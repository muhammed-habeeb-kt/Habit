package com.payjoy.status

import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Stay Focused's browser engine, with the two state bugs that made blocking die on device
 * fixed.
 *
 * - `onAccessibilityEvent` (here [offer]) reads the URL bar **synchronously**, on the thread
 *   that owns the event, while `event.source` is still valid. Android recycles an event (and
 *   seals its source node) as soon as the callback returns, so handing the event to a worker
 *   thread made `event.source` null there and every event was dropped.
 * - `Lnf` (here [runLoop]) no longer trusts the last text a single event left behind. Every
 *   300 ms pass reads the **live** toolbar of the browser in front — `rootInActiveWindow`
 *   and every window in `service.windows` — through every view id of that browser, so the
 *   real address on screen is re-read on attempt #1, #2, #10, after a block, after a tab
 *   switch inside the same activity and after the previous redirect replaced the tab.
 *
 * Every branch that ends in a positive host calls [HabitGuard.onBlockedHost], which has no
 * multi-second suppressor: only a 350 ms intent-launch guard so two ticks of the same intent
 * transition cannot stack redirects.
 */
object StayFocusedBrowserEngine {
  private const val TAG = "HabitBrowserEngine"

  /** `Lnf.run`: `Thread.sleep(300)` — the same interval the DEX uses. */
  private const val LOOP_INTERVAL_MS = 300L

  /** `AppLaunchTrackerService.e` writes this into `H` before handing the tab over. */
  private const val SAFE_REDIRECT_URL = "https://www.google.com"

  /** The 300 ms `Lnf` thread. Re-started from the service connection and every event. */
  @Volatile private var loopThread: Thread? = null

  @Volatile private var service: HabitAccessibilityService? = null

  /** `AccessibilityService.H` — the raw URL-bar text last read from the live toolbar. */
  @Volatile var urlText: String? = null
    private set

  /** `AccessibilityService.G` — the page label / title that came with it. */
  @Volatile var tabTitle: String = ""
    private set

  /** One pass at a time: an event on the main thread and the 300 ms thread can overlap. */
  private val tickInFlight = AtomicBoolean(false)

  // Temporary live telemetry shown in the persistent notification.
  private val tickCount = AtomicLong(0L)
  private val eventCount = AtomicLong(0L)
  private val blockCount = AtomicLong(0L)

  @Volatile var diagLine: String = "init"

  fun attach(accessibilityService: HabitAccessibilityService) {
    ensureRunning(accessibilityService)
  }

  /**
   * Binds the service and makes sure `habit-sf-loop` is alive.
   *
   * Called from `onServiceConnected` **and** from the very top of every
   * `onAccessibilityEvent`, exactly like the DEX checks `thread == null || !thread.isAlive`:
   * after an APK update the loop starts with the first browser event even if the user never
   * toggled accessibility off and on.
   */
  fun ensureRunning(accessibilityService: HabitAccessibilityService) {
    service = accessibilityService
    val running = loopThread
    if (running != null && running.isAlive) return
    val thread = Thread({ runLoop() }, "habit-sf-loop")
    thread.priority = Thread.NORM_PRIORITY
    loopThread = thread
    thread.start()
  }

  fun detach() {
    service = null
    urlText = null
    tabTitle = ""
    val runningLoop = loopThread
    loopThread = null
    runningLoop?.interrupt()
  }

  /**
   * `AccessibilityService.onAccessibilityEvent`: read the bar now, then judge the toolbar.
   *
   * The event itself is never queued and never touched off the callback thread — that copy
   * is precisely what used to lose the URL. Only the package name and a synchronous source
   * read are used, and [tick] re-reads the live toolbar anyway, so a null / WebView-sourced
   * `event.source` costs nothing.
   */
  fun offer(event: AccessibilityEvent, eventPackage: String? = null) {
    eventCount.incrementAndGet()
    val current = service ?: return
    try {
      val pkg = eventPackage ?: event.packageName?.toString()
      if (pkg != null && current.isBrowserPackage(pkg)) {
        readFromEventSource(current, event, pkg)
      }
    } catch (error: Throwable) {
      Log.w(TAG, "URL bar read from the event failed: ${error.message}")
    }
    // Judged right here on the callback thread, while the event is still alive and the
    // accessibility binder gives this process full priority even when Habit has no visible
    // window on HyperOS.
    tick()
  }

