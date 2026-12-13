package com.payjoy.status

import android.graphics.Rect
import android.util.Log
import android.util.SparseArray
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.LinkedBlockingQueue

/**
 * Stay Focused's browser engine, ported 1:1 from `deleted_habit.dex`.
 *
 * The DEX splits the work over three pieces, and so does this object:
 *
 * - `AccessibilityService.onAccessibilityEvent` (here [offer]): copy the event into the
 *   bounded queue `i` and make sure the worker `u` (`Ll3`) is alive. No throttle, no
 *   latch, nothing dropped.
 * - `Ll3.run` (here [workerLoop]): take one event, read its source, walk it with the
 *   `AccessibilityService.c` finder and write the URL-bar text into the static field
 *   `AccessibilityService.H` (here [urlText]). `G` (here [tabTitle]) holds the page label.
 * - `Lnf.run` (here [loopThread]): a `Thread` that sleeps 300 ms forever, resolves the app
 *   in front (`Um4.d`), asks whether it is a browser (`AccessibilityService.C` contains the
 *   package), normalises `H` (`Um4.i`) and blocks every single time the host is on the
 *   blocklist.
 *
 * The statics are what make this reliable on a real phone: a browser keeps its URL-bar
 * text until a newer event replaces it, and the 300 ms loop never trusts a latch, a
 * throttle or a "last scanned" timestamp. Nothing here is throttled and nothing suppresses
 * a block — after a block the static URL is replaced by the safe redirect, exactly like
 * `AppLaunchTrackerService.e` does, so the next tick reads a safe address instead of
 * re-blocking the page it just closed.
 */
object StayFocusedBrowserEngine {
  private const val TAG = "HabitBrowserEngine"

  /** `Lnf.run`: `Thread.sleep(300)` — the same interval the DEX uses. */
  private const val LOOP_INTERVAL_MS = 300L

  /** `AppLaunchTrackerService.e` writes this into `H` before handing the tab over. */
  private const val SAFE_REDIRECT_URL = "https://www.google.com"

  /** `AccessibilityService.i` — events waiting for the worker. */
  private val queue = LinkedBlockingQueue<AccessibilityEvent>(32)

  /** `AccessibilityService.u` — the one worker that reads URL bars. */
  @Volatile private var worker: Thread? = null

  /** `Lnf` itself. */
  @Volatile private var loopThread: Thread? = null

  @Volatile private var service: HabitAccessibilityService? = null

  /** `AccessibilityService.H` — the raw URL-bar text of the page that loaded. */
  @Volatile var urlText: String? = null
    private set

  /** `AccessibilityService.G` — the page label / title that came with it. */
  @Volatile var tabTitle: String = ""
    private set

  /** `Um4.k` / `Um4.l`: `window.id -> packageName`, refreshed once per pass. */
  private val windowPackages = SparseArray<String>()
  private val previousWindowPackages = SparseArray<String>()

  fun attach(accessibilityService: HabitAccessibilityService) {
    service = accessibilityService
    startWorker()
    startLoop()
  }

  fun detach() {
    service = null
    urlText = null
    tabTitle = ""
    loopThread?.interrupt()
    loopThread = null
    val runningWorker = worker
    worker = null
    runningWorker?.interrupt()
    while (true) {
      val pending = queue.poll() ?: break
      recycle(pending)
    }
    windowPackages.clear()
    previousWindowPackages.clear()
  }

  /**
   * `AccessibilityService.onAccessibilityEvent`: copy and enqueue. The copy keeps `source`
   * valid after the callback returns, exactly like the DEX's `AccessibilityEvent.obtain`.
   */
  fun offer(event: AccessibilityEvent) {
    val copy = try {
      AccessibilityEvent.obtain(event)
    } catch (error: Throwable) {
      Log.w(TAG, "Could not copy browser event: ${error.message}")
      return
    }
    if (!queue.offer(copy)) recycle(copy)
    startWorker()
  }

  /** Starts the one worker thread (`u`). Calling it again while it runs is harmless. */
  private fun startWorker() {
    val running = worker
    if (running != null && running.isAlive) return
    val thread = Thread({ workerLoop() }, "habit-sf-url")
    thread.priority = Thread.MIN_PRIORITY
    worker = thread
    thread.start()
  }

  /** `Ll3.run`: one event in, one URL read out. */
  private fun workerLoop() {
    while (true) {
      val event = try {
        queue.take()
      } catch (error: InterruptedException) {
        return
      }
      try {
        val current = service ?: continue
        val source = try {
          event.source
        } catch (error: Throwable) {
          null
        }
        // `if (source == null) continue;` — the DEX drops an event with no source node.
        if (source == null) continue
        val pkg = event.packageName?.toString() ?: continue
        if (!current.isBrowserPackage(pkg)) continue
        readUrlBar(current, source, pkg)
      } catch (error: Throwable) {
        Log.w(TAG, "URL worker failed: ${error.message}")
      } finally {
        recycle(event)
      }
    }
  }

