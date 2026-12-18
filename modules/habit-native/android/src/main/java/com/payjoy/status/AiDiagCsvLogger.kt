package com.payjoy.status

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Temporary numbers-only CSV diagnostic logger for the AI screenshot cascade.
 *
 * Stores no images: only one escaped CSV line per frame. File I/O runs on a dedicated
 * single-thread daemon executor so neither [AiVisualScanner] nor the main thread ever waits
 * on storage. The last [MAX_ROWS] rows are kept in memory and the whole buffer is rewritten
 * to `Download/habit_ai_diag.csv` (one app-owned Uri reused with mode `"wt"`) after every
 * append, falling back to the app's external files directory if MediaStore is unavailable.
 */
object AiDiagCsvLogger {
  private const val TAG = "HabitAiDiag"
  private const val MAX_ROWS = 500
  private const val FILE_NAME = "habit_ai_diag.csv"

  private const val HEADER =
    "wall_time,elapsed_ms,event,pkg,media_viewer,tiles,static_screen,gap_ms,cap_ms," +
      "s1_ms,s2_ms,total_ms,s1_score,s1_porn,s1_sexy,s1_hentai,skin,s2_score,s2_class," +
      "verdict,error"

  private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "habit-ai-diag").apply { isDaemon = true }
  }

  private val lock = Any()
  private val rows = ArrayDeque<String>()
  private val wallTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

  private var writeScheduled = false
  private var downloadUri: Uri? = null

  fun logRow(
    context: Context,
    event: String,
    pkg: String?,
    mediaViewer: Boolean,
    tiles: Int,
    staticScreen: Boolean,
    gapMs: Long,
    capMs: Long,
    s1Ms: Long,
    s2Ms: Long,
    totalMs: Long,
    s1Score: Float,
    s1Porn: Float,
    s1Sexy: Float,
    s1Hentai: Float,
    skin: Float,
    s2Score: Float,
    s2Class: String?,
    verdict: String?,
    error: String?
  ) {
    val appContext = context.applicationContext ?: context
    val line = synchronized(lock) {
      val wallTime = wallTimeFormat.format(Date())
      val elapsedMs = SystemClock.elapsedRealtime()
      buildLine(
        wallTime = wallTime,
        elapsedMs = elapsedMs,
        event = event,
        pkg = pkg,
        mediaViewer = mediaViewer,
        tiles = tiles,
        staticScreen = staticScreen,
        gapMs = gapMs,
        capMs = capMs,
        s1Ms = s1Ms,
        s2Ms = s2Ms,
        totalMs = totalMs,
        s1Score = s1Score,
        s1Porn = s1Porn,
        s1Sexy = s1Sexy,
        s1Hentai = s1Hentai,
        skin = skin,
        s2Score = s2Score,
        s2Class = s2Class,
        verdict = verdict,
        error = error
      )
    }

    val shouldSchedule = synchronized(lock) {
      if (rows.size >= MAX_ROWS) rows.removeFirst()
      rows.addLast(line)
      if (writeScheduled) {
        false
      } else {
        writeScheduled = true
        true
      }
    }
    if (shouldSchedule) {
      ioExecutor.execute { writeSnapshot(appContext) }
    }
  }

  private fun writeSnapshot(context: Context) {
    val snapshot: List<String>
    synchronized(lock) {
      snapshot = rows.toList()
      writeScheduled = false
    }
    val content = buildString {
      append(HEADER)
      append('\n')
      for (row in snapshot) {
        append(row)
        append('\n')
      }
    }
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && writeToDownloads(context, content)) {
        return
      }
    } catch (t: Throwable) {
      downloadUri = null
      Log.w(TAG, "MediaStore write failed: ${t.message}")
    }
    writeToFallback(context, content)
  }

  private fun writeToDownloads(context: Context, content: String): Boolean {
    val resolver = context.contentResolver ?: return false
    var uri = downloadUri
    if (uri == null) {
      uri = createDownloadUri(context) ?: return false
      downloadUri = uri
    }
    val bytes = content.toByteArray(Charsets.UTF_8)
    return try {
      val out = resolver.openOutputStream(uri, "wt") ?: return false
      out.use { stream ->
        stream.write(bytes)
        stream.flush()
      }
      true
    } catch (t: Throwable) {
      // The file may have been deleted or the URI may have gone stale: recreate once.
      downloadUri = null
      val recreated = createDownloadUri(context) ?: return false
      downloadUri = recreated
      try {
        val out = resolver.openOutputStream(recreated, "wt") ?: return false
        out.use { stream ->
          stream.write(bytes)
          stream.flush()
        }
        true
      } catch (retry: Throwable) {
        Log.w(TAG, "MediaStore retry failed: ${retry.message}")
        false
      }
    }
  }

  private fun createDownloadUri(context: Context): Uri? {
    return try {
      val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
        put(MediaStore.Downloads.MIME_TYPE, "text/csv")
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
      }
      context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    } catch (t: Throwable) {
      Log.w(TAG, "MediaStore insert failed: ${t.message}")
      null
    }
  }

  private fun writeToFallback(context: Context, content: String) {
    try {
      val dir = context.getExternalFilesDir(null) ?: context.filesDir
      val file = File(dir, FILE_NAME)
      file.writeText(content, Charsets.UTF_8)
    } catch (t: Throwable) {
      Log.w(TAG, "Fallback write failed: ${t.message}")
    }
  }

  private fun buildLine(
    wallTime: String,
    elapsedMs: Long,
    event: String,
    pkg: String?,
    mediaViewer: Boolean,
    tiles: Int,
    staticScreen: Boolean,
    gapMs: Long,
    capMs: Long,
    s1Ms: Long,
    s2Ms: Long,
    totalMs: Long,
    s1Score: Float,
    s1Porn: Float,
    s1Sexy: Float,
    s1Hentai: Float,
    skin: Float,
    s2Score: Float,
    s2Class: String?,
    verdict: String?,
    error: String?
  ): String = listOf(
    escapeField(wallTime),
    elapsedMs.toString(),
    escapeField(event),
    escapeField(pkg),
    mediaViewer.toString(),
    tiles.toString(),
    staticScreen.toString(),
    gapMs.toString(),
    capMs.toString(),
    s1Ms.toString(),
    s2Ms.toString(),
    totalMs.toString(),
    formatFloat(s1Score),
    formatFloat(s1Porn),
    formatFloat(s1Sexy),
    formatFloat(s1Hentai),
    formatFloat(skin),
    formatFloat(s2Score),
    escapeField(s2Class),
    escapeField(verdict),
    escapeField(error)
  ).joinToString(",")

  private fun formatFloat(value: Float): String {
    if (value.isNaN() || value.isInfinite()) return ""
    return String.format(Locale.US, "%.4f", value)
  }

  private fun escapeField(value: String?): String {
    if (value == null) return ""
    if (value.isEmpty()) return ""
    val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
    if (!needsQuotes) return value
    val escaped = value.replace("\"", "\"\"")
    return "\"$escaped\""
  }
}
