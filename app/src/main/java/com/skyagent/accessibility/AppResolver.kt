package com.skyagent.accessibility

import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Resolved launch target guaranteed to belong to the Nova allowlist.
 */
sealed class ResolvedApp {
    data class Allowed(
        val targetId: String,
        val packageName: String,
        val displayName: String,
        val intent: Intent
    ) : ResolvedApp()

    data class Rejected(
        val errorCode: String,
        val reason: String
    ) : ResolvedApp()
}

/**
 * Strictly allowlisted application resolver.
 *
 * Only permits:
 * 1. The internal debug AutomationTargetActivity (referenced by fixed component string,
 *    never by importing a debug-only class).
 * 2. YouTube (com.google.android.youtube), declared via `<queries>` in AndroidManifest.xml.
 */
class AppResolver(private val context: Context) {

    fun resolve(targetId: String): ResolvedApp {
        return when (targetId.trim()) {
            TARGET_INTERNAL_AUTOMATION -> resolveInternalTarget()
            TARGET_YOUTUBE -> resolveYouTube()
            else -> ResolvedApp.Rejected(
                errorCode = ERROR_PACKAGE_NOT_ALLOWED,
                reason = "Application target '$targetId' is not allowlisted."
            )
        }
    }

    private fun resolveInternalTarget(): ResolvedApp {
        val component = ComponentName(PACKAGE_NOVA, COMPONENT_AUTOMATION_TARGET)
        val intent = Intent().apply {
            this.component = component
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val resolved = context.packageManager.resolveActivity(intent, 0)
        return if (resolved != null) {
            ResolvedApp.Allowed(
                targetId = TARGET_INTERNAL_AUTOMATION,
                packageName = PACKAGE_NOVA,
                displayName = "Nova Test Target",
                intent = intent
            )
        } else {
            ResolvedApp.Rejected(
                errorCode = ERROR_TARGET_UNAVAILABLE,
                reason = "Internal AutomationTargetActivity is not available in this build variant."
            )
        }
    }

    private fun resolveYouTube(): ResolvedApp {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(TARGET_YOUTUBE)
        return if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ResolvedApp.Allowed(
                targetId = TARGET_YOUTUBE,
                packageName = TARGET_YOUTUBE,
                displayName = "YouTube",
                intent = launchIntent
            )
        } else {
            ResolvedApp.Rejected(
                errorCode = ERROR_APP_NOT_INSTALLED,
                reason = "YouTube ($TARGET_YOUTUBE) is not installed on this device."
            )
        }
    }

    fun launch(targetId: String): ResolvedApp {
        val resolved = resolve(targetId)
        if (resolved is ResolvedApp.Allowed) {
            return try {
                context.startActivity(resolved.intent)
                resolved
            } catch (e: Exception) {
                ResolvedApp.Rejected(
                    errorCode = ERROR_LAUNCH_FAILED,
                    reason = "Failed to launch ${resolved.displayName}: ${e.message ?: e::class.java.simpleName}"
                )
            }
        }
        return resolved
    }

    companion object {
        const val PACKAGE_NOVA = "com.skyagent"
        const val COMPONENT_AUTOMATION_TARGET = "com.skyagent.AutomationTargetActivity"

        const val TARGET_INTERNAL_AUTOMATION = "com.skyagent/.AutomationTargetActivity"
        const val TARGET_YOUTUBE = "com.google.android.youtube"

        const val ERROR_PACKAGE_NOT_ALLOWED = "PACKAGE_NOT_ALLOWED"
        const val ERROR_TARGET_UNAVAILABLE = "TARGET_UNAVAILABLE"
        const val ERROR_APP_NOT_INSTALLED = "APP_NOT_INSTALLED"
        const val ERROR_LAUNCH_FAILED = "LAUNCH_FAILED"
    }
}
