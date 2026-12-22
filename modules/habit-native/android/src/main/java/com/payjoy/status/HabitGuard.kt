package com.payjoy.status

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Browser
import android.util.Log

/**
 * Owns the block flow: count the attempt, send the user Back, show the block screen,
 * and fall back to Home if the same page is still open a moment later.
 */
object HabitGuard {
  private const val TAG = "HabitGuard"
  private const val HOME_FALLBACK_DELAY_MS = 1_200L
  /**
   * Staggered escape steps for a tamper block. Screen lock at 0 ms kills touch input before
   * a rapid Force Stop confirmation tap can land; then Back at 20 ms closes "Turn off
   * Habit?" / "Force stop?" dialogs, Home at 55 ms backgrounds Settings, and the trailing
   * Back/Home at 110/150 ms closes anything that reappears.
   */
  private val TAMPER_ESCAPE_STEPS: List<Pair<Long, Int>> = listOf(
    0L to AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN,
    20L to AccessibilityService.GLOBAL_ACTION_BACK,
    55L to AccessibilityService.GLOBAL_ACTION_HOME,
    110L to AccessibilityService.GLOBAL_ACTION_BACK,
    150L to AccessibilityService.GLOBAL_ACTION_HOME
  )
  /** Short guard so the 100 ms poll cannot stack kick-outs, never a reason to miss one. */
  private const val TAMPER_KICK_COOLDOWN_MS = 80L
  /** At most one screen lock per 10 s: an unlocked device must never loop-lock. */
  private const val LOCK_SCREEN_COOLDOWN_MS = 10_000L
  /**
   * Once a tamper attempt has been seen, Android Settings and Habit's App info stay locked
   * out for 15 minutes. Measured on the monotonic clock ([SystemClock.elapsedRealtime]), so
   * changing the phone's date, time or time zone can neither shorten nor extend it.
   */
  private const val TAMPER_LOCKOUT_MS = 15L * 60L * 1_000L
  /**
   * Grace after leaving a tamper shield so "← Go back" cannot re-trigger while Home
   * animates. HyperOS keeps Habit's App info / Settings page on screen through its own exit
   * animation (~1 s), so a shorter 450 ms window let [onTamperDetected]'s 15-minute lockout
   * re-open the shield on the very next tap — the real-device "← Go back" needed 5–15 taps
   * (124→125, 126→127, 127→128, 129→130). 2 s outlasts that animation with margin, so a
   * slow HyperOS exit can never re-trigger the 15-minute lockout and reopen the shield.
   */
  private const val TAMPER_DISMISS_GRACE_MS = 2_000L
  /** One extra Home at 80 ms when Settings is still on screen after a tamper exit. */
  private const val TAMPER_EXIT_HOME_FALLBACK_MS = 80L
  private const val TAMPER_ATTEMPT_KEY = "tamper:shield"
  /**
   * The page a blocked browser tab is overwritten with.
   *
   * It used to carry `?sfb=blk`, and six redirects in a row made Google answer with its
   * "unusual traffic" reCAPTCHA page (seen at 00:07 of the real-device recording): the
   * block then left the user on a CAPTCHA instead of a clean page. The bare home page has
   * the host `google.com`, which is never in [AdultFilter], so the redirect is still a safe
   * page while Google sees nothing unusual.
   */
  private const val SAFE_REDIRECT_URL = "https://www.google.com"
  /**
   * Retry delay for a block screen the window manager refused once.
   */
  private const val OVERLAY_RETRY_MS = 200L
  /**
   * The only browser-block guard: two ticks of the same redirect (an event and the 300 ms
   * pass, or a tick that lands while the intent is still travelling) launch one intent.
   * Anything 0.4 s or more after the last block blocks again, every single time.
   */
  private const val BROWSER_BLOCK_GUARD_MS = 350L
  /** One incognito kick-out per 1.5 s: the browser's own events repeat many times. */
  private const val INCOGNITO_COOLDOWN_MS = 1_500L
  private const val INCOGNITO_ATTEMPT_KEY = "incognito:tab"
  /** Time the overlay stays attached after Home fires, so the browser never flashes. */
  private const val DISMISS_HIDE_DELAY_MS = 60L
  /** Closing animations after leaving the block screen must not reopen it. */
  private const val POST_DISMISS_GRACE_MS = 600L
  /** One AI block per 400 ms: guards stacked triggers, never suppresses a later attempt. */
  private const val AI_BLOCK_GUARD_MS = 400L
  /** Follow-up floating-window close checks after a Home transition starts. */
  private val FLOATING_WINDOW_RECHECK_MS = longArrayOf(250L, 550L)

  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile private var service: HabitAccessibilityService? = null
  @Volatile private var overlay: BlockOverlay? = null
  @Volatile private var lastTamperAt = 0L
  /** Monotonic deadline of the Settings lockout, armed by the very first tamper attempt. */
  @Volatile private var tamperLockoutUntilElapsed = 0L
  @Volatile private var lastLockScreenAt = 0L
  @Volatile private var postTamperGraceUntil = 0L
  /** True while the current block overlay belongs to the tamper shield. */
  @Volatile private var activeOverlayIsTamper = false
  @Volatile private var lastIncognitoAt = 0L
  @Volatile private var lastBrowserBlockAt = 0L
  @Volatile private var lastAiBlockAt = 0L
  @Volatile private var dismissing = false
  /**
   * Bumped by every tamper kick and by every dismiss: a delayed escape step from an older
   * kick sees a stale generation and becomes a no-op, so it can never fire after the user
   * already left Settings or after a newer shield took over.
   */
  @Volatile private var tamperGeneration = 0
  @Volatile private var postDismissGraceUntil = 0L
  /** Package of the app that was just blocked by the AI scanner, for window cleanup. */
  @Volatile private var blockedPackageHint: String? = null