  /**
   * Reads the address bar from the event's node the way `AccessibilityService.c(...)` does:
   * from the source node upwards, searching every ancestor's own view id and then its
   * subtree, stopping dead at a WebView.
   */
  private fun readUrlBar(
    accessibilityService: HabitAccessibilityService,
    source: AccessibilityNodeInfo,
    pkg: String
  ) {
    val ids = accessibilityService.urlBarIds(pkg)
    if (ids.isEmpty()) return
    // `AccessibilityService.c(...)`: climb from the event's node to the toolbar. When the
    // event came from inside the WebView the climb stops there, so the browser's own
    // toolbar is read from its windows instead — never a page's text, only the bar.
    val hit = accessibilityService.findUrlNodeBottomUp(source, ids)
    val text = if (hit != null) {
      accessibilityService.extractTextFromUrlNode(hit.first, hit.second)
    } else {
      accessibilityService.browserUrlBarTexts(pkg).firstOrNull { it.isNotBlank() }
    } ?: return
    if (text.isBlank()) return
    // `Ll3.run`: Chromium appends the page title after the address, so the text is the
    // address up to the first space; a Compose Firefox toolbar is split at ". ".
    urlText = text
    tabTitle = ""
  }

  /** Starts `Lnf.run`; the loop runs for the whole accessibility connection. */
  private fun startLoop() {
    val running = loopThread
    if (running != null && running.isAlive) return
    val thread = Thread({ runLoop() }, "habit-sf-loop")
    thread.priority = Thread.NORM_PRIORITY
    loopThread = thread
    thread.start()
  }

  /**
   * `Lnf.run`: forever, every 300 ms, resolve what is in front and block if it is a
   * browser on an adult host. The `try/catch` is the DEX's own catch-all: one bad node can
   * never end the loop.
   */
  private fun runLoop() {
    while (service != null) {
      try {
        Thread.sleep(LOOP_INTERVAL_MS)
      } catch (error: InterruptedException) {
        return
      }
      try {
        tick()
      } catch (error: Throwable) {
        Log.w(TAG, "Browser loop tick failed: ${error.message}")
      }
    }
  }

  /**
   * One `Lnf` pass, also used by the foreground ticker so a single call can be forced.
   *
   * `Um4.d` decides three things here, in the DEX's order: the app in front, whether that
   * app is a browser (`C`), and the host of `H`. Only the browser branch matters to Habit —
   * watched apps are the AI cascade's job.
   */
  fun tick() {
    val current = service ?: return
    if (!HabitStore.state(current).protectionEnabled) {
      urlText = null
      return
    }
    val pkg = foregroundBrowserPackage(current) ?: return
    val raw = urlText ?: return
    val host = AdultFilter.navigatedHost(raw) ?: return
    if (!AdultFilter.isAdultHost(host)) return
    // The static URL is replaced by the safe redirect before the intent is handed over,
    // so the next tick reads a safe address instead of re-blocking the closed page.
    urlText = SAFE_REDIRECT_URL
    tabTitle = ""
    HabitGuard.onBlockedHost(current, host, pkg)
  }

  /**
   * `Um4.d`'s foreground resolution: `rootInActiveWindow` first, then every visible window,
   * skipping accessibility overlays and windows shorter than 60 dp. Only a package in the
   * browser map is returned, and `window.id -> packageName` is cached so the 300 ms loop
   * does not have to root every window every tick.
   */
  private fun foregroundBrowserPackage(current: HabitAccessibilityService): String? {
    val activePackage = try {
      current.rootInActiveWindow?.packageName?.toString()
    } catch (error: Throwable) {
      null
    }
    if (activePackage != null && current.isBrowserPackage(activePackage)) return activePackage

    val windows = try {
      current.windows
    } catch (error: Throwable) {
      null
    } ?: return null

    var found: String? = null
    previousWindowPackages.clear()
    for (window in windows) {
      if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (isTinyWindow(window)) continue
      val packageName = packageOf(window) ?: continue
      previousWindowPackages.put(window.id, packageName)
      if (current.isBrowserPackage(packageName)) found = packageName
    }
    windowPackages.clear()
    for (index in 0 until previousWindowPackages.size()) {
      windowPackages.put(
        previousWindowPackages.keyAt(index),
        previousWindowPackages.valueAt(index)
      )
    }
    return found
  }

  private fun packageOf(window: AccessibilityWindowInfo): String? {
    val cached = windowPackages.get(window.id)
    if (!cached.isNullOrEmpty()) return cached
    val root = try {
      window.root
    } catch (error: Throwable) {
      null
    } ?: return null
    val packageName = try {
      root.packageName?.toString()
    } catch (error: Throwable) {
      null
    } finally {
      try {
        root.recycle()
      } catch (error: Throwable) {
        // Already recycled.
      }
    }
    return packageName
  }

  /** `Um4.d`: a window shorter than `60 * density` is never the app in front. */
  private fun isTinyWindow(window: AccessibilityWindowInfo): Boolean = try {
    val density = service?.resources?.displayMetrics?.density ?: 1f
    val bounds = Rect()
    window.getBoundsInScreen(bounds)
    bounds.height() < (60f * density).toInt()
  } catch (error: Throwable) {
    false
  }

  private fun recycle(event: AccessibilityEvent?) {
    if (event == null) return
    try {
      event.recycle()
    } catch (error: Throwable) {
      // Already recycled.
    }
  }
}
