package com.payjoy.status

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the guard process alive and visible with a persistent notification.
 */
class HabitForegroundService : Service() {
  private val handler = Handler(Looper.getMainLooper())
  private var lastNotificationText: String? = null

  /** Drives the unlock cooldown / auto re-enable transitions once a second. */
  private val ticker = object : Runnable {
    override fun run() {
      try {
        HabitStore.init(this@HabitForegroundService)
        // If startForeground failed on a previous attempt (for example because the
        // notification channel or the process was still settling), keep retrying every
        // second: without the foreground promotion HyperOS freezes the process after ~10 s.
        if (!isRunning) startAsForeground()
        HabitUnlock.tick(this@HabitForegroundService)
        HabitWatchdog.check(this@HabitForegroundService)
        // The AI loop normally arms from an accessibility event; this is the independent
        // once-a-second path that re-arms it when an event was missed or the loop stopped
        // while the watched app / website is still in front.
        HabitGuard.refreshAiScanner()
        // Independent adult-URL check: a browser that stops emitting events must still be
        // blocked the moment its toolbar shows an adult domain. One node walk, no frame.
        HabitGuard.pollBrowserGuard()
        // Independent private-tab check: a browser can swap tabs inside the same activity
        // without any accessibility window change, and a private tab must never survive a
        // second. Screenshot-free (native chrome only), so it costs one node walk.
        HabitGuard.pollIncognitoGuard()
        // Includes the live AI line, so the notification updates once a second while a
        // watched app is being scanned (frames, both scores, verdict or the exact error).
        val text = notificationText()
        if (text != lastNotificationText) {
          startAsForeground()
        }
      } catch (error: Throwable) {
        Log.w(TAG, "Unlock tick failed: ${error.message}")
      }
      handler.postDelayed(this, TICK_INTERVAL_MS)
    }
  }

  override fun onCreate() {
    super.onCreate()
    try {
      createChannel()
    } catch (error: Throwable) {
      Log.w(TAG, "Notification channel creation failed: ${error.message}")
    }
    handler.post(ticker)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    try {
      HabitStore.init(this)
      startAsForeground()
    } catch (error: Throwable) {
      Log.w(TAG, "startForeground failed: ${error.message}")
    }
    // Stay Focused's AppLaunchTrackerService returns START_STICKY here; the persistent
    // foreground service gives the process IMPORTANCE_FOREGROUND so HyperOS does not freeze
    // it ~10 seconds after MainActivity goes to the background.
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  /**
   * Stay Focused's `AppLaunchTrackerService.onTaskRemoved`: if the user swipes Habit out of
   * recents, schedule an AlarmManager restart one second later so the guard process (and the
   * accessibility service) keeps running in the background.
   */
  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    try {
      val restart = Intent(applicationContext, HabitForegroundService::class.java)
      val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
      val pending = PendingIntent.getService(
        applicationContext,
        RESTART_REQUEST_CODE,
        restart,
        pendingFlags
      )
      val alarms = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
      alarms.set(
        AlarmManager.ELAPSED_REALTIME,
        SystemClock.elapsedRealtime() + RESTART_DELAY_MS,
        pending
      )
    } catch (error: Throwable) {
      Log.w(TAG, "Foreground service restart could not be scheduled: ${error.message}")
    }
  }

  override fun onDestroy() {
    handler.removeCallbacks(ticker)
    isRunning = false
    super.onDestroy()
  }