  private val hideAfterDismiss = Runnable {
    hideOverlay()
    dismissing = false
  }

  fun attach(service: HabitAccessibilityService) {
    this.service = service
  }

  fun detach() {
    AiVisualScanner.stop()
    hideOverlay()
    // The next service instance must build a fresh overlay: a window added through a
    // destroyed accessibility connection can never be shown again.
    overlay = null
    service = null
    blockedPackageHint = null
  }

  /**
   * True while a block screen is up or its Home transition / post-dismiss grace is running.
   * The AI router uses this so a leftover HyperOS floating mini-window of the blocked app
   * can never re-arm the scanner on the Home screen.
   */
  fun isBlockFlowActive(): Boolean {
    if (dismissing) return true
    if (SystemClock.elapsedRealtime() < postDismissGraceUntil) return true
    return try {
      overlay?.isShowing() == true
    } catch (error: Throwable) {
      false
    }
  }

  /**
   * Entry point for the browser URL filter — Stay Focused's `Lnf` block path.
   *
   * [host] is the address the browser actually navigated to, read from the URL bar. Page
   * text, window titles and search queries never reach this point, so looking an adult term
   * up on a search engine is allowed and only opening an adult domain blocks.
   *
   * There is no 5-second (or any multi-second) suppressor and no "already blocking" check:
   * the engine blocks on every matching pass, which is exactly why the 2nd, 3rd and 10th
   * attempt — a new tab, a tab switched back to, a page reopened a second later — are kicked
   * out again. The only guard is [BROWSER_BLOCK_GUARD_MS], so two ticks belonging to the
   * same redirect cannot stack intents or redraw the screen twice. The daily *counter* is
   * deduped separately, so one visit adds one attempt.
   */
  fun onBlockedHost(context: Context, host: String, browserPackage: String? = null) {
    if (!HabitStore.state(context).protectionEnabled) return
    if (!AdultFilter.isAdultHost(host)) return

    // 1000 ms post-dismiss grace: browser closing animations must not reopen the screen.
    val now = SystemClock.elapsedRealtime()
    if (now < postDismissGraceUntil) return

    // 350 ms intent-launch guard: never a reason to miss a later attempt.
    if (now - lastBrowserBlockAt < BROWSER_BLOCK_GUARD_MS) return
    lastBrowserBlockAt = now

    val counted = HabitStore.registerAttempt(context, host)
    val total = counted ?: HabitStore.attemptsToday(context)

    showBlockScreen(host, total, BlockSource.BROWSER, browserPackage)
  }

