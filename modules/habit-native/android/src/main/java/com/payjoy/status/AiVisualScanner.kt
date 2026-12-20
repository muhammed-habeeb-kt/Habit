package com.payjoy.status

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.min

/**
 * On-device NSFW screenshot cascade.
 *
 * A fresh frame every single second while a watched app is in front, and only one frame in
 * flight:
 *  - Stage 1 (TFLite MobileNetV2, 224x224, XNNPACK + fp16) scores three squares cut from
 *    the app's central media viewport, and stage 2 (ONNX NudeNet 320n, 320x320) adds
 *    explicit-body detections on the tiles stage 1 found suspicious.
 *  - Blocking is instant: the first positive frame closes the app, so a fast scroll past 18+
 *    media and a two-second clip are caught. The media-viewport crop, the NudeNet box-size
 *    filter and the skin / Hentai gates are what keep avatars, chat-list thumbnails and dark
 *    UI from ever scoring positive.
 *  - There is no "screen did not change" gate and no adaptive slow-down: every tick takes a
 *    screenshot and classifies it, so a still explicit image is re-scored every second and
 *    the loop can never fall behind the content.
 *
 * No image is ever written to disk: only numeric per-frame diagnostic rows through
 * [AiDiagCsvLogger]. Every frame always blocks for real: the calibration recorder is gone,
 * so there is no dry-run switch left to suppress a block screen. Every bitmap and hardware
 * buffer is released in a `finally` block, and models are loaded lazily on the scanner
 * thread.
 *
 * Every failure is recorded instead of swallowed: the foreground notification reads
 * [summary] and the bridge exposes [statusMap], so a screenshot error, a broken model or a
 * missing permission is visible on the phone instead of looking like "nothing happens".
 */
object AiVisualScanner {
  private const val TAG = "AiVisualScanner"

  private const val STAGE1_THREADS = 4
  /** NSFW MobileNetV2 output: drawings, hentai, neutral, porn, sexy. */
  private const val STAGE1_CLASSES = 5
  /** Retry a failed model load after this long instead of giving up for the session. */
  private const val MODEL_RETRY_MS = 15_000L
  /**
   * A screenshot callback that never arrives (HyperOS drops one now and then) would keep
   * [isProcessing] true and the cascade would analyse zero frames while it waits. After
   * this long the frame is abandoned: its pixels are dropped, the in-flight guard is
   * released and the next 1 s tick fires a fresh capture, so the scanner is never blind
   * for longer than one capture interval.
   */
  private const val FRAME_TIMEOUT_MS = 1_200L
  /** The worker may take longer than the screenshot timeout (model inference), but a hung
   * worker thread must still be abandoned instead of freezing the whole scanner. */
  private const val WORKER_TIMEOUT_MS = 3_500L
  /**
   * A tick can land a few milliseconds early (a rescheduled watchdog tick, a late capture
   * start). Instead of burning the whole tick — two blind seconds — the exact remainder of
   * the interval is waited out with this slack on top, so the loop keeps its 1 s rhythm.
   */
  private const val SCHEDULE_SLACK_MS = 8L
  /** Re-check a busy scanner quickly once its in-flight frame has been released. */
  private const val FRAME_RETRY_MS = 120L

  /** NudeNet class indices that matter: explicit exposed body parts only. */
  private val EXPOSED_CLASS_INDICES = intArrayOf(2, 3, 4, 6, 14)
  /**
   * The 18 NudeNet labels in model order, so a result can name the winning class instead
   * of only its index. Covered classes and faces are listed but never scored.
   */
  private val NUDE_CLASS_NAMES = arrayOf(
    "FEMALE_GENITALIA_COVERED",
    "FACE_FEMALE",
    "BUTTOCKS_EXPOSED",
    "FEMALE_BREAST_EXPOSED",
    "FEMALE_GENITALIA_EXPOSED",
    "MALE_BREAST_EXPOSED",
    "ANUS_EXPOSED",
    "FEET_EXPOSED",
    "BELLY_COVERED",
    "FEET_COVERED",
    "ARMPITS_COVERED",
    "ARMPITS_EXPOSED",
    "FACE_MALE",
    "BELLY_EXPOSED",
    "MALE_GENITALIA_EXPOSED",
    "ANUS_COVERED",
    "BUTTOCKS_COVERED",
    "MALE_GENITALIA_COVERED"
  )
  /** Tile names in the order the squares are cut (center first), used in the verdict reason. */
  private val TILE_NAMES = arrayOf("center", "top", "bottom")
  /** A crop rectangle smaller than this (either axis) is not a usable window. */
  private const val MIN_TILE_PX = 24
  /** YOLOv8 output rows: 4 box coordinates, then one row per class. */
  private const val YOLO_BOX_ROWS = 4
  private const val YOLO_CLASS_COUNT = 18
  private const val YOLO_ROWS = YOLO_BOX_ROWS + YOLO_CLASS_COUNT

  private const val STAGE1_PIXELS =
    AiCascadeConfig.STAGE1_INPUT_SIZE * AiCascadeConfig.STAGE1_INPUT_SIZE
  private const val STAGE2_PIXELS =
    AiCascadeConfig.STAGE2_INPUT_SIZE * AiCascadeConfig.STAGE2_INPUT_SIZE
  private const val STAGE1_BYTES = STAGE1_PIXELS * 3 * 4
  private const val STAGE2_BYTES = STAGE2_PIXELS * 3 * 4
  /** Per-capture diagnostics for one CSV row; only one frame is in flight at a time. */
  private class FrameDiag(
    val generation: Int,
    val gapMs: Long,
    val captureStartAt: Long
  ) {
    @Volatile var capMs: Long = 0L
    @Volatile var totalMs: Long = 0L
    @Volatile var s1Ms: Long = 0L
    @Volatile var s2Ms: Long = 0L
    @Volatile var tiles: Int = 0
    @Volatile var staticScreen: Boolean = false
    @Volatile var s1Score: Float = 0f
    @Volatile var s1Porn: Float = 0f
    @Volatile var s1Sexy: Float = 0f
    @Volatile var s1Hentai: Float = 0f
    @Volatile var skin: Float = 0f
    @Volatile var s2Score: Float = 0f
    @Volatile var s2Class: String? = null
    @Volatile var error: String? = null
  }

  private val timerThread = HandlerThread("habit-ai-timer").apply { start() }
  private val timerHandler = Handler(timerThread.looper)
  private val captureCallbackExecutor: ExecutorService =
    Executors.newSingleThreadExecutor { Thread(it, "habit-ai-cap").apply { isDaemon = true } }
  @Volatile private var worker: ExecutorService = newWorker()

