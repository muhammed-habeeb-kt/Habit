package com.payjoy.status

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * One opaque, touch-swallowing bar drawn over the bottom of Habit's own App info screen.
 *
 * Why a bar and not the full block screen: the destructive buttons (`Force stop`,
 * `Uninstall`, `Clear data`) sit in the bottom action bar of Android's App info page, and
 * everything else on that page — App permissions, Notifications, Battery, the `⋮` menu — must
 * stay usable. A thin opaque window over exactly that strip keeps the page readable while
 * making the three dangerous taps physically impossible: the window has no
 * `FLAG_NOT_TOUCHABLE`, so every touch inside its bounds lands on it and goes nowhere.
 *
 * Deliberately cheap: no layout inflation, no text, no animation, no screenshot. The view is
 * built once and reused, and the colour is picked synchronously from the configuration's
 * night mode so it matches MIUI's dark (or light) App info background with 0 ms overhead.
 */
object AppInfoGuardBar {
  private const val TAG = "HabitAppInfoGuard"

  private val handler = Handler(Looper.getMainLooper())

  /** The single reused bar. Allocated once, recoloured per show, never inflated twice. */
  private var bar: View? = null
  private var windowManager: WindowManager? = null
  private var added = false
  private var shownHeightPx = -1
  private var shownNight = false

  /** The live window params of the attached bar, so a resize is a patch, not a re-add. */
  private var shownParams: WindowManager.LayoutParams? = null

  /**
   * Cheap, thread-safe answer to "is the bar on screen right now?" — no looper hop, no
   * window-list call, so a caller on the accessibility thread can hide it in microseconds.
   */
  @Volatile private var showing = false

  /**
   * Monotonic token that makes a queued [show] stale the moment a later [hide] is requested
   * (and vice versa). Without it a queued show could land after the user already left App
   * info and leave an opaque black strip painted over Home forever.
   */
  @Volatile private var barGeneration = 0

  /** True while the bar is attached to the display. Safe to call from any thread. */
  fun isShowing(): Boolean = showing

  /**
   * Covers the bottom [barHeightPx] of the display. Always runs on the main looper; a repeat
   * call with the same height and the same night mode is a no-op, so a per-second re-check
   * cannot make the window flicker.
   */
  fun show(service: AccessibilityService, barHeightPx: Int) {
    val height = if (barHeightPx > 0) barHeightPx else 1
    val gen = ++barGeneration
    if (Looper.myLooper() == Looper.getMainLooper()) {
      showOnMain(service, height)
    } else {
      handler.post {
        if (gen != barGeneration) return@post
        showOnMain(service, height)
      }
    }
  }

  /** Idempotent: whatever state the window was in, nothing is left attached afterwards. */
  fun hide() {
    val gen = ++barGeneration
    if (Looper.myLooper() == Looper.getMainLooper()) {
      hideOnMain()
    } else {
      handler.post {
        if (gen != barGeneration) return@post
        hideOnMain()
      }
    }
  }

  private fun showOnMain(service: AccessibilityService, heightPx: Int) {
    val night = isNight(service)
    // An attached bar is patched in place. Tearing it down and adding it again is a visible
    // frame of bare Settings, and the height is corrected from the fallback value to the
    // measured button row a moment after App info opens — so that teardown blinked every time.
    if (patchInPlace(heightPx, night)) return
    hideOnMain()
    val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
    val view = barView(service, night)
    val windowType = preferredWindowType(service)
    var params = addView(wm, view, heightPx, windowType)
    if (params == null) {
      // The other type is the only fallback: an accessibility overlay needs no permission,
      // TYPE_APPLICATION_OVERLAY is what HyperOS keeps above Settings when it is granted.
      val fallback = if (windowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
      } else {
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
      }
      params = addView(wm, view, heightPx, fallback)
      if (params == null) {
        Log.w(TAG, "Could not show the App info guard bar: both window types were refused")
        return
      }
    }
    bar = view
    windowManager = wm
    shownParams = params
    added = true
    showing = true
    shownHeightPx = heightPx
    shownNight = night
  }

  /**
   * Recolours / resizes the bar already on screen without touching the window (no remove, no
   * add, so no blink). Returns true when the bar is attached with the requested height and
   * colour; false means the caller must do the full hide + add.
   */
  private fun patchInPlace(heightPx: Int, night: Boolean): Boolean {
    val existing = bar ?: return false
    val wm = windowManager ?: return false
    if (!added || !existing.isAttachedToWindow) return false
    if (shownHeightPx == heightPx && shownNight == night) return true
    existing.setBackgroundColor(backgroundFor(night))
    val params = shownParams ?: return false
    if (shownHeightPx != heightPx) {
      // The live params object is mutated in place (and restored if the window manager
      // refuses), so the resize needs no second WindowManager.LayoutParams instance.
      val previousHeight = params.height
      params.height = heightPx
      try {
        wm.updateViewLayout(existing, params)
      } catch (error: Throwable) {
        params.height = previousHeight
        Log.w(TAG, "Could not resize the App info guard bar: ${error.message}")
        return false
      }
    }
    shownHeightPx = heightPx
    shownNight = night
    return true
  }

  private fun addView(
    windowManager: WindowManager,
    view: View,
    heightPx: Int,
    windowType: Int
  ): WindowManager.LayoutParams? {
    if (windowType == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
      if (!Settings.canDrawOverlays(view.context)) return null
    }
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT,
      heightPx,
      windowType,
      // No FLAG_NOT_TOUCHABLE on purpose: the bar must swallow every tap on the buttons
      // underneath it. Not focusable, so the Settings page keeps key / Back handling.
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
      PixelFormat.OPAQUE
    ).apply {
      gravity = Gravity.BOTTOM or Gravity.START
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        layoutInDisplayCutoutMode =
          WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      }
    }
    return try {
      view.visibility = View.VISIBLE
      windowManager.addView(view, params)
      params
    } catch (error: Throwable) {
      Log.w(TAG, "window type $windowType refused: ${error.message}")
      null
    }
  }

  private fun hideOnMain() {
    val view = bar
    val wm = windowManager
    if (view != null && added && wm != null) {
      try {
        // Immediate teardown: leaving the bar painted over the page for even one frame after
        // the user leaves App info would look like a stuck, dead strip.
        wm.removeViewImmediate(view)
      } catch (error: Throwable) {
        Log.w(TAG, "Could not hide the App info guard bar: ${error.message}")
      }
    }
    added = false
    showing = false
    shownHeightPx = -1
    shownParams = null
    windowManager = null
  }

  /** The bar itself: one opaque view, built once, clicks swallowed. */
  private fun barView(service: AccessibilityService, night: Boolean): View {
    val existing = bar
    if (existing != null && existing.context === service) {
      existing.setBackgroundColor(backgroundFor(night))
      return existing
    }
    return View(service).apply {
      setBackgroundColor(backgroundFor(night))
      isClickable = true
      isFocusable = false
      isFocusableInTouchMode = false
      setOnTouchListener { _, _ -> true }
    }
  }

  private fun preferredWindowType(service: AccessibilityService): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(service)) {
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
      WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    }

  private fun isNight(service: AccessibilityService): Boolean {
    val uiMode = service.resources.configuration.uiMode
    return (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
  }

  private fun backgroundFor(night: Boolean): Int = if (night) Color.BLACK else Color.WHITE
}
