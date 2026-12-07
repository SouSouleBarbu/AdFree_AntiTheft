package com.sousoulebarbu.adfreeantitheft

import android.app.Activity
import android.app.KeyguardManager
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat

class BiometricHelper(
    private val activity: AppCompatActivity,
    private val onSuccess: () -> Unit
) {

    private companion object {
        private const val TAG = "AntiTheftDebug"
        private const val ALLOWED_AUTHENTICATORS =
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
    }

    private val executor = ContextCompat.getMainExecutor(activity)
    private val keyguardManager = activity.getSystemService(KeyguardManager::class.java)
    private val confirmCredential = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) onSuccess()
    }
    private val biometricPrompt: BiometricPrompt
    private val promptInfo: BiometricPrompt.PromptInfo

    init {
        biometricPrompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    Log.d(TAG, "Authentification biométrique réussie.")
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    Log.d(TAG, "Erreur d'authentification biométrique ($errorCode): $errString")
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED && errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                        Toast.makeText(activity.applicationContext, errString, Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    Log.d(TAG, "Échec d'authentification biométrique (empreinte non reconnue).")
                    Toast.makeText(
                        activity.applicationContext,
                        activity.getString(R.string.biometric_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )

        promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(activity.getString(R.string.biometric_title))
            .setSubtitle(activity.getString(R.string.biometric_subtitle))
            // BiometricPrompt interdit DEVICE_CREDENTIAL combiné à un negative button :
            // l'annulation reste possible via le système (icône/geste retour).
            .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
            .build()
    }

    @Suppress("DEPRECATION")
    fun authenticate() {
        val biometricManager = BiometricManager.from(activity)
        if (biometricManager.canAuthenticate(ALLOWED_AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS) {
            biometricPrompt.authenticate(promptInfo)
            return
        }

        if (keyguardManager.isDeviceSecure) {
            val credentialIntent = keyguardManager.createConfirmDeviceCredentialIntent(
                activity.getString(R.string.biometric_title),
                activity.getString(R.string.biometric_subtitle)
            )
            if (credentialIntent != null) {
                confirmCredential.launch(credentialIntent)
                return
            }
        }

        Toast.makeText(activity, R.string.biometric_not_available, Toast.LENGTH_LONG).show()
        if (!keyguardManager.isDeviceSecure) onSuccess()
    }
}