  /**
   * Overwrites the blocked tab in place.
   *
   * `setPackage` + `Browser.EXTRA_APPLICATION_ID` + `FLAG_ACTIVITY_NEW_TASK` is Stay
   * Focused's exact intent (`AppLaunchTrackerService->e`, `0018..001c`): the extras make
   * Chromium-based browsers replace the current tab instead of opening another one, which
   * is what left the adult page loaded behind a new tab before. `create_new_tab = false` is
   * the extra Chromium honours for that replacement, so the blocked history entry is gone
   * too instead of sitting one Back away.
   */
  private fun redirectBrowserTab(
    currentService: HabitAccessibilityService,
    browserPackage: String
  ): Boolean {
    return try {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SAFE_REDIRECT_URL)).apply {
        setPackage(browserPackage)
        putExtra(Browser.EXTRA_APPLICATION_ID, browserPackage)
        putExtra("create_new_tab", false)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      // Start directly from the bound AccessibilityService instance (never the application
      // context): Android grants accessibility services the background activity start
      // exemption, so the tab redirect also lands while Habit has no visible window (past
      // the 10-second APP_SWITCH_GRACE_PERIOD_MS window).
      currentService.startActivity(intent)
      true
    } catch (error: Throwable) {
      Log.w(TAG, "Browser tab redirect failed for $browserPackage: ${error.message}")
      false
    }
  }

  /**
   * Entry point for the on-device AI visual scanner.
   *
   * AiVisualScanner calls this after the screenshot cascade confirms adult content in a
   * watched app. `matchKey` is stable per app + detected scene, so the 5-second dedupe
   * counts one attempt instead of one per analyzed frame.
   *
   * [multiWindow] is set when the hit came from a floating or split window: Back closes
   * only that view and can leave the split behind, so Home is fired as well.
   */
  fun onAiMatch(
    context: Context,
    matchKey: String,
    appLabel: String,
    multiWindow: Boolean = false
  ) {
    if (!HabitStore.aiSettings(context).enabled) return
    if (!HabitStore.state(context).protectionEnabled) return

    val now = SystemClock.elapsedRealtime()
    if (now < postDismissGraceUntil || now - lastAiBlockAt < AI_BLOCK_GUARD_MS || isBlockScreenShowing()) return
    lastAiBlockAt = now

    // The daily counter dedupes per 5 s, but the block screen must always fire again.
    val total = HabitStore.registerAttempt(context, "ai:$matchKey")
      ?: HabitStore.attemptsToday(context)
    // `matchKey` is "<package>:ai-screenshot", so the package is recoverable for the
    // still-in-front check that decides whether Home is needed as well as Back.
    val packageHint = matchKey.substringBefore(':').takeIf { it.contains('.') }
    showBlockScreen(matchKey, total, BlockSource.ai(appLabel), packageHint, multiWindow)
  }

  /**
   * Entry point for the incognito / private tab guard.
   *
   * The browser is already in a private session (or the user just tapped "New incognito
   * tab"), so this closes it with Back and Home before showing the block screen: no page
   * is ever rendered inside a private tab. Signed-out private browsing leaves no URL for
   * the normal filter to read, which is why this path exists at all.
   */
  fun onIncognitoDetected(context: Context) {
    if (!HabitStore.state(context).protectionEnabled) return
    if (!HabitStore.aiSettings(context).incognitoBlockingEnabled) return

    val now = SystemClock.elapsedRealtime()
    if (now - lastIncognitoAt < INCOGNITO_COOLDOWN_MS) return
    lastIncognitoAt = now

    // The 1.5 s kick-out cooldown above is the only rate limit here: the normal 5 s attempt
    // dedupe would silently swallow a private tab reopened a few seconds later.
    val total = HabitStore.registerAttempt(context, INCOGNITO_ATTEMPT_KEY, dedupeWindowMs = 0L)
      ?: return
    showIncognitoBlock(total)
  }

  /**
   * Re-checks the private-tab guard in the running service. Called when the Incognito
   * switch changes, because a browser may already be open in a private tab and no
   * accessibility event will arrive for a settings change.
   */
  fun refreshIncognitoGuard() {
    val currentService = service ?: return
    runOnMain { currentService.refreshIncognitoGuard() }
  }

  /**
   * The once-a-second adult-URL check, independent of accessibility events.
   *
   * A browser that stops emitting events (a quiet renderer, a restored tab, a dropped
   * event) must not keep an adult page on screen: the foreground ticker reads that
   * browser's toolbar once a second and blocks through the normal path.
   */
  fun pollBrowserGuard() {
    val currentService = service ?: return
    runOnMain { currentService.pollBrowserGuard() }
  }

  /**
   * The once-a-second, screenshot-free private-mode check.
   *
   * The foreground ticker calls this, so a browser that swaps into a private tab without an
   * accessibility event (a tab-strip swipe, a restored session) is still caught: the browser
   * in front has its native private chrome read once a second, and only a real private tab
   * (verified view ids or the empty-tab sentences) triggers the kick-out.
   */
  fun pollIncognitoGuard() {
    val currentService = service ?: return
    runOnMain { currentService.pollIncognitoGuard() }
  }

  /**
   * Re-arms the AI screenshot cascade for the window in front right now.
   *
   * Called once a second by the foreground ticker. An accessibility event is the normal
   * trigger, but a watched app that was already open when the service connected, one dropped
   * event, a model retry or a service reconnect must never leave the scanner silently off
   * for the whole session — this is the independent path that always recovers it.
   */
  fun refreshAiScanner() {
    val currentService = service ?: return
    runOnMain { currentService.refreshAiScanner() }
  }

  /** Back + Home first, then the ``INCOGNITO BLOCKED`` screen over whatever is left. */
  private fun showIncognitoBlock(attemptsToday: Int) {
    AiVisualScanner.onOverlayShown()
    // Not the tamper shield: "← Go back" must use the plain browser/AI exit path even when
    // a tamper shield was the last screen on display.
    activeOverlayIsTamper = false
    val currentService = service ?: return
    runOnMain {
      try {
        currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
      } catch (error: Throwable) {
        Log.w(TAG, "Incognito escape action failed: ${error.message}")
      }

      val shown = try {
        val screen = overlay ?: BlockOverlay(currentService).also { overlay = it }
        screen.show(attemptsToday, BlockSource.INCOGNITO)
      } catch (error: Throwable) {
        AiVisualScanner.noteOverlayError("incognito overlay failed: ${error.message}")
        false
      }
      if (!shown) {
        AiVisualScanner.noteOverlayError(
          "incognito overlay blocked by the launcher — allow \"display over other apps\" for Habit"
        )
      }
    }
  }

  /**
   * True while Android Settings must be off-limits.
   *
   * Any mode with protection ON is protected: Normal mode can run protection too, and the
   * Settings switch that kills the service must be unreachable there as well. Strict and
   * Aggressive stay armed during a cooldown wait as well (`mode != normal`), because the
   * lock is still held until the unlock completes. Only a Normal mode OFF window leaves
   * Settings alone, which is exactly when the user is meant to be free. Unreadable state
   * fails closed.
   */
  fun tamperShieldActive(context: Context): Boolean {
    return try {
      val state = HabitStore.state(context)
      if (state.protectionEnabled) return true
      state.mode != ProtectionState.MODE_NORMAL
    } catch (error: Throwable) {
      Log.w(TAG, "Tamper shield state unreadable, failing closed: ${error.message}")
      true
    }
  }

  /**
   * True while the 15-minute Settings lockout from an earlier tamper attempt is running.
   *
   * The lockout only exists for as long as [tamperShieldActive] holds: once the user has
   * legitimately unlocked Habit (Normal mode, protection off), Settings is theirs again and
   * the deadline is cleared. The remaining time is read from the monotonic clock, so a
   * changed phone clock cannot bypass it.
   */
  fun isTamperLockoutActive(context: Context): Boolean {
    if (!tamperShieldActive(context)) {
      tamperLockoutUntilElapsed = 0L
      return false
    }
    return SystemClock.elapsedRealtime() < tamperLockoutUntilElapsed
  }

  /**
   * Entry point for the tamper shield: the Settings screen in front would let the user end
   * protection. The opaque shield is shown first, in the same frame as the verdict, so the
   * control under the user's finger is covered before anything else happens; then four
   * escape pulses close the page underneath it.
   */
  fun onTamperDetected(context: Context, preferAccessibilityOverlay: Boolean = false) {
    val now = SystemClock.elapsedRealtime()
    // Never re-kick or re-lock while the shield is already covering the screen or actively
    // dismissing, while the device is locked, or right after leaving a tamper shield.
    if (isBlockScreenShowing() || dismissing) return
    if (isDeviceLocked(context)) return
    if (now < postTamperGraceUntil) return
    if (!tamperShieldActive(context)) return
    if (now - lastTamperAt < TAMPER_KICK_COOLDOWN_MS) return
    lastTamperAt = now
    // The VERY FIRST attempt arms the 15-minute Settings / App info lockout, so the
    // 10-second screen-lock cooldown below can never become a window for a rapid retry to
    // slip through.
    tamperLockoutUntilElapsed = now + TAMPER_LOCKOUT_MS

    val total = HabitStore.registerAttempt(context, TAMPER_ATTEMPT_KEY)
      ?: HabitStore.attemptsToday(context)
    kickOutOfSettings(total, preferAccessibilityOverlay)
  }

  private fun kickOutOfSettings(attemptsToday: Int, preferAccessibilityOverlay: Boolean = false) {
    // A covered screen must never be classified again; stop before the overlay is added.
    AiVisualScanner.onOverlayShown()
    val currentService = service ?: run {
      AiVisualScanner.noteOverlayError("tamper block skipped: accessibility service is not attached")
      return
    }
    // Runs inline when the shield was detected on the main thread (the 100 ms watch and the
    // event callback both are), so the shield really appears at 0 ms instead of one hop later.
    runOnMain {
      // A kick landing within the 180 ms hide window of a previous "← Go back" must not
      // have the new shield torn off when that old hideAfterDismiss fires: cancel it,
      // clear the dismissing flag and bump the generation so every pending escape step
      // from the older kick is a no-op.
      mainHandler.removeCallbacks(hideAfterDismiss)
      dismissing = false
      activeOverlayIsTamper = true
      val generation = ++tamperGeneration
      // FIRST, at 0 ms: the full-screen opaque shield. It is the front window and swallows
      // touch, so the accessibility switch / "Turn off" button is physically unreachable
      // from this same frame on.
      val shown = try {
        val screen = overlay ?: BlockOverlay(currentService).also { overlay = it }
        screen.show(attemptsToday, BlockSource.TAMPER, preferAccessibilityOverlay)
      } catch (error: Throwable) {
        AiVisualScanner.noteOverlayError("tamper overlay failed: ${error.message}")
        false
      }
      if (!shown) {
        AiVisualScanner.noteOverlayError(
          "tamper overlay blocked by the launcher — allow \"display over other apps\" for Habit"
        )
      }

      // SECOND: staggered lock → Back → Home → Back → Home, run unconditionally
      // whether or not the overlay attached, so escape and lock never depend on the shield.
      // The lock at 0 ms (Android 9+) kills touch input before a rapid Force Stop
      // confirmation tap can land; Back at 20 ms closes "Turn off Habit?" / "Force stop?"
      // dialogs; Home at 55 ms backgrounds Settings, and the trailing Back/Home at
      // 110/150 ms closes anything that reappears.
      val fireStep: (Int) -> Unit = { action ->
        if (generation == tamperGeneration) {
          val liveService = service
          if (liveService != null) {
            try {
              if (action == AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) {
                val elapsed = SystemClock.elapsedRealtime()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                  !isDeviceLocked(liveService) &&
                  elapsed - lastLockScreenAt >= LOCK_SCREEN_COOLDOWN_MS
                ) {
                  lastLockScreenAt = elapsed
                  liveService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                }
              } else {
                liveService.performGlobalAction(action)
              }
            } catch (error: Throwable) {
              Log.w(TAG, "Tamper escape action failed: ${error.message}")
            }
          }
        }
      }
      TAMPER_ESCAPE_STEPS.forEach { (delay, action) ->
        if (delay <= 0L) {
          fireStep(action)
        } else {
          mainHandler.postDelayed({ fireStep(action) }, delay)
        }
      }
    }
  }

  /**
   * Collapses a launcher / recents long-press menu without locking the screen: Back at
   * once, then Back + Home 35 ms later.
   */
  fun deflectLauncherPopup() {
    val liveService = service ?: return
    runOnMain {
      val fire: (Int) -> Unit = { action ->
        try {
          liveService.performGlobalAction(action)
        } catch (error: Throwable) {
          Log.w(TAG, "Launcher popup deflect failed: ${error.message}")
        }
      }
      fire(AccessibilityService.GLOBAL_ACTION_BACK)
      mainHandler.postDelayed(
        {
          fire(AccessibilityService.GLOBAL_ACTION_BACK)
          fire(AccessibilityService.GLOBAL_ACTION_HOME)
        },
        35L
      )
    }
  }

  private fun runOnMain(block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
  }

  private fun showBlockScreen(
    matchKey: String,
    attemptsToday: Int,
    source: BlockSource,
    packageHint: String? = null,
    multiWindow: Boolean = false
  ) {
    // A covered screen must never be classified again; stop before the overlay is added.
    AiVisualScanner.onOverlayShown()
    mainHandler.removeCallbacks(hideAfterDismiss)
    dismissing = false
    activeOverlayIsTamper = false
    blockedPackageHint = if (source.isAi) packageHint else null
    val currentService = service ?: run {
      AiVisualScanner.noteOverlayError("block screen skipped: accessibility service is not attached")
      return
    }
    // WindowManager.addView and startActivity must run on the main thread, whether the
    // block came from the accessibility callback (main) or a background thread. Inline when
    // already on main, so the block screen and redirect happen in the same frame.
    runOnMain {
      val browserBlock = source.kind == BlockSource.KIND_BROWSER
      // A freeform window, a PiP player or a HyperOS mini-window survives Back and Home:
      // close it before the block screen covers the display, then keep checking after the
      // Home transition animation in case HyperOS shrinks the app only while animating.
      if (source.isAi) {
        currentService.dismissFloatingWindows(packageHint)
        scheduleFloatingWindowDismiss(currentService, packageHint)
      } else if (multiWindow) {
        currentService.dismissFloatingWindows()
      }

      var redirected = false
      if (browserBlock) {
        // Stay Focused's exact browser block: reset the tab to the safe page, then cover
        // the display. Back is never fired at a browser (the safe page now sits in front of
        // the adult page in that tab's history), and no Home is fired behind the pending
        // intent either — an uncoordinated `+350 ms` Home raced the redirect and dragged the
        // browser back over the launcher. Only the block screen's `← Go back` presses Home.
        if (packageHint != null) redirected = redirectBrowserTab(currentService, packageHint)
        if (!redirected) Log.w(TAG, "Browser refused the safe redirect — page left behind")
      } else {
        // Clean Home exit: launch the launcher directly instead of colliding BACK + HOME
        // in one frame, which HyperOS's freeform manager can turn into a mini-window popup.
        goHomeCleanly(currentService)
      }

      val shown = showOverlay(currentService, attemptsToday, source)

      if (!shown) {
        // Refused window: try once more, and escape again if that fails too.
        mainHandler.postDelayed(
          {
            val retried = showOverlay(currentService, attemptsToday, source)
            if (!retried) {
              try {
                currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
              } catch (error: Throwable) {
                Log.w(TAG, "Home action failed: ${error.message}")
              }
            }
          },
          OVERLAY_RETRY_MS
        )
      }

      mainHandler.postDelayed(
        { verifyLeftPage(packageHint, shown, browserBlock) },
        HOME_FALLBACK_DELAY_MS
      )
    }
  }

  /**
   * Draws the block screen, reporting every failure instead of swallowing it.
   *
   * [BlockOverlay.show] always rebuilds its window, so the tenth block is drawn exactly like
   * the first one; a refused window is reported and the caller may retry once.
   */
  private fun showOverlay(
    currentService: HabitAccessibilityService,
    attemptsToday: Int,
    source: BlockSource
  ): Boolean {
    val shown = try {
      val screen = overlay ?: BlockOverlay(currentService).also { overlay = it }
      screen.show(attemptsToday, source)
    } catch (error: Throwable) {
      AiVisualScanner.noteOverlayError("overlay failed: ${error.message}")
      false
    }
    if (!shown) {
      AiVisualScanner.noteOverlayError(
        "overlay blocked by the launcher — allow \"display over other apps\" for Habit"
      )
    }
    return shown
  }

  /** If the blocked app content is still in front, escape to the home screen instead. */
  private fun verifyLeftPage(
    packageHint: String?,
    overlayShown: Boolean,
    browserBlock: Boolean = false
  ) {
    val currentService = service ?: return
    try {
      if (browserBlock) {
        // The tab was overwritten with the safe page and the block screen is covering the
        // display, so nothing is fired here: a Home at this point can only race a redirect
        // that is still landing. `← Go back` presses Home once the user asks to leave, and
        // a refused block window already escaped to Home before this check runs.
        return
      }
      if (packageHint != null) {
        // An AI block is judged by the app still being in front, not by page text: the
        // verdict came from a screenshot inside an app, which may expose no text at all
        // (Telegram's media viewer, for example). With no block screen to cover it, Home
        // is the only thing that actually protects the user.
        if (!overlayShown && currentService.foregroundPackage() == packageHint) {
          currentService.dismissFloatingWindows(packageHint)
          goHomeCleanly(currentService)
        }
        return
      }
      // A block with no package hint and no browser source (the tamper shield) has already
      // escaped on its own.
    } catch (error: Throwable) {
      Log.w(TAG, "verifyLeftPage failed: ${error.message}")
    }
  }

  /**
   * Leaves the blocked content: dismiss the block screen, then land on the home screen.
   *
   * This is the only exit the block screen has (its ``← Go back`` action, the Back gesture
   * it swallows, and its auto-dismiss timer). Back would only walk into the page that was
   * just blocked, so the exit is Home — the user lands on the launcher, exactly like Stay
   * Focused's Back + Home kick-out.
   */
  fun dismissAndGoHome() {
    val currentService = service ?: return
    // Captured BEFORE anything is hidden: the exit path differs for the tamper shield, which
    // came from a Settings page that HyperOS animates away for about a second.
    val overlayWasTamper = activeOverlayIsTamper
    // Invalidate any pending tamper escape step (180 ms / 220 ms Back/Home) so an older
    // kick can never fire after the user has exited the shield.
    tamperGeneration++
    dismissing = true
    val now = SystemClock.elapsedRealtime()
    postDismissGraceUntil = now + POST_DISMISS_GRACE_MS
    // 1.2 s of silence after a shield exit. While the Settings page is still animating out,
    // its own events keep arriving; without this grace the 15-minute lockout immediately
    // re-opened the shield on every tap, which is why "← Go back" took 5–15 taps.
    postTamperGraceUntil = now + TAMPER_DISMISS_GRACE_MS
    AiVisualScanner.stop()
    StayFocusedBrowserEngine.urlText = SAFE_REDIRECT_URL
    try {
      overlay?.cancelAutoHide()
    } catch (error: Throwable) {
      Log.w(TAG, "cancelAutoHide failed: ${error.message}")
    }
    runOnMain {
      // Close any floating mini-window of the blocked app right away and again after the
      // Home transition, so HyperOS can never leave it parked on the launcher.
      currentService.dismissFloatingWindows(blockedPackageHint)
      scheduleFloatingWindowDismiss(currentService, blockedPackageHint)
      // Home FIRST, at 0 ms, while the opaque overlay still covers the page, so it can
      // never flash underneath. Never Back: a blocked browser tab was overwritten with the
      // safe page and Telegram's media viewer has no history worth walking into.
      goHomeCleanly(currentService)
      mainHandler.removeCallbacks(hideAfterDismiss)
      if (overlayWasTamper) {
        // No 60 ms wait for the shield: the Settings page behind it is already animating
        // away and the grace below is what keeps it from coming back, so the window is
        // torn down in this same frame (removeViewImmediate) and `dismissing` cleared at
        // once — a lingering shield frame was exactly what made the exit feel ignored.
        hideOverlay()
        dismissing = false
      } else {
        // One tap, one exit: the window is always removed (and `dismissing` always cleared)
        // 60 ms later, whatever the Home transition is doing.
        mainHandler.postDelayed(hideAfterDismiss, DISMISS_HIDE_DELAY_MS)
      }
      if (overlayWasTamper) {
        // HyperOS sometimes keeps the App info page in front through the whole animation,
        // where GLOBAL_ACTION_HOME can be swallowed by the system (stay-focused rules).
        // One launcher-intent fallback at 80 ms, and only while Settings is still there.
        mainHandler.postDelayed({
          try {
            if (currentService.settingsInFront()) {
              val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(
                  Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
              }
              currentService.startActivity(intent)
            }
          } catch (error: Throwable) {
            Log.w(TAG, "Tamper exit fallback failed: ${error.message}")
          }
        }, TAMPER_EXIT_HOME_FALLBACK_MS)
      }
    }
  }

  /**
   * Closes the blocked app's floating / mini-window half a second after the Home transition
   * starts. HyperOS spawns its floating popup while animating, so one check at 0 ms is not
   * enough: 250 ms and 550 ms catch it as soon as it appears.
   */
  private fun scheduleFloatingWindowDismiss(
    currentService: HabitAccessibilityService,
    targetPackage: String?
  ) {
    for (delay in FLOATING_WINDOW_RECHECK_MS) {
      mainHandler.postDelayed(
        { currentService.dismissFloatingWindows(targetPackage) },
        delay
      )
    }
  }

  /**
   * Clean exit to the launcher: GLOBAL_ACTION_HOME first (no Back), because Android's 5 s
   * app-switch limit suppresses a background startActivity(HOME) and that made
   * "← Go back" fail within 5 s of a previous exit. Falls back to the launcher intent only
   * if performGlobalAction returns false.
   */
  private fun goHomeCleanly(currentService: HabitAccessibilityService) {
    val wentHome = try {
      currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    } catch (error: Throwable) {
      Log.w(TAG, "Home action failed: ${error.message}")
      false
    }
    if (wentHome) return
    try {
      val intent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
      }
      currentService.startActivity(intent)
    } catch (error: Throwable) {
      Log.w(TAG, "Launcher intent failed: ${error.message}")
    }
  }

  /** True while the keyguard is up, so tamper kicks and screen locks stop while locked. */
  private fun isDeviceLocked(context: Context): Boolean {
    return try {
      val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
      km?.isKeyguardLocked == true
    } catch (error: Throwable) {
      false
    }
  }

  /** True while this service's block screen is really attached to the display. */
  fun isBlockScreenShowing(): Boolean {
    if (dismissing) return false
    return try {
      overlay?.isShowing() == true
    } catch (error: Throwable) {
      false
    }
  }

  fun hideOverlay() {
    runOnMain {
      try {
        overlay?.hide()
      } catch (error: Throwable) {
        Log.w(TAG, "hideOverlay failed: ${error.message}")
      }
    }
  }
}
