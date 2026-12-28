package com.skyagent.accessibility

/**
 * Immutable record of the most recently observed genuine external foreground application.
 *
 * Security boundary:
 * - Observing an application here records what the user was most recently using.
 * - It NEVER adds the application to Nova's allowlist or authorizes automating it.
 */
data class ObservedAppContext(
    val packageName: String,
    val timestampMs: Long,
    val source: String,
    val retainedThroughTransient: Boolean = false,
    val className: String? = null
)

/**
 * Pure-Kotlin tracker separating genuine external foreground app observations from
 * transient self/system/IME packages (`com.skyagent`, `com.android.systemui`,
 * `com.samsung.android.honeyboard`) and proven transient activity classes
 * (Samsung One UI Recents `com.sec.android.app.launcher` /
 * `com.android.quickstep.RecentsActivity`).
 *
 * Genuine screens within the launcher package (e.g. Home screen
 * `com.sec.android.app.launcher.Launcher`) are NOT transient and immediately supersede
 * any previous external app context.
 *
 * Any non-transient package — whether allowlisted (e.g. YouTube) or not (e.g. Chrome) —
 * immediately supersedes the previous observed external app.
 */
class ObservedAppTracker(
    private val transientPackages: Set<String> = DEFAULT_TRANSIENT_PACKAGES,
    private val transientActivityClasses: Map<String, Set<String>> = DEFAULT_TRANSIENT_ACTIVITY_CLASSES
) {
    private val lock = Any()
    private var currentObserved: ObservedAppContext? = null
    private var currentRaw: String? = null

    val observedExternalApp: ObservedAppContext?
        get() = synchronized(lock) { currentObserved }

    val rawActivePackage: String?
        get() = synchronized(lock) { currentRaw }

    /**
     * Records a foreground observation event.
     *
     * Returns `true` when [observedExternalApp] meaningfully changed (new external package
     * arrived, class name changed, or an existing external observation transitioned to
     * [ObservedAppContext.retainedThroughTransient]).
     */
    fun onPackageObserved(
        packageName: String?,
        source: String,
        timestampMs: Long = System.currentTimeMillis(),
        className: String? = null
    ): Boolean = synchronized(lock) {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val cls = className?.trim()?.takeIf { it.isNotEmpty() }
        currentRaw = pkg
        if (isTransient(pkg, cls)) {
            val previous = currentObserved ?: return false
            if (previous.retainedThroughTransient) return false
            currentObserved = previous.copy(retainedThroughTransient = true)
            return true
        }
        val previous = currentObserved
        if (previous != null &&
            previous.packageName == pkg &&
            !previous.retainedThroughTransient &&
            previous.source == source &&
            previous.className == cls
        ) {
            currentObserved = previous.copy(timestampMs = timestampMs)
            return false
        }
        currentObserved = ObservedAppContext(
            packageName = pkg,
            timestampMs = timestampMs,
            source = source,
            retainedThroughTransient = false,
            className = cls
        )
        return true
    }

    fun isTransient(packageName: String, className: String? = null): Boolean {
        if (packageName in transientPackages) return true
        val cls = className?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return transientActivityClasses[packageName]?.contains(cls) == true
    }

    fun clear() = synchronized(lock) {
        currentObserved = null
        currentRaw = null
    }

    companion object {
        /**
         * Transient self, system overlay, and IME packages verified on SM-E556B (Android 16).
         */
        val DEFAULT_TRANSIENT_PACKAGES: Set<String> = setOf(
            "com.skyagent",
            "com.android.systemui",
            "com.samsung.android.honeyboard"
        )

        /**
         * Package-scoped transient activity classes verified via live Logcat on
         * Samsung SM-E556B (Android 16 / API 36):
         * - Home screen: `com.sec.android.app.launcher.Launcher` (NOT transient — updates context).
         * - Recents / Task Switcher: `com.android.quickstep.RecentsActivity` (transient).
         */
        val DEFAULT_TRANSIENT_ACTIVITY_CLASSES: Map<String, Set<String>> = mapOf(
            "com.sec.android.app.launcher" to setOf(
                "com.android.quickstep.RecentsActivity"
            )
        )
    }
}
