package com.payjoy.status

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.util.SparseArray
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat/**
 * Watches browser windows and blocks adult pages.
 *
 * Only the URL bar of the page a browser actually navigated to is read, focused or not, and
 * a private tab has no such address at all, which is why the private-tab guard is separate:
 * browser-chrome labels, native private view ids and one secure-window probe. The URL path
 * never takes a screenshot, and nothing is stored except a per-day counter.
 */
class HabitAccessibilityService : AccessibilityService() {
  /**
   * Every browser installed on the phone, discovered through PackageManager instead of a
   * hardcoded list, so Brave, DuckDuckGo, Vivaldi, Kiwi, UC, Tor and anything else that
   * handles an http VIEW intent is guarded. Refreshed when a package is installed, removed
   * or changed, and once per service connection.
   */
  @Volatile private var discoveredBrowsers: Set<String> = emptySet()
  private var browserPackageReceiver: BroadcastReceiver? = null
  private var userPresentReceiver: BroadcastReceiver? = null
  /**
   * `window.id -> packageName` for the previous and the current window scan, so identifying
   * the packages on screen does not have to root every window again. A root is still fetched
   * whenever the nodes inside a window matter (URL bar, private chrome, Settings pages).
   */
  private val prevWindowPackages = SparseArray<String>()
  private val currWindowPackages = SparseArray<String>()
  /**
   * The browser the user was last seen in. A private window is FLAG_SECURE and can refuse
   * its accessibility root, so `service.windows` / `rootInActiveWindow` may both look empty
   * while a private tab is exactly what is on screen. This latch keeps a queued probe
   * pointed at that browser. Any event from another real app clears it, so a probe never
   * judges a different app's secure window.
   */
  @Volatile private var lastBrowserFrontPackage: String? = null
  /** Throttles the AI router: content-changed events arrive many times per second. */
  private var lastRoutedPackage: String? = null
  private var lastRoutedAt = 0L
  /** Last Telegram screen classification, reused for 400 ms by watchedWindow(). */
  private var telegramAnalysisAt = 0L
  private var telegramAnalysisResult: Pair<Boolean, Boolean>? = null
  /**
   * The app the user is really in, latched across transient overlays (notification shade,
   * volume panel, soft keyboard). Once a monitored app is in front it keeps the 1 s loop
   * alive until a different non-monitored app or the launcher takes over.
   */
  @Volatile private var currentForegroundAppPackage: String? = null
  /** Last watched website matched in a browser tab, kept while the URL bar is hidden. */
  @Volatile private var latchedBrowserDomain: String? = null
  @Volatile private var latchedBrowserPackage: String? = null
  /** The launcher package never changes while the service runs. */
  @Volatile private var cachedHomePackage: String? = null
  /**
   * Drives the continuous Settings poll; idle whenever Settings is not in front.
   *
   * It runs on its own [HandlerThread], never on the main looper. Every tick is dozens of
   * binder round-trips (each window root, each node's text and contentDescription), and on
   * the main thread that IPC queue starved touch input: "<- Go back" and App info taps
   * stalled for 4-12 s while the poll was armed. Off main, the UI thread keeps dispatching
   * touches at full speed and the scan simply takes as long as it takes.
   */
  private val tamperThread = HandlerThread("habit-tamper").apply { start() }
  private val tamperHandler = Handler(tamperThread.looper)
  // Read and written from both the main looper (events, arming) and the tamper thread
  // (poll, follow-ups), so every shared field is volatile.
  @Volatile private var tamperPolling = false
  @Volatile private var tamperFollowUpsScheduled = false
  @Volatile private var lastDeepTamperWalkAt = 0L
  /** When Settings entry began; the deep node walk waits out the first 150 ms. */
  @Volatile private var settingsEntryAt = 0L
  /** Throttles the quiet Back + Home exit after a tamper shield is dismissed via Go back. */
  @Volatile private var lastUnlockExitAt = 0L
  /** When the launcher last saw a touch on Habit's icon; arms the popup deflection. */
  @Volatile private var lastLauncherHabitTouchAt = 0L
  /**
   * True while the open Settings page belongs to Habit (its App info / Storage screen), so a
   * destructive tap or a dialog there can be told apart from another app's settings.
   */
  @Volatile private var isHabitAppInfoContext = false
  @Volatile private var habitAppInfoContextAt = 0L
  /**
   * Last time the App info guard bar was measured. The fast path and the deep walk both see
   * Habit's App info page on every tick, and re-measuring the button bounds 20 times a second
   * would be pure IPC churn for a strip that only changes on rotation.
   */
  @Volatile private var lastAppInfoBarAt = 0L
  /**
   * Staged FLAG_SECURE probes. A private tab is a secure window, so a screenshot of it is
   * refused; [probeGeneration] cancels the remaining stages once the tab has been caught.
   */
  private val privateProbeHandler = Handler(Looper.getMainLooper())
  private var probeGeneration = 0
  private var lastProbeAt = 0L
  /** Browser of the live probe burst and when it was armed, so events cannot restart it. */
  @Volatile private var probeArmedPackage: String? = null
  @Volatile private var probeArmedAt = 0L
  /**
   * True once a browser frame was captured successfully in this service session. HyperOS
   * refuses a secure window with error 2 — the same code Android returns when Habit has no
   * screenshot capability at all — so error 2 is only trusted after a real capture.
   */
  @Volatile private var screenshotAccessWorks = false
  /** Last attempt to prove the screenshot capability; proof attempts are throttled. */
  private var lastProofAt = 0L
  /** Bounded, so an install that can never capture does not screenshot all session. */
  private var proofAttempts = 0
  /** Outlives [stopPrivateProbes], so the connect-time proof is never cancelled. */
  private val capabilityHandler = Handler(Looper.getMainLooper())
  /**
   * Main-looper 300 ms browser loop. The background `habit-sf-loop` thread is kept as a
   * second path, but HyperOS freezes plain background threads while Habit has no visible
   * window; the bound accessibility service's main Looper keeps ticking at full priority.
   */
  private val browserGuardHandler = Handler(Looper.getMainLooper())
  private var lastMainBrowserTickAt = 0L
  private val mainBrowserTick = object : Runnable {
    override fun run() {
      try {
        ensureForegroundService()
        StayFocusedBrowserEngine.tick()
      } catch (error: Throwable) {
        Log.w(TAG, "Main browser tick failed: ${error.message}")
      } finally {
        lastMainBrowserTickAt = SystemClock.elapsedRealtime()
        browserGuardHandler.removeCallbacks(this)
        browserGuardHandler.postDelayed(this, BROWSER_GUARD_INTERVAL_MS)
      }
    }
  }

  /** Starts (or restarts) the main-looper 300 ms browser guard. */
  private fun armMainBrowserLoop() {
    browserGuardHandler.removeCallbacks(mainBrowserTick)
    browserGuardHandler.postDelayed(mainBrowserTick, BROWSER_GUARD_INTERVAL_MS)
  }

  /** Re-arms the main loop immediately when an event arrives more than 300 ms after its last tick. */
  private fun scheduleMainBrowserTickIfDue() {
    val now = SystemClock.elapsedRealtime()
    if (now - lastMainBrowserTickAt < BROWSER_GUARD_INTERVAL_MS) return
    browserGuardHandler.removeCallbacks(mainBrowserTick)
    browserGuardHandler.post(mainBrowserTick)
  }

  private fun stopMainBrowserLoop() {
    browserGuardHandler.removeCallbacks(mainBrowserTick)
  }

  /**
   * Keeps HabitForegroundService alive whenever protection or an unlock timer needs it.
   *
   * HyperOS (Millet app freezer) freezes a backgrounded process roughly 10 seconds after
   * MainActivity leaves the foreground unless a foreground service is promoting it. Starting
   * it from both the service connection and every accessibility event/tick means an APK
   * update, a reboot or a missed initial start can never leave the guard without a
   * foreground promotion in the background. `HabitForegroundService.start` itself is a cheap
   * no-op when the service is already running, and `isRunning` is only true after
   * startForeground succeeds.
   */
  private fun ensureForegroundService() {
    if (HabitForegroundService.isRunning) return
    try {
      val state = HabitStore.state(this)
      val unlock = HabitStore.unlockState(this)
      if (state.protectionEnabled || unlock.cooldown != null || unlock.offWindow != null) {
        HabitForegroundService.start(this)
      }
    } catch (error: Throwable) {
      Log.w(TAG, "Could not ensure foreground service: ${error.message}")
    }
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    try {
      HabitStore.init(this)
      HabitStore.ensureFilter(this)
      // Delete any debug frames/CSV left by an older calibration build, even when the Habit
      // UI is never opened.
      HabitStore.clearAiDebugSessionDir(this)
      HabitGuard.attach(this)
      // Stay Focused's browser engine owns URL detection from here: synchronous event reads,
      // the 300 ms background loop, and the main-looper 300 ms loop started below.
      StayFocusedBrowserEngine.attach(this)
      armMainBrowserLoop()
      // Starts the keep-alive only when protection (or an unlock timer) needs it.
      HabitUnlock.resumeAfterBoot(this)
      ensureForegroundService()
      // If Habit was enabled while a watched app was already open, no window change
      // will arrive, so arm the cascade from the current window once.
      rootInActiveWindow?.packageName?.toString()?.let {
        updateAiScanner(it, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
      }
      // Same for the shield: a service switched on while a Settings page is already open
      // gets no event at all, so the watch is armed from the window in front.
      if (foregroundPackage()?.let { isSettingsPackage(it) } == true) armTamperWatch()
      // Same idea for private tabs: a browser that was already showing a private page when
      // the service connected emits no fresh event, so its chrome is inspected once here.
      refreshBrowserPackages()
      registerBrowserPackageReceiver()
      registerUserPresentReceiver()
      noteBrowserFront(foregroundPackage() ?: "")
      browserFrontPackage()?.let { handleBrowserFront(it) }
      // Error 2 is both "FLAG_SECURE window" and "no screenshot access", so the capability
      // has to be proven before a code 2 can close a private tab. The screen in front while
      // the service connects is Settings or the launcher (never secure), which is exactly
      // the moment to prove it — otherwise a private tab opened first stays unblocked for
      // the whole session because nothing ever succeeded.
      proofAttempts = 0
      capabilityHandler.postDelayed(
        { proveScreenshotAccess("service connected") },
        SERVICE_CONNECT_PROOF_MS
      )
    } catch (error: Throwable) {
      Log.w(TAG, "onServiceConnected failed: ${error.message}")
    }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    val safeEvent = event ?: return
    when (safeEvent.eventType) {
      AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
      AccessibilityEvent.TYPE_WINDOWS_CHANGED,
      AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
      AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
      AccessibilityEvent.TYPE_VIEW_CLICKED,
      AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
      AccessibilityEvent.TYPE_VIEW_SCROLLED -> Unit
      else -> return
    }

    // Stay Focused's own check (`thread == null || !thread.isAlive`) runs on every event, so
    // the 300 ms `Lnf` loop is alive immediately after an APK update instead of waiting for
    // the user to toggle accessibility off and on.
    StayFocusedBrowserEngine.ensureRunning(this)
    ensureForegroundService()

    // HyperOS drops packageName on some TYPE_WINDOWS_CHANGED events while a Settings
    // window is animating in; fall back to the window actually in front so the shield
    // still sees the event instead of dropping it.
    val pkg = safeEvent.packageName?.toString() ?: foregroundPackage() ?: ""

    // The App info guard bar belongs to Habit's Settings page and to nothing else, but it must
    // not blink while that page is open: SystemUI republishes the status bar (clock, KB/s
    // meter, Dynamic Island) and MIUI's screen recorder republishes its floating timer once a
    // second, and every one of those events names a package that is not Settings. A transient
    // overlay sits *on top of* the page, so it says nothing about the user leaving: only a real
    // non-Settings app in front — both as the event package and as the live front window —
    // tears the strip down. This is a volatile read plus two package checks, no looper hop and
    // no window walk, so leaving App info still hides it at 0 ms.
    if (
      AppInfoGuardBar.isShowing() &&
        pkg.isNotEmpty() &&
        !isTransientOverlay(pkg) &&
        !isSettingsOrDialogPackage(pkg) &&
        foregroundPackage()?.let { !isTransientOverlay(it) && !isSettingsOrDialogPackage(it) } == true
    ) {
      hideAppInfoBar()
    }

    // Instant Recents-menu deflection: MIUI's launcher popup ("App info" / "Uninstall")
    // is caught the moment its Info row renders, before a tap can land on it.
    if (deflectLauncherRecentsMenu(pkg)) return

    // Remember (or forget) which browser is in front before anything else: a private
    // window can hide its accessibility root, and the watchdog still has to probe it.
    noteBrowserFront(pkg)

    // Read the URL bar and judge the browser right here, synchronously, while
    // `event.source` is still alive and the accessibility binder callback has full CPU
    // priority. No background thread or queued event is needed when Habit is in the
    // background on HyperOS.
    StayFocusedBrowserEngine.offer(safeEvent, pkg)
    scheduleMainBrowserTickIfDue()

    // Any app that is not a browser is a safe place to prove the screenshot capability: a
    // browser may already be a private (secure) window, which can never prove anything.
    if (pkg.isNotEmpty() && !screenshotAccessWorks && pkg != packageName && !isBrowserPackage(pkg)) {
      proveScreenshotAccess("$pkg in front")
    }

    // Launcher / Recents long-press deflection: a long-press on Habit's icon opens "App
    // info" / "Uninstall" without touching Settings, so collapse the popup before it
    // renders. Only long-clicks (and popup actions right after one) are touched, so a
    // normal single tap on Habit is never blocked.
    if (handleLauncherHabitLongPress(safeEvent, pkg)) return

    // Tamper shield: Android Settings, the vendor security centre and the installers are
    // read on every event with no throttle at all, and the moment one of them is in front
    // the 50 ms poll is armed. HyperOS finishes rendering the accessibility page *after*
    // its own events are over, so waiting for another event (or for the 180 ms page
    // throttle below) is exactly how the "Use Habit" switch used to be missed.
    //
    // An event can also be attributed to another package (SystemUI, the launcher) while a
    // Settings page is already in front, so the front window is checked on every event too;
    // the shield then arms from that window instead of waiting for a Settings event.

    val settingsEvent = pkg.isNotEmpty() && isSettingsOrDialogPackage(pkg)
    // App info can start rendering while rootInActiveWindow still reports com.miui.home:
    // any Settings window already present in service.windows on a window transition is a
    // reason to scan and arm the watch even when the event and front window say otherwise.
    val settingsWindowEvent =
      (safeEvent.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
        safeEvent.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
        settingsRoots(null).isNotEmpty()
    if (
      settingsEvent ||
        (pkg.isNotEmpty() && foregroundPackage()?.let { isSettingsOrDialogPackage(it) } == true) ||
        settingsWindowEvent
    ) {
      if (scanTamperWindows(if (settingsEvent) safeEvent else null)) return
      armTamperWatch()
    }

    // Incognito / Private / Secret / InPrivate tabs have no readable URL and must never
    // render at all, so this runs before the URL scan. A tap that opens private mode and
    // browser chrome that only exists inside one are the two signals: an open ⋮ menu, a
    // normal home page and a page that merely contains the word are never matched.
    if (isBrowserPackage(pkg)) {
      if (handlePrivateTabEvent(safeEvent, pkg)) return
    } else if (safeEvent.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
      // A browser popup menu (⋮ → "New private tab") can be attributed to another package
      // while the browser still owns the screen, so the click vocabulary is read against the
      // browser in front as well — but only while that browser really is on screen.
      val latched = browserFrontPackage()
      if (latched != null && browserOnScreen(latched) && handlePrivateTabEvent(safeEvent, latched)) {
        return
      }
    }

    // An event with neither a package name nor a resolvable window in front is not tied to
    // any app: the shield and private-tab checks above already ran, nothing below can use it.
    if (pkg.isEmpty()) return

    // Watched apps and watched websites are guarded by the screenshot cascade, not by text
    // or URL scanning. Every event is offered to the router, not just a window-state change:
    // Telegram can become visible through a notification, a share sheet or a split-screen
    // resume without ever emitting TYPE_WINDOW_STATE_CHANGED, and the loop has to arm the
    // moment the user is inside a monitored app or site. The router returns immediately once
    // the loop is running, so the extra events cost nothing, and it stops the loop as soon
    // as another app or page is in front.
    //
    // This runs before the browser page scan below on purpose: arming is asynchronous, and
    // if the instant adult blocker matches in this same event it blocks the page and stops
    // the cascade, so the browser verdict always wins over a late AI screenshot.
    val activePkg = resolveForegroundPackage(pkg) ?: pkg
    // While a non-browser watched app is already being scanned, scroll and content-change
    // bursts do not need a window/IPC walk through the router on every event: the 1 s
    // refreshAiScanner ticker keeps it armed. Window switches, window-list changes and
    // clicks still route normally.
    val skipRouterBurst = !isBrowserPackage(pkg) && !isSettingsPackage(pkg) &&
      AiVisualScanner.isRunningForPackage(activePkg) &&
      (safeEvent.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
        safeEvent.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED)
    if (!skipRouterBurst) updateAiScanner(pkg, safeEvent.eventType)

    // A running watched loop reacts to user interaction at once: a tap, a window switch
    // or a window-list change wakes the loop so fresh content is scored without waiting out
    // the slow static interval.
    if (AiVisualScanner.isRunningForPackage(activePkg)) {
      when (safeEvent.eventType) {
        AccessibilityEvent.TYPE_VIEW_CLICKED,
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED,
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> AiVisualScanner.wakeOnInteraction()
      }
    }

    if (pkg == packageName) return
    if (!isBrowserPackage(pkg)) return
    // The synchronous `StayFocusedBrowserEngine.offer` above already read this event's
    // source and re-read the live toolbar, so there is no delayed scan to queue here.
  }

  override fun onInterrupt() = Unit

  /**
   * Routes the window in front once, bypassing the event throttle.
   *
   * The foreground ticker calls this every second, so the cascade is armed from the real
   * window instead of only from an accessibility event. Nothing is ever stopped here (the
   * router only stops on an explicit app switch, and no event type is passed), so a healthy
   * loop is never interrupted by the watchdog.
   */
  fun refreshAiScanner() {
    try {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
      val pkg = foregroundPackage() ?: lastBrowserFrontPackage ?: return
      // Force the router past its per-package throttle: this runs once a second on purpose.
      lastRoutedPackage = null
      updateAiScanner(pkg)
    } catch (error: Throwable) {
      Log.w(TAG, "AI re-arm failed: ${error.message}")
    }
  }

  /**
   * Routes the cascade: a selected app or watched website keeps the loop alive wherever it
   * is on screen — full screen, split screen or a floating window.
   *
   * Only an explicit foreground switch (TYPE_WINDOW_STATE_CHANGED to the launcher, Habit or
   * another unselected app) stops a healthy loop. A momentary empty `service.windows` or a
   * null `rootInActiveWindow` while a video plays is not an app switch, so it never kills
   * the scanner.
   */
  private fun updateAiScanner(eventPackage: String, eventType: Int? = null) {
    try {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
      // The block screen is up: routing would only churn stop/start on the blocked app.
      if (HabitGuard.isBlockScreenShowing()) return

      // SystemUI (shade / volume panel), soft keyboards and Habit itself are transient
      // overlays, never a different app. Resolving and latching the real foreground package
      // keeps the loop alive behind them instead of stopping protection while the user is
      // still inside a watched app or site.
      val pkg = resolveForegroundPackage(eventPackage) ?: return
      val browser = isBrowserPackage(pkg)
      // An explicit app switch is the ONLY thing that may stop a healthy loop.
      val appSwitch = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED

      // The Phone Home Screen / MIUI App Drawer is on top: a backgrounded app window behind
      // it (often still present in `service.windows`) must never keep the scanner alive.
      // Only a real PiP / floating watched window above Home keeps the loop running.
      val activeRootPackage = try {
        rootInActiveWindow?.packageName?.toString()
      } catch (error: Throwable) {
        null
      }
      val home = homePackage()
      if (
        activeRootPackage != null &&
        activeRootPackage == home &&
        !hasSplitScreenDivider()
      ) {
        val aiNow = HabitStore.aiSettings(this)
        if (!hasFloatingWatchedWindowAboveHome(aiNow)) {
          AiVisualScanner.stop()
          return
        }
      }

      // Every event comes through here, and TYPE_WINDOW_CONTENT_CHANGED can fire dozens of
      // times a second. Routing is only re-run when the package changes or the throttle has
      // passed, so it stays cheap while still refreshing a moved floating window.
      val now = SystemClock.elapsedRealtime()
      val throttle = if (browser) BROWSER_ROUTE_INTERVAL_MS else ROUTE_INTERVAL_MS
      // An explicit app switch while the cascade is not running starts it at 0 ms: the
      // throttle must never delay arming a watched app or site the user just opened.
      val bypassThrottle = appSwitch && !AiVisualScanner.isRunning
      if (!bypassThrottle && pkg == lastRoutedPackage && now - lastRoutedAt < throttle) return
      lastRoutedPackage = pkg
      lastRoutedAt = now

      // Telegram: the home chat list is all avatars and must never be scanned, while a media
      // viewer gets the wider single-tile crop. This runs at most once per route interval
      // instead of on every event, so the node walk never chokes the main thread.
      if (pkg == "org.telegram.messenger") {
        val (isHomeChatList, isMediaViewer) =
          analyzeTelegramScreen(rootInActiveWindow, eventType)
        if (isHomeChatList) {
          AiVisualScanner.stop()
          return
        }
        AiVisualScanner.setMediaViewerMode(isMediaViewer)
      }

      val state = HabitStore.state(this)
      val ai = HabitStore.aiSettings(this)
      if (!state.protectionEnabled || !ai.enabled) {
        clearBrowserLatch()
        AiVisualScanner.stop()
        return
      }

      // While the block screen is up (or its Home transition is still settling), the blocked
      // app must never be re-armed — even if HyperOS leaves a floating mini-window visible.
      if (HabitGuard.isBlockFlowActive()) {
        AiVisualScanner.stop()
        return
      }

      // Split-screen and floating windows first: the watched app or site can be visible
      // while the launcher or another app owns the focus, and this window's rectangle is
      // what the scanner crops to.
      val watched = watchedWindow(ai)
      if (watched != null) {
        AiVisualScanner.start(
          this,
          watched.packageName,
          watched.domain,
          watched.bounds,
          floatingLayoutFor(watched.bounds)
        )
        return
      }

      if (pkg == packageName || pkg == homePackage()) {
        if (appSwitch) {
          clearBrowserLatch()
          AiVisualScanner.stop()
        }
        return
      }

      if (browser) {
        val host = currentBrowserHost(pkg)
        if (host == null) {
          // The URL bar empties for a moment while a page loads or while the browser hides
          // it during scrolling / video playback. Never clear a watched website here: keep
          // the latched domain (or the loop that already belongs to this browser) and keep
          // scanning every 1000 ms until a new non-matching URL is actually read or the
          // user leaves the browser.
          val latched = if (latchedBrowserPackage == pkg) latchedBrowserDomain else null
          val fallback = latched ?: if (AiVisualScanner.isRunningForPackage(pkg)) {
            AiVisualScanner.runningDomain()
          } else {
            null
          }
          if (fallback != null) {
            latchedBrowserPackage = pkg
            latchedBrowserDomain = fallback
            if (!AiVisualScanner.isRunningFor(pkg, fallback)) {
              AiVisualScanner.start(this, pkg, fallback, floatingLayout = floatingLayoutFor())
            }
          } else if (AiVisualScanner.isRunning && !AiVisualScanner.isRunningForPackage(pkg)) {
            AiVisualScanner.stop()
          }
          return
        }
        // Flexible host matching: a watched telegram.org covers web.telegram.org,
        // k.telegram.org and t.me, and vice versa.
        val domain = AdultFilter.monitoredDomainFor(host, ai.monitoredDomains)
        if (domain == null) {
          // A real, different URL that is not watched: scanning stops with the page.
          clearBrowserLatch()
          if (AiVisualScanner.isRunning) AiVisualScanner.stop()
          return
        }
        latchedBrowserPackage = pkg
        latchedBrowserDomain = domain
        if (!AiVisualScanner.isRunningFor(pkg, domain)) {
          AiVisualScanner.start(this, pkg, domain, floatingLayout = floatingLayoutFor())
        }
        return
      }

      // Rock-solid foreground latch: once a monitored app is in front, the loop keeps
      // running even while `service.windows` or `rootInActiveWindow` momentarily return
      // null (video playback, window transitions). Missing windows are not an app switch.
      if (pkg in ai.monitoredAppPackages) {
        if (!AiVisualScanner.isRunningFor(pkg)) {
          AiVisualScanner.start(this, pkg, floatingLayout = floatingLayoutFor())
        }
        return
      }

      // Another non-overlay app. Only an explicit foreground switch may stop the loop;
      // content changes and missing window roots never do.
      if (appSwitch) {
        clearBrowserLatch()
        AiVisualScanner.stop()
      }
    } catch (error: Throwable) {
      Log.w(TAG, "AI scanner routing failed: ${error.message}")
    }
  }

  /**
   * Incognito / private-tab guard. Three layers, all native chrome, never page text.
   *
   * Layer 2 (primary) — the exact ids and sentences captured from Chrome and Brave with the
   * on-device node-tree X-ray: `new_tab_incognito_icon`, `new_tab_incognito_container`,
   * `incognito_ntp_content` and `incognito_badge`, plus "You've gone Incognito", Brave's
   * "Leave no trace on your device" and "This is a private tab". Every node is read only
   * while it is visible and the walk stops at every WebView / GeckoView, so a normal page —
   * including Chrome's home page with its `Incognito` shortcut chip — can never match.
   *
   * Layer 1 — FLAG_SECURE. A private tab is a secure window, so `takeScreenshot` is refused
   * even after the empty new-tab page is replaced by a loaded site, where the ids above no
   * longer render. Three probes run at +900 / +2000 / +3200 ms after a window change or tap.
   *
   * Layer 3 — browsers with no normal mode at all (Firefox Focus, Tor Browser).
   *
   * A hit fires Back + Home and the `• INCOGNITO BLOCKED` screen. This matters because a
   * signed-out private tab shows no URL to the adult filter.
   */
  private fun handlePrivateTabEvent(event: AccessibilityEvent, pkg: String): Boolean {
    if (!incognitoGuardNeeded()) return false

    // Firefox Focus and Tor Browser have no normal mode: every screen in them is private.
    if (pkg in ALWAYS_PRIVATE_BROWSERS) {
      blockPrivateTab()
      return true
    }

    // The tap that opens private mode is the moment it starts. Waiting for the private page
    // to render its own chrome is what let Brave's "New private tab" through on HyperOS: the
    // tab can appear with no private label and, on those builds, a secure window can even
    // capture as a plain black frame. Only TYPE_VIEW_CLICKED is read here, so merely opening
    // the ⋮ menu (or a normal page) never blocks.
    if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && isPrivateTabEntryTap(event)) {
      Log.i(TAG, "Private-mode entry tapped in $pkg")
      blockPrivateTab()
      armPrivateProbes(pkg, PRIVATE_PROBE_STAGES_MS)
      return true
    }

    return when (event.eventType) {
      // A tap inside the page can never open a private tab, so it never costs a probe: only
      // a tap on the browser's own chrome re-reads the ids and re-arms the staged probe.
      AccessibilityEvent.TYPE_VIEW_CLICKED -> {
        if (isPageTap(event)) return false
        if (scanPrivateModeWindows(pkg)) return true
        armPrivateProbes(pkg, PRIVATE_PROBE_STAGES_MS)
        false
      }
      AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
      AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
        if (scanPrivateModeWindows(pkg)) return true
        armPrivateProbes(pkg, PRIVATE_PROBE_STAGES_MS)
        false
      }
      else -> false
    }
  }