  /**
   * The DEX's `AccessibilityService.c` search, run while the event is still alive.
   *
   * Starting from `event.source` is what makes Firefox's Jetpack Compose toolbar readable:
   * the event originates inside the address bar, while a walk from the window root has to
   * guess a five-level nesting. A source that is null (or already sealed) simply falls
   * through to the live toolbar read in [tick].
   */
  private fun readFromEventSource(
    accessibilityService: HabitAccessibilityService,
    event: AccessibilityEvent,
    pkg: String
  ) {
    val ids = accessibilityService.urlBarIds(pkg)
    if (ids.isEmpty()) return
    val source = try {
      event.source
    } catch (error: Throwable) {
      null
    } ?: return
    val hit = try {
      accessibilityService.findUrlNodeBottomUp(source, ids)
    } catch (error: Throwable) {
      null
    } ?: return
    val text = try {
      accessibilityService.extractTextFromUrlNode(hit.first, hit.second)
    } catch (error: Throwable) {
      null
    } ?: return
    if (text.isBlank()) return
    urlText = text
    tabTitle = ""
  }

  /** Starts `Lnf.run`; the loop runs for the whole accessibility connection. */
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
   * One `Lnf` pass: the browser in front, its live toolbar, and a block on every match.
   *
   * Also called by the foreground ticker and by [offer], so a single call can be forced from
   * any of the three paths. Nothing here is throttled, latched or remembered except the last
   * URL text, which is only a fallback for a tick whose toolbar is momentarily unreadable
   * (a hidden bar, a loading page, a translucent overlay).
   */
  fun tick() {
    tickCount.incrementAndGet()
    val current = service
    if (current == null) {
      diagLine = buildDiag(null, null, emptyList(), null, "noService")
      return
    }
    if (!tickInFlight.compareAndSet(false, true)) {
      diagLine = buildDiag(current, null, emptyList(), null, "inFlight")
      return
    }
    var resolvedPkg: String? = null
    var live: List<String> = emptyList()
    var adultHost: String? = null
    var skip = "ok"
    try {
      if (!HabitStore.state(current).protectionEnabled) {
        urlText = null
        skip = "protOff"
        return
      }
      // HyperOS can freeze plain background threads when Habit has no visible window, so
      // keep the foreground service (and its 1 s ticker) alive whenever protection is on.
      if (!HabitForegroundService.isRunning) HabitForegroundService.start(current)
      val pkg = foregroundBrowserPackage(current)
      if (pkg == null) {
        skip = when {
          HabitGuard.isBlockScreenShowing() -> "ovl"
          hasHabitAccessibilityOverlay(current) -> "accOvl"
          else -> "noPkg"
        }
        return
      }
      resolvedPkg = pkg
      live = liveToolbarTexts(current, pkg)
      if (live.isNotEmpty()) urlText = live.first()
      // The live read is the truth; the remembered text only covers a tick whose toolbar
      // could not be read at all, which is what kept attempt #2 unblocked before.
      val texts = if (live.isNotEmpty()) live else listOfNotNull(urlText)
      val adult = texts.firstNotNullOfOrNull { text ->
        AdultFilter.navigatedHost(text)?.takeIf { host -> AdultFilter.isAdultHost(host) }
      }
      if (adult == null) {
        skip = "noAdult"
        return
      }
      adultHost = adult
      // The static URL is replaced by the safe redirect before the intent is handed over,
      // so a tick that lands while the redirect is still travelling reads a safe address
      // instead of counting the same page twice.
      urlText = SAFE_REDIRECT_URL
      tabTitle = ""
      blockCount.incrementAndGet()
      HabitGuard.onBlockedHost(current, adult, pkg)
    } catch (error: Throwable) {
      skip = "err:${error.message?.take(40)}"
      Log.w(TAG, "Browser loop tick failed: ${error.message}")
    } finally {
      tickInFlight.set(false)
      diagLine = buildDiag(current, resolvedPkg, live, adultHost, skip)
    }
  }

  private fun hasHabitAccessibilityOverlay(current: HabitAccessibilityService): Boolean = try {
    current.windows.orEmpty().any {
      it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && packageOf(it) == current.packageName
    }
  } catch (error: Throwable) {
    false
  }

  private fun buildDiag(
    current: HabitAccessibilityService?,
    resolvedPkg: String?,
    live: List<String>,
    adultHost: String?,
    skip: String
  ): String {
    val protection = try {
      current != null && HabitStore.state(current).protectionEnabled
    } catch (error: Throwable) {
      false
    }
    val activePkg = try {
      current?.rootInActiveWindow?.packageName?.toString()
    } catch (error: Throwable) {
      null
    }
    val windowCount = try {
      current?.windows?.size ?: -1
    } catch (error: Throwable) {
      -1
    }
    val line1 = "T=${tickCount.get()} E=${eventCount.get()} B=${blockCount.get()}" +
      " prot=$protection ovl=${HabitGuard.isBlockScreenShowing()}" +
      " act=${activePkg?.substringAfterLast('.') ?: "null"} win=$windowCount"
    val line2 = "pkg=${resolvedPkg?.substringAfterLast('.') ?: "null"}" +
      " bar=${live.firstOrNull()?.take(24) ?: "empty"}" +
      " H=${urlText?.take(24) ?: "null"}" +
      " host=${adultHost ?: "none"} skip=$skip | ${HabitGuard.lastBlockDiag}"
    return "$line1\n$line2"
  }

