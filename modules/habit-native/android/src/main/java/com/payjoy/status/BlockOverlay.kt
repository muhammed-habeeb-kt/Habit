package com.payjoy.status

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where a block came from. Browser blocks come from the URL/text filter, AI blocks come
 * from the on-device screenshot cascade and carry the app name, the tamper shield blocks
 * Android Settings while the protection lock is armed, and an incognito block closes a
 * private tab before any page can render.
 */
data class BlockSource(
  val kind: String,
  val appLabel: String? = null
) {
  val isAi: Boolean
    get() = kind == KIND_AI

  val isTamper: Boolean
    get() = kind == KIND_TAMPER

  val isIncognito: Boolean
    get() = kind == KIND_INCOGNITO

  companion object {
    const val KIND_BROWSER = "browser"
    const val KIND_AI = "ai"
    const val KIND_TAMPER = "tamper"
    const val KIND_INCOGNITO = "incognito"

    val BROWSER = BlockSource(KIND_BROWSER)

    /** The Settings / security-centre shield, not a content verdict. */
    val TAMPER = BlockSource(KIND_TAMPER)

    /** Incognito / Private / Secret / InPrivate tab blocking. */
    val INCOGNITO = BlockSource(KIND_INCOGNITO)

    fun ai(appLabel: String): BlockSource = BlockSource(KIND_AI, appLabel)
  }
}

/**
 * Full-screen block screen, drawn as an accessibility overlay so it appears over the
 * browser instantly and without any background-activity-start restrictions.
 *
 * Layout mirrors screen(10) of the design: a centered raised card with a glowing shield
 * badge, the "Blocked by Habit" title, an amber source pill, the reason, a sunken metric
 * well and the amber "Go back" action. Title, pill and everything below are laid out in a
 * vertical LinearLayout with explicit 12 dp spacing, so nothing can ever overlap.
 */
class BlockOverlay(private val service: HabitAccessibilityService) {
  private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  private val handler = Handler(Looper.getMainLooper())

  private var root: FrameLayout? = null
  private var added = false
  private var dismissRequested = false
  private var currentSource: BlockSource = BlockSource.BROWSER
  private val backInFlight = AtomicBoolean(false)
  /**
   * The amber "← Go back" label, kept so the press feedback ("Closing...") can be undone
   * whenever a block screen is drawn or reused — a leftover "Closing..." on the next block
   * would look like a dead screen the user cannot leave.
   */
  private var goBackLabel: TextView? = null

  /** Dismissing is the same as leaving the blocked content: Home, never Back. */
  private val autoHide = Runnable { HabitGuard.dismissAndGoHome() }