  private fun newWorker(): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "habit-ai-cascade").apply { isDaemon = true }
  }

  /** One capture + inference in flight; a tick that arrives meanwhile is dropped. */
  private val isProcessing = AtomicBoolean(false)
  /** When the in-flight capture started, so the 800 ms watchdog can judge it. */
  @Volatile private var processingSince = 0L
  /** True once onSuccess handed the frame to the worker, so the watchdog uses the longer
   * worker timeout while inference runs. */
  @Volatile private var inWorker = false
  /**
   * Bumped for every capture and for every frame that is abandoned (the 800 ms watchdog
   * fired, or the loop stopped). A callback with a stale generation releases its buffer and
   * is otherwise ignored, so it can never analyse an outdated screen or clear the next
   * capture's in-flight guard.
   */
  private val captureGeneration = AtomicInteger(0)
  @Volatile private var running = false
  @Volatile private var activePackage: String? = null
  /** Monitored website that armed this loop inside a browser, or null for a watched app. */
  @Volatile private var activeDomain: String? = null
  @Volatile private var activeService: AccessibilityService? = null
  /**
   * On-screen rectangle of the watched floating / split window, in display pixels. Null
   * means the full screen, which keeps the classic three-tile crop.
   */
  @Volatile private var activeBounds: Rect? = null
  /**
   * True when the service already knows the display is shared (a split-screen divider) or the
   * watched window is a floating one. A block then also closes the window itself.
   */
  @Volatile private var multiWindowLayout = false
  /**
   * Media viewer layout: when true, full-screen windows use a wide media viewport and one
   * centred square tile instead of three overlapping squares.
   */
  @Volatile private var mediaViewerMode = false

  /** Application context for diagnostic rows written from any thread. */
  @Volatile private var diagContext: Context? = null
  /** Start of the previous capture, used only for the diagnostic gap column. */
  @Volatile private var lastCaptureStartAt = 0L
  /** Timing of the single in-flight frame, or null when none is being captured. */
  @Volatile private var activeFrame: FrameDiag? = null

  @Volatile private var lastCaptureAt = 0L
  /**
   * Adaptive cadence state: whether the last frame was safe and the screen had not changed
   * (so a static safe screen can be sampled more slowly).
   */
  @Volatile private var lastFrameWasSafe = false
  @Volatile private var lastFrameWasStatic = false
  /** 16x16 screen signature of the previous frame, used by the worker thread only. */
  private var prevScreenSig: IntArray? = null
  /** Consecutive safe static frames skipped without running the models. */
  @Volatile private var staticSkipStreak = 0
  /**
   * Positives seen in a row. The project rule is an instant 1-frame block, so this reaches
   * [AiCascadeConfig.CONFIRM_FRAMES] on the first positive frame; it is still counted and
   * reset so a future confirmation level keeps working unchanged.
   */
  @Volatile private var consecutivePositiveFrames = 0

  // region diagnostics
  @Volatile private var appLabel: String? = null
  @Volatile private var frameCount = 0
  @Volatile private var blockCount = 0
  @Volatile private var lastStage1Score = 0f
  @Volatile private var lastStage2Score = 0f
  @Volatile private var lastVerdict = "idle"
  @Volatile private var lastFrameAt = 0L
  @Volatile private var lastError: String? = null
  @Volatile private var lastErrorAt = 0L
  @Volatile private var modelError: String? = null
  @Volatile private var stage1Info: String? = null
  @Volatile private var stage2Info: String? = null
  // endregion

  /** Reused on the single scanner thread so a frame allocates no pixel arrays. */
  private val stage1Pixels = IntArray(STAGE1_PIXELS)
  private val stage2Pixels = IntArray(STAGE2_PIXELS)
  /** Reused worker-thread buffer for the raw NudeNet output tensor. */
  private var stage2OutputScratch = FloatArray(0)

  private var stage1: Interpreter? = null
  private var stage1Input: ByteBuffer? = null
  private var ortEnv: OrtEnvironment? = null
  private var stage2: OrtSession? = null
  private var stage2Input: ByteBuffer? = null

  @Volatile private var modelsReady = false
  @Volatile private var modelsFailedAt = 0L

  /**
   * The loop is a strict 1 s rhythm, and no tick is ever wasted: a tick that arrives before
   * the interval has really elapsed (a rescheduled watchdog tick, or a capture that started
   * late) waits out exactly the remaining milliseconds instead of dropping the frame, and a
   * tick that finds a frame still in flight comes back as soon as that frame is released.
   */
  private val tick = object : Runnable {
    override fun run() {
      if (!running) return
      val now = SystemClock.elapsedRealtime()
      val since = now - lastCaptureAt
      val interval = currentIntervalMs()
      if (since < interval) {
        // Android also refuses two screenshots inside one second, so this wait is the only
        // correct move; dropping the tick would blind the scanner for two seconds.
        timerHandler.postDelayed(
          this,
          interval - since + SCHEDULE_SLACK_MS
        )
        return
      }
      val started = captureFrame()
      if (!running) return
      val delay = when {
        // Next capture exactly one interval after this one started.
        started -> (currentIntervalMs() -
          (SystemClock.elapsedRealtime() - lastCaptureAt)).coerceAtLeast(0L)
        // A frame is still in flight: come back as soon as it is released, and the interval
        // guard above then waits out whatever is left of the second.
        isProcessing.get() -> FRAME_RETRY_MS
        else -> currentIntervalMs()
      }
      timerHandler.postDelayed(this, delay)
    }
  }

  /**
   * HyperOS drops a `takeScreenshot` callback now and then. The watchdog runs on the main
   * thread 800 ms after every capture starts, so a dropped frame is abandoned on time
   * instead of waiting for the next tick.
   */
  private val frameWatchdog = object : Runnable {
    override fun run() {
      if (!isProcessing.get()) return
      val startedAt = processingSince
      if (startedAt == 0L) return
      val timeout = if (inWorker) WORKER_TIMEOUT_MS else FRAME_TIMEOUT_MS
      if (SystemClock.elapsedRealtime() - startedAt < timeout) return
      abandonFrame(
        if (inWorker) "worker timed out after ${WORKER_TIMEOUT_MS} ms; retrying"
        else "screenshot callback timed out after ${FRAME_TIMEOUT_MS} ms; retrying"
      )
    }
  }

  /**
   * Gives up on the frame that is in flight right now: its late callback must not reach the
   * models or clear the next capture's lock, so its generation is invalidated first, then
   * the lock is released and the loop is put back on the fast 1 s rhythm so the next fresh
   * screenshot is taken as soon as the interval allows.
   */
  private fun abandonFrame(reason: String) {
    val frame = activeFrame
    val abandonPackage = activePackage
    val abandonContext = activeService?.applicationContext ?: diagContext
    activeFrame = null
    captureGeneration.incrementAndGet()
    val replaceWorker = inWorker
    inWorker = false
    if (replaceWorker) {
      // The old worker thread is hung inside inference: never call close() on its models
      // (that would block on the hung thread), just drop references so the fresh worker
      // loads clean models.
      worker = newWorker()
      modelsReady = false
      stage1 = null
      stage2 = null
    }
    processingSince = 0L
    isProcessing.set(false)
    if (running) {
      // Put the loop back on the 1 s rhythm now instead of waiting for a stale callback.
      timerHandler.removeCallbacks(tick)
      val wait = (currentIntervalMs() -
        (SystemClock.elapsedRealtime() - lastCaptureAt)).coerceAtLeast(0L)
      timerHandler.postDelayed(tick, wait)
    }
    if (abandonContext != null) {
      val capMs = if (frame != null) {
        (SystemClock.elapsedRealtime() - frame.captureStartAt).coerceAtLeast(0L)
      } else {
        0L
      }
      logDiag(
        context = abandonContext,
        event = "error",
        pkg = abandonPackage,
        gapMs = frame?.gapMs ?: 0L,
        capMs = capMs,
        verdict = lastVerdict,
        error = reason
      )
    }
    recordError(reason)
  }

  /**
   * Called on user interaction (tap, scroll, window change): marks the screen as freshly
   * changed so the static interval no longer applies, and moves the next tick up to now (or
   * the remainder of the current interval) instead of waiting out the slow static interval.
   */
  fun wakeOnInteraction() {
    staticSkipStreak = 0
    if (isProcessing.get() && processingSince != 0L &&
      SystemClock.elapsedRealtime() - processingSince > 4_000L
    ) {
      abandonFrame("stale lock recovered")
      return
    }
    if (!running || !lastFrameWasStatic) return
    lastFrameWasStatic = false
    val remaining = currentIntervalMs() -
      (SystemClock.elapsedRealtime() - lastCaptureAt)
    timerHandler.removeCallbacks(tick)
    if (remaining <= 0L) {
      timerHandler.post(tick)
    } else {
      timerHandler.postDelayed(tick, remaining + SCHEDULE_SLACK_MS)
    }
  }

  /** The capture interval for the current moment: static-safe or normal. */
  private fun currentIntervalMs(): Long {
    if (lastFrameWasSafe && lastFrameWasStatic) return AiCascadeConfig.STATIC_INTERVAL_MS
    return AiCascadeConfig.NORMAL_INTERVAL_MS
  }

  val isRunning: Boolean
    get() = running

  fun isRunningFor(pkg: String, domain: String? = null): Boolean =
    running && activePackage == pkg && activeDomain == domain

  /** True while the loop belongs to [pkg], whatever app or website armed it. */
  fun isRunningForPackage(pkg: String): Boolean = running && activePackage == pkg

  /** The website a running browser loop belongs to, or null for an app loop. */
  fun runningDomain(): String? = if (running) activeDomain else null

  /**
   * Starts (or keeps) the loop for [packageName]. The caller has already checked that
   * protection is on, AI monitoring is enabled and either the app is selected or
   * [domain] is one of the watched websites open in that browser.
   *
   * [windowBounds] is the watched window's on-screen rectangle when it is not the focused
   * full-screen app (a freeform floating window or a split-screen half). The scanner crops
   * to it, so the rest of the display is never classified.
   */
  fun start(
    service: AccessibilityService,
    packageName: String,
    domain: String? = null,
    windowBounds: Rect? = null,
    floatingLayout: Boolean = false
  ) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
      recordError("Screenshots need Android 11 or newer")
      return
    }
    if (running && activePackage == packageName && activeService === service &&
      activeDomain == domain
    ) {
      // Same window target: only its rectangle can have changed (a dragged floating
      // window). No restart, so the cascade never loses its frame history.
      activeBounds = windowBounds?.let { Rect(it) }
      multiWindowLayout = floatingLayout
      return
    }

    activeService = service
    activePackage = packageName
    activeDomain = domain
    activeBounds = windowBounds?.let { Rect(it) }
    multiWindowLayout = floatingLayout
    diagContext = service.applicationContext
    lastCaptureStartAt = 0L
    activeFrame = null
    // A website block names the site (`• AI • TELEGRAM.ORG`); an app block names the app.
    appLabel = domain?.uppercase() ?: appLabelFor(service.applicationContext, packageName)
    // A frame from an earlier loop (or one the watchdog abandoned) must never block the
    // first capture of this one: its callback is stale, so it is invalidated here.
    timerHandler.removeCallbacks(frameWatchdog)
    captureGeneration.incrementAndGet()
    processingSince = 0L
    isProcessing.set(false)
    running = true
    lastFrameWasSafe = false
    lastFrameWasStatic = false
    staticSkipStreak = 0
    frameCount = 0
    consecutivePositiveFrames = 0
    lastVerdict = "starting"
    logDiag(
      context = service.applicationContext,
      event = "start",
      pkg = packageName,
      mediaViewer = mediaViewerMode,
      verdict = lastVerdict
    )
    timerHandler.removeCallbacks(tick)
    timerHandler.post(tick)
  }

  fun setMediaViewerMode(enabled: Boolean) {
    mediaViewerMode = enabled
  }

  /** Stops the loop and drops the borderline-frame memory. Safe from any thread. */
  fun stop(reason: String? = null) {
    val wasRunning = running
    val stopPackage = activePackage
    val stopMediaViewer = mediaViewerMode
    val stopStatic = lastFrameWasStatic
    val stopContext = activeService?.applicationContext ?: diagContext
    running = false
    timerHandler.removeCallbacks(tick)
    timerHandler.removeCallbacks(frameWatchdog)
    // Any callback still in flight belongs to a frame nobody wants any more, and its
    // generation guard means it will never release this lock itself.
    captureGeneration.incrementAndGet()
    inWorker = false
    processingSince = 0L
    isProcessing.set(false)
    activeFrame = null
    lastCaptureStartAt = 0L
    activeService = null
    activePackage = null
    activeDomain = null
    activeBounds = null
    multiWindowLayout = false
    mediaViewerMode = false
    lastFrameWasSafe = false
    lastFrameWasStatic = false
    staticSkipStreak = 0
    consecutivePositiveFrames = 0
    if (!lastVerdict.startsWith("blocked") && lastVerdict != "idle") lastVerdict = "stopped"
    if (wasRunning && stopContext != null) {
      logDiag(
        context = stopContext,
        event = "stop",
        pkg = stopPackage,
        mediaViewer = stopMediaViewer,
        staticScreen = stopStatic,
        verdict = lastVerdict,
        error = reason
      )
    }
  }

  /** Called the moment the block screen appears: no point classifying a covered screen. */
  fun onOverlayShown() = stop()

  /**
   * Records a failure that happened outside the cascade (for example the block overlay was
   * refused by the launcher), so the phone shows the real reason instead of silence.
   */
  fun noteOverlayError(message: String) = recordError(message)

  /** Closes both interpreters once the accessibility connection goes away. */
  fun release() {
    stop()
    // Flip the flag before the close task runs so no later frame reuses a closed model.
    modelsReady = false
    modelsFailedAt = 0L
    worker.execute {
      closeModels()
      modelsReady = false
      modelsFailedAt = 0L
    }
  }

  // region status

  /**
   * Live diagnostics for the Apps tab card. Every value is a real observation of the
   * running scanner, not a stored setting.
   */
  fun statusMap(context: Context): Map<String, Any?> {
    val now = SystemClock.elapsedRealtime()
    val ai = try {
      HabitStore.aiSettings(context)
    } catch (error: Throwable) {
      null
    }
    val protectionEnabled = try {
      HabitStore.state(context).protectionEnabled
    } catch (error: Throwable) {
      true
    }
    return mapOf(
      "running" to running,
      "packageName" to activePackage,
      "appLabel" to appLabel,
      "frames" to frameCount,
      "captureIntervalMs" to AiCascadeConfig.CAPTURE_INTERVAL_MS,
      "blocks" to blockCount,
      "stage1Score" to lastStage1Score.toDouble(),
      "stage2Score" to lastStage2Score.toDouble(),
      "verdict" to lastVerdict,
      "modelsReady" to modelsReady,
      "modelError" to modelError,
      "stage1Model" to stage1Info,
      "stage2Model" to stage2Info,
      "lastError" to lastError,
      "lastErrorAgeMs" to ageOf(lastErrorAt, now),
      "lastFrameAgeMs" to ageOf(lastFrameAt, now),
      "screenshotSupported" to (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R),
      "accessibilityEnabled" to HabitAccessibilityService.isEnabled(context),
      "overlayAllowed" to canDrawOverlays(context),
      "monitoredApps" to (ai?.monitoredAppPackages?.size ?: 0),
      "aiEnabled" to (ai?.enabled ?: false),
      "protectionEnabled" to protectionEnabled
    )
  }

  /**
   * Live line for the persistent notification. Production text only: the watched app and
   * that the scanner is on, never the per-frame model scores (those would rewrite the
   * notification every second with debug numbers). A model that failed to load or a frame
   * error is still reported by name, so a broken scanner is never silent.
   */
  fun summary(): String? {
    val label = appLabel ?: activePackage ?: "app"
    val failure = modelError
    if (!modelsReady && failure != null) {
      return "AI Model Error: $failure"
    }
    val error = lastError
    if (error != null && ageOf(lastErrorAt, SystemClock.elapsedRealtime()) < 15_000) {
      return "AI error: $error"
    }
    if (!running) {
      return error?.let { "AI idle — last error: $it" }
    }
    return "Watching $label • AI protection on"
  }

  // endregion

  // region self-test

  /**
   * Runs both bundled models once on a generated bitmap (never on the screen) so the user
   * can prove the APK really contains two working models. Nothing is classified or stored.
   */
  fun selfTest(context: Context): Map<String, Any?> {
    val started = SystemClock.elapsedRealtime()
    // Wait for any in-flight capture so the reused buffers and interpreter are free.
    val waitUntil = started + 5_000
    while (isProcessing.get() && SystemClock.elapsedRealtime() < waitUntil) {
      Thread.sleep(20)
    }
    val latch = CountDownLatch(1)
    var result: Map<String, Any?>? = null
    worker.execute {
      result = runSelfTest(context)
      latch.countDown()
    }
    if (!latch.await(60, TimeUnit.SECONDS)) {
      return mapOf(
        "stage1Ok" to false,
        "stage1Score" to 0.0,
        "stage1Error" to "stage 1 self-test timed out",
        "stage2Ok" to false,
        "stage2Score" to 0.0,
        "stage2Error" to "stage 2 self-test timed out",
        "elapsedMs" to (SystemClock.elapsedRealtime() - started)
      )
    }
    return result ?: mapOf(
      "stage1Ok" to false,
      "stage1Score" to 0.0,
      "stage1Error" to "self-test produced no result",
      "stage2Ok" to false,
      "stage2Score" to 0.0,
      "stage2Error" to "self-test produced no result",
      "elapsedMs" to (SystemClock.elapsedRealtime() - started)
    )
  }

  private fun runSelfTest(context: Context): Map<String, Any?> {
    val started = SystemClock.elapsedRealtime()
    var stage1Ok = false
    var stage1Score = 0f
    var stage1Error: String? = null
    var stage2Ok = false
    var stage2Score = 0f
    var stage2Error: String? = null

    val ready = ensureModels(context)
    if (!ready) {
      stage1Error = modelError ?: "models could not be loaded"
      stage2Error = stage1Error

      return mapOf(
        "stage1Ok" to false,
        "stage1Score" to 0.0,
        "stage1Error" to stage1Error,
        "stage2Ok" to false,
        "stage2Score" to 0.0,
        "stage2Error" to stage2Error,
        "elapsedMs" to (SystemClock.elapsedRealtime() - started)
      )
    }

    val probe1 = probeBitmap(AiCascadeConfig.STAGE1_INPUT_SIZE)
    try {
      stage1Score = stage1Score(probe1, AiCascadeConfig.thresholds(context).sexyWeight)
      stage1Ok = true
    } catch (error: Throwable) {
      stage1Error = describe(error)
    } finally {
      recycle(probe1)
    }

    val probe2 = probeBitmap(AiCascadeConfig.STAGE2_INPUT_SIZE)
    try {
      stage2Score = stage2Score(probe2)
      stage2Ok = true
    } catch (error: Throwable) {
      stage2Error = describe(error)
    } finally {
      recycle(probe2)
    }

    return mapOf(
      "stage1Ok" to stage1Ok,
      "stage1Score" to stage1Score.toDouble(),
      "stage1Error" to stage1Error,
      "stage2Ok" to stage2Ok,
      "stage2Score" to stage2Score.toDouble(),
      "stage2Error" to stage2Error,
      "elapsedMs" to (SystemClock.elapsedRealtime() - started)
    )
  }

  /** Deterministic grey ramp; a neutral image the models can classify without a screen. */
  private fun probeBitmap(size: Int): Bitmap {
    val pixels = IntArray(size * size)
    for (y in 0 until size) {
      for (x in 0 until size) {
        val value = 40 + ((x * 3 + y * 2) % 160)
        pixels[y * size + x] = (0xFF shl 24) or (value shl 16) or (value shl 8) or value
      }
    }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
  }

  // endregion

  // region capture loop

  /** True when a capture was actually requested for this tick. */
  private fun captureFrame(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
    val service = activeService ?: run {
      stop()
      return false
    }
    val pkg = activePackage ?: run {
      stop()
      return false
    }

    if (!shouldScan(service, pkg, activeDomain)) {
      stop()
      return false
    }
    if (!isScreenInteractive(service)) return false

    val now = SystemClock.elapsedRealtime()
    if (now - lastCaptureAt < currentIntervalMs()) return false
    if (!isProcessing.compareAndSet(false, true)) return false
    processingSince = now
    lastCaptureAt = now
    val gapMs = if (lastCaptureStartAt != 0L) {
      (now - lastCaptureStartAt).coerceAtLeast(0L)
    } else {
      0L
    }
    lastCaptureStartAt = now
    // The watchdog and every callback share this generation: whoever abandons the frame
    // first invalidates the other's callback, so a dropped frame can never wedge the loop
    // or be analysed out of order.
    val generation = captureGeneration.incrementAndGet()
    val timing = FrameDiag(generation = generation, gapMs = gapMs, captureStartAt = now)
    activeFrame = timing
    timerHandler.removeCallbacks(frameWatchdog)
    timerHandler.postDelayed(frameWatchdog, FRAME_TIMEOUT_MS)

    try {
      service.takeScreenshot(
        Display.DEFAULT_DISPLAY,
        captureCallbackExecutor,
        object : AccessibilityService.TakeScreenshotCallback {
          override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
            if (generation != captureGeneration.get()) {
              // The watchdog already gave up on this frame: release its pixels, keep nothing.
              closeScreenshot(screenshot)
              return
            }
            inWorker = true
            processingSince = SystemClock.elapsedRealtime()
            timerHandler.removeCallbacks(frameWatchdog)
            timerHandler.postDelayed(frameWatchdog, WORKER_TIMEOUT_MS)
            worker.execute {
              if (generation != captureGeneration.get()) {
                closeScreenshot(screenshot)
                return@execute
              }
              handleScreenshot(pkg, screenshot, timing)
            }
          }

          override fun onFailure(errorCode: Int) {
            if (generation != captureGeneration.get()) return
            timerHandler.removeCallbacks(frameWatchdog)
            processingSince = 0L
            isProcessing.set(false)
            activeFrame = null
            val errorName = screenshotErrorName(errorCode)
            val capMs = (SystemClock.elapsedRealtime() - timing.captureStartAt)
              .coerceAtLeast(0L)
            logDiag(
              context = service.applicationContext,
              event = "error",
              pkg = pkg,
              mediaViewer = mediaViewerMode,
              gapMs = timing.gapMs,
              capMs = capMs,
              verdict = lastVerdict,
              error = "screenshot failed: $errorName"
            )
            // A refused frame is evidence too: inside a browser, the private-tab guard reads
            // the FLAG_SECURE refusal from this very capture, so a secure tab stays caught
            // even while the cascade owns Android's one-second screenshot quota.
            (activeService as? HabitAccessibilityService)
              ?.onScreenshotRefused(pkg, errorCode)
            if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
              // Asked too soon after the last capture; wait for the next tick silently.
              // lastCaptureAt is intentionally left unchanged: resetting it here put the
              // loop into a multi-second stall instead of keeping its original cadence.
              return
            }
            recordError("screenshot failed: $errorName")
          }
        }
      )
    } catch (error: Throwable) {
      timerHandler.removeCallbacks(frameWatchdog)
      if (generation == captureGeneration.get()) {
        processingSince = 0L
        isProcessing.set(false)
        activeFrame = null
      }
      val message = "takeScreenshot threw: ${describe(error)}"
      logDiag(
        context = service.applicationContext,
        event = "error",
        pkg = pkg,
        mediaViewer = mediaViewerMode,
        gapMs = gapMs,
        capMs = (SystemClock.elapsedRealtime() - timing.captureStartAt).coerceAtLeast(0L),
        verdict = lastVerdict,
        error = message
      )
      recordError(message)
    }
    return true
  }

  /** Releases a screenshot the watchdog already abandoned, so no hardware buffer leaks. */
  private fun closeScreenshot(screenshot: AccessibilityService.ScreenshotResult) {
    try {
      screenshot.hardwareBuffer.close()
    } catch (error: Throwable) {
      Log.w(TAG, "buffer close failed: ${error.message}")
    }
  }

  private fun handleScreenshot(
    pkg: String,
    screenshot: AccessibilityService.ScreenshotResult,
    timing: FrameDiag
  ) {
    var buffer: HardwareBuffer? = null
    var hardware: Bitmap? = null
    var screen: Bitmap? = null
    var logContext: Context? = null
    val handleStart = SystemClock.elapsedRealtime()
    try {
      val hardwareBuffer = screenshot.hardwareBuffer
      buffer = hardwareBuffer
      if (!isActive(pkg)) return
      val service = activeService ?: return
      val context = service.applicationContext
      logContext = context
      diagContext = context

      // HARDWARE bitmaps cannot be read pixel by pixel, so copy once to ARGB_8888.
      val hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
        ?: run {
          timing.error = "could not wrap the screenshot buffer"
          recordError("could not wrap the screenshot buffer")
          return
        }
      hardware = hardwareBitmap
      val softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
        ?: run {
          timing.error = "could not copy the screenshot into ARGB_8888"
          recordError("could not copy the screenshot into ARGB_8888")
          return
        }
      screen = softwareBitmap
      // Capture latency ends the moment the ARGB_8888 bitmap is ready to classify.
      timing.capMs = (SystemClock.elapsedRealtime() - timing.captureStartAt).coerceAtLeast(0L)

      // A frame that really arrived proves the screenshot capability, which is what lets the
      // private-tab guard read HyperOS's ambiguous error 2 as a FLAG_SECURE private tab.
      (service as? HabitAccessibilityService)?.onScreenshotCaptured()

      analyze(pkg, softwareBitmap, AiCascadeConfig.thresholds(context), timing)
    } catch (error: Throwable) {
      val message = "frame failed: ${describe(error)}"
      timing.error = message
      recordError(message)
    } finally {
      recycle(screen)
      recycle(hardware)
      try {
        buffer?.close()
      } catch (error: Throwable) {
        Log.w(TAG, "buffer close failed: ${error.message}")
      }
      timing.totalMs = (SystemClock.elapsedRealtime() - handleStart).coerceAtLeast(0L)
      val context = logContext ?: activeService?.applicationContext
      if (context != null) {
        logDiag(
          context = context,
          event = "frame",
          pkg = pkg,
          mediaViewer = mediaViewerMode,
          tiles = timing.tiles,
          staticScreen = timing.staticScreen,
          gapMs = timing.gapMs,
          capMs = timing.capMs,
          s1Ms = timing.s1Ms,
          s2Ms = timing.s2Ms,
          totalMs = timing.totalMs,
          s1Score = timing.s1Score,
          s1Porn = timing.s1Porn,
          s1Sexy = timing.s1Sexy,
          s1Hentai = timing.s1Hentai,
          skin = timing.skin,
          s2Score = timing.s2Score,
          s2Class = timing.s2Class,
          verdict = lastVerdict,
          error = timing.error
        )
      }
      // Whatever happened above (a throw, a block that stopped the loop, a model error),
      // this frame's pixels are gone and the in-flight guard must be free, otherwise the
      // scanner would stay wedged on `isProcessing = true` and never capture again. Only the
      // current generation may release the lock or cancel the watchdog: a late frame whose
      // worker was abandoned must never clear the next capture's lock.
      if (timing.generation == captureGeneration.get()) {
        timerHandler.removeCallbacks(frameWatchdog)
        inWorker = false
        processingSince = 0L
        isProcessing.set(false)
        if (running && !lastFrameWasStatic) {
          val remaining = currentIntervalMs() -
            (SystemClock.elapsedRealtime() - lastCaptureAt)
          timerHandler.removeCallbacks(tick)
          if (remaining <= 0L) {
            timerHandler.post(tick)
          } else {
            timerHandler.postDelayed(tick, remaining + SCHEDULE_SLACK_MS)
          }
        }
      }
    }
  }

  private fun analyze(
    pkg: String,
    screen: Bitmap,
    thresholds: AiCascadeConfig.Thresholds,
    timing: FrameDiag
  ) {
    val service = activeService ?: return
    val context = service.applicationContext

    // 16x16 screen signature sampled only inside the app viewport (top status-bar speeds
    // and the clock excluded). A static safe screen skips model runs for a short streak.
    val sig = screenSignature(screen)
    val prev = prevScreenSig
    lastFrameWasStatic = prev != null && signaturesMatch(prev, sig)
    prevScreenSig = sig
    timing.staticScreen = lastFrameWasStatic

    if (lastFrameWasSafe && lastFrameWasStatic && staticSkipStreak < 2) {
      staticSkipStreak += 1
      lastVerdict = "static-skip"
      logDiag(
        context = context,
        event = "static_skip",
        pkg = pkg,
        staticScreen = true,
        verdict = lastVerdict
      )
      return
    }
    staticSkipStreak = 0

    if (!ensureModels(context)) {
      // Keep the loop alive: the model load is retried, and the notification shows why.
      lastVerdict = "model error"
      timing.error = modelError ?: "models not ready"
      return
    }

    // Only the watched media area is classified: the central viewport as three squares for
    // a full-screen window, or the floating / split window's own rectangle.
    val plan = planTiles(screen)
    val tiles = ArrayList<Bitmap>(plan.rects.size)
    val tileNames = ArrayList<String>(plan.rects.size)

    try {
      // Every crop goes through safeCrop, which clamps the rectangle into the real bitmap
      // before Bitmap.createBitmap runs, so a stale or unscaled window rectangle can never
      // throw IllegalArgumentException.
      for (index in plan.rects.indices) {
        val tile = safeCrop(screen, plan.rects[index]) ?: continue
        tiles.add(tile)
        tileNames.add(plan.names.getOrElse(index) { "tile" })
      }
      timing.tiles = tiles.size

      // Skin gate: a text / code / dashboard tile has (almost) no human skin, so its stage 1
      // output is not evidence on its own. Such a tile can only be positive when NudeNet
      // actually sees an exposed body part.
      fun stage1Allowed(result: Stage1Result): Boolean =
        result.skinRatio >= AiCascadeConfig.SKIN_MIN_RATIO

      // Stage 1 `Hentai` alone is the second false-positive source (dark high-contrast UI).
      // It only counts at full confidence or when NudeNet backs it up.
      fun hentaiTrusted(output: FloatArray, nude: Float): Boolean =
        probability(output, 1) >= AiCascadeConfig.HENTAI_SOLO_TRUST ||
          nude >= AiCascadeConfig.HENTAI_NUDE_TRUST

      /** One reason line for the verdict, so the early and late blocks read the same. */
      fun describeTile(index: Int, result: Stage1Result, nudeScore: Float): String {
        val output = result.probabilities
        val hentai = if (hentaiTrusted(output, nudeScore)) probability(output, 1) else 0f
        val porn = probability(output, 3)
        val effective = porn + hentai + thresholds.sexyWeight * probability(output, 4)
        return "${tileNames.getOrElse(index) { "tile" }} stage1 ${format(effective)}," +
          " explicit ${format(porn + hentai)}, sexy ${format(probability(output, 4))}," +
          " nude ${format(nudeScore)}, skin ${format(result.skinRatio)}"
      }

      var strongest = 0f
      var nudeMax = 0f
      var reason: String? = null
      lastStage1Score = 0f
      lastStage2Score = 0f
      lastFrameAt = SystemClock.elapsedRealtime()
      frameCount += 1

      // Tiles are evaluated one-by-one, center first: the first tile that passes Stage 1
      // blocks on the spot, so a clear hit never spends time on the remaining tiles.
      val results = arrayOfNulls<Stage1Result>(tiles.size)
      var haveBestTile = false
      for (index in tiles.indices) {
        val s1Start = SystemClock.elapsedRealtime()
        val result = stage1Result(tiles[index])
        timing.s1Ms += (SystemClock.elapsedRealtime() - s1Start).coerceAtLeast(0L)
        results[index] = result
        val allowed = stage1Allowed(result)
        val output = result.probabilities
        val score = combinedStage1Score(output, thresholds.sexyWeight)
        if (!haveBestTile || score > timing.s1Score) {
          haveBestTile = true
          timing.s1Score = score
          timing.s1Porn = probability(output, 3)
          timing.s1Sexy = probability(output, 4)
          timing.s1Hentai = probability(output, 1)
          timing.skin = result.skinRatio
        }
        if (allowed && score > strongest) strongest = score
        lastStage1Score = strongest
        if (!allowed) continue
        val hentai = if (hentaiTrusted(output, 0f)) probability(output, 1) else 0f
        val porn = probability(output, 3)
        val explicit = porn + hentai
        val combined = explicit + thresholds.sexyWeight * probability(output, 4)
        val skinBacked = result.skinRatio >= AiCascadeConfig.HENTAI_SKIN_TRUST_RATIO &&
          (porn + probability(output, 1)) >= AiCascadeConfig.POSITIVE_SKIN_PORN_HENTAI
        val positive = combined >= AiCascadeConfig.POSITIVE_STAGE1_COMBINED ||
          explicit >= AiCascadeConfig.POSITIVE_STAGE1_EXPLICIT ||
          probability(output, 4) >= AiCascadeConfig.POSITIVE_STAGE1_SEXY ||
          skinBacked
        if (positive) {
          val tileReason = "stage1 ${describeTile(index, result, 0f)}"
          if (blockOnPositive(pkg, plan.floating, tileReason, 0f)) return
          if (reason == null) reason = tileReason
        }
      }

      // Stage 2 is additive and runs on at most the two highest-scoring gated tiles (center
      // first still breaks ties), so worst-case NudeNet latency is bounded; the first
      // positive tile blocks immediately instead of scoring the rest.
      val gatedTiles = ArrayList<Pair<Int, Float>>()
      for (index in tiles.indices) {
        val result = results[index] ?: continue
        val output = result.probabilities
        val score = combinedStage1Score(output, thresholds.sexyWeight)
        val gated = score >= AiCascadeConfig.STAGE2_GATE_SCORE ||
          probability(output, 3) >= AiCascadeConfig.STAGE2_GATE_PORN ||
          probability(output, 4) >= AiCascadeConfig.STAGE2_GATE_SEXY
        if (!gated) continue
        gatedTiles.add(index to score)
      }
      val stage2Order = gatedTiles
        .sortedByDescending { it.second }
        .take(2)
        .map { it.first }
      for (index in stage2Order) {
        val result = results[index] ?: continue
        val output = result.probabilities
        val s2Start = SystemClock.elapsedRealtime()
        val nude = stage2Detail(tiles[index])
        timing.s2Ms += (SystemClock.elapsedRealtime() - s2Start).coerceAtLeast(0L)
        val nudeScore = nude.score
        if (timing.s2Class == null || nudeScore > timing.s2Score) {
          timing.s2Score = nudeScore
          timing.s2Class = nude.className
        }
        if (nudeScore > nudeMax) nudeMax = nudeScore
        lastStage2Score = nudeMax
        val allowed = stage1Allowed(result)
        val positive = if (!allowed) {
          nudeScore >= AiCascadeConfig.SKINLESS_NUDE_CONFIRM
        } else {
          val hentai = if (hentaiTrusted(output, nudeScore)) probability(output, 1) else 0f
          val porn = probability(output, 3)
          val explicit = porn + hentai
          val combined = explicit + thresholds.sexyWeight * probability(output, 4)
          val skinBacked = result.skinRatio >= AiCascadeConfig.HENTAI_SKIN_TRUST_RATIO &&
            (porn + probability(output, 1)) >= AiCascadeConfig.POSITIVE_SKIN_PORN_HENTAI
          combined >= AiCascadeConfig.POSITIVE_STAGE1_COMBINED ||
            explicit >= AiCascadeConfig.POSITIVE_STAGE1_EXPLICIT ||
            probability(output, 4) >= AiCascadeConfig.POSITIVE_STAGE1_SEXY ||
            skinBacked ||
            nudeScore >= AiCascadeConfig.POSITIVE_NUDE
        }
        if (positive) {
          val tileReason = "nudenet ${describeTile(index, result, nudeScore)}"
          if (blockOnPositive(pkg, plan.floating, tileReason, nudeScore)) return
          if (reason == null) reason = tileReason
        }
      }

      if (reason == null) {
        lastFrameWasSafe = true
        consecutivePositiveFrames = 0
        lastVerdict = "safe (stage1 ${format(strongest)}, nudenet ${format(nudeMax)})"
      }
    } finally {
      for (tile in tiles) recycle(tile)
    }
  }

  /**
   * Handles one positive tile: increments the confirmation counter and, once the project's
   * confirmation level is reached, fails safe and blocks immediately. Returns true when the
   * caller must return (the block was triggered).
   */
  private fun blockOnPositive(
    pkg: String,
    floating: Boolean,
    reason: String,
    nudeScore: Float
  ): Boolean {
    consecutivePositiveFrames += 1
    if (consecutivePositiveFrames >= AiCascadeConfig.CONFIRM_FRAMES) {
      lastFrameWasSafe = false
      if (nudeScore > lastStage2Score) lastStage2Score = nudeScore
      blockCount += 1
      lastVerdict = "blocked (${consecutivePositiveFrames} frames: $reason)"
      triggerBlock(pkg, floating)
      return true
    }
    lastVerdict =
      "confirming $consecutivePositiveFrames/${AiCascadeConfig.CONFIRM_FRAMES} ($reason)"
    return false
  }

  /**
   * Samples a 16x16 grid of RGB values only inside the app viewport: x from 4% to 96% of
   * width, y from 14% to 88% of height, so top status-bar network speeds and the clock
   * never count as movement.
   */
  private fun screenSignature(screen: Bitmap): IntArray {
    val grid = 16
    val sig = IntArray(grid * grid)
    val width = screen.width.coerceAtLeast(1)
    val height = screen.height.coerceAtLeast(1)
    val x0 = (width * 0.04f).toInt().coerceIn(0, width - 1)
    val x1 = (width * 0.96f).toInt().coerceIn(x0, width - 1)
    val y0 = (height * 0.14f).toInt().coerceIn(0, height - 1)
    val y1 = (height * 0.88f).toInt().coerceIn(y0, height - 1)
    for (row in 0 until grid) {
      val y = y0 + row * (y1 - y0) / (grid - 1)
      for (col in 0 until grid) {
        val x = x0 + col * (x1 - x0) / (grid - 1)
        sig[row * grid + col] = screen.getPixel(x, y) and 0x00FFFFFF
      }
    }
    return sig
  }

  /** True when at most 6 of the 256 points differ by more than 10 in any RGB channel. */
  private fun signaturesMatch(previous: IntArray, current: IntArray): Boolean {
    if (previous.size != current.size) return false
    var changedPoints = 0
    for (index in previous.indices) {
      val a = previous[index]
      val b = current[index]
      val dr = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
      val dg = abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
      val db = abs((a and 0xFF) - (b and 0xFF))
      if (dr > 10 || dg > 10 || db > 10) {
        changedPoints += 1
        if (changedPoints > 6) return false
      }
    }
    return true
  }

  /** Where the models look this frame: rectangles plus a short name for the reason line. */
  private data class TilePlan(
    val rects: List<Rect>,
    val names: List<String>,
    /** True when the watched window covers only part of the display (floating / split). */
    val floating: Boolean
  )

  /**
   * Smart, crash-proof crop plan.
   *
   * Every rectangle is built from normalized percentages of the REAL bitmap and clamped
   * with `coerceIn` (and [safeCrop]) before `Bitmap.createBitmap` sees it, so a stale or
   * unscaled window rectangle can never throw IllegalArgumentException.
   *
   * Case A — a full-screen window (or no bounds at all): the app's central media viewport
   * (top 14% header, left 18% avatar gutter and the 4% right scrollbar strip removed) is
   * covered by three overlapping squares (top, centre, bottom). Only video / photo content
   * is ever classified, so scrolling a chat list full of circular avatars cannot block.
   *
   * Case B — a floating or split window: the screenshot is cropped to the window first (its
   * own title bar dropped), so no CPU is spent on the rest of the display. A window that is
   * already roughly square becomes ONE tile — a third of the stage 1 / stage 2 work at 100%
   * of the window's pixels. A taller or wider window is covered by two overlapping squares
   * along its long axis.
   */
  private fun planTiles(screen: Bitmap): TilePlan {
    val screenWidth = screen.width.coerceAtLeast(1)
    val screenHeight = screen.height.coerceAtLeast(1)
    // activeBounds arrives in display coordinates, which do not always match the captured
    // bitmap, so it is mapped to fractions of the real bitmap instead of being used raw.
    val bounds = normalizedWindow(screen)
    val left = bounds?.left ?: 0
    val top = bounds?.top ?: 0
    val right = bounds?.right ?: screenWidth
    val bottom = bounds?.bottom ?: screenHeight
    val windowWidth = (right - left).coerceAtLeast(1)
    val windowHeight = (bottom - top).coerceAtLeast(1)
    val coversScreen =
      windowWidth >= screenWidth * AiCascadeConfig.WINDOW_FULL_SCREEN_RATIO &&
        windowHeight >= screenHeight * AiCascadeConfig.WINDOW_FULL_SCREEN_RATIO

    if (!coversScreen) {
      // The window's own title / drag bar is a control strip, never content.
      val titleBar = (windowHeight * AiCascadeConfig.WINDOW_TITLE_RATIO).toInt()
      val contentTop = (top + titleBar).coerceAtMost(bottom - 1)
      // The same media rule as the full-screen case: a floating Telegram window has the
      // same avatar header and left avatar gutter, so they are cropped away there too.
      val media = mediaViewport(left, contentTop, right, bottom)
      val mediaTop = media.top
      val mediaWidth = (media.right - media.left).coerceAtLeast(1)
      val mediaHeight = (media.bottom - mediaTop).coerceAtLeast(1)
      val ratio =
        maxOf(mediaWidth, mediaHeight).toFloat() / minOf(mediaWidth, mediaHeight).toFloat()
      val side = minOf(mediaWidth, mediaHeight).coerceAtLeast(1)
      if (ratio <= AiCascadeConfig.WINDOW_SQUARE_RATIO) {
        val x = media.left + (mediaWidth - side) / 2
        val y = mediaTop + (mediaHeight - side) / 2
        return TilePlan(listOf(Rect(x, y, x + side, y + side)), listOf("window"), true)
      }
      if (mediaWidth >= mediaHeight) {
        val y = mediaTop + (mediaHeight - side) / 2
        val xs = intArrayOf(media.left, media.right - side).distinct()
        return TilePlan(
          xs.map { x -> Rect(x, y, x + side, y + side) },
          windowTileNames(xs.size),
          true
        )
      }
      val x = media.left + (mediaWidth - side) / 2
      val ys = intArrayOf(mediaTop, media.bottom - side).distinct()
      return TilePlan(
        ys.map { y -> Rect(x, y, x + side, y + side) },
        windowTileNames(ys.size),
        true
      )
    }

    // Media viewer mode: a wider viewport (left 4%, right 96%, top 14%, bottom 88%) covered
    // by the same center-first overlapping squares as full-screen mode, so top and bottom
    // areas are still scanned while the center is checked first.
    if (mediaViewerMode) {
      val mediaLeft = (screenWidth * 0.04f).toInt()
      val mediaRight = (screenWidth * 0.96f).toInt()
      val mediaTop = (screenHeight * 0.14f).toInt()
      val mediaBottom = (screenHeight * 0.88f).toInt()
      val mediaWidth = (mediaRight - mediaLeft).coerceAtLeast(1)
      val mediaHeight = (mediaBottom - mediaTop).coerceAtLeast(1)
      val tileSide = minOf(mediaWidth, mediaHeight).coerceAtLeast(1)
      val x = mediaLeft + (mediaWidth - tileSide) / 2
      val yEnd = (mediaHeight - tileSide).coerceAtLeast(0)
      val offsets = intArrayOf(yEnd / 2, 0, yEnd).distinct()
      return TilePlan(
        offsets.map { y -> Rect(x, mediaTop + y, x + tileSide, mediaTop + y + tileSide) },
        if (offsets.size == 3) TILE_NAMES.toList() else windowTileNames(offsets.size),
        false
      )
    }

    // The app's central media viewport: the status bar / header strip with its circular
    // profile avatar (top 14%), the chat-list avatar gutter (left 18%) and the scrollbar
    // strip (right 4%) are not content and are excluded. Three overlapping squares cover
    // what is left from top to bottom, which is exactly where video and posts play.
    val media = mediaViewport(0, 0, screenWidth, screenHeight)
    val mediaWidth = (media.right - media.left).coerceAtLeast(1)
    val mediaHeight = (media.bottom - media.top).coerceAtLeast(1)
    val tileSide = min(mediaWidth, mediaHeight).coerceAtLeast(1)
    val x = media.left + (mediaWidth - tileSide) / 2
    val yEnd = (mediaHeight - tileSide).coerceAtLeast(0)
    // A wide-enough viewport makes the three offsets collapse into one; dedupe them so the
    // same square is never classified (and stage-1 scored) three times.
    val offsets = intArrayOf(yEnd / 2, 0, yEnd).distinct()
    return TilePlan(
      offsets.map { y -> Rect(x, media.top + y, x + tileSide, media.top + y + tileSide) },
      if (offsets.size == 3) TILE_NAMES.toList() else windowTileNames(offsets.size),
      false
    )
  }

  /**
   * The app's central media viewport inside [left, top]-[right, bottom]: the top header and
   * the left avatar gutter are dropped, because circular profile pictures live there and
   * must never be the thing that closes the app.
   */
  private fun mediaViewport(left: Int, top: Int, right: Int, bottom: Int): Rect {
    val width = (right - left).coerceAtLeast(1)
    val height = (bottom - top).coerceAtLeast(1)
    val x0 = left + (width * AiCascadeConfig.MEDIA_LEFT_RATIO).toInt()
    val x1 = left + (width * AiCascadeConfig.MEDIA_RIGHT_RATIO).toInt()
    val y0 = top + (height * AiCascadeConfig.MEDIA_TOP_RATIO).toInt()
    val y1 = top + (height * AiCascadeConfig.MEDIA_BOTTOM_RATIO).toInt()
    return Rect(x0, y0, x1.coerceAtLeast(x0 + 1), y1.coerceAtLeast(y0 + 1))
  }

  private fun windowTileNames(count: Int): List<String> =
    if (count <= 1) listOf("window") else List(count) { index -> "window ${index + 1}" }

  /**
   * The watched floating / split window in the screenshot's own pixel space.
   *
   * [activeBounds] is in display coordinates, which do not always match the captured bitmap
   * (scaled screenshots, cutouts, rotation). Converting to fractions of the display and back
   * to fractions of the bitmap keeps the crop inside the real pixels; a degenerate rectangle
   * falls back to the whole screen.
   */
  private fun normalizedWindow(screen: Bitmap): Rect? {
    val bounds = activeBounds ?: return null
    val metrics = activeService?.resources?.displayMetrics ?: return null
    val displayWidth = metrics.widthPixels.coerceAtLeast(1)
    val displayHeight = metrics.heightPixels.coerceAtLeast(1)
    val left = (bounds.left.toFloat() / displayWidth * screen.width).toInt()
      .coerceIn(0, screen.width - 1)
    val top = (bounds.top.toFloat() / displayHeight * screen.height).toInt()
      .coerceIn(0, screen.height - 1)
    val right = (bounds.right.toFloat() / displayWidth * screen.width).toInt()
      .coerceIn(left + 1, screen.width)
    val bottom = (bounds.bottom.toFloat() / displayHeight * screen.height).toInt()
      .coerceIn(top + 1, screen.height)
    if (right - left < MIN_TILE_PX || bottom - top < MIN_TILE_PX) return null
    return Rect(left, top, right, bottom)
  }

  /** The one place a tile is cut: clamped into the real bitmap, so it can never throw. */
  private fun safeCrop(screen: Bitmap, rect: Rect): Bitmap? {
    if (screen.width <= 0 || screen.height <= 0) return null
    val left = rect.left.coerceIn(0, screen.width - 1)
    val top = rect.top.coerceIn(0, screen.height - 1)
    val right = rect.right.coerceIn(left + 1, screen.width)
    val bottom = rect.bottom.coerceIn(top + 1, screen.height)
    if (right - left < MIN_TILE_PX || bottom - top < MIN_TILE_PX) return null
    return try {
      Bitmap.createBitmap(screen, left, top, right - left, bottom - top)
    } catch (error: Throwable) {
      recordError("tile crop failed: ${describe(error)}")
      null
    }
  }

  // endregion

  // region models

  private fun ensureModels(context: Context): Boolean {
    if (modelsReady) return true
    // A failed load is retried later instead of disabling the scanner for the whole session.
    if (modelsFailedAt != 0L && SystemClock.elapsedRealtime() - modelsFailedAt < MODEL_RETRY_MS) {
      return false
    }

    return try {
      closeModels()

      // XNNPACK is the only delegate that keeps a 224px MobileNet inside a few ms, and fp16
      // accumulation (ARMv8.2+) halves its memory traffic; unsupported CPUs fall back to
      // fp32 kernels of the same graph without failing the load.
      val options = Interpreter.Options()
        .setNumThreads(STAGE1_THREADS)
        .setUseXNNPACK(true)
        .setAllowFp16PrecisionForFp32(true)
      val interpreter = Interpreter(loadTflite(context), options)
      stage1Info = describeTflite(interpreter)

      val inputShape = interpreter.getInputTensor(0).shape()
      if (!inputShape.contentEquals(
          intArrayOf(
            AiCascadeConfig.STAGE1_INPUT_SIZE,
            AiCascadeConfig.STAGE1_INPUT_SIZE,
            3
          )
        ) &&
        !inputShape.contentEquals(
          intArrayOf(
            1,
            AiCascadeConfig.STAGE1_INPUT_SIZE,
            AiCascadeConfig.STAGE1_INPUT_SIZE,
            3
          )
        )
      ) {
        interpreter.close()
        throw IllegalStateException("stage 1 input shape is ${inputShape.joinToString("x")}")
      }

      val env = OrtEnvironment.getEnvironment()
      val session = try {
        val bytes = context.assets.open(AiCascadeConfig.STAGE2_ASSET).use { it.readBytes() }
        val options = OrtSession.SessionOptions()
        try {
          options.setIntraOpNumThreads(STAGE1_THREADS)
          options.setInterOpNumThreads(1)
          options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
          // XNNPACK is intentionally not used for Stage 2: YOLOv8 contains ops XNNPACK
          // does not support, which silently degrades detection accuracy.
          env.createSession(bytes, options)
        } finally {
          options.close()
        }
      } catch (error: Throwable) {
        interpreter.close()
        throw error
      }

      val inputName = try {
        session.inputNames.first()
      } catch (error: Throwable) {
        ""
      }
      if (inputName.isNotEmpty()) {
        val shape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape
        stage2Info = "${AiCascadeConfig.STAGE2_ASSET} " +
          (shape?.joinToString("x") ?: "input") +
          " -> " + session.outputNames.joinToString(",")
      } else {
        stage2Info = AiCascadeConfig.STAGE2_ASSET
      }

      stage1 = interpreter
      ortEnv = env
      stage2 = session
      stage1Input = ByteBuffer.allocateDirect(STAGE1_BYTES).order(ByteOrder.nativeOrder())
      stage2Input = ByteBuffer.allocateDirect(STAGE2_BYTES).order(ByteOrder.nativeOrder())
      modelsReady = true
      modelsFailedAt = 0L
      modelError = null
      true
    } catch (error: Throwable) {
      modelsFailedAt = SystemClock.elapsedRealtime()
      modelError = describe(error)
      stage1Info = null
      stage2Info = null
      recordError("models unavailable: $modelError")
      closeModels()
      false
    }
  }

  private fun closeModels() {
    try {
      stage1?.close()
    } catch (error: Throwable) {
      Log.w(TAG, "stage 1 close failed: ${error.message}")
    }
    stage1 = null
    stage1Input = null
    try {
      stage2?.close()
    } catch (error: Throwable) {
      Log.w(TAG, "stage 2 close failed: ${error.message}")
    }
    stage2 = null
    stage2Input = null
    modelsReady = false
  }

  /**
   * Loads stage 1 either memory-mapped (fastest) or, when the asset ended up compressed in
   * the APK and `openFd` refuses it, copied into a direct buffer. The copy path is what
   * keeps the scanner working on a build where `noCompress` did not take effect.
   */
  private fun loadTflite(context: Context): ByteBuffer {
    try {
      val descriptor = context.assets.openFd(AiCascadeConfig.STAGE1_ASSET)
      val stream = FileInputStream(descriptor.fileDescriptor)
      // MappedByteBuffer is a ByteBuffer, so Interpreter's ByteBuffer constructor is used.
      val mapped: MappedByteBuffer = stream.channel.map(
        FileChannel.MapMode.READ_ONLY,
        descriptor.startOffset,
        descriptor.declaredLength
      )
      mapped.rewind()
      return mapped
    } catch (error: Throwable) {
      Log.w(TAG, "asset is not mappable (${error.message}); copying it instead")
      val bytes = context.assets.open(AiCascadeConfig.STAGE1_ASSET).use { it.readBytes() }
      if (bytes.isEmpty()) throw IllegalStateException("stage 1 asset is empty")
      val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
      buffer.put(bytes)
      buffer.rewind()
      return buffer
    }
  }

  private fun describeTflite(interpreter: Interpreter): String {
    return try {
      val input = interpreter.getInputTensor(0)
      val output = interpreter.getOutputTensor(0)
      "${AiCascadeConfig.STAGE1_ASSET} ${input.dataType()} " +
        input.shape().joinToString("x", "[", "]") +
        " -> " + output.shape().joinToString("x", "[", "]") +
        " (XNNPACK, fp16)"
    } catch (error: Throwable) {
      AiCascadeConfig.STAGE1_ASSET
    }
  }

  /** Stage 1 combined score for the self-test. */
  private fun stage1Score(crop: Bitmap, sexyWeight: Float): Float =
    combinedStage1Score(stage1Result(crop).probabilities, sexyWeight)

  /** One stage 1 run: every class probability plus the tile's skin-tone fraction. */
  private data class Stage1Result(val probabilities: FloatArray, val skinRatio: Float)

  /**
   * Stage 1 raw output: RGB / 255, NHWC [1, 224, 224, 3] -> one probability per class, in
   * the model order drawing, hentai, neutral, porn, sexy. The combined score is computed
   * separately by [combinedStage1Score], which needs the per-class probabilities.
   *
   * The same 224x224 pixels give the tile's skin-tone ratio for free: text, code and a
   * dashboard UI have none, so the caller can refuse a stage 1-only verdict on them.
   */
  private fun stage1Result(crop: Bitmap): Stage1Result {
    val interpreter = stage1 ?: error("stage 1 model is not loaded")
    val buffer = stage1Input ?: error("stage 1 buffer is missing")
    val size = AiCascadeConfig.STAGE1_INPUT_SIZE
    val resized = Bitmap.createScaledBitmap(crop, size, size, true)

    try {
      resized.getPixels(stage1Pixels, 0, size, 0, 0, size, size)

      var skinPixels = 0
      buffer.rewind()
      val floats = buffer.asFloatBuffer()
      floats.clear()
      for (pixel in stage1Pixels) {
        val red = (pixel shr 16) and 0xFF
        val green = (pixel shr 8) and 0xFF
        val blue = pixel and 0xFF
        if (isSkinTone(red, green, blue)) skinPixels += 1
        floats.put(red / 255f)
        floats.put(green / 255f)
        floats.put(blue / 255f)
      }
      floats.rewind()
      buffer.rewind()

      val outputShape = interpreter.getOutputTensor(0).shape()
      val classes = outputShape.lastOrNull()?.coerceAtLeast(1) ?: STAGE1_CLASSES
      val output = Array(1) { FloatArray(classes) }
      interpreter.run(buffer, output)
      val skinRatio = if (stage1Pixels.isEmpty()) {
        0f
      } else {
        skinPixels.toFloat() / stage1Pixels.size
      }
      return Stage1Result(output[0], skinRatio)
    } finally {
      if (resized !== crop) recycle(resized)
    }
  }

  /** Classic RGB skin-tone test: warm, bright enough and clearly red-dominant. */
  private fun isSkinTone(red: Int, green: Int, blue: Int): Boolean =
    red > 95 && green > 40 && blue > 20 &&
      red > green && red > blue && red - green > 15

  /**
   * Stage 1 combined score: Porn + Hentai + sexyWeight * Sexy. The sexy weight is the
   * sensitivity preset's (`0.85` in high, `0.60` in balanced, `0.30` in low), so bikini,
   * cleavage and lingerie frames score high enough to block without NudeNet.
   */
  private fun combinedStage1Score(probabilities: FloatArray, sexyWeight: Float): Float = when {
    probabilities.size >= STAGE1_CLASSES ->
      probabilities[3] + probabilities[1] + sexyWeight * probabilities[4]
    probabilities.size == 1 -> probabilities[0]
    probabilities.isEmpty() -> 0f
    // Unknown class order: treat every non-zero class as explicit rather than ignoring it.
    else -> probabilities.maxOrNull() ?: 0f
  }

  /** One class probability, 0 for a model whose output is shorter than the NSFW classes. */
  private fun probability(probabilities: FloatArray, index: Int): Float =
    if (index in probabilities.indices) probabilities[index] else 0f

  /** One NudeNet verdict: the strongest explicit class found in a tile. */
  private data class NudeResult(val score: Float, val className: String)

  /** Stage 2: NCHW [1, 3, 320, 320] -> highest confidence of the explicit exposed classes. */
  private fun stage2Score(crop: Bitmap): Float = stage2Detail(crop).score

  /** Stage 2 including the class that produced the score. */
  private fun stage2Detail(crop: Bitmap): NudeResult {
    val env = ortEnv ?: error("ONNX environment is not loaded")
    val session = stage2 ?: error("stage 2 model is not loaded")
    val buffer = stage2Input ?: error("stage 2 buffer is missing")
    val size = AiCascadeConfig.STAGE2_INPUT_SIZE
    val resized = Bitmap.createScaledBitmap(crop, size, size, true)

    try {
      resized.getPixels(stage2Pixels, 0, size, 0, 0, size, size)

      buffer.rewind()
      val floats = buffer.asFloatBuffer()
      floats.clear()
      for (channel in 0..2) {
        val shift = when (channel) {
          0 -> 16
          1 -> 8
          else -> 0
        }
        for (pixel in stage2Pixels) {
          floats.put(((pixel shr shift) and 0xFF) / 255f)
        }
      }
      floats.rewind()
      buffer.rewind()

      val tensor = OnnxTensor.createTensor(
        env,
        buffer.asFloatBuffer(),
        longArrayOf(1L, 3L, size.toLong(), size.toLong())
      )
      tensor.use { input ->
        val inputName = session.inputNames.first()
        session.run(mapOf(inputName to input)).use { result ->
          val value = result.get(0)
          if (value is OnnxTensor) return readNudeDetail(value)
        }
      }
    } finally {
      if (resized !== crop) recycle(resized)
    }
    return NudeResult(0f, "none")
  }

  /**
   * Reads [1, 22, 2100] (or its transposed form) and keeps only the explicit exposed
   * classes: 2 BUTTOCKS_EXPOSED, 3 FEMALE_BREAST_EXPOSED, 4 FEMALE_GENITALIA_EXPOSED,
   * 6 ANUS_EXPOSED, 14 MALE_GENITALIA_EXPOSED. Covered classes and faces are ignored.
   */
  private fun readNudeDetail(tensor: OnnxTensor): NudeResult {
    val info = tensor.info
    if (info !is TensorInfo) return NudeResult(0f, "none")
    val shape = info.shape
    if (shape.size != 3) return NudeResult(0f, "none")

    val raw = tensor.floatBuffer
    raw.rewind()
    val count = raw.remaining()
    if (count <= 0) return NudeResult(0f, "none")
    if (stage2OutputScratch.size < count) stage2OutputScratch = FloatArray(count)
    val values = stage2OutputScratch
    raw.get(values, 0, count)

    val dim1 = shape[1].toInt()
    val dim2 = shape[2].toInt()
    val channelMajor = dim1 == YOLO_ROWS
    val anchorMajor = dim2 == YOLO_ROWS
    if (!channelMajor && !anchorMajor) return NudeResult(0f, "none")

    val anchors = if (channelMajor) dim2 else dim1
    fun valueAt(row: Int, anchor: Int): Float {
      val index = if (channelMajor) row * anchors + anchor else anchor * YOLO_ROWS + row
      return if (index in 0 until count) values[index] else 0f
    }

    // Only substantial media counts. A detection narrower or shorter than 18% of the crop
    // side (58 px of 320) or covering less than 4% of the crop area is an icon, an emoji or
    // a circular profile avatar, never a real photo or video, so it is ignored. Boxes are
    // in input pixels for the bundled export; a normalized export (all sides <= 1.5) is
    // scaled up first.
    val size = AiCascadeConfig.STAGE2_INPUT_SIZE.toFloat()
    val minSide = size * AiCascadeConfig.MIN_NUDE_BOX_RATIO
    val minArea = size * size * AiCascadeConfig.MIN_NUDE_BOX_AREA_RATIO
    val bigEnough = BooleanArray(anchors) { anchor ->
      val width = abs(valueAt(2, anchor))
      val height = abs(valueAt(3, anchor))
      val scale = if (width <= 1.5f && height <= 1.5f) size else 1f
      val widthPx = width * scale
      val heightPx = height * scale
      widthPx >= minSide && heightPx >= minSide && widthPx * heightPx >= minArea
    }

    var best = 0f
    var bestClass = -1
    for (classIndex in EXPOSED_CLASS_INDICES) {
      if (classIndex < 0 || classIndex >= YOLO_CLASS_COUNT) continue
      val classRow = YOLO_BOX_ROWS + classIndex
      for (anchor in 0 until anchors) {
        if (!bigEnough[anchor]) continue
        val confidence = valueAt(classRow, anchor)
        if (confidence > best) {
          best = confidence
          bestClass = classIndex
        }
      }
    }
    return NudeResult(best, NUDE_CLASS_NAMES.getOrElse(bestClass) { "none" })
  }

  // endregion

  // region block + helpers

  private fun triggerBlock(pkg: String, multiWindow: Boolean = false) {
    val service = activeService ?: return
    val context = service.applicationContext
    val domain = activeDomain
    // A split-screen divider or a floating window is a multi-window block even when the
    // window happens to be large enough for the full-screen crop plan.
    val multiWindowBlock = multiWindow || multiWindowLayout
    // A browser block names the website (`• AI • TELEGRAM.ORG`), an app block the app.
    val label = appLabel ?: domain?.uppercase() ?: appLabelFor(context, pkg)
    // Stop before the overlay exists so the covered screen is never classified again.
    stop("blocked")
    HabitGuard.onAiMatch(
      context,
      "$pkg:ai-screenshot${domain?.let { ":$it" } ?: ""}",
      label,
      multiWindowBlock
    )
  }

  private fun shouldScan(
    service: AccessibilityService,
    pkg: String,
    domain: String?
  ): Boolean {
    val context = service.applicationContext
    val state = HabitStore.state(context)
    if (!state.protectionEnabled) return false
    val ai = HabitStore.aiSettings(context)
    if (!ai.enabled) return false
    // A browser loop lives only as long as its website is still one of the watched ones.
    if (domain != null) {
      val wanted = AdultFilter.normalizeDomain(domain)
      return ai.monitoredDomains.any { AdultFilter.normalizeDomain(it) == wanted }
    }
    return pkg in ai.monitoredAppPackages
  }

  private fun isActive(pkg: String): Boolean = running && activePackage == pkg

  private fun isScreenInteractive(service: AccessibilityService): Boolean {
    val power = service.getSystemService(Context.POWER_SERVICE) as? PowerManager
    if (power != null && !power.isInteractive) return false
    val km = service.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
    if (km?.isKeyguardLocked == true) return false
    return true
  }

  private fun canDrawOverlays(context: Context): Boolean = try {
    Settings.canDrawOverlays(context)
  } catch (error: Throwable) {
    false
  }

  @Suppress("DEPRECATION")
  private fun appLabelFor(context: Context, pkg: String): String = try {
    val info = context.packageManager.getApplicationInfo(pkg, 0)
    context.packageManager.getApplicationLabel(info).toString().ifBlank { pkg }
  } catch (error: Throwable) {
    pkg
  }

  private fun recordError(message: String) {
    lastError = message
    lastErrorAt = SystemClock.elapsedRealtime()
    Log.w(TAG, message)
  }

  /** Numbers-only diagnostic row; never allowed to affect the scan loop. */
  @Suppress("LongParameterList")
  private fun logDiag(
    context: Context,
    event: String,
    pkg: String?,
    mediaViewer: Boolean = false,
    tiles: Int = 0,
    staticScreen: Boolean = false,
    gapMs: Long = 0L,
    capMs: Long = 0L,
    s1Ms: Long = 0L,
    s2Ms: Long = 0L,
    totalMs: Long = 0L,
    s1Score: Float = 0f,
    s1Porn: Float = 0f,
    s1Sexy: Float = 0f,
    s1Hentai: Float = 0f,
    skin: Float = 0f,
    s2Score: Float = 0f,
    s2Class: String? = null,
    verdict: String? = null,
    error: String? = null
  ) {
    try {
      AiDiagCsvLogger.logRow(
        context = context,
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
    } catch (error2: Throwable) {
      Log.w(TAG, "diag log failed: ${error2.message}")
    }
  }

  private fun screenshotErrorName(code: Int): String = when (code) {
    AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "internal error ($code)"
    AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
      "Android denied screenshot access — turn Habit's accessibility service off and on ($code)"
    AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "captured too often ($code)"
    AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "invalid display ($code)"
    else -> "error code $code"
  }

  private fun describe(error: Throwable): String {
    val message = error.message?.trim()
    return if (message.isNullOrEmpty()) error.javaClass.simpleName else message
  }

  private fun format(value: Float): String = String.format(java.util.Locale.US, "%.2f", value)

  private fun ageOf(at: Long, now: Long): Long = if (at == 0L) -1L else now - at

  private fun recycle(bitmap: Bitmap?) {
    if (bitmap == null || bitmap.isRecycled) return
    try {
      bitmap.recycle()
    } catch (error: Throwable) {
      Log.w(TAG, "bitmap recycle failed: ${error.message}")
    }
  }

  // endregion
}
