package com.sousoulebarbu.adfreeantitheft

import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.system.exitProcess

/**
 * Phase globale de l'application, partagée entre les écrans et le service.
 *
 * Tant que la phase est protégée (temporisation pour poser le téléphone, calibration,
 * surveillance active, délai d'annulation, alarme déclenchée), le processus doit rester vivant même quand
 * l'application n'est plus au premier plan. Sinon (état INACTIVE), l'application se tue
 * dès qu'elle quitte le premier plan.
 */
object AppGuard {

    data class ProtectionState(
        val phase: UIState,
        val deadlineMs: Long? = null,
    )

    private val currentState = MutableStateFlow(ProtectionState(UIState.INACTIVE))
    val state = currentState.asStateFlow()

    fun setState(phase: UIState, durationMs: Long? = null) {
        val deadlineMs = durationMs?.let { SystemClock.elapsedRealtime() + it }
        currentState.value = ProtectionState(phase, deadlineMs)
    }

    /** Vrai si l'app doit rester vivante en arrière-plan. */
    fun isProtected(): Boolean = state.value.phase != UIState.INACTIVE

    /**
     * Arrête proprement les alarmes en cours (libération du MediaPlayer et du vibreur)
     * puis tue le processus courant.
     */
    fun killApp() {
        try {
            AlarmController.stopAll()
        } catch (_: Exception) {
        }
        Process.killProcess(Process.myPid())
        exitProcess(0)
    }
}
