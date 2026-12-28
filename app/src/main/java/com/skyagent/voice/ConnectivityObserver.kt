package com.skyagent.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Pure-Kotlin connectivity check injected into [SelectableVoiceRecognizer].
 * True ONLY when an active network advertises both INTERNET and VALIDATED
 * capabilities (applies equally to Wi-Fi and cellular networks).
 */
fun interface ConnectivityChecker {
    fun hasValidatedInternet(): Boolean
}

/**
 * Android [ConnectivityManager] implementation of [ConnectivityChecker].
 * Checks `NET_CAPABILITY_INTERNET` AND `NET_CAPABILITY_VALIDATED` on the active network
 * (supports both Wi-Fi and cellular mobile data).
 */
class AndroidConnectivityChecker(
    context: Context
) : ConnectivityChecker {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    override fun hasValidatedInternet(): Boolean {
        val cm = connectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
