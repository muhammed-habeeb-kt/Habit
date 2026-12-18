package com.payjoy.status

import android.accessibilityservice.AccessibilityService
import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.util.concurrent.Executors

/**
 * Temporary diagnostic helper for Telegram.
 *
 * Records the accessibility node tree shape (never middle chat message text) so the Telegram
 * media viewport can be verified on a real device. Triggered only for
 * `org.telegram.messenger`, throttled to at most one snapshot every 1500 ms and capped at
 * 15 snapshots per session. All snapshots are written to `Download/habit_tg_dump.txt` via
 * MediaStore (with an app-specific external fallback).
 */
object TelegramUiDumper {
  private const val TAG = "TelegramUiDumper"
  private const val TELEGRAM_PACKAGE = "org.telegram.messenger"
  private const val THROTTLE_MS = 1_500L
  private const val MAX_SNAPSHOTS = 15
  private const val MAX_DEPTH = 12
  private const val MAX_NODES = 120
  private const val SHORT_TEXT_LENGTH = 24
  private const val FILE_NAME = "habit_tg_dump.txt"

  private val snapshots = ArrayList<String>()
  private val writer = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "habit-tg-dump").apply { isDaemon = true }
  }
  private var lastSnapshotAt = 0L
  private var snapshotCount = 0

  fun onEvent(service: AccessibilityService, event: AccessibilityEvent) {
    try {
      if (event.packageName?.toString() != TELEGRAM_PACKAGE) return
      val type = event.eventType
      if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
        type != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
        type != AccessibilityEvent.TYPE_VIEW_CLICKED
      ) {
        return
      }
      val now = SystemClock.elapsedRealtime()
      // Reject a null-root event before spending a throttle slot or a snapshot count.
      val root = service.rootInActiveWindow ?: return
      synchronized(this) {
        if (snapshotCount >= MAX_SNAPSHOTS) return
        if (now - lastSnapshotAt < THROTTLE_MS) return
        lastSnapshotAt = now
        snapshotCount += 1
      }
      val screenHeight = service.resources.displayMetrics.heightPixels.coerceAtLeast(1)
      val body = StringBuilder()
      body.append("--- snapshot #").append(snapshotCount)
        .append(" type=").append(eventTypeName(type))
        .append(" at=").append(now).append("ms ---\n")
      walk(root, screenHeight, body)
      synchronized(this) {
        snapshots.add(body.toString())
        val dump = buildDump()
        writer.execute { writeDump(service.applicationContext, dump) }
      }
    } catch (error: Throwable) {
      Log.w(TAG, "snapshot failed: ${error.message}")
    }
  }

  private fun buildDump(): String {
    val builder = StringBuilder()
    builder.append("=== Habit Telegram UI dump ===\n")
    builder.append("snapshots: ").append(snapshots.size).append("\n\n")
    for (snapshot in snapshots) builder.append(snapshot)
    return builder.toString()
  }

  private fun walk(root: AccessibilityNodeInfo, screenHeight: Int, out: StringBuilder) {
    val queue = ArrayDeque<Pending>()
    queue.add(Pending(root, 0, false))
    var count = 0
    while (queue.isNotEmpty() && count < MAX_NODES) {
      val current = queue.removeFirst()
      val node = current.node
      try {
        count += 1
        recordNode(node, current.depth, screenHeight, out)
        if (current.depth < MAX_DEPTH && count < MAX_NODES) {
          val children = node.childCount
          for (index in 0 until children) {
            if (count + queue.size >= MAX_NODES) break
            val child = try {
              node.getChild(index)
            } catch (error: Throwable) {
              null
            } ?: continue
            queue.add(Pending(child, current.depth + 1, true))
          }
        }
      } catch (error: Throwable) {
        out.append("  (node error: ").append(error.javaClass.simpleName).append(")\n")
      } finally {
        if (current.owned) {
          try {
            node.recycle()
          } catch (error: Throwable) {
            // Already recycled.
          }
        }
      }
    }
    while (queue.isNotEmpty()) {
      val leftover = queue.removeFirst()
      if (leftover.owned) {
        try {
          leftover.node.recycle()
        } catch (error: Throwable) {
          // Already recycled.
        }
      }
    }
  }

  private fun recordNode(
    node: AccessibilityNodeInfo,
    depth: Int,
    screenHeight: Int,
    out: StringBuilder
  ) {
    val className = shortClassName(node.className?.toString())
    val viewId = node.viewIdResourceName
    val bounds = Rect()
    node.getBoundsInScreen(bounds)
    val clickable = node.isClickable
    val scrollable = node.isScrollable
    val editable = node.isEditable
    val childCount = node.childCount
    val text = node.text?.toString()
    val description = node.contentDescription?.toString()
    val textLen = text?.length ?: 0
    val descLen = description?.length ?: 0

    out.append("  ".repeat(depth.coerceAtMost(MAX_DEPTH)))
      .append("d=").append(depth)
      .append(" cls=").append(className)
      .append(" id=").append(viewId ?: "-")
      .append(" b=[").append(bounds.left).append(',').append(bounds.top)
      .append("][").append(bounds.right).append(',').append(bounds.bottom).append(']')
      .append(" click=").append(clickable)
      .append(" scroll=").append(scrollable)
      .append(" edit=").append(editable)
      .append(" children=").append(childCount)
      .append(" textLen=").append(textLen)
      .append(" descLen=").append(descLen)

    // Privacy rule: never dump middle chat message text. Short text / description is only
    // included for chrome zones (top 18% or bottom 18% of the screen) or for a non-scrollable
    // clickable button.
    val centerY = bounds.centerY()
    val inChromeZone =
      centerY <= (screenHeight * 0.18f).toInt() ||
        centerY >= (screenHeight * 0.82f).toInt()
    val isNonScrollableButton = clickable && !scrollable
    if (inChromeZone || isNonScrollableButton) {
      if (text != null && text.isNotEmpty() && text.length <= SHORT_TEXT_LENGTH) {
        out.append(" text=\"").append(escape(text)).append('"')
      }
      if (description != null && description.isNotEmpty() &&
        description.length <= SHORT_TEXT_LENGTH
      ) {
        out.append(" desc=\"").append(escape(description)).append('"')
      }
    }
    out.append('\n')
  }

  private fun shortClassName(name: String?): String {
    if (name.isNullOrEmpty()) return "-"
    return name.substringAfterLast('.')
  }

  private fun eventTypeName(type: Int): String = when (type) {
    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "WINDOW_STATE_CHANGED"
    AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "WINDOWS_CHANGED"
    AccessibilityEvent.TYPE_VIEW_CLICKED -> "VIEW_CLICKED"
    else -> type.toString()
  }

  private fun escape(value: String): String =
    value.replace("\\", "\\\\").replace("\n", " ").replace("\r", " ").replace("\"", "'")

  private fun writeDump(context: Context, dump: String) {
    try {
      val saved = writeToDownloads(context, dump)
      if (!saved) writeToAppExternal(context, dump)
    } catch (error: Throwable) {
      Log.w(TAG, "download write failed: ${error.message}")
      try {
        writeToAppExternal(context, dump)
      } catch (fallbackError: Throwable) {
        Log.w(TAG, "fallback write failed: ${fallbackError.message}")
      }
    }
  }

  private fun writeToDownloads(context: Context, dump: String): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    return try {
      val resolver = context.contentResolver
      val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
      var uri: Uri? = null
      val existing = resolver.query(
        collection,
        arrayOf(MediaStore.Downloads._ID),
        "${MediaStore.Downloads.DISPLAY_NAME} = ?",
        arrayOf(FILE_NAME),
        null
      )
      existing?.use { cursor ->
        if (cursor.moveToFirst()) {
          val id = cursor.getLong(0)
          uri = Uri.withAppendedPath(collection, id.toString())
        }
      }
      if (uri == null) {
        val values = ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
          put(MediaStore.Downloads.MIME_TYPE, "text/plain")
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
        uri = resolver.insert(collection, values)
      }
      val target = uri ?: return false
      resolver.openOutputStream(target, "wt")?.use { stream ->
        stream.write(dump.toByteArray(Charsets.UTF_8))
        stream.flush()
      } ?: return false
      val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
      try {
        resolver.update(target, done, null, null)
      } catch (error: Throwable) {
        // Some providers reject IS_PENDING updates on existing rows; the write already landed.
      }
      true
    } catch (error: Throwable) {
      Log.w(TAG, "MediaStore download write failed: ${error.message}")
      false
    }
  }

  private fun writeToAppExternal(context: Context, dump: String) {
    val dir = context.getExternalFilesDir(null) ?: context.filesDir
    if (!dir.exists()) dir.mkdirs()
    val file = File(dir, FILE_NAME)
    file.writeText(dump, Charsets.UTF_8)
  }

  private data class Pending(
    val node: AccessibilityNodeInfo,
    val depth: Int,
    val owned: Boolean
  )
}