  /**
   * True when this click opened a private / incognito tab.
   *
   * Android popup menus deliver the tapped row's own label, and on a browser menu that label
   * is the entry point of private mode itself: Chrome's "New Incognito tab", Brave's "New
   * private tab", Edge's "New InPrivate tab", Firefox's "New private tab". Only the exact
   * label counts, and only on a click, so a visible menu row, a home shortcut chip or a page
   * that merely mentions private tabs never blocks. A click with no source node still matches,
   * because the row's text arrives on the event itself.
   */
  private fun isPrivateTabEntryTap(event: AccessibilityEvent): Boolean {
    var node: AccessibilityNodeInfo? = try {
      event.source
    } catch (error: Throwable) {
      null
    }
    // Page content is never read: a link called "New private tab" inside a page is a page.
    if (node != null && insideWebView(node)) return false

    // A popup row often delivers its label on the event itself, with no source node at all.
    for (raw in event.text) {
      if (isPrivateTabEntryLabel(raw)) return true
    }
    if (isPrivateTabEntryLabel(event.contentDescription)) return true

    var level = 0
    while (node != null && level <= PRIVATE_CLICK_LEVELS) {
      if (isPrivateTabEntryLabel(node.text)) return true
      if (isPrivateTabEntryLabel(node.contentDescription)) return true
      node = try {
        node.parent
      } catch (error: Throwable) {
        null
      }
      level += 1
    }
    return false
  }

  private fun isPrivateTabEntryLabel(raw: CharSequence?): Boolean {
    val label = normalizeLabel(raw) ?: return false
    return label in PRIVATE_ENTRY_LABELS
  }

  /** True when the tap landed in a WebView / GeckoView, i.e. on the page itself. */
  private fun isPageTap(event: AccessibilityEvent): Boolean {
    val source = try {
      event.source
    } catch (error: Throwable) {
      null
    } ?: return false
    return insideWebView(source)
  }

  /**
   * Layer 2: is private mode on screen right now?
   *
   * One capped walk over the browser's own windows, stopping at every WebView / GeckoView so
   * page text is never read. Only labels and native view ids that exist solely while private
   * mode is on are matched, which is why Chrome's home "Incognito" chip and Brave's "New
   * private tab" menu row cannot trigger it.
   */
  private fun scanPrivateModeWindows(pkg: String): Boolean {
    val roots = browserRoots(pkg)
    if (roots.isEmpty()) return false
    val budget = intArrayOf(PRIVATE_WALK_LIMIT)
    for (root in roots) {
      if (walkPrivateModeWindow(root, 0, budget)) {
        Log.i(TAG, "Private mode on screen in $pkg")
        blockPrivateTab()
        return true
      }
      if (budget[0] <= 0) break
    }
    return false
  }

  private fun walkPrivateModeWindow(
    node: AccessibilityNodeInfo,
    depth: Int,
    budget: IntArray
  ): Boolean {
    if (budget[0] <= 0 || depth > PRIVATE_WALK_DEPTH) return false
    budget[0] -= 1

    val className = try {
      node.className?.toString() ?: ""
    } catch (error: Throwable) {
      ""
    }
    // Page content is never read: private-mode labels live in browser chrome only.
    if (isWebViewClass(className)) return false

    val visible = try {
      node.isVisibleToUser
    } catch (error: Throwable) {
      false
    }
    if (visible) {
      val labelMatches = try {
        matchesPrivateStateLabel(node.text, className, depth) ||
          matchesPrivateStateLabel(node.contentDescription, className, depth)
      } catch (error: Throwable) {
        false
      }
      if (labelMatches) return true

      val viewId = try {
        node.viewIdResourceName
      } catch (error: Throwable) {
        null
      }
      if (viewId != null && isPrivateViewId(viewId)) return true
    }

    val children = try {
      node.childCount
    } catch (error: Throwable) {
      0
    }
    for (index in 0 until minOf(children, PRIVATE_CHILD_LIMIT)) {
      val child = try {
        node.getChild(index)
      } catch (error: Throwable) {
        null
      } ?: continue
      if (walkPrivateModeWindow(child, depth + 1, budget)) return true
    }
    return false
  }

  /**
   * One exact private-mode sentence. "New private tab" is the only label that also exists as
   * a menu row, so it counts only on the private new-tab page itself (a FrameLayout container
   * or the window root), never on the button that opens one.
   */
  private fun matchesPrivateStateLabel(
    raw: CharSequence?,
    className: String,
    depth: Int
  ): Boolean {
    val label = normalizeLabel(raw) ?: return false
    if (label in PRIVATE_STATE_LABELS) return true
    if (label == "new private tab") {
      return depth == 0 || className.contains("FrameLayout", ignoreCase = true)
    }
    return false
  }

  /**
   * Lowercase, collapsed whitespace, no trailing ellipsis or arrow, so a menu row rendered
   * as "New private tab…" still matches its label.
   */
  private fun normalizeLabel(raw: CharSequence?): String? {
    if (raw == null) return null
    val cleaned = raw.toString()
      .replace('\u00A0', ' ')
      // "You’ve gone Incognito" is rendered with a typographic apostrophe; fold it so one
      // label covers both spellings.
      .replace('\u2019', '\'')
      .replace('\u2018', '\'')
      .trim()
      .trimEnd('…', '.', '›', '>', ':')
      .trim()
      .lowercase()
    if (cleaned.isEmpty()) return null
    return cleaned.replace(WHITESPACE, " ")
  }

  /** A native view that only exists while the browser is in private mode. */
  private fun isPrivateViewId(viewId: String): Boolean {
    val lower = viewId.lowercase()
    return PRIVATE_VIEW_IDS.any { suffix -> lower.endsWith(":id/$suffix") }
  }

  /** One state scan plus the secure-window probe for the browser already in front. */
  private fun handleBrowserFront(pkg: String) {
    if (!incognitoGuardNeeded()) return
    if (pkg in ALWAYS_PRIVATE_BROWSERS) {
      blockPrivateTab()
      return
    }
    if (!scanPrivateModeWindows(pkg)) armPrivateProbes(pkg, PRIVATE_PROBE_CONNECT_STAGES_MS)
  }

  private fun blockPrivateTab() {
    // The tab is being closed: the remaining stages would only re-block the same view.
    stopPrivateProbes()
    AiVisualScanner.stop()
    HabitGuard.onIncognitoDetected(this)
  }

  private fun stopPrivateProbes() {
    probeGeneration += 1
    probeArmedPackage = null
    probeArmedAt = 0L
    privateProbeHandler.removeCallbacksAndMessages(null)
  }