  private fun startAsForeground() {
    val notification = try {
      buildNotification()
    } catch (error: Throwable) {
      Log.w(TAG, "Could not build protection notification: ${error.message}")
      buildFallbackNotification()
    }
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        // Platform API (added in API 29): the typed overload from androidx.core was the only
        // call that stopped resolving once ML Kit joined the module's classpath, so use the
        // framework method directly. The API 34 guard keeps this safe on older devices.
        startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
      isRunning = true
    } catch (error: Throwable) {
      Log.w(TAG, "startForeground failed: ${error.message}")
      // A vendor build can still reject the typed overload; the two-argument call uses the
      // manifest type and keeps the notification (and IMPORTANCE_FOREGROUND) alive.
      try {
        startForeground(NOTIFICATION_ID, notification)
        isRunning = true
      } catch (fallbackError: Throwable) {
        Log.w(TAG, "Fallback startForeground failed: ${fallbackError.message}")
      }
    }
  }

  private fun buildFallbackNotification(): Notification {
    val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
    val contentIntent = launchIntent?.let {
      PendingIntent.getActivity(
        this,
        0,
        it,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )
    }
    val builder = NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle("Habit protection")
      .setContentText("Adult websites stay blocked while protection is on.")
      .setSmallIcon(android.R.drawable.ic_lock_lock)
      .setOngoing(true)
      .setShowWhen(false)
      .setOnlyAlertOnce(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
    if (contentIntent != null) builder.setContentIntent(contentIntent)
    return builder.build()
  }

  /** Protection sentence, then the live AI scanner line when there is one. */
  private fun notificationText(): String {
    val ai = AiVisualScanner.summary()
    val base = if (ai.isNullOrBlank()) protectionText() else "${protectionText()}\n$ai"
    return "$base\n${StayFocusedBrowserEngine.diagLine}"
  }

  private fun protectionText(): String {
    return try {
      val unlock = HabitStore.unlockState(this)
      val offWindow = unlock.offWindow
      val cooldown = unlock.cooldown
      when {
        offWindow != null -> {
          val remaining = HabitUnlock.remainingOffMs(
            offWindow,
            SystemClock.elapsedRealtime(),
            HabitStore.bootCount(this)
          )
          "Protection is off. Turns back on in ${formatRemaining(remaining)}."
        }
        cooldown != null -> "Cooldown running — protection stays on."
        HabitStore.state(this).protectionEnabled -> "Adult websites stay blocked while protection is on."
        else -> "Protection is paused."
      }
    } catch (error: Throwable) {
      "Adult websites stay blocked while protection is on."
    }
  }

  /** "59m", "1h", "1h 25m" for a real remaining OFF window, never a built-in default. */
  private fun formatRemaining(remainingMs: Long): String {
    val totalMinutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
      hours > 0L && minutes > 0L -> "${hours}h ${minutes}m"
      hours > 0L -> "${hours}h"
      else -> "${minutes}m"
    }
  }

  private fun buildNotification(): Notification {
    val body = notificationText()
    val ai = AiVisualScanner.summary()
    lastNotificationText = body
    val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
    val contentIntent = launchIntent?.let {
      PendingIntent.getActivity(
        this,
        0,
        it,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )
    }

    val builder = NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle(if (ai.isNullOrBlank()) "Habit protection" else "Habit AI scanner")
      // Collapsed: the AI line is what the user is looking for. Expanded: both lines.
      .setContentText(ai ?: body)
      .setStyle(NotificationCompat.BigTextStyle().bigText(body))
      // A system silhouette icon is always a valid monochrome small icon; an adaptive
      // launcher icon can make vendor builds drop the foreground notification (and with
      // it the status-bar icon and IMPORTANCE_FOREGROUND promotion).
      .setSmallIcon(android.R.drawable.ic_lock_lock)
      .setOngoing(true)
      .setShowWhen(false)
      .setOnlyAlertOnce(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)

    if (contentIntent != null) builder.setContentIntent(contentIntent)
    return builder.build()
  }

  private fun createChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(CHANNEL_ID) != null) return
    val channel = NotificationChannel(
      CHANNEL_ID,
      "Protection",
      NotificationManager.IMPORTANCE_LOW
    ).apply {
      description = "Keeps Habit active so blocked pages stay blocked."
      setShowBadge(false)
      enableVibration(false)
      enableLights(false)
    }
    manager.createNotificationChannel(channel)
  }

  companion object {
    private const val TAG = "HabitForeground"
    private const val CHANNEL_ID = "habit_protection"
    private const val NOTIFICATION_ID = 4211
    private const val TICK_INTERVAL_MS = 1000L
    private const val RESTART_REQUEST_CODE = 1001
    private const val RESTART_DELAY_MS = 1000L

    @Volatile var isRunning: Boolean = false
      private set

    fun start(context: Context) {
      try {
        ContextCompat.startForegroundService(
          context,
          Intent(context, HabitForegroundService::class.java)
        )
      } catch (error: Throwable) {
        Log.w(TAG, "Could not start foreground service: ${error.message}")
      }
    }

    fun stop(context: Context) {
      try {
        context.stopService(Intent(context, HabitForegroundService::class.java))
      } catch (error: Throwable) {
        Log.w(TAG, "Could not stop foreground service: ${error.message}")
      }
    }
  }
}
