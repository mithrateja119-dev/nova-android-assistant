package com.skyagent.agent

import com.skyagent.accessibility.AppResolver
import com.skyagent.accessibility.ResolvedApp

/**
 * Debug-only adapter delegating [SafetyGate]'s [AllowedAppCatalog] directly to the
 * authoritative [AppResolver] policy without duplicating or broadening allowlist entries.
 */
class AppResolverAllowedAppCatalog(
    private val appResolver: AppResolver
) : AllowedAppCatalog {
    override fun isAllowed(appId: String): Boolean =
        appResolver.resolve(appId) is ResolvedApp.Allowed
}
