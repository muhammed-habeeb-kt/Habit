package com.payjoy.status

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.net.Uri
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
   * Escape pulses for a tamper block: each one fires Back twice then Home, so a fragment
   * transition that swallows the first Back cannot leave Settings in front.
   */
  private val TAMPER_PULSE_DELAYS_MS = longArrayOf(0L, 80L, 180L, 320L)
  /** Short guard so the 100 ms poll cannot stack kick-outs, never a reason to miss one. */
  private const val TAMPER_KICK_COOLDOWN_MS = 400L
  private const val TAMPER_ATTEMPT_KEY = "tamper:shield"
  /**
   * The page a blocked browser tab is sent to. It carries the `sfb=blk` marker so a
   * redirected tab can never be read as a fresh adult navigation.
   */
  private const val SAFE_REDIRECT_URL = "https://www.google.com/?sfb=blk"
  /**
   * The block screen is what leaves the browser, so nothing presses Home behind it: the
   * redirect intent is only handed over at 0 ms. This is the retry delay for a block screen
   * the window manager refused once.
   */
  private const val OVERLAY_RETRY_MS = 200L
  /**
   * How long one browser block sequence is allowed to run before another may start. This is
   * an in-flight guard for the redirect intent, *not* a blocking suppression: it is short
   * enough that a page still on screen one second later (a Back into the tab's history, a
   * redirect the browser refused) is blocked again immediately.
   */
  private const val BROWSER_BLOCK_IN_FLIGHT_MS = 800L
  /**
   * How long a freshly drawn block screen suppresses a second detection of the same visit.
   * Bounded on purpose: if the system ever keeps the window attached without painting it,
   * the next second re-blocks and the screen is drawn again, so a phantom overlay heals
   * itself instead of muting the browser for the whole session.
   */
  private const val BLOCK_SCREEN_SETTLE_MS = 5_000L
  /** One incognito kick-out per 1.5 s: the browser's own events repeat many times. */
  private const val INCOGNITO_COOLDOWN_MS = 1_500L
  private const val INCOGNITO_ATTEMPT_KEY = "incognito:tab"

  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile private var service: HabitAccessibilityService? = null
  @Volatile private var overlay: BlockOverlay? = null
  @Volatile private var lastTamperAt = 0L
  @Volatile private var lastIncognitoAt = 0L
  @Volatile private var lastBrowserBlockAt = 0L
  @Volatile private var blockScreenShownAt = 0L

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
  }

  /**
   * Entry point for the browser URL filter.
   *
   * [host] is the address the browser actually navigated to, read from the URL bar. Page
   * text, window titles and search queries never reach this point, so looking an adult term
   * up on a search engine is allowed and only opening an adult domain blocks.
   */
  fun onBlockedHost(context: Context, host: String, browserPackage: String? = null) {
    if (!HabitStore.state(context).protectionEnabled) return
    if (!AdultFilter.isAdultHost(host)) return

    // The redirect + overlay sequence needs a moment to land, so a burst of events from the
    // same visit must not stack intents. This is the only suppression, and it is checked
    // *before* the counter: the number on Home can therefore never move without a block
    // really running.
    val now = SystemClock.elapsedRealtime()
    if (now - lastBrowserBlockAt < BROWSER_BLOCK_IN_FLIGHT_MS) return
    lastBrowserBlockAt = now

    // Only the *counter* is deduped: one visit adds one attempt even though the browser
    // emits an event per 60 ms. The block itself is never swallowed for those 5 seconds —
    // that is exactly how a page returned to with Back, or one the browser refused to
    // redirect, loaded again with nothing happening.
    val counted = HabitStore.registerAttempt(context, host)
    val total = counted ?: HabitStore.attemptsToday(context)

    showBlockScreen(host, total, BlockSource.BROWSER, browserPackage)
  }

  /**
   * Overwrites the browser's active tab with the safe page.
   *
   * Back only works when the adult page was reached from somewhere inside that tab. A tab
   * opened from a bookmark, a link in another app or a notification has no history at all, so
   * Back does nothing and Home only minimizes the browser — the adult page would still be
   * loaded the next time the browser is opened. `ACTION_VIEW` with the browser's own package
   * and `EXTRA_APPLICATION_ID` set to that same package makes Chrome / Brave / Edge / Firefox
   * / Samsung Internet navigate the *existing* tab to the safe page, destroying the adult
   * page in place. Returns false when the browser refused the intent.
   */
  private fun redirectBrowserTab(context: Context, browserPackage: String): Boolean {
    return try {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SAFE_REDIRECT_URL)).apply {
        setPackage(browserPackage)
        putExtra(Browser.EXTRA_APPLICATION_ID, browserPackage)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
      }
      context.startActivity(intent)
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

    val total = HabitStore.registerAttempt(context, "ai:$matchKey") ?: return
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
   * Entry point for the tamper shield: the Settings screen in front would let the user end
   * protection. The opaque shield is shown first, in the same frame as the verdict, so the
   * control under the user's finger is covered before anything else happens; then four
   * escape pulses close the page underneath it.
   */
  fun onTamperDetected(context: Context) {
    val now = SystemClock.elapsedRealtime()
    if (now - lastTamperAt < TAMPER_KICK_COOLDOWN_MS) return
    if (!tamperShieldActive(context)) return
    lastTamperAt = now

    val total = HabitStore.registerAttempt(context, TAMPER_ATTEMPT_KEY)
      ?: HabitStore.attemptsToday(context)
    kickOutOfSettings(total)
  }

  private fun kickOutOfSettings(attemptsToday: Int) {
    // A covered screen must never be classified again; stop before the overlay is added.
    AiVisualScanner.onOverlayShown()
    val currentService = service ?: run {
      AiVisualScanner.noteOverlayError("tamper block skipped: accessibility service is not attached")
      return
    }
    // Runs inline when the shield was detected on the main thread (the 100 ms watch and the
    // event callback both are), so the shield really appears at 0 ms instead of one hop later.
    runOnMain {
      // FIRST, at 0 ms: the full-screen opaque shield. It is the front window and swallows
      // touch, so the accessibility switch / "Turn off" button is physically unreachable
      // from this same frame on.
      val shown = try {
        val screen = overlay ?: BlockOverlay(currentService).also { overlay = it }
        screen.show(attemptsToday, BlockSource.TAMPER)
      } catch (error: Throwable) {
        AiVisualScanner.noteOverlayError("tamper overlay failed: ${error.message}")
        false
      }
      if (!shown) {
        AiVisualScanner.noteOverlayError(
          "tamper overlay blocked by the launcher — allow \"display over other apps\" for Habit"
        )
      }

      // SECOND: Back twice then Home, repeated four times. HyperOS slides the fragment in
      // over ~250 ms and can swallow a single Back, and the last Home makes sure Settings
      // is out of the foreground even if every Back was lost.
      TAMPER_PULSE_DELAYS_MS.forEach { delay ->
        if (delay <= 0L) {
          tamperEscapePulse()
        } else {
          mainHandler.postDelayed({ tamperEscapePulse() }, delay)
        }
      }
    }
  }

  private fun runOnMain(block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
  }

  private fun tamperEscapePulse() {
    val currentService = service ?: return
    try {
      currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
      currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
      currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    } catch (error: Throwable) {
      Log.w(TAG, "Tamper escape action failed: ${error.message}")
    }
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
    val currentService = service ?: run {
      AiVisualScanner.noteOverlayError("block screen skipped: accessibility service is not attached")
      return
    }
    mainHandler.post {
      val browserBlock = source.kind == BlockSource.KIND_BROWSER
      // A freeform window or a PiP player survives Back and Home: the window itself has to
      // be dismissed before the block screen covers the display.
      if (multiWindow) currentService.dismissFloatingWindows()
      var redirected = false
      if (browserBlock) {
        // Overwrite the adult tab in place. A tab opened from a bookmark, a link in another
        // app or a notification has no history at all, so Back does nothing and Home only
        // minimizes the browser with the page still loaded — the tab itself has to be sent
        // to the safe page.
        if (packageHint != null) redirected = redirectBrowserTab(currentService, packageHint)
      } else {
        // Back goes first: the overlay asks for focus, and a global Back fired afterwards
        // would be delivered to the block screen's own key handler instead of the app.
        try {
          currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } catch (error: Throwable) {
          Log.w(TAG, "Back action failed: ${error.message}")
        }
        // A floating window or a split half survives a single Back, so both views are closed
        // before the block screen takes over the display.
        if (multiWindow) {
          try {
            currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
          } catch (error: Throwable) {
            Log.w(TAG, "Home action failed: ${error.message}")
          }
        }
      }

      val shown = showOverlay(currentService, attemptsToday, source)

      if (browserBlock) {
        // Stay Focused's sequence, without the race that real-device testing exposed: the
        // tab is overwritten at 0 ms and the block screen covers the display at 0 ms.
        // NOTHING presses Home here — Home fired behind a just-started redirect intent made
        // the browser activity come back to the front *after* Home and sit on the launcher,
        // which is what left the page visible with no block screen over it. The block screen
        // is the one that leaves the browser: its ``← Go back`` goes Home.
        if (!redirected) Log.w(TAG, "Browser refused the safe redirect — page left behind")
        if (!shown) {
          // Refused window: try once more, and escape the browser if that fails too.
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
    } else {
      blockScreenShownAt = SystemClock.elapsedRealtime()
    }
    return shown
  }

  /** If the blocked content is still on screen, escape to the home screen instead. */
  private fun verifyLeftPage(
    packageHint: String?,
    overlayShown: Boolean,
    browserBlock: Boolean = false
  ) {
    val currentService = service ?: return
    try {
      if (browserBlock) {
        // Home only, and only when the block screen is not on screen to cover the page: the
        // tab was overwritten with the safe page, so Back from here would reopen the adult
        // page, and a second redirect intent would pull the browser back to the front.
        if (!isBlockScreenVisible() && currentService.stillOnAdultHost()) {
          currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
        return
      }
      if (packageHint != null) {
        // An AI block is judged by the app still being in front, not by page text: the
        // verdict came from a screenshot inside an app, which may expose no text at all
        // (Telegram's media viewer, for example). With no block screen to cover it, Home
        // is the only thing that actually protects the user.
        if (!overlayShown && currentService.foregroundPackage() == packageHint) {
          currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
        return
      }
      // A block with no package hint and no browser source (the tamper shield) has already
      // escaped on its own.
    } catch (error: Throwable) {
      Log.w(TAG, "verifyLeftPage failed: ${error.message}")
    }
  }

  /** True while the block screen is really attached to the display. */
  fun isBlockScreenVisible(): Boolean = try {
    overlay?.isShowing() == true
  } catch (error: Throwable) {
    false
  }

  /**
   * True while the block screen covers the same visit it was drawn for.
   *
   * The page behind it is already the safe redirect, so scanning it again would only fire a
   * second intent and pull the browser to the front. The window is bounded: after
   * [BLOCK_SCREEN_SETTLE_MS] an adult page that is still readable wins over a screen that is
   * attached but not painted, so protection cannot be muted by a stuck overlay.
   */
  fun isBlockScreenCovering(): Boolean =
    isBlockScreenVisible() &&
      SystemClock.elapsedRealtime() - blockScreenShownAt < BLOCK_SCREEN_SETTLE_MS

  /**
   * Leaves the blocked content: dismiss the block screen, then land on the home screen.
   *
   * This is the only exit the block screen has (its ``← Go back`` action, the Back gesture
   * it swallows, and its auto-dismiss timer). It is never a global Back: for a browser the
   * adult tab was overwritten with the safe page, so Back would walk back into the adult
   * page from that tab's history. Home is also what the user asked for — they land on the
   * launcher while the blocked tab is already the safe page.
   */
  fun dismissAndGoHome() {
    hideOverlay()
    val currentService = service ?: return
    runOnMain {
      try {
        currentService.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
      } catch (error: Throwable) {
        Log.w(TAG, "Home action failed: ${error.message}")
      }
    }
  }

  fun hideOverlay() {
    mainHandler.post {
      try {
        overlay?.hide()
      } catch (error: Throwable) {
        Log.w(TAG, "hideOverlay failed: ${error.message}")
      }
    }
  }
}
