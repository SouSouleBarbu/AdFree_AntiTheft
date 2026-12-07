package com.sousoulebarbu.adfreeantitheft

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class AntiTheftService : Service() {

    companion object {
        private const val TAG = "AntiTheftDebug"
        private const val CHANNEL_ID = "anti_theft_channel"
        private const val ALERT_CHANNEL_ID = "anti_theft_alerts"
        private const val NOTIF_ID = 1001
        private const val ALERT_NOTIF_ID = 1002
        private const val CALIBRATION_MS = 3000L
    }

    private lateinit var motionDetector: MotionDetector
    private lateinit var settingsRepository: SettingsRepository
    private var cableUnplugAlarmEnabled = true
    private var alarmCancellationDelaySec = AppSettings.DEFAULT_ALARM_CANCELLATION_DELAY_SEC

    private val alarmController = AlarmController(this, TAG)

    private var wakeLock: PowerManager.WakeLock? = null

    private val handler = Handler(Looper.getMainLooper())

    private val calibrationRunnable = Runnable {
        if (AppGuard.state.value.phase != UIState.CALIBRATING) return@Runnable

        motionDetector.stopCalibrationAndCompute()
        AppGuard.setState(UIState.ACTIVE)
        motionDetector.startMonitoring()
        if (cableUnplugAlarmEnabled) {
            registerPowerReceiver()
        }
        Log.d(TAG, "Service : Passé en surveillance active. (Écoute câble: $cableUnplugAlarmEnabled)")
    }

    private val pendingAlarmRunnable = Runnable {
        if (AppGuard.state.value.phase == UIState.ALARM_PENDING) {
            startAlarm()
        }
    }

    private fun registerPowerReceiver() {
        if (isPowerReceiverRegistered) return

        val filter = IntentFilter(Intent.ACTION_POWER_DISCONNECTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(powerConnectionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(powerConnectionReceiver, filter)
        }
        isPowerReceiverRegistered = true
        Log.d(TAG, "Écoute du débranchement câble activée.")
    }
    private var isPowerReceiverRegistered = false

    private val powerConnectionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_POWER_DISCONNECTED) {
                Log.w(TAG, "Câble débranché pendant la surveillance ! Déclenchement alarme.")
                triggerAlarm()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        createNotificationChannels()

        settingsRepository = SettingsRepository(this)
        motionDetector = MotionDetector(this) {
            triggerAlarm()
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AntiTheft::ServiceWakeLock"
        )
        wakeLock?.acquire()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIF_ID,
            createNotification(CHANNEL_ID, R.string.notif_surveillance_active).build()
        )

        val settings = runBlocking(Dispatchers.IO) {
            settingsRepository.getSettingsSnapshot()
        }
        cableUnplugAlarmEnabled = settings.cableUnplugAlarmEnabled
        alarmCancellationDelaySec = settings.alarmCancellationDelaySec
        motionDetector.updateConfig(
            sensitivityLimit = settings.sensitivityLimit,
            requiredCount = settings.consecutiveExceededCount,
            checkIntervalMs = settings.checkIntervalMs
        )

        handler.removeCallbacks(calibrationRunnable)
        motionDetector.startCalibration()
        AppGuard.setState(UIState.CALIBRATING, CALIBRATION_MS)
        handler.postDelayed(calibrationRunnable, CALIBRATION_MS)

        return START_STICKY
    }

    private fun triggerAlarm() {
        // Seule la première détection lance le délai.
        if (AppGuard.state.value.phase != UIState.ACTIVE) return

        val delayMs = alarmCancellationDelaySec * 1000L
        if (delayMs == 0L) {
            startAlarm()
        } else {
            AppGuard.setState(UIState.ALARM_PENDING, delayMs)
            handler.postDelayed(pendingAlarmRunnable, delayMs)
            notifyAlert(R.string.notif_alarm_pending, openOnLockScreen = true)
        }
    }

    private fun startAlarm() {
        val wasPending = AppGuard.state.value.phase == UIState.ALARM_PENDING
        AppGuard.setState(UIState.ALARM)

        Log.e(TAG, "Service : DÉCLENCHEMENT DE L'ALARME !")

        alarmController.start()
        notifyAlert(R.string.notif_alarm_triggered, openOnLockScreen = !wasPending)
    }

    private fun notifyAlert(contentRes: Int, openOnLockScreen: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = createNotification(ALERT_CHANNEL_ID, contentRes)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(!openOnLockScreen)
        if (openOnLockScreen) {
            notification.setFullScreenIntent(openMainIntent(), true)
        }
        notificationManager.notify(ALERT_NOTIF_ID, notification.build())
    }

    private fun cleanUpResources() {
        if (AppGuard.state.value.phase != UIState.DELAY) {
            AppGuard.setState(UIState.INACTIVE)
        }

        alarmController.stop()

        handler.removeCallbacks(calibrationRunnable)
        handler.removeCallbacks(pendingAlarmRunnable)

        unregisterPowerReceiver()

        motionDetector.stop()

        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(ALERT_NOTIF_ID)

        Log.d(TAG, "Service arrêté.")
    }
    private fun unregisterPowerReceiver() {
        if (isPowerReceiverRegistered) {
            try {
                unregisterReceiver(powerConnectionReceiver)
                Log.d(TAG, "Écoute du débranchement câble désactivée.")
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Le récepteur câble n'était pas enregistré.", e)
            } finally {
                isPowerReceiverRegistered = false
            }
        }
    }

    private fun openMainIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun createNotification(channelId: String, contentRes: Int): NotificationCompat.Builder =
        NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(contentRes))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openMainIntent())

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            )

            val manager = getSystemService(NotificationManager::class.java)
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                getString(R.string.notification_alert_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannels(listOf(channel, alertChannel))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cleanUpResources()
        super.onDestroy()
    }
}
