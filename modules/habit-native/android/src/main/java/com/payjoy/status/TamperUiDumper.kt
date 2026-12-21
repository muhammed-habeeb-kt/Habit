package com.payjoy.status

import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Temporary diagnostic logger for the MIUI Launcher [i] popup and the 400 ms App info launch
 * delay. Writes the last 250 event / node-tree lines to Download/habit_tamper_diag.txt through
 * MediaStore, falling back to the app's external files directory when MediaStore is
 * unavailable. All disk I/O runs on one daemon thread so accessibility callbacks never block.
 */
object TamperUiDumper {
  private const val FILE_NAME = "habit_tamper_diag.txt"
  private const val MAX_LINES = 250
  private const val NODE_LIMIT = 60
  private const val MAX_DEPTH = 8
  private const val DUMP_THROTTLE_MS = 150L
  private const val MAX_TEXT = 24

  private val executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "habit-tamper-diag").apply { isDaemon = true }
  }
  private val lock = Any()
  private val lines = ArrayDeque<String>()
  private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
  private var lastLogAt = 0L
  private var lastDumpAt = 0L

  /** The one app-owned Download Uri; only touched on the writer thread. */
  private var mediaUri: Uri? = null
  private var mediaPending = false

  fun logEvent(
    context: Context,
    event: AccessibilityEvent,
    root: AccessibilityNodeInfo?,
    allWindows: List<AccessibilityWindowInfo>?
  ) {
    try {
      val appContext = context.applicationContext ?: context
      val now = SystemClock.elapsedRealtime()
      val eventType = event.eventType
      val important = eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
        eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
        eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
        eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED

      var snapshot: List<String>? = null
      synchronized(lock) {
        val due = now - lastLogAt >= DUMP_THROTTLE_MS
        if (!important && !due) return
        lastLogAt = now

        val pkg = try {
          event.packageName?.toString() ?: ""
        } catch (error: Throwable) {
          ""
        }
        val eventText = try {
          event.text.joinToString(" | ") { it?.toString() ?: "" }
        } catch (error: Throwable) {
          ""
        }
        val desc = try {
          event.contentDescription?.toString() ?: ""
        } catch (error: Throwable) {
          ""
        }
        val rootPkg = try {
          root?.packageName?.toString() ?: ""
        } catch (error: Throwable) {
          ""
        }

        appendLocked(
          "${stampLocked(now)} EVENT ${eventTypeName(eventType)}($eventType) " +
            "pkg=$pkg text=[${sanitize(eventText, 80)}] " +
            "desc=[${sanitize(desc, 80)}] rootPkg=[$rootPkg]"
        )

        if (now - lastDumpAt >= DUMP_THROTTLE_MS) {
          lastDumpAt = now
          for (line in buildTreeLines(root, allWindows)) appendLocked(line)
        }
        snapshot = lines.toList()
      }
      val toWrite = snapshot ?: return
      writeAsync(appContext, toWrite)
    } catch (error: Throwable) {
      // Diagnostic logging must never crash the accessibility service.
    }
  }

  fun logNote(context: Context, note: String) {
    try {
      val appContext = context.applicationContext ?: context
      val now = SystemClock.elapsedRealtime()
      val snapshot: List<String>
      synchronized(lock) {
        appendLocked("${stampLocked(now)} NOTE ${sanitize(note, 240)}")
        lastLogAt = now
        snapshot = lines.toList()
      }
      writeAsync(appContext, snapshot)
    } catch (error: Throwable) {
      // Diagnostic logging must never crash the accessibility service.
    }
  }

  private fun stampLocked(now: Long): String =
    "${timeFormat.format(Date())} +${now}ms"

  private fun appendLocked(line: String) {
    while (lines.size >= MAX_LINES) lines.removeFirst()
    lines.addLast(line)
  }

  private fun eventTypeName(eventType: Int): String = when (eventType) {
    AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "TYPE_VIEW_LONG_CLICKED"
    AccessibilityEvent.TYPE_VIEW_CLICKED -> "TYPE_VIEW_CLICKED"
    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "TYPE_WINDOW_STATE_CHANGED"
    AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "TYPE_WINDOWS_CHANGED"
    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "TYPE_WINDOW_CONTENT_CHANGED"
    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "TYPE_VIEW_TEXT_CHANGED"
    AccessibilityEvent.TYPE_VIEW_SCROLLED -> "TYPE_VIEW_SCROLLED"
    else -> "TYPE_$eventType"
  }

  private fun buildTreeLines(
    root: AccessibilityNodeInfo?,
    allWindows: List<AccessibilityWindowInfo>?
  ): List<String> {
    val out = ArrayList<String>()
    val budget = intArrayOf(NODE_LIMIT)
    try {
      if (root != null) walkNode(root, 0, out, budget)
      if (allWindows != null) {
        for (window in allWindows) {
          if (budget[0] <= 0) break
          try {
            if (window.type == AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val windowRoot = window.root ?: continue
            val pkg = try {
              windowRoot.packageName?.toString() ?: ""
            } catch (error: Throwable) {
              ""
            }
            if (isSystemWindowPackage(pkg)) continue
            val bounds = try {
              val rect = Rect()
              window.getBoundsInScreen(rect)
              "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]"
            } catch (error: Throwable) {
              "[]"
            }
            out.add(
              "  WINDOW id=${window.id} type=${window.type} pkg=$pkg bounds=$bounds"
            )
            walkNode(windowRoot, 0, out, budget)
          } catch (error: Throwable) {
            // A window root can disappear between the list snapshot and the read.
          }
        }
      }
    } catch (error: Throwable) {
      // Keep whatever was dumped before the failure.
    }
    return out
  }

  private fun isSystemWindowPackage(pkg: String): Boolean =
    pkg == "android" || pkg == "com.android.systemui"

  private fun walkNode(
    node: AccessibilityNodeInfo,
    depth: Int,
    out: MutableList<String>,
    budget: IntArray
  ) {
    if (budget[0] <= 0 || depth > MAX_DEPTH) return
    budget[0] -= 1
    out.add(describeNode(node, depth))
    if (depth == MAX_DEPTH) return
    val count = try {
      node.childCount
    } catch (error: Throwable) {
      0
    }
    for (index in 0 until count) {
      if (budget[0] <= 0) break
      val child = try {
        node.getChild(index)
      } catch (error: Throwable) {
        null
      } ?: continue
      walkNode(child, depth + 1, out, budget)
    }
  }

  private fun describeNode(node: AccessibilityNodeInfo, depth: Int): String {
    val className = try {
      node.className?.toString() ?: ""
    } catch (error: Throwable) {
      ""
    }
    val shortClass = className.substringAfterLast('.').ifEmpty { className }
    val viewId = try {
      node.viewIdResourceName ?: ""
    } catch (error: Throwable) {
      ""
    }
    val bounds = try {
      val rect = Rect()
      node.getBoundsInScreen(rect)
      "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]"
    } catch (error: Throwable) {
      "[]"
    }
    val clickable = try {
      node.isClickable
    } catch (error: Throwable) {
      false
    }
    val longClickable = try {
      node.isLongClickable
    } catch (error: Throwable) {
      false
    }
    val text = truncate(nodeText(node))
    val desc = truncate(nodeDescription(node))
    return "  d=$depth $shortClass id=$viewId bounds=$bounds " +
      "click=$clickable longClick=$longClickable text=\"$text\" desc=\"$desc\""
  }

  private fun nodeText(node: AccessibilityNodeInfo): String? = try {
    node.text?.toString()
  } catch (error: Throwable) {
    null
  }

  private fun nodeDescription(node: AccessibilityNodeInfo): String? = try {
    node.contentDescription?.toString()
  } catch (error: Throwable) {
    null
  }

  private fun truncate(raw: String?): String {
    if (raw == null) return ""
    val cleaned = sanitize(raw, MAX_TEXT)
    return if (raw.length > MAX_TEXT) cleaned.take(MAX_TEXT) else cleaned
  }

  private fun sanitize(raw: String, max: Int): String {
    val singleLine = raw.replace('\n', ' ').replace('\r', ' ').replace('"', '\'')
    return if (singleLine.length > max) singleLine.take(max) else singleLine
  }

  private fun writeAsync(context: Context, snapshot: List<String>) {
    val content = snapshot.joinToString("\n", postfix = "\n")
    try {
      executor.execute {
        try {
          if (!writeToMediaStore(context, content)) writeToFallback(context, content)
        } catch (error: Throwable) {
          try {
            writeToFallback(context, content)
          } catch (fallbackError: Throwable) {
            // Nothing else can be done for a diagnostic log.
          }
        }
      }
    } catch (error: Throwable) {
      // Executor rejected the write; keep the in-memory lines.
    }
  }

  private fun writeToMediaStore(context: Context, content: String): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    try {
      val resolver = context.contentResolver
      var uri = mediaUri
      if (uri == null) {
        val values = ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
          put(MediaStore.Downloads.MIME_TYPE, "text/plain")
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
        uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: return false
        mediaUri = uri
        mediaPending = true
      }
      val stream = resolver.openOutputStream(uri, "wt") ?: return false
      stream.use { output ->
        output.write(content.toByteArray(Charsets.UTF_8))
        output.flush()
      }
      if (mediaPending) {
        mediaPending = false
        try {
          val done = ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
          }
          resolver.update(uri, done, null, null)
        } catch (error: Throwable) {
          // The file is still written; visibility is best-effort.
        }
      }
      return true
    } catch (error: Throwable) {
      // Permission or provider failure: the next write retries, and this write falls back.
      return false
    }
  }

  private fun writeToFallback(context: Context, content: String): Boolean {
    return try {
      val dir = context.getExternalFilesDir(null) ?: return false
      val file = File(dir, FILE_NAME)
      file.writeText(content, Charsets.UTF_8)
      true
    } catch (error: Throwable) {
      false
    }
  }
}