  /**
   * Draws the block screen and returns true when a window is actually on screen. A false
   * result means the phone refused the overlay (HyperOS needs "display over other apps"
   * for the fallback path), so the caller can report the failure and still escape the app.
   *
   * Every call starts from a removed window and builds a brand-new view. Reusing an attached
   * one is what made the second and later blocks invisible: the flag still said "shown"
   * while the window had already been taken off the display, so only the attempt number on a
   * detached view was updated. Block N is now drawn exactly like block 1.
   */
  fun show(
    attemptsToday: Int,
    source: BlockSource = BlockSource.BROWSER,
    preferAccessibilityOverlay: Boolean = false
  ): Boolean {
    // WindowManager.addView must always happen on the main looper. HabitGuard already calls
    // this inline on the main thread; the off-main path is a synchronous safety net for any
    // future caller from the browser loop thread.
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return showOnMain(attemptsToday, source, preferAccessibilityOverlay)
    }
    val latch = CountDownLatch(1)
    var shown = false
    handler.post {
      try {
        shown = showOnMain(attemptsToday, source, preferAccessibilityOverlay)
      } finally {
        latch.countDown()
      }
    }
    return try {
      latch.await(1, TimeUnit.SECONDS)
      shown
    } catch (error: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }
  }

  private fun showOnMain(
    attemptsToday: Int,
    source: BlockSource,
    preferAccessibilityOverlay: Boolean = false
  ): Boolean {
    // A fresh show() always owns the screen again: an interrupted dismiss (or a shield that
    // was torn down by the window manager) must never leave the next "← Go back" dead.
    dismissRequested = false
    // Already on screen for this exact block: keep the window it has instead of tearing a
    // painted screen down and re-adding it (a browser can emit several matching events a
    // second). The attachment check is what makes this safe — a stale flag is never trusted.
    if (isShowing() && source == currentSource) {
      // Clear the in-flight dismiss latch before reusing the attached overlay, so an
      // interrupted dismiss can never leave "← Go back" dead on screen.
      dismissRequested = false
      backInFlight.set(false)
      goBackLabel?.text = GO_BACK_LABEL
      goBackLabel?.alpha = 1f
      root?.visibility = View.VISIBLE
      handler.removeCallbacks(autoHide)
      handler.postDelayed(autoHide, AUTO_HIDE_MS)
      return true
    }
    hide()
    backInFlight.set(false)
    // buildRoot() creates a fresh goBackLabel; forget the old one first so a detached view
    // is never written to.
    goBackLabel = null
    currentSource = source
    val view = buildRoot(attemptsToday, source)
    // TYPE_APPLICATION_OVERLAY (with "display over other apps") is preferred: MIUI / HyperOS
    // is more reliable with it than with an accessibility overlay once MainActivity is in
    // the background. TYPE_ACCESSIBILITY_OVERLAY remains the permission-free fallback.
    val canUseAppOverlay =
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(service)
    added = if (source.isTamper && preferAccessibilityOverlay) {
      // TYPE_ACCESSIBILITY_OVERLAY is trusted by AOSP and stays visible even when
      // HIDE_NON_SYSTEM_OVERLAY_WINDOWS hides untrusted TYPE_APPLICATION_OVERLAY windows
      // (e.g. on Android's Accessibility "Use Habit" / "Turn off Habit?" screen).
      addView(view, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) ||
        (canUseAppOverlay &&
          addView(view, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY))
    } else if (canUseAppOverlay) {
      addView(view, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) ||
        addView(view, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    } else {
      addView(view, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) ||
        addView(view, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
    }
    if (added) {
      root = view
      view.requestFocus()
    } else {
      Log.w(TAG, "Could not show block overlay: both window types were refused")
    }
    handler.removeCallbacks(autoHide)
    handler.postDelayed(autoHide, AUTO_HIDE_MS)
    return added
  }

  /** True only while the view is really attached, never from a stale flag. */
  fun isShowing(): Boolean = added && root?.isAttachedToWindow == true

  private fun addView(view: View, windowType: Int): Boolean {
    if (windowType == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
      if (!Settings.canDrawOverlays(service)) return false
    }
    var flags =
      WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    // The tamper shield must never take key focus: the Settings dialog underneath (e.g.
    // MIUI's "Force stop?") has to receive GLOBAL_ACTION_BACK. Touches stay fully blocked
    // by the opaque view (no FLAG_NOT_TOUCHABLE), so the shield still covers every button.
    if (currentSource.isTamper) {
      flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    }
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT,
      WindowManager.LayoutParams.MATCH_PARENT,
      windowType,
      flags,
      PixelFormat.TRANSLUCENT
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        layoutInDisplayCutoutMode =
          WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      }
    }
    return try {
      view.visibility = View.VISIBLE
      windowManager.addView(view, params)
      true
    } catch (error: Throwable) {
      Log.w(TAG, "window type $windowType refused: ${error.message}")
      false
    }
  }

  /** Idempotent: whatever state the window is in afterwards, nothing is left attached. */
  fun hide() {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      hideOnMain()
    } else {
      handler.post { hideOnMain() }
    }
  }

  private fun hideOnMain() {
    handler.removeCallbacks(autoHide)
    // A hidden overlay owns nothing any more: clearing both latches here is what makes the
    // next block's "← Go back" live from the very first tap.
    backInFlight.set(false)
    dismissRequested = false
    val view = root
    if (view != null && added) {
      try {
        // removeViewImmediate tears the window down in this frame, so no lingering frame of
        // the block screen is left painted over the app the user returned to.
        windowManager.removeViewImmediate(view)
      } catch (error: Throwable) {
        Log.w(TAG, "Could not hide block overlay: ${error.message}")
      }
    }
    added = false
    root = null
  }

  private fun buildRoot(attemptsToday: Int, source: BlockSource): FrameLayout {
    val container = OverlayRoot(service)
    container.setBackgroundColor(BG)
    container.setFocusableInTouchMode(true)

    val scroll = ScrollView(service).apply {
      isFillViewport = true
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
      )
    }

    val content = LinearLayout(service).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
      setPadding(dp(20), dp(48), dp(20), dp(112))
      // WRAP_CONTENT lets fillViewport stretch and centre the card on tall screens while
      // still scrolling on short ones.
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.WRAP_CONTENT
      )
    }

    val card = LinearLayout(service).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER_HORIZONTAL
      setPadding(dp(24), dp(24), dp(24), dp(24))
      background = rounded(RAISED, 28, 1, BORDER)
    }

    card.addView(badge())

    card.addView(
      label("Blocked by Habit", 22f, TITLE, Typeface.DEFAULT_BOLD).apply {
        gravity = Gravity.CENTER
        setPadding(0, dp(18), 0, 0)
        setLineSpacing(dp(2).toFloat(), 1f)
      }
    )

    // 12 dp of vertical breathing room keeps the pill clear of the title, always.
    card.addView(
      sourceChip(source),
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(12) }
    )

    card.addView(
      label(
        when {
          source.isTamper ->
            "Habit is locked. Unlock inside the Habit app before changing system settings."
          source.isIncognito -> "Incognito & private tabs are blocked by Habit."
          source.isAi -> "Habit closed this screen to protect you."
          else -> "Habit closed this page to protect you."
        },
        14f,
        BODY,
        Typeface.DEFAULT
      ).apply {
        gravity = Gravity.CENTER
        setPadding(0, dp(16), 0, 0)
        setLineSpacing(dp(4).toFloat(), 1f)
      }
    )

    card.addView(
      attemptsCard(attemptsToday),
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(20) }
    )

    card.addView(
      goBackButton(),
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(20) }
    )

    content.addView(
      card,
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      )
    )

    scroll.addView(content)
    container.addView(scroll)
    container.addView(
      footer(source),
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT,
        FrameLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        bottomMargin = dp(40)
      }
    )
    return container
  }

  private fun sourceChip(source: BlockSource): View {
    val text = when {
      source.isTamper -> "• TAMPER SHIELD"
      source.isIncognito -> "• INCOGNITO BLOCKED"
      source.isAi -> "• AI • ${source.appLabel?.uppercase() ?: "APP"}"
      else -> "• BROWSER"
    }
    val chip = label(text, 11f, AMBER, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)).apply {
      letterSpacing = 0.08f
      setPadding(dp(12), dp(6), dp(12), dp(6))
      background = rounded(AMBER_SOFT, 100, 1, AMBER)
    }
    return LinearLayout(service).apply {
      gravity = Gravity.CENTER
      addView(chip)
    }
  }

  private fun attemptsCard(attemptsToday: Int): View {
    val row = LinearLayout(service).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(14), dp(13), dp(14), dp(13))
      background = rounded(WELL, 16)
    }

    row.addView(
      MetricIconView(service),
      LinearLayout.LayoutParams(dp(20), dp(20))
    )

    row.addView(
      label("BLOCKED ATTEMPTS TODAY", 11f, BODY, Typeface.MONOSPACE).apply {
        letterSpacing = 0.06f
        setPadding(dp(10), 0, dp(12), 0)
      },
      LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        gravity = Gravity.CENTER_VERTICAL
      }
    )

    val count = label(attemptsToday.toString(), 20f, AMBER, Typeface.DEFAULT_BOLD).apply {
      gravity = Gravity.CENTER_VERTICAL
    }
    row.addView(
      count,
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { gravity = Gravity.CENTER_VERTICAL }
    )
    return row
  }

  private fun goBackButton(): View {
    return label(GO_BACK_LABEL, 16f, BUTTON_TEXT, Typeface.DEFAULT_BOLD).apply {
      goBackLabel = this
      gravity = Gravity.CENTER
      setPadding(dp(24), dp(16), dp(24), dp(16))
      background = rounded(AMBER, 20)
      isClickable = true
      isFocusable = false
      isFocusableInTouchMode = false
      contentDescription = "Go back to the previous screen"
      setOnTouchListener { view, event ->
        when (event.action) {
          MotionEvent.ACTION_DOWN -> {
            // Dismiss on the press itself, not on the release: waiting for an ACTION_UP
            // inside strict bounds dropped real taps whenever the thumb drifted a few
            // pixels or HyperOS sent an ACTION_CANCEL after the unlock, so the user had to
            // tap several times before "← Go back" did anything.
            view.parent?.requestDisallowInterceptTouchEvent(true)
            view.alpha = 0.78f
            // Instant visual confirmation: the window teardown and the Home transition take
            // a few frames, and without this the press looked ignored until the screen
            // finally vanished. showOnMain() puts the label back on every new block.
            (view as? TextView)?.text = CLOSING_LABEL
            view.performClick()
            goBack()
            true
          }
          MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            view.parent?.requestDisallowInterceptTouchEvent(false)
            view.alpha = 1f
            true
          }
          else -> false
        }
      }
      setOnKeyListener { _, keyCode, event ->
        if ((keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) &&
          event.action == KeyEvent.ACTION_UP
        ) {
          goBack()
          true
        } else {
          false
        }
      }
    }
  }

  private fun footer(source: BlockSource): View {
    val row = LinearLayout(service).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(4), dp(4), dp(4), dp(4))
    }
    row.addView(
      View(service).apply {
        background = rounded(GREEN, 100)
        layoutParams = LinearLayout.LayoutParams(dp(6), dp(6))
      }
    )
    row.addView(
      label(
        when {
          source.isTamper -> "TAMPER SHIELD ACTIVE"
          source.isIncognito -> "INCOGNITO BLOCKING ACTIVE"
          source.isAi -> "ON-DEVICE MODEL PROTECTION"
          else -> "REAL-TIME PROTECTION ACTIVE"
        },
        9f,
        MUTED,
        Typeface.MONOSPACE
      ).apply {
        letterSpacing = 0.16f
        setPadding(dp(8), 0, 0, 0)
      }
    )
    return row
  }

  private fun badge(): View {
    // The visible badge is 64 dp; the extra 10 dp on each side leaves room for the glow.
    val view = ShieldBadgeView(service)
    view.layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
    view.contentDescription = "Habit shield"
    return view
  }

  /** 64 dp circular badge: amber border, soft amber glow, shield with a lock inside. */
  private inner class ShieldBadgeView(context: Context) : View(context) {
    // Hardware-accelerated glow: translucent ring strokes instead of a software shadow
    // layer, so the shield paints in the same frame as the opaque overlay (<5 ms).
    private val glowInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dpF(4f)
      color = Color.argb(80, 251, 191, 36)
    }
    private val glowMid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dpF(3f)
      color = Color.argb(52, 251, 191, 36)
    }
    private val glowOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dpF(2f)
      color = Color.argb(28, 251, 191, 36)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AMBER_DEEP }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dpF(1.5f)
      color = AMBER
    }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dpF(1.8f)
      strokeCap = Paint.Cap.ROUND
      strokeJoin = Paint.Join.ROUND
      color = AMBER
    }
    private val shield = Path()
    private val shackle = RectF()

    override fun onDraw(canvas: Canvas) {
      val center = width / 2f
      val radius = center - dpF(10f)
      val diameter = radius * 2f

      canvas.drawCircle(center, center, radius + dpF(4f), glowOuter)
      canvas.drawCircle(center, center, radius + dpF(2f), glowMid)
      canvas.drawCircle(center, center, radius, glowInner)
      canvas.drawCircle(center, center, radius, fill)
      canvas.drawCircle(center, center, radius, ring)

      val halfWidth = diameter * 0.15f
      val height = diameter * 0.21f
      val top = center - height * 0.52f
      shield.reset()
      shield.moveTo(center - halfWidth, top)
      shield.lineTo(center + halfWidth, top)
      shield.lineTo(center + halfWidth, top + height * 0.52f)
      shield.quadTo(center + halfWidth, top + height * 0.86f, center, top + height)
      shield.quadTo(center - halfWidth, top + height * 0.86f, center - halfWidth, top + height * 0.52f)
      shield.close()
      canvas.drawPath(shield, mark)

      // Small lock inside the shield.
      val bodyWidth = diameter * 0.14f
      val bodyHeight = diameter * 0.11f
      val bodyTop = center + diameter * 0.01f
      canvas.drawRoundRect(
        center - bodyWidth / 2f,
        bodyTop,
        center + bodyWidth / 2f,
        bodyTop + bodyHeight,
        dpF(1.5f),
        dpF(1.5f),
        mark
      )
      shackle.set(
        center - bodyWidth * 0.32f,
        bodyTop - bodyHeight * 0.95f,
        center + bodyWidth * 0.32f,
        bodyTop + bodyHeight * 0.4f
      )
      canvas.drawArc(shackle, 180f, 180f, false, mark)
    }
  }

  /** Tiny rounded-square "blocked" glyph shown at the left of the metric well. */
  private inner class MetricIconView(context: Context) : View(context) {
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dpF(1.2f)
      color = MUTED
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.FILL
      color = AMBER
    }

    override fun onDraw(canvas: Canvas) {
      val inset = dpF(2f)
      canvas.drawRoundRect(
        inset,
        inset,
        width - inset,
        height - inset,
        dpF(4f),
        dpF(4f),
        outline
      )
      canvas.drawCircle(width / 2f, height / 2f, dpF(1.6f), dot)
    }
  }

  private fun label(text: String, sizeSp: Float, color: Int, typeface: Typeface): TextView {
    return TextView(service).apply {
      this.text = text
      setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
      setTextColor(color)
      this.typeface = typeface
      includeFontPadding = false
    }
  }

  private fun rounded(color: Int, radiusDp: Int): GradientDrawable {
    return GradientDrawable().apply {
      shape = GradientDrawable.RECTANGLE
      setColor(color)
      cornerRadius = dp(radiusDp).toFloat()
    }
  }

  private fun rounded(color: Int, radiusDp: Int, strokeDp: Int, strokeColor: Int): GradientDrawable {
    return rounded(color, radiusDp).apply {
      setStroke(dp(strokeDp), strokeColor)
    }
  }

  private fun dp(value: Int): Int {
    return (value * service.resources.displayMetrics.density).toInt()
  }

  private fun dpF(value: Float): Float {
    return value * service.resources.displayMetrics.density
  }

  /** Stops the auto-dismiss timer without removing the window (used while leaving). */
  fun cancelAutoHide() {
    handler.removeCallbacks(autoHide)
  }

  private fun goBack() {
    // Only one dismiss can be in flight: the button tap, the Back gesture and the key
    // fallback can all arrive in the same frame, and the second one must not fire Home or
    // hide the overlay twice.
    if (!backInFlight.compareAndSet(false, true)) return
    dismissRequested = true
    // Home is fired first and the overlay stays attached for 180 ms afterwards, so the
    // browser underneath is never flashed before the launcher takes the screen. Never a
    // global Back: the blocked tab was overwritten with the safe page, so Back would reopen
    // the adult page from that tab's history, and Home is where the user asked to be left.
    try {
      HabitGuard.dismissAndGoHome()
    } catch (error: Throwable) {
      // Release the latch so a failed dismiss cannot leave the button dead for good.
      backInFlight.set(false)
      Log.w(TAG, "Overlay back action failed: ${error.message}")
    }
  }

  /** Swallows the system back gesture while the block screen is visible. */
  private inner class OverlayRoot(context: Context) : FrameLayout(context) {
    private val backCallback: OnBackInvokedCallback? =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        OnBackInvokedCallback {
          if (!currentSource.isTamper) goBack()
        }
      } else {
        null
      }

    override fun onAttachedToWindow() {
      super.onAttachedToWindow()
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val callback = backCallback
        if (callback != null) {
          findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            callback
          )
        }
      }
    }

    override fun onDetachedFromWindow() {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        try {
          val callback = backCallback
          if (callback != null) {
            findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback)
          }
        } catch (error: Throwable) {
          Log.w(TAG, "Back callback unregister failed: ${error.message}")
        }
      }
      super.onDetachedFromWindow()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
      if (event.keyCode == KeyEvent.KEYCODE_BACK) {
        // The tamper shield must outlive the escape pulses fired at it: a swallowed Back
        // belongs to the Settings page being closed underneath, never to the shield itself.
        if (!currentSource.isTamper && event.action == KeyEvent.ACTION_UP) goBack()
        return true
      }
      return super.dispatchKeyEvent(event)
    }
  }

  companion object {
    private const val TAG = "HabitOverlay"
    private const val AUTO_HIDE_MS = 25_000L
    private const val GO_BACK_LABEL = "←  Go back"
    private const val CLOSING_LABEL = "Closing..."

    private val BG = Color.rgb(16, 17, 20)
    private val RAISED = Color.rgb(18, 20, 23)
    private val WELL = Color.rgb(13, 14, 16)
    private val AMBER = Color.rgb(251, 191, 36)
    private val AMBER_SOFT = Color.argb(38, 251, 191, 36)
    private val AMBER_DEEP = Color.argb(46, 251, 191, 36)
    private val BORDER = Color.argb(31, 255, 255, 255)
    private val TITLE = Color.rgb(242, 242, 244)
    private val BODY = Color.rgb(154, 156, 166)
    private val MUTED = Color.rgb(94, 96, 106)
    private val GREEN = Color.rgb(52, 211, 153)
    private val BUTTON_TEXT = Color.rgb(16, 17, 20)
  }
}
