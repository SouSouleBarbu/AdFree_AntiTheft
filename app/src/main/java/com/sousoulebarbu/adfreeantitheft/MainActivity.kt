package com.sousoulebarbu.adfreeantitheft

import android.content.Intent
import android.media.AudioManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.sousoulebarbu.adfreeantitheft.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "AntiTheftDebug"
        const val EXTRA_SKIP_DND_CHECK = "EXTRA_SKIP_DND_CHECK"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsRepository: SettingsRepository
    private var countDownTimer: CountDownTimer? = null

    private lateinit var biometricHelper: BiometricHelper

    /** Vrai tant que le test du flux STREAM_ALARM n'a pas été effectué après l'onboarding. */
    private var dndAlarmCheckPending = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()

        setupLockscreenFlags()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        settingsRepository = SettingsRepository(this)

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        biometricHelper = BiometricHelper(this) {
            onBiometricSuccess()
        }

        lifecycleScope.launch {
            val settings = settingsRepository.getSettingsSnapshot()
            if (!settings.onboardingCompleted && !AppGuard.isProtected()) {
                startActivity(Intent(this@MainActivity, OnboardingActivity::class.java))
            }
        }

        readLaunchOptions(intent)

        binding.btnMainAction.setOnClickListener {
            biometricHelper.authenticate()
        }

        lifecycleScope.launch {
            AppGuard.state.collect(::showProtectionState)
        }
    }

    override fun onResume() {
        super.onResume()

        // Test DND : exécuté une seule fois par lancement, une fois l'onboarding terminé.
        if (dndAlarmCheckPending && !AppGuard.isProtected()) {
            lifecycleScope.launch {
                val settings = settingsRepository.getSettingsSnapshot()
                if (settings.onboardingCompleted && !AppGuard.isProtected()) {
                    dndAlarmCheckPending = false
                    if (!settings.ignoreAlarmBlockedAlways) {
                        checkDndAlarmStream()
                    }
                }
            }
        }
    }

    /**
     * Force le volume du flux ALARM au maximum, puis vérifie si le changement a bien été appliqué.
     * Si le volume reste à 0 ou si le flux est muet (ex. : mode DND bloquant), l'accueil est
     * remplacé par l'écran "Alarme bloquée".
     */
    private fun checkDndAlarmStream() {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVolume, 0)
        } catch (e: SecurityException) {
            // Certains constructeurs lèvent une SecurityException si DND bloque le changement de volume
            Log.w("test dnd", "SecurityException levée par le mode DND", e)
        }

        val finalVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
        val finalMute = audioManager.isStreamMute(AudioManager.STREAM_ALARM)

        val alarmBlocked = finalVolume == 0 || finalMute
        if (alarmBlocked) {
            startActivity(Intent(this, AlarmBlockedActivity::class.java))
            finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readLaunchOptions(intent)
    }

    private fun readLaunchOptions(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_SKIP_DND_CHECK, false) == true) {
            dndAlarmCheckPending = false
        }
    }

    private fun setupLockscreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }

    private fun onBiometricSuccess() {
        if (AppGuard.isProtected()) {
            AppGuard.setState(UIState.INACTIVE)
            stopService(Intent(this, AntiTheftService::class.java))
        } else {
            lifecycleScope.launch {
                val settings = settingsRepository.getSettingsSnapshot()
                if (!AppGuard.isProtected()) {
                    AppGuard.setState(UIState.DELAY, settings.placementDelaySec * 1000L)
                }
            }
        }
    }

    private fun showProtectionState(state: AppGuard.ProtectionState) {
        countDownTimer?.cancel()
        countDownTimer = null
        updateUI(state.phase)

        val deadlineMs = state.deadlineMs ?: return
        startCountdown((deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) {
            if (state.phase == UIState.DELAY && AppGuard.state.value == state) {
                AppGuard.setState(UIState.CALIBRATING)
                val intent = Intent(this, AntiTheftService::class.java)
                ContextCompat.startForegroundService(this, intent)
            }
        }
    }

    private fun startCountdown(totalMs: Long, onFinish: () -> Unit) {
        binding.tvCountdown.visibility = View.VISIBLE
        binding.tvCountdown.text = ((totalMs + 999L) / 1000L).toString()

        countDownTimer = object : CountDownTimer(totalMs, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val secondsLeft = ((millisUntilFinished + 999L) / 1000L).toInt()
                binding.tvCountdown.text = secondsLeft.toString()
            }

            override fun onFinish() {
                onFinish()
            }
        }.start()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (AppGuard.isProtected() &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                    keyCode == KeyEvent.KEYCODE_VOLUME_MUTE)
        ) {
            Log.d(TAG, "Tentative de baisse du volume bloquée !")
            return true
        }

        return super.onKeyDown(keyCode, event)
    }

    private fun setCircleStyles(
        haloColor: Int,
        ringColor: Int,
        discFillColor: Int,
        discStrokeColor: Int = Color.TRANSPARENT
    ) {
        binding.viewHaloOuter.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(haloColor)
        }

        binding.viewRing.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dpToPx(3), ringColor)
        }

        binding.viewCenterDisc.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(discFillColor)
            if (discStrokeColor != Color.TRANSPARENT) {
                setStroke(dpToPx(2), discStrokeColor)
            }
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    private fun updateUI(state: UIState) {
        val colorGreen = ContextCompat.getColor(this, R.color.state_green)
        val colorRed = ContextCompat.getColor(this, R.color.state_red)
        val colorOrange = ContextCompat.getColor(this, R.color.state_orange)
        val colorSurface = ContextCompat.getColor(this, R.color.surface_dark)

        val textOnGreen = ContextCompat.getColor(this, R.color.text_on_green)
        val textOnRed = ContextCompat.getColor(this, R.color.text_on_red)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val textAlarm = ContextCompat.getColor(this, R.color.status_alarm_text)

        when (state) {
            UIState.INACTIVE -> {
                binding.btnSettings.visibility = View.VISIBLE

                setCircleStyles(
                    haloColor = ColorUtils.setAlphaComponent(colorGreen, (0.10 * 255).toInt()),
                    ringColor = ColorUtils.setAlphaComponent(colorGreen, (0.25 * 255).toInt()),
                    discFillColor = colorGreen
                )

                binding.ivButtonIcon.setImageResource(R.drawable.ic_shield_off)
                binding.ivButtonIcon.imageTintList = null

                binding.tvButtonLabel.text = getString(R.string.btn_activate)
                binding.tvButtonLabel.setTextColor(textOnGreen)
                binding.tvButtonLabel.visibility = View.VISIBLE

                binding.tvStatus.text = getString(R.string.status_inactive)
                binding.tvStatus.setTextColor(textSecondary)

                binding.tvCountdown.visibility = View.GONE
            }

            UIState.DELAY -> {
                binding.btnSettings.visibility = View.GONE

                setCircleStyles(
                    haloColor = ColorUtils.setAlphaComponent(colorOrange, (0.08 * 255).toInt()),
                    ringColor = ColorUtils.setAlphaComponent(colorOrange, (0.35 * 255).toInt()),
                    discFillColor = colorSurface,
                    discStrokeColor = ColorUtils.setAlphaComponent(colorOrange, (0.45 * 255).toInt())
                )

                binding.ivButtonIcon.setImageResource(R.drawable.ic_phone_arrow)
                binding.ivButtonIcon.imageTintList = ColorStateList.valueOf(colorOrange)

                binding.tvButtonLabel.visibility = View.GONE

                binding.tvStatus.text = getString(R.string.status_delay)
                binding.tvStatus.setTextColor(textPrimary)

                binding.tvCountdown.setTextColor(colorOrange)
                binding.tvCountdown.visibility = View.VISIBLE
            }

            UIState.CALIBRATING -> {
                binding.btnSettings.visibility = View.GONE

                setCircleStyles(
                    haloColor = ColorUtils.setAlphaComponent(colorOrange, (0.08 * 255).toInt()),
                    ringColor = ColorUtils.setAlphaComponent(colorOrange, (0.35 * 255).toInt()),
                    discFillColor = colorSurface,
                    discStrokeColor = ColorUtils.setAlphaComponent(colorOrange, (0.45 * 255).toInt())
                )

                binding.ivButtonIcon.setImageResource(R.drawable.ic_target)
                binding.ivButtonIcon.imageTintList = ColorStateList.valueOf(colorOrange)

                binding.tvButtonLabel.visibility = View.GONE

                binding.tvStatus.text = getString(R.string.status_calibrating)
                binding.tvStatus.setTextColor(textPrimary)

                binding.tvCountdown.setTextColor(colorOrange)
                binding.tvCountdown.visibility = View.GONE
            }

            UIState.ACTIVE -> {
                binding.btnSettings.visibility = View.GONE

                setCircleStyles(
                    haloColor = ColorUtils.setAlphaComponent(colorRed, (0.10 * 255).toInt()),
                    ringColor = ColorUtils.setAlphaComponent(colorRed, (0.25 * 255).toInt()),
                    discFillColor = colorRed
                )

                binding.ivButtonIcon.setImageResource(R.drawable.ic_shield)
                binding.ivButtonIcon.imageTintList = ColorStateList.valueOf(textOnRed)

                binding.tvButtonLabel.text = getString(R.string.btn_deactivate)
                binding.tvButtonLabel.setTextColor(textOnRed)
                binding.tvButtonLabel.visibility = View.VISIBLE

                binding.tvStatus.text = getString(R.string.status_active)
                binding.tvStatus.setTextColor(textPrimary)

                binding.tvCountdown.visibility = View.GONE
            }

            UIState.ALARM_PENDING -> {
                binding.btnSettings.visibility = View.GONE

                setCircleStyles(
                    haloColor = ColorUtils.setAlphaComponent(colorOrange, (0.20 * 255).toInt()),
                    ringColor = ColorUtils.setAlphaComponent(colorOrange, (0.90 * 255).toInt()),
                    discFillColor = colorOrange
                )

                binding.ivButtonIcon.setImageResource(R.drawable.ic_alarm_pending)
                binding.ivButtonIcon.imageTintList = null

                binding.tvButtonLabel.text = getString(R.string.btn_cancel_alarm)
                binding.tvButtonLabel.setTextColor(textOnRed)
                binding.tvButtonLabel.visibility = View.VISIBLE

                binding.tvStatus.text = getString(R.string.status_alarm_pending)
                binding.tvStatus.setTextColor(textPrimary)

                binding.tvCountdown.setTextColor(colorOrange)
            }

            UIState.ALARM -> {
                binding.btnSettings.visibility = View.GONE

                setCircleStyles(
                    haloColor = ColorUtils.setAlphaComponent(colorRed, (0.20 * 255).toInt()),
                    ringColor = ColorUtils.setAlphaComponent(colorRed, (0.90 * 255).toInt()),
                    discFillColor = colorRed
                )

                binding.ivButtonIcon.setImageResource(R.drawable.ic_alert)
                binding.ivButtonIcon.imageTintList = null

                binding.tvButtonLabel.text = getString(R.string.btn_deactivate)
                binding.tvButtonLabel.setTextColor(textOnRed)
                binding.tvButtonLabel.visibility = View.VISIBLE

                binding.tvStatus.text = getString(R.string.status_alarm)
                binding.tvStatus.setTextColor(textAlarm)

                binding.tvCountdown.visibility = View.GONE
            }
        }
    }

    override fun onDestroy() {
        countDownTimer?.cancel()
        super.onDestroy()
    }
}