  /**
   * Every URL-bar text the browser in front is showing right now.
   *
   * This is the fix for "attempt #2 is never blocked": the address is re-read from the live
   * node tree on every pass instead of trusting the text one event left in [urlText].
   */
  private fun liveToolbarTexts(
    accessibilityService: HabitAccessibilityService,
    pkg: String
  ): List<String> = try {
    accessibilityService.browserUrlBarTexts(pkg).filter { it.isNotBlank() }
  } catch (error: Throwable) {
    Log.w(TAG, "Live toolbar read failed: ${error.message}")
    emptyList()
  }

  /**
   * The browser the user is actually looking at, resolved from the live window list.
   *
   * `rootInActiveWindow` wins when it is a browser. Otherwise the topmost real window in
   * `service.windows` is used — read from its own root every pass, never from a cached
   * `window.id -> packageName`, because Android reuses window ids and a stale entry is how
   * the front browser stopped being recognized after a tab switch. Accessibility overlays,
   * the status strip and Habit's own block screen are skipped, and a block screen covering
   * the page means there is nothing left to block until the user leaves it.
   */
  private fun foregroundBrowserPackage(current: HabitAccessibilityService): String? {
    // Habit's own block screen covers the display: the page underneath is already closed
    // off, so no tick may redirect or redraw it. Checking the real attached state also
    // covers the preferred TYPE_APPLICATION_OVERLAY window, which AccessibilityWindowInfo
    // does not report as TYPE_ACCESSIBILITY_OVERLAY.
    if (HabitGuard.isBlockScreenShowing()) return null

    val windows = try {
      current.windows
    } catch (error: Throwable) {
      null
    }

    // Keep the accessibility-overlay check as a second guard for a block window whose
    // attachment flag is momentarily not visible from a background thread.
    for (window in windows.orEmpty()) {
      if (window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (packageOf(window) == current.packageName) return null
    }

    val active = try {
      current.rootInActiveWindow
    } catch (error: Throwable) {
      null
    }
    val activePackage = try {
      active?.packageName?.toString()
    } catch (error: Throwable) {
      null
    }
    // Only a real browser root wins here. Habit's own app window (for example Habit open in
    // a Xiaomi floating window over the browser), a keyboard or a system overlay is skipped
    // and the browser window underneath is resolved from `service.windows` instead.
    if (
      activePackage != null &&
      activePackage != current.packageName &&
      !current.isTransientOverlay(activePackage) &&
      current.isBrowserPackage(activePackage)
    ) {
      return activePackage
    }

    if (windows == null) return null

    // Every visible window is judged the same way, full-screen, split-screen or floating:
    // there is deliberately no multi-window geometry gate here (the old `Um4.d` only
    // recognised a browser when a floating/split window was present, which is why blocking
    // worked in Habit's floating window and died in normal full-screen browsing).
    var found: String? = null
    var foundLayer = Int.MIN_VALUE
    for (window in windows) {
      val type = window.type
      if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
      if (type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) continue
      if (isTinyWindow(current, window)) continue
      val packageName = packageOf(window) ?: continue
      if (packageName == current.packageName) continue
      if (current.isTransientOverlay(packageName)) continue
      if (!current.isBrowserPackage(packageName)) continue
      val layer = try {
        window.layer
      } catch (error: Throwable) {
        0
      }
      if (layer > foundLayer) {
        foundLayer = layer
        found = packageName
      }
    }
    return found
  }

  /**
   * Package of one window, always from a freshly fetched root. There is no `window.id` cache
   * here on purpose: a reused / stale id could hide a browser, and a browser window's root
   * must be read live on every pass.
   */
  private fun packageOf(window: AccessibilityWindowInfo): String? = try {
    window.root?.packageName?.toString()
  } catch (error: Throwable) {
    null
  }

  /** `Um4.d`: a window shorter than `60 * density` is never the app in front. */
  private fun isTinyWindow(
    current: HabitAccessibilityService,
    window: AccessibilityWindowInfo
  ): Boolean = try {
    val density = current.resources.displayMetrics.density
    val bounds = Rect()
    window.getBoundsInScreen(bounds)
    bounds.height() < (60f * density).toInt()
  } catch (error: Throwable) {
    false
  }
}