  /**
   * Arms the staged FLAG_SECURE probes. A stage is only a look: the page needs a moment to
   * render, which is why the first one is 900 ms after the event and why three are queued —
   * a slow HyperOS transition, a tab that is still painting, and a loaded private page all
   * get their own chance. Re-arming cancels every unfinished stage of the previous burst.
   */
  private fun armPrivateProbes(pkg: String, stages: LongArray) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    // Opening a private tab emits a stream of window-state, windows-changed and chrome-click
    // events. Restarting the burst on each of them pushed the +900 ms stage forward for as
    // long as the stream lasted, which is how Brave's private page stayed on screen for four
    // seconds and only blocked after the user left the browser. A burst that is already
    // queued for this browser therefore keeps its own schedule, and a fresh one is armed
    // once it has run out (or the browser in front changed).
    val now = SystemClock.elapsedRealtime()
    if (pkg == probeArmedPackage && now - probeArmedAt < PROBE_BURST_MS) return
    stopPrivateProbes()
    probeArmedPackage = pkg
    probeArmedAt = now
    val generation = probeGeneration
    for (delay in stages) {
      privateProbeHandler.postDelayed({
        if (generation == probeGeneration) probeSecureBrowserWindow(pkg)
      }, delay)
    }
  }

  /**
   * Proves once per service session that this build can really capture the screen.
   *
   * HyperOS / MIUI return error 2 both for a FLAG_SECURE window and for a missing
   * `canTakeScreenshot` grant, so [screenshotAccessWorks] is what makes error 2 readable.
   * Waiting for a capture to succeed by accident kept private tabs unblocked for a whole
   * session, so the capability is proven up front (Settings or the launcher is in front when
   * the service connects) and retried from any non-browser app. The frame is released
   * immediately; nothing is analysed or stored.
   */
  private fun proveScreenshotAccess(reason: String) {
    if (screenshotAccessWorks) return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    if (proofAttempts >= MAX_PROOF_ATTEMPTS) return
    val now = SystemClock.elapsedRealtime()
    if (now - lastProofAt < PROOF_RETRY_MS) return
    lastProofAt = now
    proofAttempts += 1
    // A probe waiting on the screenshot gap must see this capture too.
    lastProbeAt = now
    try {
      takeScreenshot(
        Display.DEFAULT_DISPLAY,
        ContextCompat.getMainExecutor(this),
        object : TakeScreenshotCallback {
          override fun onSuccess(screenshot: ScreenshotResult) {
            screenshotAccessWorks = true
            try {
              screenshot.hardwareBuffer.close()
            } catch (error: Throwable) {
              // Already closed by the framework.
            }
            Log.i(TAG, "Screenshot capability proven ($reason)")
          }

          override fun onFailure(errorCode: Int) {
            // A secure window in front, or a genuinely missing grant: retried later.
            Log.w(TAG, "Screenshot capability still refused ($reason): code $errorCode")
          }
        }
      )
    } catch (error: Throwable) {
      Log.w(TAG, "Screenshot capability probe unavailable: ${error.message}")
    }
  }

  /**
   * Called by the AI cascade for every frame it captured successfully. A capture that really
   * arrived is proof the capability exists, so a later vendor code 2 can only mean a
   * FLAG_SECURE private tab — the cascade is the most common proof path, because it already
   * screenshots a watched app once a second.
   */
  fun onScreenshotCaptured() {
    screenshotAccessWorks = true
  }

  /**
   * Called by the AI cascade for every frame the platform refused.
   *
   * The cascade captures once a second, so this is the continuous form of the FLAG_SECURE
   * check: while it is armed inside a browser, a refusal is the same proof a staged probe
   * would have produced, and it costs no extra screenshot. A vendor code 2 without a proven
   * capture only asks for the capability proof, exactly like the probe does, so an ordinary
   * page is never closed on a broken install.
   */
  fun onScreenshotRefused(pkg: String, errorCode: Int) {
    try {
      if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return
      if (!incognitoGuardNeeded() || !isBrowserPackage(pkg)) return
      if (isSecureWindowRefusal(errorCode)) {
        Log.i(TAG, "Secure window while scanning $pkg (code $errorCode) — private tab")
        stopPrivateProbes()
        blockPrivateTab()
        return
      }
      if (errorCode == SCREENSHOT_SECURE_WINDOW_VENDOR) {
        // Ambiguous code: prove the capability so the next refusal can be trusted.
        proveScreenshotAccess("AI frame refused in $pkg")
      }
    } catch (error: Throwable) {
      Log.w(TAG, "Screenshot refusal handling failed: ${error.message}")
    }
  }

  /**
   * True when a refused capture means the window is FLAG_SECURE. Error 6 is Android 14's
   * dedicated code; HyperOS / MIUI fold it into error 2, which is only readable once a real
   * capture has succeeded in this service session.
   */
  private fun isSecureWindowRefusal(errorCode: Int): Boolean =
    errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ||
      (errorCode == SCREENSHOT_SECURE_WINDOW_VENDOR && screenshotAccessWorks)

  /**
   * Layer 1: is the browser showing a FLAG_SECURE window right now?
   *
   * `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW` (Android 14) and HyperOS / MIUI's error 2 mean the
   * window cannot be captured, which a normal browser page never is. A successful capture
   * proves the capability works and makes error 2 trustworthy; without that proof error 2 is
   * the "no screenshot access" code and blocking on it would close ordinary pages.
   */
  private fun probeSecureBrowserWindow(pkg: String) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    if (!incognitoGuardNeeded() || !isBrowserPackage(pkg)) return
    // The frame covers the whole display, so a probe may only run while this browser is
    // still in front: another app's secure window must never be judged as Habit's.
    if (!browserIsInFront(pkg)) return
    if (!screenInteractive()) return

    val now = SystemClock.elapsedRealtime()
    if (now - lastProbeAt < SCREENSHOT_MIN_GAP_MS) {
      // Android refuses two captures inside a second: queue this stage past the gap.
      val generation = probeGeneration
      privateProbeHandler.postDelayed({
        if (generation == probeGeneration) probeSecureBrowserWindow(pkg)
      }, SCREENSHOT_MIN_GAP_MS - (now - lastProbeAt))
      return
    }
    lastProbeAt = now

    try {
      takeScreenshot(
        Display.DEFAULT_DISPLAY,
        ContextCompat.getMainExecutor(this),
        object : TakeScreenshotCallback {
          override fun onSuccess(screenshot: ScreenshotResult) {
            // A normal page is never FLAG_SECURE. Remember that this build can really
            // capture, which is what makes error 2 mean "private tab".
            screenshotAccessWorks = true
            // HyperOS / MIUI do not always refuse a secure window: the capture succeeds and
            // hands over a frame in which every pixel is pure black (the same black the
            // screen recorder shows over a private tab). A normal page always paints its
            // status bar or toolbar, so an all-black frame inside a browser *is* the private
            // tab, and waiting for a refusal code alone never caught Brave's.
            if (secureFrameIsBlack(screenshot)) {
              Log.i(TAG, "All-black secure frame in $pkg — private tab")
              stopPrivateProbes()
              blockPrivateTab()
              return
            }
          }

          override fun onFailure(errorCode: Int) {
            val secureRefusal = isSecureWindowRefusal(errorCode)
            if (secureRefusal) {
              Log.i(TAG, "Secure window in $pkg (probe code $errorCode) — private tab")
              stopPrivateProbes()
              blockPrivateTab()
              // One follow-up look in case Back + Home did not leave the private tab.
              val generation = probeGeneration
              privateProbeHandler.postDelayed({
                if (generation == probeGeneration) probeSecureBrowserWindow(pkg)
              }, FOLLOW_UP_PROBE_MS)
              return
            }
            if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
              // The AI scanner won the race; the next stage retries the same look.
              return
            }
            Log.w(TAG, "Screenshot probe failed for $pkg with code $errorCode")
            if (errorCode == SCREENSHOT_SECURE_WINDOW_VENDOR) {
              // Ambiguous code: prove the capability so the next stage can trust a code 2.
              proveScreenshotAccess("code 2 inside $pkg")
            }
          }
        }
      )
    } catch (error: Throwable) {
      Log.w(TAG, "Secure probe unavailable: ${error.message}")
    }
  }

  /**
   * True when a *successful* capture is nothing but black.
   *
   * The frame is copied, sampled on a fixed grid and released in a `finally` block, so the
   * hardware buffer never leaks and no pixel is kept: only the yes / no answer leaves this
   * method. The grid covers the whole width between the system bars, so a single painted
   * pixel anywhere in the page area (text, toolbar, image, video) answers false, which is
   * why a dark-mode page or a letterboxed video is never mistaken for a secure window.
   */
  private fun secureFrameIsBlack(screenshot: ScreenshotResult): Boolean {
    var bitmap: Bitmap? = null
    try {
      val wrapped = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, null) ?: return false
      bitmap = wrapped.copy(Bitmap.Config.ARGB_8888, false) ?: return false
      val width = bitmap.width
      val height = bitmap.height
      if (width <= 0 || height <= 0) return false
      // The status bar and the navigation bar are drawn by the system even over a secure
      // window, so the band between them is what is sampled: a private tab paints nothing
      // there at all, while any real page or a letterboxed video paints content in it.
      val top = (height * BLACK_FRAME_TOP_RATIO).toInt()
      val bottom = (height * (1f - BLACK_FRAME_BOTTOM_RATIO)).toInt().coerceAtMost(height)
      if (bottom - top < BLACK_FRAME_SAMPLES) return false
      val stepX = maxOf(1, width / BLACK_FRAME_SAMPLES)
      val stepY = maxOf(1, (bottom - top) / BLACK_FRAME_SAMPLES)
      var y = top
      while (y < bottom) {
        var x = 0
        while (x < width) {
          val pixel = bitmap.getPixel(x, y)
          val red = (pixel shr 16) and 0xFF
          val green = (pixel shr 8) and 0xFF
          val blue = pixel and 0xFF
          if (red > BLACK_FRAME_MAX_CHANNEL ||
            green > BLACK_FRAME_MAX_CHANNEL ||
            blue > BLACK_FRAME_MAX_CHANNEL
          ) {
            return false
          }
          x += stepX
        }
        y += stepY
      }
      return true
    } catch (error: Throwable) {
      return false
    } finally {
      try {
        bitmap?.recycle()
      } catch (error: Throwable) {
        // Already recycled.
      }
      try {
        screenshot.hardwareBuffer.close()
      } catch (error: Throwable) {
        // Already closed by the framework.
      }
    }
  }

  /**
   * True while [pkg] is the browser on screen. A FLAG_SECURE window can hide its root, so the
   * event latch and any readable window of that package keep the probe pointed at it.
   */
  private fun browserIsInFront(pkg: String): Boolean {
    val front = foregroundPackage()
    // An overlay (screen recorder, shade, keyboard) does not mean the user left the browser:
    // it belongs to the browser underneath, exactly like [isTransientOverlay] says.
    if (front != null && !isTransientOverlay(front)) return front == pkg
    if (lastBrowserFrontPackage == pkg) return true
    return browserRoots(pkg).isNotEmpty()
  }

  /** True while the keyguard is up or the display is off, so tamper work stays idle. */
  private fun isDeviceLocked(): Boolean {
    return try {
      val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
      km?.isKeyguardLocked == true || !screenInteractive()
    } catch (error: Throwable) {
      false
    }
  }

  private fun screenInteractive(): Boolean {
    return try {
      val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
      if (power == null || power.isInteractive) {
        true
      } else {
        // Some vendor builds can briefly report isInteractive=false while the display is on;
        // the display state is a second source of truth so a live browser is never treated as
        // a locked screen by the secure-window probes.
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        displayManager?.displays?.any { display -> display.state == Display.STATE_ON } == true
      }
    } catch (error: Throwable) {
      true
    }
  }

  /** True when [start] or any ancestor is a webpage view, never native browser chrome. */
  private fun insideWebView(start: AccessibilityNodeInfo): Boolean {
    var node: AccessibilityNodeInfo? = start
    var level = 0
    while (node != null && level <= WEBVIEW_ANCESTOR_DEPTH) {
      val className = try {
        node.className?.toString() ?: ""
      } catch (error: Throwable) {
        ""
      }
      if (isWebViewClass(className)) return true
      node = try {
        node.parent
      } catch (error: Throwable) {
        null
      }
      level += 1
    }
    return false
  }

  private fun isWebViewClass(className: String): Boolean {
    if (className.isEmpty()) return false
    val lower = className.lowercase()
    return lower.contains("webview") ||
      lower.contains("geckoview") ||
      lower.contains("webviewchromium")
  }

  /**
   * Re-checks the private-tab guard right now. The UI calls this when the switch is turned
   * on while a browser is already open, because a settings change emits no accessibility
   * event at all.
   */
  fun refreshIncognitoGuard() {
    try {
      if (!incognitoGuardNeeded()) return
      val pkg = browserFrontPackage() ?: return
      handleBrowserFront(pkg)
    } catch (error: Throwable) {
      Log.w(TAG, "Incognito refresh failed: ${error.message}")
    }
  }

  /**
   * Screenshot-free private-mode re-check, kept for the 1 s foreground ticker.
   *
   * A browser can swap a tab inside the same activity without emitting any accessibility
   * window change (a tab-strip swipe, a restored session), so the native private chrome is
   * read on a fixed rhythm. There is deliberately **no** `takeScreenshot` here any more:
   * Stay Focused never captures a frame, and a capture every second on HyperOS contends
   * with the screen recorder, stalls its callback executor and is what took browser scanning
   * down with it. The staged `FLAG_SECURE` probes still run from events (a window change or
   * a chrome tap), never from this tick.
   */
  fun pollIncognitoGuard() {
    try {
      if (!incognitoGuardNeeded()) return
      val pkg = browserFrontPackage() ?: return
      if (pkg in ALWAYS_PRIVATE_BROWSERS) {
        // The latch can outlive the browser by one event; a kick-out may only happen while
        // that browser really owns the screen, never in whatever app the user opened next.
        if (browserOnScreen(pkg)) blockPrivateTab()
        return
      }
      scanPrivateModeWindows(pkg)
    } catch (error: Throwable) {
      Log.w(TAG, "Incognito poll failed: ${error.message}")
    }
  }

  /** True when [pkg] owns the focused window, or a real window of its own, right now. */
  private fun browserOnScreen(pkg: String): Boolean {
    val front = foregroundPackage()
    if (front == pkg) return true
    // Another app is focused and its window is readable: the latch is stale, not a hit.
    if (front != null) return false
    return browserRoots(pkg).isNotEmpty()
  }

  /** Protection and the incognito switch are both required before any work is done. */
  private fun incognitoGuardNeeded(): Boolean = try {
    HabitStore.state(this).protectionEnabled &&
      HabitStore.aiSettings(this).incognitoBlockingEnabled
  } catch (error: Throwable) {
    Log.w(TAG, "Incognito state unreadable: ${error.message}")
    false
  }

  /**
   * True for every installed app that can open a web page: the known browsers plus every
   * package PackageManager resolved for an http VIEW intent. This is what makes private-tab
   * blocking browser-agnostic instead of an eight-package allowlist.
   */
  internal fun isBrowserPackage(pkg: String): Boolean {
    // Apps that merely register an http VIEW filter (deep links, security suites, players)
    // are never browsers, whether or not they were discovered.
    if (pkg in NON_BROWSER_HTTP_EXCLUDES) return false
    return pkg in BROWSER_PACKAGES || pkg in discoveredBrowsers
  }

  /** Caches the installed browsers; called on service connect and on package changes. */
  private fun refreshBrowserPackages() {
    try {
      val probe = Intent(Intent.ACTION_VIEW, Uri.parse("http://www.example.com"))
      val found = HashSet<String>()
      @Suppress("DEPRECATION")
      val resolved = packageManager.queryIntentActivities(probe, PackageManager.MATCH_ALL)
      for (info in resolved) {
        val pkg = info.activityInfo?.packageName ?: continue
        // An http filter is not proof of a browser: Taobao, MX Player, DHL, OPay and the
        // security suites all register one for deep links.
        if (pkg in NON_BROWSER_HTTP_EXCLUDES) continue
        found.add(pkg)
      }
      // An empty answer means Android hid the list (a stale <queries> declaration); keep the
      // previous cache rather than silently losing every discovered browser.
      if (found.isNotEmpty()) discoveredBrowsers = found
    } catch (error: Throwable) {
      Log.w(TAG, "Browser discovery failed: ${error.message}")
    }
  }

  private fun registerBrowserPackageReceiver() {
    if (browserPackageReceiver != null) return
    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_PACKAGE_ADDED)
      addAction(Intent.ACTION_PACKAGE_REMOVED)
      addAction(Intent.ACTION_PACKAGE_CHANGED)
      addDataScheme("package")
    }
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        refreshBrowserPackages()
      }
    }
    try {
      ContextCompat.registerReceiver(
        this,
        receiver,
        filter,
        ContextCompat.RECEIVER_NOT_EXPORTED
      )
      browserPackageReceiver = receiver
    } catch (error: Throwable) {
      Log.w(TAG, "Browser package receiver unavailable: ${error.message}")
    }
  }

  private fun unregisterBrowserPackageReceiver() {
    val receiver = browserPackageReceiver ?: return
    browserPackageReceiver = null
    try {
      unregisterReceiver(receiver)
    } catch (error: Throwable) {
      Log.w(TAG, "Browser package receiver already gone: ${error.message}")
    }
  }

  /**
   * Unlock wake-up for the tamper shield. While the phone is locked the 50 ms Settings
   * watch stops (and unlocking does not emit a Settings window event), so a 0 ms lock that
   * landed inside App info used to be followed by a silent return to Settings once the user
   * unlocked. ACTION_USER_PRESENT fires on every unlock, so the shield re-checks the window
   * in front right then and either closes the waiting Settings page or re-arms the watch.
   */
  private fun registerUserPresentReceiver() {
    if (userPresentReceiver != null) return
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != Intent.ACTION_USER_PRESENT) return
        try {
          if (!HabitGuard.tamperShieldActive(this@HabitAccessibilityService)) return
          if (!settingsInFront()) return
          if (HabitGuard.isBlockScreenShowing()) {
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
          } else {
            scanTamperWindows(null)
            armTamperWatch()
          }
        } catch (error: Throwable) {
          Log.w(TAG, "Unlock tamper re-check failed: ${error.message}")
        }
      }
    }
    try {
      ContextCompat.registerReceiver(
        this,
        receiver,
        IntentFilter(Intent.ACTION_USER_PRESENT),
        ContextCompat.RECEIVER_EXPORTED
      )
      userPresentReceiver = receiver
    } catch (error: Throwable) {
      Log.w(TAG, "Unlock receiver unavailable: ${error.message}")
    }
  }

  private fun unregisterUserPresentReceiver() {
    val receiver = userPresentReceiver ?: return
    userPresentReceiver = null
    try {
      unregisterReceiver(receiver)
    } catch (error: Throwable) {
      Log.w(TAG, "Unlock receiver already gone: ${error.message}")
    }
  }

  /**
   * The browser in front right now: the focused browser window first, otherwise the browser
   * named by the latest browser event. A private window may expose no readable root at all,
   * so the event latch is the fallback that keeps the probe running exactly when it matters.
   */
  private fun browserFrontPackage(): String? {
    foregroundPackage()?.let { front -> if (isBrowserPackage(front)) return front }
    val currentWindows = currentWindowList() ?: return lastBrowserFrontPackage
    for (window in currentWindows) {
      if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (isTinyWindow(window)) continue
      val owner = packageOfWindow(window) ?: continue
      if (isBrowserPackage(owner)) return owner
    }
    return lastBrowserFrontPackage
  }

  /**
   * `service.windows` with the window-id cache rotated first.
   *
   * A window id is stable while its window exists, so its package does not have to be looked
   * up through `window.root` again on the next scan. Nodes are still read from the root
   * whenever their content matters.
   */
  private fun currentWindowList(): List<AccessibilityWindowInfo>? {
    val list = try {
      windows
    } catch (error: Throwable) {
      Log.w(TAG, "Window list unavailable: ${error.message}")
      return null
    } ?: return null
    rotateWindowPackageCache()
    return list
  }

  /** Keeps the last scan's ids as the fallback cache and starts a fresh current one. */
  private fun rotateWindowPackageCache() {
    prevWindowPackages.clear()
    for (index in 0 until currWindowPackages.size()) {
      prevWindowPackages.put(currWindowPackages.keyAt(index), currWindowPackages.valueAt(index))
    }
    currWindowPackages.clear()
  }

  /** Package of one window, from the two-scan cache when it is already known. */
  private fun packageOfWindow(window: AccessibilityWindowInfo): String? {
    // Always read the root fresh: a browser window's toolbar must be live on every pass,
    // and a cached window id can be reused by the system for a different window.
    val pkg = try {
      window.root?.packageName?.toString()
    } catch (error: Throwable) {
      null
    } ?: return null
    val id = try {
      window.id
    } catch (error: Throwable) {
      -1
    }
    if (id >= 0) currWindowPackages.put(id, pkg)
    return pkg
  }

  /**
   * Tiny system / toolbar windows (a status-bar strip, a gesture hint) are never an app the
   * user is looking at, so they are dropped before any root is inspected.
   */
  private fun isTinyWindow(window: AccessibilityWindowInfo): Boolean = try {
    val bounds = Rect()
    window.getBoundsInScreen(bounds)
    bounds.height() < MIN_WINDOW_HEIGHT_DP * resources.displayMetrics.density
  } catch (error: Throwable) {
    false
  }

  /** True when [bounds] covers less than the display: a split half or a floating window. */
  private fun isPartialWindow(bounds: Rect): Boolean {
    val metrics = resources.displayMetrics
    val width = metrics.widthPixels.coerceAtLeast(1)
    val height = metrics.heightPixels.coerceAtLeast(1)
    return bounds.width() < width || bounds.height() < height * MULTI_WINDOW_HEIGHT_RATIO
  }

  /** True while Android shows a split-screen divider, i.e. two apps share the display. */
  private fun hasSplitScreenDivider(): Boolean = try {
    windows?.any { window ->
      window.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
    } == true
  } catch (error: Throwable) {
    false
  }

  /**
   * True when the watched content is not alone on the display: a split-screen divider is on
   * screen, or its own window is smaller than the display. The AI block then closes the
   * window itself instead of trusting Back.
   */
  private fun floatingLayoutFor(bounds: Rect? = null): Boolean =
    hasSplitScreenDivider() || (bounds != null && isPartialWindow(bounds))

  /** True for a freeform / picture-in-picture window that Back and Home do not close. */
  private fun isFloatingWindow(window: AccessibilityWindowInfo): Boolean {
    // Only a real app window may be dismissed: a dialog or the keyboard is none of Habit's
    // business, even while a floating window is being blocked.
    if (
      window.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
      window.type != WINDOW_TYPE_PICTURE_IN_PICTURE
    ) {
      return false
    }
    return try {
      val bounds = Rect()
      window.getBoundsInScreen(bounds)
      isPartialWindow(bounds)
    } catch (error: Throwable) {
      false
    }
  }

  /**
   * Closes floating / mini-window popups of the blocked app (or any partial app window).
   *
   * A freeform window or a PiP player survives Back and Home, and HyperOS can shrink a
   * blocked app into a floating mini-window while the Home transition animates. Every
   * partial app window is inspected and closed through ACTION_DISMISS, the legacy close
   * action (0x00040000) or the mini-window header's own `×` control, whichever the window
   * actually honours. [targetPackage] limits the pass to the blocked app; null closes any
   * floating app window. Stops at every WebView so page content is never clicked.
   */
  fun dismissFloatingWindows(targetPackage: String? = null) {
    try {
      for (window in currentWindowList().orEmpty()) {
        if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
        if (!isFloatingWindow(window)) continue
        val root = try {
          window.root
        } catch (error: Throwable) {
          null
        } ?: continue
        val owner = try {
          root.packageName?.toString()
        } catch (error: Throwable) {
          null
        }
        if (targetPackage != null && owner != targetPackage) continue
        if (owner == packageName || (owner != null && isTransientOverlay(owner))) continue
        if (dismissWindowRoot(root, window)) continue
      }
    } catch (error: Throwable) {
      Log.w(TAG, "Floating window dismiss unavailable: ${error.message}")
    }
  }

  /** One closing attempt on a floating window: dismiss, legacy close, then the × control. */
  private fun dismissWindowRoot(
    root: AccessibilityNodeInfo,
    window: AccessibilityWindowInfo
  ): Boolean {
    if (performCloseAction(root, AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.id)) {
      return true
    }
    if (performCloseAction(root, LEGACY_WINDOW_CLOSE_ACTION)) return true
    val bounds = try {
      Rect().also { window.getBoundsInScreen(it) }
    } catch (error: Throwable) {
      null
    }
    return clickMiniWindowClose(root, 0, intArrayOf(WINDOW_CLOSE_NODE_BUDGET), bounds)
  }

  /**
   * Finds a node advertising [actionId] (root first, then child containers) and performs
   * it. The root is also tried directly even without an advertised action, because some
   * vendor mini-window containers accept the legacy id without listing it.
   */
  private fun performCloseAction(root: AccessibilityNodeInfo, actionId: Int): Boolean {
    if (tryNodeCloseAction(root, actionId, isRoot = true)) return true
    return findNodeWithCloseAction(root, actionId, 0, intArrayOf(WINDOW_CLOSE_NODE_BUDGET))
  }

  private fun tryNodeCloseAction(
    node: AccessibilityNodeInfo,
    actionId: Int,
    isRoot: Boolean = false
  ): Boolean {
    val advertises = try {
      node.actionList?.any { action -> action.id == actionId } == true
    } catch (error: Throwable) {
      false
    }
    if (!advertises && !isRoot) return false
    return try {
      node.performAction(actionId)
    } catch (error: Throwable) {
      false
    }
  }

  private fun findNodeWithCloseAction(
    node: AccessibilityNodeInfo,
    actionId: Int,
    depth: Int,
    budget: IntArray
  ): Boolean {
    if (budget[0] <= 0 || depth > WINDOW_CLOSE_MAX_DEPTH) return false
    budget[0] -= 1
    val className = try {
      node.className?.toString() ?: ""
    } catch (error: Throwable) {
      ""
    }
    if (isWebViewClass(className)) return false
    if (depth > 0 && tryNodeCloseAction(node, actionId)) return true
    val children = try {
      node.childCount
    } catch (error: Throwable) {
      0
    }
    for (index in 0 until minOf(children, WINDOW_CLOSE_CHILD_LIMIT)) {
      val child = try {
        node.getChild(index)
      } catch (error: Throwable) {
        null
      } ?: continue
      if (findNodeWithCloseAction(child, actionId, depth + 1, budget)) return true
    }
    return false
  }

  /**
   * Taps the mini-window header's own close control when the actions above are refused.
   * Only the top control bar is read and page WebViews are pruned, so a close-looking
   * button inside an app's content can never be clicked.
   */
  private fun clickMiniWindowClose(
    node: AccessibilityNodeInfo,
    depth: Int,
    budget: IntArray,
    windowBounds: Rect?
  ): Boolean {
    if (budget[0] <= 0 || depth > WINDOW_CLOSE_MAX_DEPTH) return false
    budget[0] -= 1
    val className = try {
      node.className?.toString() ?: ""
    } catch (error: Throwable) {
      ""
    }
    if (isWebViewClass(className)) return false

    if (isMiniWindowCloseControl(node, windowBounds)) {
      val clicked = try {
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
      } catch (error: Throwable) {
        false
      }
      if (clicked) return true
    }

    val children = try {
      node.childCount
    } catch (error: Throwable) {
      0
    }
    for (index in 0 until minOf(children, WINDOW_CLOSE_CHILD_LIMIT)) {
      val child = try {
        node.getChild(index)
      } catch (error: Throwable) {
        null
      } ?: continue
      if (clickMiniWindowClose(child, depth + 1, budget, windowBounds)) return true
    }
    return false
  }

  private fun isMiniWindowCloseControl(
    node: AccessibilityNodeInfo,
    windowBounds: Rect?
  ): Boolean {
    val visible = try {
      node.isVisibleToUser
    } catch (error: Throwable) {
      true
    }
    if (!visible) return false
    // Restrict to the window's top header strip where the HyperOS mini-window close sits.
    if (windowBounds != null) {
      val nodeBounds = Rect()
      try {
        node.getBoundsInScreen(nodeBounds)
      } catch (error: Throwable) {
        return false
      }
      val headerBottom = windowBounds.top + (windowBounds.height() * WINDOW_CLOSE_HEADER_RATIO).toInt()
      if (nodeBounds.top > headerBottom) return false
    }
    val clickable = try {
      node.isClickable ||
        node.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } == true
    } catch (error: Throwable) {
      false
    }
    if (!clickable) return false
    val description = try {
      (node.contentDescription ?: node.text)?.toString()?.lowercase() ?: ""
    } catch (error: Throwable) {
      ""
    }
    val viewId = try {
      node.viewIdResourceName?.lowercase() ?: ""
    } catch (error: Throwable) {
      ""
    }
    return WINDOW_CLOSE_LABELS.any { token ->
      description.contains(token) || viewId.contains(token)
    }
  }

  /**
   * Latches the browser in front, and only ever lets a *real* app switch clear it.
   *
   * An overlay event — the screen recorder's timer, the notification shade, a keyboard, a
   * permission dialog, Habit's own block screen — says nothing about which browser the user
   * is on, so it never clears the latch. Clearing it there was Bug 1: 30 seconds into a
   * recording every scan found no browser and the page stayed open.
   */
  private fun noteBrowserFront(eventPackage: String) {
    if (isBrowserPackage(eventPackage)) {
      lastBrowserFrontPackage = eventPackage
      return
    }
    if (eventPackage.isEmpty() || isTransientOverlay(eventPackage)) return
    lastBrowserFrontPackage = null
  }

  /** Every window root that belongs to the browser currently in front. */
  private fun browserRoots(pkg: String): List<AccessibilityNodeInfo> {
    val roots = ArrayList<AccessibilityNodeInfo>()
    try {
      currentWindowList()?.forEach { window ->
        if (isTinyWindow(window)) return@forEach
        val root = try {
          window.root
        } catch (error: Throwable) {
          null
        } ?: return@forEach
        val rootPackage = try {
          root.packageName?.toString()
        } catch (error: Throwable) {
          null
        }
        if (rootPackage == pkg && roots.none { it == root }) roots.add(root)
      }
    } catch (error: Throwable) {
      Log.w(TAG, "Incognito window list unavailable: ${error.message}")
    }
    val active = try {
      rootInActiveWindow
    } catch (error: Throwable) {
      null
    }
    if (active != null) {
      val activePackage = try {
        active.packageName?.toString()
      } catch (error: Throwable) {
        null
      }
      if (activePackage == pkg && roots.none { it == active }) roots.add(active)
    }
    return roots
  }

  /**
   * Host currently in the browser's URL bar, or null while the toolbar is empty, hidden or
   * still loading. Only the URL bar is read; the window title is the page title, not a URL.
   *
   * Used to arm the watched-website AI scanner, where a search page is a legitimate place
   * to scan. The adult blocklist uses `AdultFilter.navigatedHost` instead, which refuses a
   * query.
   */
  private fun currentBrowserHost(pkg: String, preferredText: String? = null): String? =
    browserUrlBarTexts(pkg, preferredText).firstNotNullOfOrNull { text ->
      AdultFilter.hostOf(text)
    }

  /**
   * URL bar texts of [pkg]: the text the event's own node tree produced ([preferredText],
   * found bottom-up from `event.source`), then every window of the browser, the active root
   * first.
   *
   * AccessibilityWindowInfo exposes no visibility flag; a readable root is the only public
   * signal, so a window that cannot be rooted is skipped. A split or floating browser still
   * reports the address of the page it shows.
   */
  internal fun browserUrlBarTexts(pkg: String, preferredText: String? = null): List<String> {
    val texts = ArrayList<String>(3)
    if (!preferredText.isNullOrBlank()) texts.add(preferredText)
    val active = try {
      rootInActiveWindow
    } catch (error: Throwable) {
      null
    }
    for (text in urlBarTextsOf(active, pkg)) if (text !in texts) texts.add(text)
    try {
      currentWindowList()?.forEach { window ->
        if (isTinyWindow(window)) return@forEach
        val root = try {
          window.root
        } catch (error: Throwable) {
          null
        } ?: return@forEach
        val rootPackage = try {
          root.packageName?.toString()
        } catch (error: Throwable) {
          null
        } ?: return@forEach
        if (rootPackage != pkg) return@forEach
        for (text in urlBarTextsOf(root, pkg)) if (text !in texts) texts.add(text)
      }
    } catch (error: Throwable) {
      Log.w(TAG, "browser window list unavailable: ${error.message}")
    }
    return texts
  }

  /**
   * True for the notification shade, the volume panel, every soft keyboard and Habit's own
   * windows. These must never replace the latched foreground app.
   */
  internal fun isTransientOverlay(pkg: String): Boolean =
    pkg == packageName ||
      pkg == SYSTEM_UI_PACKAGE ||
      // A Settings package is never an overlay, even when it ships in the set above:
      // MIUI keeps its Settings in com.miui.securitycenter, and the tamper shield, the
      // foreground ticker and the AI router all have to see it as the app in front.
      (pkg in TRANSIENT_OVERLAY_PACKAGES && !isSettingsPackage(pkg)) ||
      pkg.contains("inputmethod", ignoreCase = true) ||
      pkg.contains("keyboard", ignoreCase = true) ||
      pkg.endsWith(".input", ignoreCase = true)

  /**
   * The app the user is actually in, latched across transient overlays.
   *
   * The event package is the window that just changed, so it wins when it is a real app.
   * When it is SystemUI / a keyboard (or missing), `rootInActiveWindow` is used instead, and
   * finally the previously latched package. Only a non-transient package is ever latched, so
   * pulling down the shade or opening a keyboard can never stop the scanner.
   */
  private fun resolveForegroundPackage(eventPackage: String): String? {
    val eventCandidate = eventPackage.takeIf { it.isNotEmpty() && !isTransientOverlay(it) }
    val rootCandidate = foregroundPackage()?.takeIf { !isTransientOverlay(it) }
    val resolved = eventCandidate ?: rootCandidate ?: currentForegroundAppPackage
    if (resolved != null && resolved != packageName) currentForegroundAppPackage = resolved
    return resolved
  }

  private fun clearBrowserLatch() {
    latchedBrowserPackage = null
    latchedBrowserDomain = null
  }

  /** URL-bar host of one browser window root (the active one, or a split/floating one). */
  private fun browserHostFor(root: AccessibilityNodeInfo?, pkg: String): String? =
    urlBarTextsOf(root, pkg).firstNotNullOfOrNull { text -> AdultFilter.hostOf(text) }

  /**
   * Every visible URL text of one browser window's toolbar, in id order.
   *
   * Stay Focused's own reader collects all of them instead of stopping at the first, and
   * that matters: Chromium keeps the editable `:id/url_bar` and the read-only `:id/origin`
   * side by side, and during a navigation one of them already shows the new address while
   * the other still holds the previous page. Reading every node of every id is what makes a
   * committed adult address impossible to miss, whichever of them carries it.
   */
  private fun urlBarTextsOf(root: AccessibilityNodeInfo?, pkg: String): List<String> {
    if (root == null) return emptyList()
    if (root.packageName?.toString() != pkg) return emptyList()
    val texts = ArrayList<String>(4)
    for (viewId in urlBarIds(pkg)) {
      val nodes = try {
        root.findAccessibilityNodeInfosByViewId(viewId)
      } catch (error: Throwable) {
        null
      }
      for (node in nodes.orEmpty()) {
        val text = extractTextFromUrlNode(node, viewId)
        if (!text.isNullOrBlank() && text !in texts) texts.add(text)
      }
    }
    // Every installed browser is guarded, but only the known packages have a resource id
    // list and vendors rename those ids between releases. The address field is still the
    // only editable node in the browser's own top bar, so it is found directly there — which
    // is what lets a watched website arm the AI scanner in Vivaldi, Kiwi, UC, Opera GX or a
    // renamed Chrome build instead of scanning nothing at all.
    if (texts.isEmpty()) genericUrlBarText(root)?.let { texts.add(it) }
    return texts
  }

  /**
   * URL text carried by one candidate node, or null when this node holds none.
   *
   * Three shapes are handled, all confirmed on device:
   *  - Chrome's `:id/location_bar_incognito_badge` is not an address at all. A visible badge
   *    while private tabs are guarded closes the tab through [blockPrivateTab], and the
   *    extraction deliberately returns null so the caller keeps looking for `:id/url_bar`.
   *  - Firefox's Jetpack Compose toolbar exposes the address only in `contentDescription`
   *    ("example.com. Secure connection"); `node.text` is always null there.
   *  - Chromium's `:id/url_bar` can append status text after a space, which is not part of
   *    the address.
   */
  internal fun extractTextFromUrlNode(node: AccessibilityNodeInfo, matchedId: String): String? {
    if (matchedId.endsWith(INCOGNITO_BADGE_ID_SUFFIX)) {
      val visible = try {
        node.isVisibleToUser
      } catch (error: Throwable) {
        false
      }
      if (visible && incognitoGuardNeeded()) {
        Log.i(TAG, "Visible private badge — private tab")
        blockPrivateTab()
      }
      return null
    }

    if (matchedId.contains(ADDRESSBAR_URL_BOX_ID)) {
      return composeUrlText(contentDescriptionOf(node))
    }

    if (matchedId.contains(COMPOSABLE_TOOLBAR_ID)) {
      return composeUrlText(composeToolbarUrlNode(node)?.let { contentDescriptionOf(it) })
    }

    val rawText = try {
      node.text?.toString()?.trim()
    } catch (error: Throwable) {
      null
    }
    if (rawText.isNullOrEmpty()) return null
    if (matchedId.endsWith(URL_BAR_ID_SUFFIX)) {
      val spaceIndex = rawText.indexOf(' ')
      return if (spaceIndex > 0) rawText.substring(0, spaceIndex) else rawText
    }
    return rawText
  }

  /**
   * Bottom-up URL bar discovery from the event's own source node.
   *
   * Starting at `event.source` is what makes Firefox's Jetpack Compose toolbar readable: the
   * event originates inside the address bar, while a top-down walk from the window root has
   * to guess a five-level nesting. Climbing stops the moment a WebView / GeckoView appears,
   * because the event then came from page content and browser chrome is on another branch.
   *
   * A candidate only wins when it is the focused editable address field or when it really
   * yields URL text: a hidden `:id/location_bar_incognito_badge` or an empty `:id/origin`
   * must never end the search before `:id/url_bar` has been checked.
   */
  internal fun findUrlNodeBottomUp(
    startNode: AccessibilityNodeInfo?,
    viewIds: List<String>
  ): Pair<AccessibilityNodeInfo, String>? {
    var node = startNode ?: return null
    var level = 0
    while (level <= MAX_BOTTOM_UP_DEPTH) {
      val className = try {
        node.className?.toString() ?: ""
      } catch (error: Throwable) {
        ""
      }
      if (isWebViewClass(className)) return null

      val ownId = try {
        node.viewIdResourceName
      } catch (error: Throwable) {
        null
      }
      for (viewId in viewIds) {
        if (ownId == viewId) {
          if (isUsableUrlCandidate(node, viewId)) return node to viewId
          continue
        }
        val matches = try {
          node.findAccessibilityNodeInfosByViewId(viewId)
        } catch (error: Throwable) {
          null
        }
        for (candidate in matches.orEmpty()) {
          if (isUsableUrlCandidate(candidate, viewId)) return candidate to viewId
        }
      }

      node = try {
        node.parent
      } catch (error: Throwable) {
        null
      } ?: return null
      level += 1
    }
    return null
  }

  /**
   * A node that really yields URL text.
   *
   * `node.isFocused` is deliberately **not** consulted: Chromium keeps `:id/url_bar` focused
   * after the user taps a suggestion or presses Enter, and skipping a focused bar is exactly
   * what made Brave and Chrome load adult pages unblocked. A focused but empty bar is also
   * not "usable" — that used to win the search and swallow the address the live read had.
   */
  private fun isUsableUrlCandidate(node: AccessibilityNodeInfo, viewId: String): Boolean =
    extractTextFromUrlNode(node, viewId) != null

  /** `"example.com. Secure connection"` -> `"example.com"`; null when there is no address. */
  private fun composeUrlText(description: String?): String? {
    val text = description?.trim().orEmpty()
    if (text.isEmpty()) return null
    return text.split(COMPOSE_URL_SEPARATOR)
      .firstOrNull()
      ?.trim()
      ?.takeIf { it.isNotBlank() }
  }

  /**
   * The address node inside Firefox's `:id/composable_toolbar`: four levels of first child,
   * then the second child. Every step is null-checked, so a Compose layout change yields no
   * text instead of a crash.
   */
  private fun composeToolbarUrlNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var current = node
    repeat(COMPOSE_TOOLBAR_DEPTH) {
      if (childCountOf(current) <= 0) return null
      current = childOf(current, 0) ?: return null
    }
    if (childCountOf(current) <= 1) return null
    return childOf(current, 1)
  }

  private fun contentDescriptionOf(node: AccessibilityNodeInfo): String? = try {
    node.contentDescription?.toString()
  } catch (error: Throwable) {
    null
  }

  private fun childCountOf(node: AccessibilityNodeInfo): Int = try {
    node.childCount
  } catch (error: Throwable) {
    0
  }

  private fun childOf(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? = try {
    node.getChild(index)
  } catch (error: Throwable) {
    null
  }

  /**
   * Address field of a browser whose view ids are unknown, read from its top bar only.
   *
   * A bounded walk of the top [GENERIC_URL_TOP_RATIO] of the window for a visible non-WebView
   * editable field whose text parses as a navigable host. Page content is pruned at every
   * WebView / GeckoView, so a search box or a comment field on the page can never be read.
   */
  private fun genericUrlBarText(root: AccessibilityNodeInfo): String? {
    val rootBounds = Rect()
    try {
      root.getBoundsInScreen(rootBounds)
    } catch (error: Throwable) {
      return null
    }
    if (rootBounds.height() <= 0) return null
    val topLimit = rootBounds.top + (rootBounds.height() * GENERIC_URL_TOP_RATIO).toInt()
    return findUrlBarText(root, topLimit, 0, intArrayOf(GENERIC_URL_NODE_BUDGET))
  }

  private fun findUrlBarText(
    node: AccessibilityNodeInfo,
    topLimit: Int,
    depth: Int,
    budget: IntArray
  ): String? {
    if (budget[0] <= 0 || depth > GENERIC_URL_MAX_DEPTH) return null
    budget[0] -= 1

    val className = try {
      node.className?.toString() ?: ""
    } catch (error: Throwable) {
      ""
    }
    if (isWebViewClass(className)) return null

    if (className.contains("EditText", ignoreCase = true)) {
      val bounds = Rect()
      val inTopBar = try {
        node.getBoundsInScreen(bounds)
        node.isVisibleToUser && bounds.top <= topLimit
      } catch (error: Throwable) {
        false
      }
      if (inTopBar) {
        val text = try {
          node.text?.toString()
        } catch (error: Throwable) {
          null
        }
        if (!text.isNullOrBlank() && AdultFilter.hostOf(text) != null) return text
      }
    }

    val children = try {
      node.childCount
    } catch (error: Throwable) {
      0
    }
    for (index in 0 until minOf(children, GENERIC_URL_CHILD_LIMIT)) {
      val child = try {
        node.getChild(index)
      } catch (error: Throwable) {
        null
      } ?: continue
      findUrlBarText(child, topLimit, depth + 1, budget)?.let { return it }
    }
    return null
  }

  /**
   * Bounded Telegram screen classifier: (isHomeChatList, isMediaViewer).
   *
   * Only nodes belonging to Telegram are read, and at most 140 nodes / depth 13 are walked.
   * Results are cached for 400 ms so watchedWindow() does not re-walk the tree for every
   * window pass; an explicit window-state change always forces a fresh walk.
   */
  private fun analyzeTelegramScreen(
    root: AccessibilityNodeInfo?,
    eventType: Int? = null
  ): Pair<Boolean, Boolean> {
    val forceRefresh = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    val cacheNow = SystemClock.elapsedRealtime()
    if (!forceRefresh) {
      val cached = telegramAnalysisResult
      if (cached != null && cacheNow - telegramAnalysisAt < TELEGRAM_ANALYSIS_CACHE_MS) {
        return cached
      }
    }
    if (root == null) return false to false
    val rootPackage = try {
      root.packageName?.toString()
    } catch (error: Throwable) {
      null
    }
    if (rootPackage != "org.telegram.messenger") return false to false
    val rootNode = root

    // Native findAccessibilityNodeInfosByText searches the whole subtree, so a chat list with
    // hundreds of expanded chats can never push "Search Chats" / "New Message" / the bottom
    // tabs out of a bounded walk and get wrongly classified as a media viewer.
    fun findByText(text: String): List<AccessibilityNodeInfo> = try {
      rootNode.findAccessibilityNodeInfosByText(text) ?: emptyList()
    } catch (error: Throwable) {
      emptyList()
    }

    val whitespace = Regex("\\s+")
    fun normalizedLabels(node: AccessibilityNodeInfo): List<String> {
      val rawTexts = ArrayList<String>(2)
      try {
        node.text?.toString()?.let { rawTexts.add(it) }
      } catch (error: Throwable) {
        // ignore
      }
      try {
        node.contentDescription?.toString()?.let { rawTexts.add(it) }
      } catch (error: Throwable) {
        // ignore
      }
      val labels = ArrayList<String>(rawTexts.size)
      for (raw in rawTexts) {
        val label = raw.lowercase().replace(whitespace, " ").trim()
        if (label.isNotEmpty()) labels.add(label)
      }
      return labels
    }

    val markerNames = arrayOf("Chats", "Contacts", "Settings", "Profile")
    var markerCount = 0
    for (marker in markerNames) {
      if (findByText(marker).isNotEmpty()) markerCount += 1
    }

    val rootBounds = Rect()
    try {
      rootNode.getBoundsInScreen(rootBounds)
    } catch (error: Throwable) {
      rootBounds.set(0, 0, 0, 0)
    }
    if (rootBounds.height() <= 0) {
      val metrics = resources.displayMetrics
      rootBounds.set(0, 0, metrics.widthPixels, metrics.heightPixels)
    }
    val topLimit = rootBounds.top + (rootBounds.height() * 0.2f).toInt()

    var hasPhotoEditor = false
    var hasSeekBar = false
    var hasSurfaceView = false
    var hasMessage = false
    var hasChats = false
    var topGoBack = false
    var topForward = false

    var visited = 0
    val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
    queue.add(rootNode to 0)
    while (queue.isNotEmpty() && visited < 160) {
      val (node, depth) = queue.removeFirst()
      if (depth > 13) continue
      visited += 1

      val className = try {
        node.className?.toString() ?: ""
      } catch (error: Throwable) {
        ""
      }
      val bounds = Rect()
      var centerY = rootBounds.top
      try {
        node.getBoundsInScreen(bounds)
        centerY = bounds.centerY()
      } catch (error: Throwable) {
        // stale node: treat its position as the top edge
      }
      val inTop = centerY <= topLimit
      if (className.contains("SeekBar")) hasSeekBar = true
      if (className.contains("SurfaceView")) hasSurfaceView = true

      for (label in normalizedLabels(node)) {
        if (label.contains("photo editor")) hasPhotoEditor = true
        if (label.contains("forward") && inTop) topForward = true
        if (label.contains("go back") && inTop) topGoBack = true
        if (label == "message" || label == "new message") hasMessage = true
        if (label == "chats" || label.contains("search chats")) hasChats = true
      }
      if (depth < 13) {
        val childCount = try {
          node.childCount
        } catch (error: Throwable) {
          0
        }
        for (index in 0 until childCount) {
          val child = try {
            node.getChild(index)
          } catch (error: Throwable) {
            null
          }
          if (child != null) queue.addLast(child to depth + 1)
        }
      }
    }

    val isHomeChatList = !hasPhotoEditor && !hasSeekBar && !hasSurfaceView && !topGoBack &&
      !topForward && markerCount >= 3

    // The video controls sit in the middle and at the bottom of Telegram's player, never in
    // the top 20%, so the player markers are matched anywhere on screen while the navigation
    // buttons (Go back / Forward) still have to be in the top bar.
    val isMediaViewer = topGoBack && topForward &&
      (hasPhotoEditor || hasSeekBar || hasSurfaceView) && !hasMessage && !hasChats

    val result = isHomeChatList to isMediaViewer
    telegramAnalysisResult = result
    telegramAnalysisAt = SystemClock.elapsedRealtime()
    return result
  }

  /** A visible window the screenshot cascade should watch, with its screen rectangle. */
  private data class WatchedWindow(
    val packageName: String,
    val domain: String?,
    val bounds: Rect
  )

  /**
   * The top layer of a full-screen Home Screen / App Drawer (or Habit itself) when no
   * split-screen divider is present. Any app window below that layer is backgrounded behind
   * MIUI Home / App Drawer and must never be scanned, even though it stays in
   * `service.windows`.
   */
  private fun homeTopFullScreenLayer(
    windows: List<AccessibilityWindowInfo>,
    displayWidth: Int,
    displayHeight: Int,
    home: String?
  ): Int? {
    var top: Int? = null
    for (window in windows) {
      if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (isTinyWindow(window)) continue
      val bounds = Rect()
      try {
        window.getBoundsInScreen(bounds)
      } catch (error: Throwable) {
        continue
      }
      if (bounds.width() <= 0 || bounds.height() <= 0) continue
      if (bounds.left < 0 || bounds.top < 0 || bounds.right > displayWidth || bounds.bottom > displayHeight) {
        continue
      }
      if (bounds.width() < displayWidth || bounds.height() < displayHeight) continue
      val owner = packageOfWindow(window) ?: continue
      if (owner != home && owner != packageName) continue
      val layer = try {
        window.layer
      } catch (error: Throwable) {
        0
      }
      if (top == null || layer > top) top = layer
    }
    return top
  }

  /** True when a real PiP / freeform watched app or site floats above the Home Screen. */
  private fun hasFloatingWatchedWindowAboveHome(ai: AiSettings): Boolean {
    val windows = currentWindowList() ?: return false
    val metrics = resources.displayMetrics
    val displayWidth = metrics.widthPixels.coerceAtLeast(1)
    val displayHeight = metrics.heightPixels.coerceAtLeast(1)
    val homeTopLayer =
      homeTopFullScreenLayer(windows, displayWidth, displayHeight, homePackage()) ?: return false
    for (window in windows) {
      val layer = try {
        window.layer
      } catch (error: Throwable) {
        0
      }
      if (layer <= homeTopLayer) continue
      if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (!isFloatingWindow(window)) continue
      val root = try {
        window.root
      } catch (error: Throwable) {
        null
      } ?: continue
      val owner = packageOfWindow(window) ?: continue
      if (owner == packageName || owner == SYSTEM_UI_PACKAGE) continue
      if (owner in ai.monitoredAppPackages) return true
      if (isBrowserPackage(owner)) {
        val host = browserHostFor(root, owner) ?: currentBrowserHost(owner) ?: continue
        if (AdultFilter.monitoredDomainFor(host, ai.monitoredDomains) != null) return true
      }
    }
    return false
  }

  /**
   * The watched window on screen right now, or null when nothing watched is visible.
   *
   * On HyperOS (and stock Android) a monitored app or a watched site can sit in a freeform
   * floating window or a split-screen half while another app, or the launcher, owns the
   * focus. `rootInActiveWindow` then belongs to the *other* app, so every visible window in
   * `service.windows` is inspected instead. The focused window wins; otherwise the largest
   * watched window does. Its exact `getBoundsInScreen` rectangle travels to
   * [AiVisualScanner], which crops to it so the rest of the display is never classified.
   */
  private fun watchedWindow(ai: AiSettings): WatchedWindow? {
    val currentWindows = currentWindowList() ?: return null
    val metrics = resources.displayMetrics
    val displayWidth = metrics.widthPixels.coerceAtLeast(1)
    val displayHeight = metrics.heightPixels.coerceAtLeast(1)
    val split = hasSplitScreenDivider()
    val homeTopLayer = if (!split) {
      homeTopFullScreenLayer(currentWindows, displayWidth, displayHeight, homePackage())
    } else {
      null
    }

    var largest: WatchedWindow? = null
    var largestArea = 0L
    for (window in currentWindows) {
      // No public visibility flag on AccessibilityWindowInfo: a window with a readable
      // root and real bounds is visible, anything else is skipped.
      if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (isTinyWindow(window)) continue
      // A window below a full-screen Home Screen / App Drawer is backgrounded, not on screen.
      if (homeTopLayer != null) {
        val layer = try {
          window.layer
        } catch (error: Throwable) {
          0
        }
        if (layer < homeTopLayer) continue
      }
      val windowBounds = Rect()
      try {
        window.getBoundsInScreen(windowBounds)
      } catch (error: Throwable) {
        continue
      }
      if (
        windowBounds.width() <= 0 ||
        windowBounds.height() <= 0 ||
        windowBounds.left < 0 ||
        windowBounds.top < 0 ||
        windowBounds.right > displayWidth ||
        windowBounds.bottom > displayHeight
      ) {
        continue
      }
      val root = try {
        window.root
      } catch (error: Throwable) {
        null
      } ?: continue
      val windowPackage = packageOfWindow(window) ?: continue
      if (windowPackage == packageName || windowPackage == SYSTEM_UI_PACKAGE) continue

      if (windowPackage == "org.telegram.messenger") {
        val (isHomeChatList, isMediaViewer) =
          analyzeTelegramScreen(rootInActiveWindow ?: root)
        if (isHomeChatList) {
          AiVisualScanner.stop()
          return null
        }
        AiVisualScanner.setMediaViewerMode(isMediaViewer)
      }

      // A browser is guarded by its website, exactly like the foreground path: being in the
      // app list as well must not turn a whole browser into a watched app.
      val domain: String?
      if (isBrowserPackage(windowPackage)) {
        val host = browserHostFor(root, windowPackage) ?: currentBrowserHost(windowPackage)
        domain = if (host == null) {
          // Private or still-loading page, or a toolbar hidden by scrolling / video: keep
          // the latched watched site (or a loop that already belongs to this browser, fail
          // closed) instead of dropping protection.
          when {
            windowPackage == latchedBrowserPackage && latchedBrowserDomain != null ->
              latchedBrowserDomain
            AiVisualScanner.isRunningForPackage(windowPackage) ->
              AiVisualScanner.runningDomain()
            else -> null
          }
        } else {
          AdultFilter.monitoredDomainFor(host, ai.monitoredDomains)
        }
        if (domain == null) continue
      } else if (windowPackage in ai.monitoredAppPackages) {
        domain = null
      } else {
        continue
      }

      val bounds = windowBounds
      if (bounds.width() < MIN_WATCHED_WINDOW_PX || bounds.height() < MIN_WATCHED_WINDOW_PX) {
        continue
      }

      val candidate = WatchedWindow(windowPackage, domain, bounds)
      val focused = try {
        window.isFocused
      } catch (error: Throwable) {
        false
      }
      if (focused) return candidate
      val area = bounds.width().toLong() * bounds.height().toLong()
      if (area > largestArea) {
        largest = candidate
        largestArea = area
      }
    }
    return largest
  }

  /**
   * One tick of the continuous Settings watch.
   *
   * Returns true while a Settings package is still in front, which is the only thing that
   * keeps the 50 ms loop alive: outside Settings the loop stops on the very next tick, so
   * there is no polling cost anywhere else.
   */
  private fun tamperTick(): Boolean {
    if (isDeviceLocked()) {
      hideAppInfoBar()
      return false
    }
    if (HabitGuard.isBlockScreenShowing()) {
      val now = SystemClock.elapsedRealtime()
      if (settingsInFront() && now - lastUnlockExitAt >= 120L) {
        lastUnlockExitAt = now
        try {
          performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
          performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (error: Throwable) {
          Log.w(TAG, "Tamper unlock exit failed: ${error.message}")
        }
      }
      hideAppInfoBar()
      return false
    }
    if (!HabitGuard.tamperShieldActive(this)) {
      hideAppInfoBar()
      return false
    }
    if (!settingsInFront()) {
      // Settings left the display: the App info guard bar belongs to that page only.
      hideAppInfoBar()
      return false
    }
    scanTamperWindows(null)
    // A hit shows the shield, which then owns the front window; polling has nothing left to
    // cover, and the next Settings event re-arms it if the user comes back.
    return settingsInFront()
  }

  /**
   * Arms the Settings watch: an immediate scan at 0 ms, repeat scans at 80/180/300/500 ms
   * (HyperOS animates a fragment for ~250 ms, so the page that opened after the event needs
   * several looks) and the 50 ms loop until Settings leaves the foreground. The follow-up
   * scans and the loop all run on [tamperHandler]'s own thread, never on the main looper.
   */
  private fun armTamperWatch() {
    if (!HabitGuard.tamperShieldActive(this)) {
      stopTamperWatch()
      return
    }
    if (!tamperPolling) {
      settingsEntryAt = SystemClock.elapsedRealtime()
      tamperPolling = true
      tamperHandler.post(tamperPoll)
    }
    if (tamperFollowUpsScheduled) return
    tamperFollowUpsScheduled = true
    TAMPER_FOLLOW_UP_MS.forEachIndexed { index, delay ->
      tamperHandler.postDelayed({
        if (index == TAMPER_FOLLOW_UP_MS.lastIndex) tamperFollowUpsScheduled = false
        tamperTick()
      }, delay)
    }
  }

  private fun stopTamperWatch() {
    tamperPolling = false
    tamperFollowUpsScheduled = false
    tamperHandler.removeCallbacksAndMessages(null)
    // The watch is the only thing that keeps the App info guard bar meaningful; whenever it
    // stops (shield inactive, device locked, service unbound) the bar goes with it.
    hideAppInfoBar()
  }

  private val tamperPoll = object : Runnable {
    override fun run() {
      if (!tamperPolling) return
      if (!tamperTick()) {
        tamperPolling = false
        return
      }
      tamperHandler.postDelayed(this, TAMPER_POLL_MS)
    }
  }

  /**
   * Instant tamper scan of every Settings window on screen.
   *
   * The active root is not enough: "Turn off Habit?" is a separate dialog window, and
   * HyperOS keeps the accessibility list in another window under the detail page, so every
   * interactive window of a Settings package is walked (`service.windows`), text and
   * contentDescription, with no small node budget. Nothing is captured, modelled or
   * uploaded: the whole check is node reads.
   *
   * Rules (all case-insensitive substrings of the visible text):
   *  - the accessibility page or its confirmation dialog by wording;
   *  - a tap on the Habit row of "Downloaded apps" / "Accessibility";
   *  - Habit's device-admin deactivation screen on entry;
   *  - a tap on force stop / uninstall / delete / clear data / clear cache / manage space /
   *    reset while Habit's App info or Storage page is open;
   *  - a destructive confirmation dialog / bottom sheet over that page.
   *
   * Habit's plain App info page is deliberately allowed: the buttons existing on screen is
   * not tampering, and the user needs App permissions, Notifications, Power and the ⋮ menu
   * ("Allow restricted settings"). Only an actual destructive tap or its dialog blocks.
   */
  private fun scanTamperWindows(event: AccessibilityEvent?): Boolean {
    // A real tap (event) is never ignored because of a stale lock check: right after
    // unlocking, the poll can still report locked while the tap lands on a Settings button.
    if (event == null && isDeviceLocked()) {
      hideAppInfoBar()
      return false
    }
    if (HabitGuard.isBlockScreenShowing()) {
      val now = SystemClock.elapsedRealtime()
      if (settingsInFront() && now - lastUnlockExitAt >= 120L) {
        lastUnlockExitAt = now
        try {
          performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
          performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        } catch (error: Throwable) {
          Log.w(TAG, "Tamper unlock exit failed: ${error.message}")
        }
      }
      hideAppInfoBar()
      return false
    }
    return try {
      if (!HabitGuard.tamperShieldActive(this)) {
        hideAppInfoBar()
        return false
      }

      val clicked = event?.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
      val clickedLabel = if (clicked && event != null) tamperClickedText(event) else ""

      val activeRoot = try {
        rootInActiveWindow
      } catch (error: Throwable) {
        null
      }
      val roots = settingsRoots(activeRoot)
      if (roots.isEmpty()) {
        isHabitAppInfoContext = false
        hideAppInfoBar()
        return false
      }
      // Any app that is not a Settings / security / installer page means the user left the
      // App info screen (Home, Habit itself, a browser …): the bar must never sit on top of
      // an unrelated app's bottom controls.
      // A transient overlay (SystemUI's status bar, MIUI's recorder timer) can be the active
      // root while Habit's App info page is still the page underneath, so it is not evidence
      // that the user left and must never take the bar down for one frame.
      val front = foregroundPackage()
      if (
        front != null && front != packageName &&
        !isTransientOverlay(front) && !isSettingsOrDialogPackage(front)
      ) {
        hideAppInfoBar()
      }
      // Android's own Settings screens (Accessibility "Use Habit", "Downloaded apps",
      // "Turn off Habit?") sit under HIDE_NON_SYSTEM_OVERLAY_WINDOWS, which hides untrusted
      // application overlays; MIUI's App info (com.miui.securitycenter) does not, so it
      // keeps the proven application-overlay-first order.
      val isAndroidSettings = roots.any { r ->
        r.packageName?.toString() == "com.android.settings" ||
          tamperRootHasText(r, "Use Habit") ||
          tamperRootHasText(r, "Turn off Habit")
      }

      // Fast path (<2 ms, a handful of IPC calls): ask each root directly for the decisive
      // strings before the full node walk, so MIUI's "Force stop?" dialog and Habit's own
      // App info / Storage page are caught the instant they render.
      val ownPackage = packageName
      val now = SystemClock.elapsedRealtime()
      if (!tamperPolling) settingsEntryAt = now
      val quickHabitContext = habitContextActive(now)
      if (tamperFastPathHit(roots, ownPackage, quickHabitContext, now, clicked, clickedLabel)) {
        AiVisualScanner.stop()
        HabitGuard.onTamperDetected(this, preferAccessibilityOverlay = isAndroidSettings)
        return true
      }

      // The deep 2 500-node walk is expensive: skip it for the first 150 ms of Settings
      // entry (unless the user actually tapped), so the 15/35/60 ms fast-path polls stay
      // under 3 ms while the App info page animates open. After that it runs on real events
      // or at most once every 250 ms.
      if (now - settingsEntryAt < SETTINGS_ENTRY_FAST_MS && !clicked) return false
      val deepWalk = event != null || now - lastDeepTamperWalkAt >= TAMPER_DEEP_WALK_INTERVAL_MS
      if (!deepWalk) return false
      lastDeepTamperWalkAt = now

      val texts = roots.map { root ->
        tamperWindowText(root, if (root == activeRoot) event else null)
      }
      // Habit's own page is recognised from any open window: the confirmation dialog in
      // front does not always repeat the app name, while the App info page behind it does.
      // The flag is kept for a short moment so a dialog that fully covers the page still
      // counts as Habit's, but it can never leak into another app's settings.
      val mentionsHabit = texts.any { text ->
        text.contains("habit") || text.contains(ownPackage)
      }
      if (mentionsHabit) {
        isHabitAppInfoContext = true
        habitAppInfoContextAt = now
      } else if (texts.any { text ->
          (text.contains("app info") || text.contains("advanced settings")) &&
            !text.contains("habit") &&
            !text.contains(ownPackage)
        }
      ) {
        // Clear the context early only when the screen clearly belongs to another app.
        isHabitAppInfoContext = false
      }
      val habitContext = habitContextActive(now)
      if (!habitContext) isHabitAppInfoContext = false

      // Choice A: Habit's own App info / Storage page stays open while Strict / Aggressive is
      // locked, and only its bottom destructive strip is covered by the opaque guard bar, so
      // Force stop / Uninstall / Clear data can never be tapped while App permissions,
      // Notifications, Power and the ⋮ menu stay reachable. Any page that shows a fatal
      // string (dialog, accessibility toggle, device-admin deactivation) is left to the
      // full-screen shield further down instead.
      val appInfoPage = strictLockActive() && habitContext && mentionsHabit &&
        texts.any { text ->
          text.contains("force stop") || text.contains("clear data") ||
            text.contains("uninstall") || text.contains("storage")
        } &&
        texts.none { text -> tamperTextIsFatal(text) }
      if (appInfoPage) {
        showAppInfoGuardBar(roots)
      } else if (
        !mentionsHabit && !habitContext &&
          texts.any { text ->
            text.contains("app info") || text.contains("advanced settings")
          }
      ) {
        // Only a page that clearly belongs to another app takes the bar down here. The fast
        // path has already shown it for Habit's page, and a fatal dialog has already hidden
        // it inside HabitGuard.kickOutOfSettings, so a plain "not this page" verdict must not
        // hide it again: that race is what made the bar blink while App info stayed open.
        hideAppInfoBar()
      }

      for (text in texts) {
        if (text.isEmpty()) continue
        if (!tamperWindowIsFatal(text, clickedLabel, clicked, habitContext)) continue

        // Stop the scanner before the overlay exists so the covered screen is never
        // classified, exactly like the browser and AI block flows.
        AiVisualScanner.stop()
        HabitGuard.onTamperDetected(this, preferAccessibilityOverlay = isAndroidSettings)
        return true
      }
      false
    } catch (error: Throwable) {
      Log.w(TAG, "Tamper shield check failed: ${error.message}")
      false
    }
  }

  /** True while Habit's App info context is still fresh (within the 15 s TTL). */
  private fun habitContextActive(now: Long = SystemClock.elapsedRealtime()): Boolean =
    isHabitAppInfoContext && now - habitAppInfoContextAt < HABIT_CONTEXT_TTL_MS

  /**
   * True while Strict or Aggressive lock is active. Unreadable state fails closed.
   */
  private fun strictLockActive(): Boolean = try {
    val st = HabitStore.state(this)
    st.protectionEnabled && st.mode != ProtectionState.MODE_NORMAL
  } catch (_: Throwable) {
    true
  }

  /**
   * Chooses the opaque bar height from the live bounds of the destructive button and shows
   * the bar. It measures the top of the Force stop / Clear data / Uninstall node and covers
   * everything from there to the bottom of the screen (plus a 36 dp cushion), clamped to
   * 92 dp .. 16 % of the display so a missing or odd node can never leave a gap over the
   * buttons or cover the whole page.
   */
  private fun showAppInfoGuardBar(roots: List<AccessibilityNodeInfo>) {
    if (!strictLockActive() || isDeviceLocked() || HabitGuard.isBlockScreenShowing()) {
      hideAppInfoBar()
      return
    }
    val now = SystemClock.elapsedRealtime()
    if (now - lastAppInfoBarAt < APP_INFO_BAR_REFRESH_MS) return
    lastAppInfoBarAt = now
    val measured = roots.firstOrNull { root ->
      APP_INFO_BAR_LABELS.any { label -> tamperRootHasText(root, label) }
    }
    if (measured == null) {
      // A measurement that comes back empty while the bar is already up is a transient
      // (a window mid-repaint, a recorder tick): hiding here is exactly what made the bar
      // flicker. It is only taken down when the user leaves App info, on a fatal dialog
      // (inside HabitGuard.kickOutOfSettings) or when another app's App info opens.
      if (!AppInfoGuardBar.isShowing()) hideAppInfoBar()
      return
    }
    AppInfoGuardBar.show(this, appInfoBarHeightPx(measured))
  }

  /**
   * Hides the App info guard bar and forgets the last measurement.
   *
   * Every hide goes through here so re-entering App info shows the bar on the first tick
   * instead of waiting out [APP_INFO_BAR_REFRESH_MS]: the throttle only exists to stop
   * re-measuring while the page stays open, not to delay a fresh visit.
   */
  private fun hideAppInfoBar() {
    lastAppInfoBarAt = 0L
    AppInfoGuardBar.hide()
  }

  /** Bottom strip height in pixels, measured from the real destructive button node. */
  private fun appInfoBarHeightPx(root: AccessibilityNodeInfo): Int {
    val metrics = resources.displayMetrics
    val density = metrics.density
    val screenHeight = metrics.heightPixels
    // Clean bounds for every return: at least 92 dp so the round icons above the labels are
    // covered as well, never more than 16 % of the display so the page above stays usable.
    val max = (screenHeight * 0.16f).toInt().coerceAtLeast(1)
    val min = (92 * density).toInt().coerceAtMost(max)
    val fallback = (screenHeight * 0.11f).toInt().coerceIn(min, max)
    var top = -1
    for (label in APP_INFO_BAR_LABELS) {
      val nodes = try {
        root.findAccessibilityNodeInfosByText(label)
      } catch (_: Throwable) {
        null
      } ?: continue
      for (node in nodes) {
        val visible = try {
          node.isVisibleToUser
        } catch (_: Throwable) {
          false
        }
        if (!visible) continue
        val bounds = Rect()
        try {
          node.getBoundsInScreen(bounds)
        } catch (_: Throwable) {
          continue
        }
        if (bounds.width() <= 0) continue
        if (bounds.top > top) top = bounds.top
      }
    }
    if (top <= 0) return fallback
    // 36 dp of cushion above the destructive row, so the round icons that sit above Force
    // stop / Uninstall / Clear cache are fully covered while Notifications, Clear defaults
    // and the ⋮ menu stay reachable.
    val cushion = minOf((36 * density).toInt(), max)
    return (screenHeight - top + cushion).coerceIn(min, max)
  }

  /** True when a Settings window shows a string that must still kick the user out. */
  private fun rootHasFatalTamperText(root: AccessibilityNodeInfo): Boolean =
    TAMPER_ACCESSIBILITY_TRIGGERS.any { needle -> tamperRootHasText(root, needle) } ||
      TAMPER_DEVICE_ADMIN_TRIGGERS.any { needle -> tamperRootHasText(root, needle) } ||
      tamperRootContainsAnyExact(root, TAMPER_CONFIRM_TEXT)

  /** Same test on an already-collected window text (lowercased). */
  private fun tamperTextIsFatal(text: String): Boolean =
    TAMPER_ACCESSIBILITY_TRIGGERS.any { text.contains(it) } ||
      TAMPER_DEVICE_ADMIN_TRIGGERS.any { text.contains(it) } ||
      TAMPER_CONFIRM_TEXT.any { text.contains(it) }

  /** True while a Settings package is really in front of the user. */
  fun settingsInFront(): Boolean {
    // Use the real front window first: during a Settings launch animation rootInActiveWindow
    // can still report com.miui.home, which used to kill tamperPoll mid-transition.
    if (foregroundPackage()?.let { isSettingsOrDialogPackage(it) } == true) return true
    // Either Android hides the active root during a transition, or Habit's own BlockOverlay
    // is the active window over Settings; any Settings window still on screen keeps the watch
    // armed instead of dropping it.
    return settingsRoots(null).isNotEmpty()
  }

  /** Decisive strings found directly for a root; avoids walking the whole tree first. */
  private fun tamperRootHasText(root: AccessibilityNodeInfo, needle: String): Boolean {
    val hits = try {
      root.findAccessibilityNodeInfosByText(needle)
    } catch (error: Throwable) {
      null
    }
    return !hits.isNullOrEmpty()
  }

  /**
   * Literal string test on the nodes' own text, for wording where punctuation matters.
   *
   * `findAccessibilityNodeInfosByText` silently drops punctuation from the needle, so
   * `"force stop?"` matched the plain `Force stop` button of Habit's own App info page (and
   * `"clear cache?"` its `Clear cache` row). That made a page which must stay open look like
   * a confirmation dialog and fired the full-screen shield, which is also why the guard bar
   * appeared late: the fatal check won before the bar could be shown. Reading `text` /
   * `contentDescription` literally keeps the question mark meaningful, so the dialog is
   * recognised only when it is really on screen.
   *
   * ONE walk answers every needle. Asking per needle meant 22 full recursive walks over
   * Binder IPC on each poll, which is what made the shield land ~1.5 s late (and several
   * seconds late while MIUI's screen recorder kept republishing events): now the fast path
   * costs a single ~60-call pass instead of ~1 300 calls.
   */
  private fun tamperRootContainsAnyExact(
    root: AccessibilityNodeInfo,
    needles: Collection<String>
  ): Boolean {
    val wanted = ArrayList<String>(needles.size)
    for (needle in needles) {
      if (needle.isNotEmpty()) wanted.add(needle.lowercase())
    }
    if (wanted.isEmpty()) return false
    return tamperRootExactIn(root, wanted, 0, intArrayOf(TAMPER_EXACT_NODE_BUDGET))
  }

  private fun tamperRootExactIn(
    node: AccessibilityNodeInfo?,
    wanted: List<String>,
    depth: Int,
    budget: IntArray
  ): Boolean {
    if (node == null || budget[0] <= 0 || depth > TAMPER_MAX_DEPTH) return false
    budget[0] -= 1
    val label = try {
      val text = node.text?.toString()
      val description = node.contentDescription?.toString()
      when {
        !text.isNullOrEmpty() && !description.isNullOrEmpty() -> "$text $description"
        !text.isNullOrEmpty() -> text
        else -> description ?: ""
      }
    } catch (error: Throwable) {
      ""
    }
    if (label.isNotEmpty()) {
      val lower = label.lowercase()
      for (needle in wanted) {
        if (lower.contains(needle)) return true
      }
    }
    val childCount = try {
      node.childCount
    } catch (error: Throwable) {
      0
    }
    for (index in 0 until childCount) {
      val child = try {
        node.getChild(index)
      } catch (error: Throwable) {
        null
      }
      if (tamperRootExactIn(child, wanted, depth + 1, budget)) return true
    }
    return false
  }

  /**
   * Tiny fast-path scan of the roots: a handful of direct node lookups instead of the deep
   * walk. Fatal accessibility strings always apply; under Strict / Aggressive lock, Habit's
   * own App info / Storage page (Habit + Force stop / Clear data) is fatal on the spot; the
   * confirmation / device-admin dialog strings apply while Habit's App info context is fresh.
   */
  private fun tamperFastPathHit(
    roots: List<AccessibilityNodeInfo>,
    ownPackage: String,
    habitContext: Boolean,
    now: Long,
    clicked: Boolean,
    clickedLabel: String
  ): Boolean {
    val strictLock = strictLockActive()
    val confirm = arrayOf(
      "Force stop?",
      "If you force stop",
      "Clear all data?",
      "Uninstall this app",
      "Deactivate this device admin"
    )
    var activeHabitContext = habitContext
    for (root in roots) {
      if (
        clicked && clickedLabel.contains("habit") &&
          (tamperRootHasText(root, "Downloaded apps") ||
            tamperRootHasText(root, "Downloaded services") ||
            tamperRootHasText(root, "Accessibility"))
      ) return true
      if (
        tamperRootHasText(root, "Turn off Habit") ||
          tamperRootHasText(root, "Use Habit")
      ) return true
      val mentionsHabit =
        tamperRootHasText(root, "Habit") || tamperRootHasText(root, ownPackage)
      if (mentionsHabit) {
        activeHabitContext = true
        isHabitAppInfoContext = true
        habitAppInfoContextAt = now
      }
      // Choice A: Habit's own App info / Storage page is no longer a kick-out. It stays open
      // with its bottom destructive strip covered by the opaque guard bar, as long as no
      // fatal dialog / accessibility / device-admin string is on the same window.
      if (
        strictLock && mentionsHabit && !rootHasFatalTamperText(root) &&
          (tamperRootHasText(root, "Force stop") ||
            tamperRootHasText(root, "Clear data") ||
            tamperRootHasText(root, "App info") ||
            tamperRootHasText(root, "Storage"))
      ) {
        showAppInfoGuardBar(listOf(root))
      }
      if (!activeHabitContext) continue
      // Confirmation wording is matched literally: the fuzzy list search ignores the "?"
      // in "Force stop?" and would treat Habit's own Force stop button as its dialog. All
      // needles are answered by one walk, so this stays a handful of IPC calls.
      if (tamperRootContainsAnyExact(root, confirm)) return true
    }
    return false
  }

  /**
   * True for every package the shield reads: the four known Settings / security / installer
   * packages plus vendor builds that ship them under a different name (the `*.settings`
   * variants and the security-centre / installer families are all covered).
   */
  private fun isSettingsPackage(pkg: String): Boolean =
    pkg in SETTINGS_PACKAGES ||
      pkg.contains(".settings") ||
      pkg.contains("securitycenter") ||
      pkg.contains("packageinstaller")

  /**
   * Settings packages plus the "android" system window while Habit's App info context is
   * fresh: MIUI sometimes attributes its "Force stop?" confirmation dialog to "android",
   * so that dialog must be scanned too, but only inside Habit's own context.
   */
  private fun isSettingsOrDialogPackage(pkg: String): Boolean =
    isSettingsPackage(pkg) || (pkg == "android" && habitContextActive())

  /** Roots of every window that belongs to a settings, security or installer package. */
  private fun settingsRoots(activeRoot: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
    val roots = ArrayList<AccessibilityNodeInfo>()
    try {
      windows?.forEach { window ->
        val root = try {
          window.root
        } catch (error: Throwable) {
          null
        } ?: return@forEach
        val pkg = try {
          root.packageName?.toString()
        } catch (error: Throwable) {
          null
        }
        if (pkg == null || !isSettingsOrDialogPackage(pkg)) return@forEach
        if (roots.none { it == root }) roots.add(root)
      }
    } catch (error: Throwable) {
      Log.w(TAG, "tamper window list unavailable: ${error.message}")
    }
    // The active root is not guaranteed to be in the list while a window is animating.
    if (activeRoot != null) {
      val pkg = try {
        activeRoot.packageName?.toString()
      } catch (error: Throwable) {
        null
      }
      if (pkg != null && isSettingsOrDialogPackage(pkg) && roots.none { it == activeRoot }) {
        roots.add(activeRoot)
      }
    }
    return roots
  }

  /** Lowercased text of one Settings window, including the event's own text. */
  private fun tamperWindowText(root: AccessibilityNodeInfo, event: AccessibilityEvent?): String {
    val builder = StringBuilder()
    try {
      val title = root.window?.title
      if (!title.isNullOrEmpty()) builder.append(title).append(' ')
    } catch (error: Throwable) {
      // window info can disappear mid-traversal
    }
    event?.text?.forEach { value -> if (!value.isNullOrEmpty()) builder.append(value).append(' ') }
    collectTamperText(root, builder, 0, intArrayOf(TAMPER_NODE_BUDGET))
    return builder.toString().lowercase()
  }

  /**
   * Deep walk of a Settings window: every node, both text and contentDescription. The budget
   * is a runaway guard (2 500 nodes, depth 60), not a page-sized cap, so a long list of
   * installed apps can never hide Habit's own row.
   */
  private fun collectTamperText(
    node: AccessibilityNodeInfo?,
    builder: StringBuilder,
    depth: Int,
    budget: IntArray
  ) {
    if (node == null || budget[0] <= 0 || depth > TAMPER_MAX_DEPTH) return
    if (builder.length > TAMPER_MAX_TEXT) return
    budget[0] -= 1
    appendNodeText(node, builder)
    val childCount = try {
      node.childCount
    } catch (error: Throwable) {
      0
    }
    for (index in 0 until childCount) {
      val child = try {
        node.getChild(index)
      } catch (error: Throwable) {
        null
      }
      collectTamperText(child, builder, depth + 1, budget)
    }
  }

  /**
   * Label of the item the user just tapped, read together with its children and its closest
   * parents: a tap on the switch inside the "Habit" row still resolves to that row.
   */
  private fun tamperClickedText(event: AccessibilityEvent): String {
    val builder = StringBuilder()
    event.text?.forEach { value -> if (!value.isNullOrEmpty()) builder.append(value).append(' ') }
    try {
      var node: AccessibilityNodeInfo? = event.source
      var level = 0
      while (node != null && level <= TAMPER_CLICK_LEVELS) {
        appendNodeText(node, builder)
        // The tapped control is often the title or the switch inside the row, so the row and
        // its direct children are read too. Ancestors above that contribute only their own
        // label: reading a list container's children would pull in every row and make a tap
        // on an unrelated app look like a tap on Habit.
        if (level <= 1) {
          val childCount = try {
            node.childCount
          } catch (error: Throwable) {
            0
          }
          for (index in 0 until childCount) {
            val child = try {
              node.getChild(index)
            } catch (error: Throwable) {
              null
            }
            if (child != null) appendNodeText(child, builder)
          }
        }
        node = try {
          node.parent
        } catch (error: Throwable) {
          null
        }
        level += 1
      }
    } catch (error: Throwable) {
      // the node can be gone by the time the event is delivered
    }
    return builder.toString().lowercase().trim()
  }

  private fun appendNodeText(node: AccessibilityNodeInfo, builder: StringBuilder) {
    try {
      node.text?.let { if (it.isNotEmpty()) builder.append(it).append(' ') }
      node.contentDescription?.let { if (it.isNotEmpty()) builder.append(it).append(' ') }
    } catch (error: Throwable) {
      // ignore stale nodes
    }
  }

  /**
   * True when the visible Settings window would let the user end protection. Split out so
   * every rule is readable in one place; [HabitGuard.tamperShieldActive] already decided
   * whether the shield applies at all.
   */
  private fun tamperWindowIsFatal(
    text: String,
    clickedLabel: String,
    clicked: Boolean,
    habitContext: Boolean
  ): Boolean {
    // Screen A — Habit's own accessibility toggle and its "Turn off Habit?" dialog. Never
    // allowed: this is what switches the whole service off.
    if (TAMPER_ACCESSIBILITY_TRIGGERS.any { text.contains(it) }) return true

    // A tap on the Habit row of the accessibility list, caught before the detail page has
    // rendered, so the tap itself can never complete.
    if (
      clicked &&
      clickedLabel.contains("habit") &&
      TAMPER_ACCESSIBILITY_LISTS.any { text.contains(it) }
    ) {
      return true
    }

    if (!habitContext) return false

    // Habit's own App info / Storage page is deliberately NOT fatal: under Strict /
    // Aggressive it stays open with only its bottom destructive strip covered by
    // AppInfoGuardBar, so a destructive tap under the bar is impossible while App
    // permissions, Notifications and the ⋮ menu remain usable. Its confirmation dialogs,
    // the accessibility toggle and device admin deactivation stay fatal below.

    // Screen C — Habit's device-admin deactivation page. Blocked on entry, exactly like the
    // accessibility toggle: lowering the mode needs Habit's own unlock flow first.
    if (TAMPER_DEVICE_ADMIN_TRIGGERS.any { text.contains(it) }) return true

    // A destructive confirmation dialog / bottom sheet is fatal on sight, even during the
    // short battery / autostart grace window.
    if (TAMPER_CONFIRM_TEXT.any { text.contains(it) }) return true

    // Habit's plain App info / Storage page is allowed. The buttons being visible is not
    // tampering; a tap on one of them is intercepted at 0 ms by the click check above.
    if (clicked && TAMPER_DANGER_LABELS.any { clickedLabel.contains(it) }) return true

    return false
  }

  /** Package of the window in front right now, or null when Android hides it. */
  fun foregroundPackage(): String? = try {
    rootInActiveWindow?.packageName?.toString()
  } catch (error: Throwable) {
    null
  }

  /**
   * The app the user is really looking at, computed from the live window list every time.
   *
   * This is deliberately stateless: it never consults `browserFrontPackage()`, which a block
   * screen, the launcher or one dropped event can leave pointing at the wrong app (or null).
   * The focused window wins; when there is none to root — a FLAG_SECURE private window, the
   * notification shade, or Habit's own block screen on top — the topmost real app window is
   * taken instead, so the browser under a block screen is still identified correctly.
   */
  private fun frontAppPackage(): String? {
    val active = try {
      rootInActiveWindow
    } catch (error: Throwable) {
      null
    }
    val activePackage = try {
      active?.packageName?.toString()
    } catch (error: Throwable) {
      null
    }
    if (activePackage != null && activePackage != packageName && !isTransientOverlay(activePackage)) {
      return activePackage
    }
    return topWindowPackage()
  }

  /** Package of the highest real window in `service.windows`, read from its own root. */
  private fun topWindowPackage(): String? {
    val list = currentWindowList() ?: return null
    var best: String? = null
    var bestLayer = Int.MIN_VALUE
    for (window in list) {
      if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
      if (isTinyWindow(window)) continue
      // Always rooted: a cached window id can be reused by the system for another window.
      val root = try {
        window.root
      } catch (error: Throwable) {
        null
      } ?: continue
      val owner = try {
        root.packageName?.toString()
      } catch (error: Throwable) {
        null
      } ?: continue
      if (owner == packageName || isTransientOverlay(owner)) continue
      val layer = try {
        window.layer
      } catch (error: Throwable) {
        0
      }
      if (layer > bestLayer) {
        bestLayer = layer
        best = owner
      }
    }
    return best
  }

  /**
   * Collapses the launcher / recents long-press menu that would offer Habit's "App info"
   * or "Uninstall" shortcut. A tap on Habit's icon records the touch, the following long
   * press or popup action deflects immediately; a normal tap is never blocked and nothing
   * runs unless the tamper shield is active.
   */
  /**
   * Detects MIUI Recents / launcher popup menu already showing its "App info" row next to
   * Habit's card and collapses it before the user can tap it. Uses the verified ids from
   * the on-device diagnostic dump: `com.miui.home:id/menu_item_info` and the Habit tile
   * whose contentDescription starts with "Habit".
   */
  private fun deflectLauncherRecentsMenu(pkg: String): Boolean {
    if (!HabitGuard.tamperShieldActive(this)) return false
    val home = homePackage()
    val isLauncher = pkg == home || pkg.isEmpty() || pkg.contains("launcher", true)
    if (!isLauncher) return false
    val root = try {
      rootInActiveWindow
    } catch (_: Throwable) {
      null
    } ?: return false
    val rootPkg = try {
      root.packageName?.toString()
    } catch (_: Throwable) {
      null
    }
    if (rootPkg != home) return false
    val infoNodes = try {
      root.findAccessibilityNodeInfosByViewId("com.miui.home:id/menu_item_info")
    } catch (_: Throwable) {
      null
    }
    if (infoNodes.isNullOrEmpty()) return false
    val habitNodes = try {
      root.findAccessibilityNodeInfosByText("Habit")
    } catch (_: Throwable) {
      null
    }
    if (habitNodes.isNullOrEmpty()) return false
    val screenWidth = resources.displayMetrics.widthPixels.coerceAtLeast(1)
    for (info in infoNodes) {
      val infoVisible = try {
        info.isVisibleToUser
      } catch (_: Throwable) {
        false
      }
      if (!infoVisible) continue
      val infoBounds = try {
        Rect().also { info.getBoundsInScreen(it) }
      } catch (_: Throwable) {
        continue
      }
      for (habit in habitNodes) {
        val habitVisible = try {
          habit.isVisibleToUser
        } catch (_: Throwable) {
          false
        }
        if (!habitVisible) continue
        val desc = try {
          habit.contentDescription?.toString() ?: ""
        } catch (_: Throwable) {
          ""
        }
        if (!desc.trim().startsWith("Habit")) continue
        val habitBounds = try {
          Rect().also { habit.getBoundsInScreen(it) }
        } catch (_: Throwable) {
          continue
        }
        val overlapsVertically =
          habitBounds.top < infoBounds.bottom && habitBounds.bottom > infoBounds.top
        if (!overlapsVertically) continue
        val habitCenterX = (habitBounds.left + habitBounds.right) / 2
        val adjacent = if (habitCenterX < screenWidth / 2) {
          val gap = infoBounds.left - habitBounds.right
          gap in -80..250
        } else {
          val gap = habitBounds.left - infoBounds.right
          gap in -80..250
        }
        if (adjacent) {
          if (!isDeviceLocked() && !HabitGuard.isBlockScreenShowing()) {
            HabitGuard.deflectLauncherPopup()
          }
          return true
        }
      }
    }
    return false
  }

  private fun handleLauncherHabitLongPress(event: AccessibilityEvent, pkg: String): Boolean {
    if (pkg == packageName) {
      lastLauncherHabitTouchAt = 0L
      return false
    }
    if (!HabitGuard.tamperShieldActive(this)) return false
    val home = homePackage()
    val isLauncher = (home != null && pkg == home) || pkg.contains("launcher", true)
    if (!isLauncher) return false
    val now = SystemClock.elapsedRealtime()
    if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
      if (launcherEventMentionsHabit(event)) lastLauncherHabitTouchAt = now
      return false
    }
    if (event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) {
      if (
        launcherEventMentionsHabit(event) ||
          (lastLauncherHabitTouchAt != 0L && now - lastLauncherHabitTouchAt < 3_000L)
      ) {
        if (!isDeviceLocked() && !HabitGuard.isBlockScreenShowing()) {
          HabitGuard.deflectLauncherPopup()
        }
        return true
      }
    }
    if (
      lastLauncherHabitTouchAt != 0L &&
        now - lastLauncherHabitTouchAt < 5_000L &&
        launcherPopupTargetsAppInfo(event)
    ) {
      if (!isDeviceLocked() && !HabitGuard.isBlockScreenShowing()) {
        HabitGuard.deflectLauncherPopup()
      }
      return true
    }
    return false
  }

  private fun launcherEventMentionsHabit(event: AccessibilityEvent): Boolean =
    launcherEventMatches(event, arrayOf("habit"), descendDepth = 4, maxNodes = 25)

  private fun launcherPopupTargetsAppInfo(event: AccessibilityEvent): Boolean =
    launcherEventMatches(
      event,
      arrayOf("app info", "info", "uninstall", "delete", "remove"),
      descendDepth = 3,
      maxNodes = 25
    )

  /** Searches the event text/description and a small bounded walk around its source. */
  private fun launcherEventMatches(
    event: AccessibilityEvent,
    needles: Array<String>,
    descendDepth: Int,
    maxNodes: Int
  ): Boolean {
    val eventLabels = StringBuilder()
    try {
      event.text?.forEach { raw -> if (!raw.isNullOrEmpty()) eventLabels.append(' ').append(raw) }
    } catch (_: Throwable) {
      // A recycled event is simply skipped.
    }
    try {
      event.contentDescription?.let { eventLabels.append(' ').append(it) }
    } catch (_: Throwable) {
      // A sealed event has no contentDescription.
    }
    if (launcherLabelsMatch(eventLabels.toString(), needles)) return true
    val source = try {
      event.source
    } catch (_: Throwable) {
      null
    } ?: return false
    val budget = intArrayOf(maxNodes)
    if (launcherSubtreeMatches(source, needles, 0, descendDepth, budget)) return true
    var parent = try {
      source.parent
    } catch (_: Throwable) {
      null
    }
    var level = 0
    while (parent != null && level < 3) {
      if (launcherNodeMatches(parent, needles)) return true
      parent = try {
        parent.parent
      } catch (_: Throwable) {
        null
      }
      level++
    }
    return false
  }

  private fun launcherSubtreeMatches(
    node: AccessibilityNodeInfo,
    needles: Array<String>,
    depth: Int,
    maxDepth: Int,
    budget: IntArray
  ): Boolean {
    if (budget[0] <= 0 || depth > maxDepth) return false
    budget[0] -= 1
    if (launcherNodeMatches(node, needles)) return true
    val childCount = try {
      node.childCount
    } catch (_: Throwable) {
      0
    }
    for (index in 0 until childCount) {
      val child = try {
        node.getChild(index)
      } catch (_: Throwable) {
        null
      } ?: continue
      if (launcherSubtreeMatches(child, needles, depth + 1, maxDepth, budget)) return true
    }
    return false
  }

  private fun launcherNodeMatches(node: AccessibilityNodeInfo, needles: Array<String>): Boolean {
    val text = try {
      node.text?.toString()
    } catch (_: Throwable) {
      null
    }
    val desc = try {
      node.contentDescription?.toString()
    } catch (_: Throwable) {
      null
    }
    val labels = (text ?: "") + " " + (desc ?: "")
    return launcherLabelsMatch(labels, needles)
  }

  private fun launcherLabelsMatch(labels: String, needles: Array<String>): Boolean {
    if (labels.isEmpty()) return false
    for (needle in needles) {
      if (labels.contains(needle, ignoreCase = true)) return true
    }
    return false
  }

  private fun homePackage(): String? {
    cachedHomePackage?.let { return it }
    val resolved = try {
      val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
      packageManager
        .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo
        ?.packageName
    } catch (error: Throwable) {
      null
    }
    if (resolved != null) cachedHomePackage = resolved
    return resolved
  }

  override fun onUnbind(intent: Intent?): Boolean {
    stopTamperWatch()
    // The guard bar is a window owned by this service: it must never outlive the connection.
    hideAppInfoBar()
    stopPrivateProbes()
    stopMainBrowserLoop()
    stopUrlScanWorker()
    unregisterBrowserPackageReceiver()
    unregisterUserPresentReceiver()
    AiVisualScanner.stop()
    HabitGuard.detach()
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    stopTamperWatch()
    // A finished service owns no overlay: drop the App info guard bar with the rest.
    hideAppInfoBar()
    // The service instance is finished: end its scan thread instead of leaving one idle
    // HandlerThread behind per accessibility reconnect.
    tamperThread.quitSafely()
    stopPrivateProbes()
    stopMainBrowserLoop()
    stopUrlScanWorker()
    unregisterBrowserPackageReceiver()
    unregisterUserPresentReceiver()
    AiVisualScanner.release()
    HabitGuard.detach()
    super.onDestroy()
  }

  /** Ends the SF browser engine worker and its 300 ms loop. */
  private fun stopUrlScanWorker() {
    StayFocusedBrowserEngine.detach()
  }

  /**
   * One adult-URL pass, forced by the 1 s foreground ticker.
   *
   * The 300 ms loop already runs this on its own thread; this is only the independent
   * once-a-second safety net, and it is the exact same `Lnf` pass (no separate scanning
   * path, no latch).
   */
  fun pollBrowserGuard() {
    try {
      StayFocusedBrowserEngine.tick()
    } catch (error: Throwable) {
      Log.w(TAG, "Browser URL poll failed: ${error.message}")
    }
  }

  /**
   * URL bar view ids of every supported browser, verified on device.
   *
   * Chromium builds show the address in `:id/url_bar`, and in Custom Tabs, PWAs and search
   * widgets in `:id/origin` as well; Chrome's private badge is listed too, because a visible
   * one is its own private-tab signal. Firefox from v120 on renders a Jetpack Compose toolbar
   * (`:id/composable_toolbar` / `ADDRESSBAR_URL_BOX`) where the address lives only in
   * `contentDescription`, which [extractTextFromUrlNode] reads.
   *
   * A browser discovered through PackageManager gets the generic ids below, and
   * [urlBarTextsOf] still falls back to [genericUrlBarText] when none of them exist.
   */
  internal fun urlBarIds(pkg: String): List<String> = when (pkg) {
    "com.android.chrome" -> listOf(
      // The editable bar first, then the read-only origin: both are read, but the editable
      // one is the address the user is looking at.
      "com.android.chrome:id/url_bar",
      "com.android.chrome:id/url_bar_amphibian",
      "com.android.chrome:id/origin",
      "com.android.chrome:id/location_bar_incognito_badge"
    )
    "com.chrome.beta" -> listOf(
      "com.chrome.beta:id/url_bar",
      "com.chrome.beta:id/origin",
      "com.chrome.beta:id/url_bar_amphibian"
    )
    "com.chrome.dev" -> listOf(
      "com.chrome.dev:id/url_bar",
      "com.chrome.dev:id/origin",
      "com.chrome.dev:id/url_bar_amphibian"
    )
    "com.brave.browser" -> listOf(
      "com.brave.browser:id/url_bar",
      "com.brave.browser:id/origin",
      "com.brave.browser:id/url_bar_amphibian"
    )
    "com.microsoft.emmx" -> listOf(
      "com.microsoft.emmx:id/url_bar",
      "com.microsoft.emmx:id/origin",
      "com.microsoft.emmx:id/url_bar_amphibian"
    )
    "com.sec.android.app.sbrowser" -> listOf(
      "com.sec.android.app.sbrowser:id/location_bar_edit_text",
      "com.sec.android.app.sbrowser:id/url_bar"
    )
    "com.sec.android.app.sbrowser.lite" -> listOf(
      "com.sec.android.app.sbrowser.lite:id/location_bar_edit_text"
    )
    "org.mozilla.firefox" -> listOf(
      "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
      "org.mozilla.firefox:id/composable_toolbar",
      ADDRESSBAR_URL_BOX_ID,
      "org.mozilla.firefox:id/url_bar_title",
      "org.mozilla.firefox:id/url_bar"
    )
    "org.mozilla.firefox_beta" -> listOf(
      "org.mozilla.firefox_beta:id/mozac_browser_toolbar_url_view",
      "org.mozilla.firefox_beta:id/composable_toolbar",
      ADDRESSBAR_URL_BOX_ID,
      "org.mozilla.firefox_beta:id/url_bar_title",
      "org.mozilla.firefox_beta:id/url_bar"
    )
    "org.mozilla.fenix" -> listOf(
      "org.mozilla.fenix:id/mozac_browser_toolbar_url_view",
      "org.mozilla.fenix:id/composable_toolbar",
      ADDRESSBAR_URL_BOX_ID
    )
    "com.opera.browser" -> listOf(
      "com.opera.browser:id/url_field",
      "com.opera.browser:id/urlbar_edit_text"
    )
    "com.opera.mini.native" -> listOf("com.opera.mini.native:id/url_field")
    "com.opera.browser.beta" -> listOf("com.opera.browser.beta:id/url_field")
    "com.opera.touch" -> listOf("com.opera.touch:id/addressbarEdit")
    "com.yandex.browser" -> listOf("com.yandex.browser:id/bro_omnibar_address_title_text")
    "com.kiwibrowser.browser" -> listOf("com.kiwibrowser.browser:id/url_bar")
    "com.nationaledtech.spinbrowser" -> listOf(
      "com.nationaledtech.spinbrowser:id/mozac_browser_toolbar_url_view"
    )
    "com.hsv.freeadblockerbrowser" -> listOf("com.hsv.freeadblockerbrowser:id/url_bar")
    "com.mi.globalbrowser" -> listOf(
      "com.mi.globalbrowser:id/url",
      "com.mi.globalbrowser:id/url_bar"
    )
    "com.huawei.browser" -> listOf("com.huawei.browser:id/url_bar")
    "com.vivaldi.browser" -> listOf("com.vivaldi.browser:id/url_bar")
    "com.ecosia.android" -> listOf("com.ecosia.android:id/url_bar")
    "com.android.browser" -> listOf("com.android.browser:id/url")
    "org.adblockplus.browser" -> listOf("org.adblockplus.browser:id/url_bar")
    "com.duckduckgo.mobile.android" -> listOf(
      "com.duckduckgo.mobile.android:id/omnibarTextInput"
    )
    else -> GENERIC_URL_BAR_IDS.map { id -> "$pkg:$id" }
  }

  companion object {
    private const val TAG = "HabitA11y"
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private const val ROUTE_INTERVAL_MS = 1_000L
    private const val TELEGRAM_ANALYSIS_CACHE_MS = 400L
    /** Main-looper cadence of the browser guard, identical to Stay Focused's `Lnf` 300 ms. */
    private const val BROWSER_GUARD_INTERVAL_MS = 300L
    /** A watched window smaller than this is a thumbnail and is not routed to the scanner. */
    private const val MIN_WATCHED_WINDOW_PX = 80
    /** Browsers re-read their URL bar on this cadence so a site change stops scanning fast. */
    private const val BROWSER_ROUTE_INTERVAL_MS = 500L
    /** Runaway guards for the unknown-browser address-field walk (top bar only). */
    private const val GENERIC_URL_NODE_BUDGET = 200
    private const val GENERIC_URL_MAX_DEPTH = 25
    private const val GENERIC_URL_CHILD_LIMIT = 40
    /** Share of the window height that is browser chrome rather than page content. */
    private const val GENERIC_URL_TOP_RATIO = 0.25f
    /** Parents climbed from `event.source` before giving up on the bottom-up search. */
    private const val MAX_BOTTOM_UP_DEPTH = 60
    /** Firefox's Compose address node: four first children, then the second child. */
    private const val COMPOSE_TOOLBAR_DEPTH = 4
    /** Firefox's Compose address box, matched by name because it carries no resource id. */
    private const val ADDRESSBAR_URL_BOX_ID = "ADDRESSBAR_URL_BOX"
    private const val COMPOSABLE_TOOLBAR_ID = "composable_toolbar"
    /** Chrome's private-mode badge, matched as a suffix so vendor builds also match. */
    private const val INCOGNITO_BADGE_ID_SUFFIX = ":id/location_bar_incognito_badge"
    /** A Chromium URL bar may append status text after the address. */
    private const val URL_BAR_ID_SUFFIX = ":id/url_bar"
    /** `"example.com. Secure connection"` is split on this separator. */
    private val COMPOSE_URL_SEPARATOR = Regex("\\. ")
    /**
     * Resource ids a browser discovered through PackageManager is probed for. Vendors rename
     * their own ids between releases, so the generic top-bar walk stays the final fallback.
     */
    private val GENERIC_URL_BAR_IDS = listOf(
      "id/url_bar",
      "id/url",
      "id/url_field",
      "id/omnibarTextInput",
      "id/url_bar_title",
      "id/location_bar_edit_text",
      "id/addressbarEdit",
      "id/bro_omnibar_address_title_text"
    )
    /** A window shorter than this is a status strip / toolbar, never an app window. */
    private const val MIN_WINDOW_HEIGHT_DP = 60f
    /** A window covering less than 90% of the display height is a floating / split window. */
    private const val MULTI_WINDOW_HEIGHT_RATIO = 0.9f
    /** AccessibilityWindowInfo.TYPE_PICTURE_IN_PICTURE, kept as a literal for old APIs. */
    private const val WINDOW_TYPE_PICTURE_IN_PICTURE = 3
    /** Legacy mini-window close action used by vendor freeform windows. */
    private const val LEGACY_WINDOW_CLOSE_ACTION = 0x00040000
    /** Runaway guards for the floating-window close walk. */
    private const val WINDOW_CLOSE_NODE_BUDGET = 400
    private const val WINDOW_CLOSE_MAX_DEPTH = 30
    private const val WINDOW_CLOSE_CHILD_LIMIT = 40
    /** Close controls live in the top 25% header of a mini-window. */
    private const val WINDOW_CLOSE_HEADER_RATIO = 0.25f
    private val WINDOW_CLOSE_LABELS = arrayOf("close", "dismiss", "exit")
    /** Ancestors walked above a tapped node to tell page content from browser chrome. */
    private const val WEBVIEW_ANCESTOR_DEPTH = 30
    /** Runaway guards for the private-mode walk: browser chrome is small, pages are pruned. */
    private const val PRIVATE_WALK_LIMIT = 2_000
    private const val PRIVATE_WALK_DEPTH = 60
    private const val PRIVATE_CHILD_LIMIT = 200
    /** Whitespace collapsed by [normalizeLabel]. */
    private val WHITESPACE = Regex("\\s+")

    /** Stages of the FLAG_SECURE probe after a browser window change or a chrome tap. */
    private val PRIVATE_PROBE_STAGES_MS = longArrayOf(900L, 2_000L, 3_200L)
    /** Stages for a browser that is already in front (service connect / switch turned on). */
    private val PRIVATE_PROBE_CONNECT_STAGES_MS = longArrayOf(0L, 900L, 2_000L, 3_200L)
    /** Android refuses two takeScreenshot calls inside 1000 ms; queue instead of dropping. */
    private const val SCREENSHOT_MIN_GAP_MS = 1_150L
    /** Second look after a block, in case Back + Home did not leave the private tab. */
    private const val FOLLOW_UP_PROBE_MS = 1_200L
    /**
     * How long one staged burst lasts (last stage 3 200 ms + slack). A browser that keeps
     * emitting events keeps the burst it already has instead of postponing it forever.
     */
    private const val PROBE_BURST_MS = 3_600L
    /** Delay before proving the screenshot capability once the service connects. */
    private const val SERVICE_CONNECT_PROOF_MS = 800L
    /** How often a refused capability proof is retried, so it never costs a frame per event. */
    private const val PROOF_RETRY_MS = 5_000L
    /** Cap on those retries per service session (about 2.5 minutes of slow retries). */
    private const val MAX_PROOF_ATTEMPTS = 30
    /**
     * HyperOS / MIUI report the FLAG_SECURE refusal as error 2, which is also the code for a
     * missing screenshot capability; it is trusted only after a successful capture in the
     * same service session (see [screenshotAccessWorks]).
     */
    private const val SCREENSHOT_SECURE_WINDOW_VENDOR = 2
    /** Grid of pixels sampled per axis to call a captured frame all-black. */
    private const val BLACK_FRAME_SAMPLES = 40
    /** A channel above this is paint, not the black of a secure window. */
    private const val BLACK_FRAME_MAX_CHANNEL = 2
    /** Status-bar / navigation-bar share skipped by [secureFrameIsBlack]. */
    private const val BLACK_FRAME_TOP_RATIO = 0.12f
    private const val BLACK_FRAME_BOTTOM_RATIO = 0.08f

    /**
     * Overlay packages that are never treated as a different foreground app: the system UI
     * (notification shade, volume panel), the common soft keyboards, the permission
     * controllers and — the one that mattered on device — MIUI's screen recorder.
     *
     * The screen recorder paints a floating timer that republishes itself every second
     * (`00:01`, `00:02`, …) with `packageName = com.miui.screenrecorder`. Treating that as a
     * real app switch is exactly what killed blocking: the browser latch was cleared, the
     * front browser disappeared and every later scan was skipped. An overlay belongs to the
     * app underneath it and must never replace it.
     */
    private val TRANSIENT_OVERLAY_PACKAGES = setOf(
      // Framework popup menus and toasts report `android`; they belong to the app below.
      "android",
      "com.android.systemui",
      "com.google.android.inputmethod.latin",
      "com.android.inputmethod.latin",
      "com.google.android.inputmethod",
      "com.samsung.android.honeyboard",
      "com.miui.inputmethod",
      "com.baidu.input",
      "com.sohu.inputmethod.sogou",
      "com.iflytek.inputmethod",
      // MIUI / HyperOS screen recorder and its floating timer overlay.
      "com.miui.screenrecorder",
      // Permission dialogs: they cover the app and belong to it, not to a new app.
      "com.google.android.permissioncontroller",
      "com.android.permissioncontroller",
      // Play services overlays (sign-in prompts, updates) and MIUI security popups.
      "com.google.android.gms",
      "com.lbe.security.miui",
      // MIUI's Settings host also renders package dialogs; [isTransientOverlay] keeps it a
      // real foreground app, because it hosts the accessibility switch the shield guards.
      "com.miui.securitycenter",
      // Habit itself, under any application id it has shipped with.
      "com.habit.guardian"
    )

    /**
     * Browsers that have no normal mode at all: Firefox Focus and Tor Browser render every
     * screen privately, so entering them is enough.
     */
    private val ALWAYS_PRIVATE_BROWSERS = setOf(
      "org.mozilla.focus",
      "org.torproject.torbrowser"
    )

    /**
     * Layer 2 vocabulary: the exact sentences the on-device dump proved a private tab
     * renders. The bare words "incognito" and "private" are deliberately absent, so Chrome's
     * home shortcut chip and its menu row can never block a normal session.
     */
    private val PRIVATE_STATE_LABELS = setOf(
      "you've gone incognito",
      "leave no trace on your device",
      "this is a private tab",
      // Chromium's / Brave's tab-switcher rows, which exist only while private tabs are open.
      "close all private tabs",
      "close all incognito tabs"
    )

    /**
     * Layer 2: the browser-menu rows that *open* private mode. They are matched only on a tap
     * (see [isPrivateTabEntryTap]), never while a menu is merely visible, so a normal session
     * that opens the ⋮ menu is untouched.
     */
    private val PRIVATE_ENTRY_LABELS = setOf(
      "new private tab",
      "new incognito tab",
      "new secret tab",
      "new inprivate tab",
      "new private window",
      "new incognito window"
    )

    /** Ancestors read above a tapped node to find the menu row it belongs to. */
    private const val PRIVATE_CLICK_LEVELS = 2

    /**
     * Native private-mode views, verified on-device with Chrome and Brave. They exist only
     * inside a private tab, so no normal page or home screen can ever match them.
     */
    private val PRIVATE_VIEW_IDS = setOf(
      "new_tab_incognito_icon",
      "new_tab_incognito_container",
      "incognito_ntp_content",
      "incognito_badge",
      "location_bar_incognito_badge",
      "secret_mode_badge"
    )

    /**
     * The continuous Settings poll: 20 scans per second while Settings is in front. It ran
     * at 25 ms (40/s) on the main thread, which choked touch dispatch; on the tamper thread
     * 50 ms is both cheap and still far faster than any real page change.
     */
    private const val TAMPER_POLL_MS = 50L
    /** Re-checks after every Settings event; HyperOS animates a fragment for ~250 ms. */
    private val TAMPER_FOLLOW_UP_MS = longArrayOf(10L, 25L, 50L, 90L, 150L)
    /**
     * How long Habit's App info context survives a scan where no open window repeats the
     * app name (a confirmation dialog covering the page), before another app's settings get
     * their own context back.
     */
    private const val HABIT_CONTEXT_TTL_MS = 15_000L
    /** Runaway guard for the deep Settings walk: every node, not a page-sized budget. */
    private const val TAMPER_NODE_BUDGET = 2_500
    /**
     * Runaway guard for the literal-wording walk. Smaller than the deep walk because it runs
     * on the fast path: a dialog is a handful of nodes, so 800 is already generous.
     */
    private const val TAMPER_EXACT_NODE_BUDGET = 800
    /** Minimum gap between deep walks while the 35 ms poll runs (events always walk). */
    private const val TAMPER_DEEP_WALK_INTERVAL_MS = 250L
    /** The first 150 ms of Settings entry stay on the <3 ms fast path unless clicked. */
    private const val SETTINGS_ENTRY_FAST_MS = 150L
    private const val TAMPER_MAX_DEPTH = 60
    private const val TAMPER_MAX_TEXT = 60_000
    /** Levels above the tapped control that are read as its row. */
    private const val TAMPER_CLICK_LEVELS = 3

    /**
     * The known Settings / vendor-security / installer packages. [isSettingsPackage] also
     * accepts the vendor variants (`*.settings`, security-centre and installer families).
     */
    private val SETTINGS_PACKAGES = setOf(
      "com.android.settings",
      "com.miui.securitycenter",
      "com.google.android.packageinstaller",
      "com.miui.packageinstaller"
    )

    /** Screen A: any of these means the accessibility detail or its dialog is open. */
    private val TAMPER_ACCESSIBILITY_TRIGGERS = listOf(
      "use habit",
      "habit shortcut",
      "turn off habit",
      "habit blocks adult websites"
    )

    /** Screen A: the lists a tap on the "Habit" item can come from. */
    private val TAMPER_ACCESSIBILITY_LISTS = listOf(
      "accessibility",
      "downloaded apps",
      "downloaded services"
    )

    /** Labels of the bottom action bar [AppInfoGuardBar] covers on Habit's App info page. */
    private val APP_INFO_BAR_LABELS = arrayOf("Force stop", "Clear data", "Uninstall")
    /** Re-measure the guarded strip at most this often (rotation is the only real change). */
    private const val APP_INFO_BAR_REFRESH_MS = 200L

    /** Screen B: controls that end protection when the user taps them on Habit's page. */
    private val TAMPER_DANGER_LABELS = listOf(
      "force stop",
      "uninstall",
      "delete",
      "clear data",
      "clear all data",
      "clear cache",
      "manage space",
      "reset",
      "deactivate",
      "remove admin"
    )

    /**
     * Screen C: Habit's device-admin deactivation page. Matched on entry, without a tap.
     */
    private val TAMPER_DEVICE_ADMIN_TRIGGERS = listOf(
      "deactivate this device admin",
      "remove this device admin",
      "deactivate & uninstall",
      "remove admin"
    )

    /**
     * Screen B: destructive confirmation dialogs and bottom sheets. These are dialog
     * wording, never the plain App info buttons, so "clear all data" is only matched with
     * a question mark (HyperOS itself labels a button "Clear all data").
     */
    private val TAMPER_CONFIRM_TEXT = listOf(
      "force stop?",
      "force stop an app",
      "if you force stop",
      "misbehave",
      "clear app data",
      "clear all data?",
      "all of this app's data",
      "all this app's data",
      "delete all data",
      "deleted permanently",
      "clear cache?",
      "uninstall this app",
      "do you want to uninstall",
      "uninstall habit",
      "remove app",
      "deactivate this device admin"
    )

    /**
     * Installed apps that answer an http VIEW intent without being a browser. They register
     * the filter for deep links, checkout flows or an in-app player, and treating them as
     * browsers would let the URL filter read their toolbar and close an ordinary app.
     */
    private val NON_BROWSER_HTTP_EXCLUDES = setOf(
      "com.cronometer.android.gold",
      "com.avast.android.mobilesecurity",
      "com.taobao.taobao",
      "com.cdt.civilsdaily",
      "com.eset.ems2.gp",
      "com.eureka.android",
      "com.mxtech.videoplayer.ad",
      "com.coinbase.android",
      "de.dhl.paket",
      "team.opay.pay",
      "com.buyhatke.assistant",
      "com.infinum.erste"
    )

    val BROWSER_PACKAGES: Set<String> = setOf(
      "com.android.chrome",
      "com.chrome.beta",
      "com.chrome.dev",
      "com.brave.browser",
      "com.microsoft.emmx",
      "com.sec.android.app.sbrowser",
      "com.sec.android.app.sbrowser.lite",
      "org.mozilla.firefox",
      "org.mozilla.firefox_beta",
      "org.mozilla.fenix",
      "com.opera.browser",
      "com.opera.browser.beta",
      "com.opera.mini.native",
      "com.opera.touch",
      "com.duckduckgo.mobile.android",
      "com.yandex.browser",
      "com.mi.globalbrowser",
      "com.android.browser",
      "com.vivaldi.browser",
      "com.kiwibrowser.browser",
      "com.nationaledtech.spinbrowser",
      "com.hsv.freeadblockerbrowser",
      "com.huawei.browser",
      "com.ecosia.android",
      "org.adblockplus.browser",
      "com.uc.browser.en",
      "com.UCMobile.intl",
      "com.opera.gx",
      "org.mozilla.focus",
      "org.torproject.torbrowser"
    )

    fun isEnabled(context: Context): Boolean {
      val component = ComponentName(context, HabitAccessibilityService::class.java)
      val enabledFlag = try {
        Settings.Secure.getInt(
          context.contentResolver,
          Settings.Secure.ACCESSIBILITY_ENABLED,
          0
        )
      } catch (error: Throwable) {
        0
      }
      if (enabledFlag != 1) return false

      val services = try {
        Settings.Secure.getString(
          context.contentResolver,
          Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
      } catch (error: Throwable) {
        null
      } ?: return false

      val shortName = component.flattenToShortString()
      val fullName = component.flattenToString()
      return services.split(':').any { entry ->
        entry.equals(shortName, ignoreCase = true) || entry.equals(fullName, ignoreCase = true)
      }
    }
  }
}
