package com.skyagent.local

import com.skyagent.accessibility.ObservedAppTracker
import com.skyagent.agent.DeterministicNextActionBackend
import com.skyagent.agent.IntentCategory
import com.skyagent.agent.IntentRouter
import com.skyagent.agent.NextActionBackend
import com.skyagent.agent.NextActionBackendResponse
import com.skyagent.agent.PlanningContext

/**
 * Hybrid `BrainMode.LOCAL` [NextActionBackend] combining:
 * 1. **Deterministic fast path** ([DeterministicNextActionBackend]) for exact, supported
 *    commands — never initializes or calls Qwen unnecessarily.
 * 2. **Allowlist enforcement boundary** — if observed foreground app is explicitly unauthorized
 *    (e.g. Chrome `com.android.chrome` or Launcher `com.sec.android.app.launcher`) on a contextual
 *    search command, rejects immediately without asking Qwen to bypass the allowlist.
 * 3. **LiteRT-LM (Qwen3 0.6B) path** ([LiteRtNextActionBackend]) for flexible natural language,
 *    imperfect STT transcripts, and screen-driven single-step reasoning.
 *
 * Security invariants:
 * - Never invokes any cloud backend.
 * - All proposals still pass `NextActionParser` -> `AllowedAppCatalog` -> `SafetyGate` ->
 *   `TargetVerifier` -> `ActionExecutor`.
 */
class HybridLocalNextActionBackend(
    private val intentRouter: IntentRouter,
    private val deterministicBackend: DeterministicNextActionBackend,
    private val liteRtBackend: LiteRtNextActionBackend,
    private val sessionContextAppProvider: () -> String? = { null },
    private val isAppAuthorized: (String) -> Boolean = { it == YOUTUBE_PACKAGE },
    private val diagnosticLogger: (String) -> Unit = {}
) : NextActionBackend {

    override val backendId: String = BACKEND_ID

    override suspend fun proposeNextAction(
        request: com.skyagent.agent.NextActionRequest
    ): NextActionBackendResponse {
        val screenPkg = request.screenState.packageName.trim().takeIf { it.isNotEmpty() }
        val observedExternal = sessionContextAppProvider()?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedFg = if (screenPkg != null && screenPkg !in ObservedAppTracker.DEFAULT_TRANSIENT_PACKAGES) {
            screenPkg
        } else {
            observedExternal
        }

        val classification = intentRouter.classify(
            request.originalTranscript,
            PlanningContext(
                sessionId = request.requestId,
                recentTurns = emptyList(),
                allowedApps = emptySet(),
                foregroundPackage = resolvedFg
            )
        )

        // Check whether deterministic fast path clearly owns this command:
        val targetHint = classification.targetAppHint
        val isExplicitUnauthorizedTarget =
            classification.category in setOf(IntentCategory.SEARCH, IntentCategory.MULTI_STEP_TASK) &&
                !targetHint.isNullOrBlank() &&
                !isAppAuthorized(targetHint)
        val isNegated = classification.confidenceReason.contains("Negated", ignoreCase = true)

        val isSupportedDeterministic =
            isNegated ||
                isExplicitUnauthorizedTarget ||
                classification.category == IntentCategory.OPEN_APPLICATION ||
                classification.category == IntentCategory.APP_NAVIGATION ||
                (classification.category in setOf(IntentCategory.SEARCH, IntentCategory.MULTI_STEP_TASK) &&
                    targetHint == YOUTUBE_PACKAGE) ||
                (classification.category == IntentCategory.CLARIFICATION_REQUIRED &&
                    targetHint == YOUTUBE_PACKAGE)

        if (isSupportedDeterministic) {
            diagnosticLogger(
                "[HybridLocal] FAST_PATH intent=${classification.category.name} target=${targetHint ?: "<null>"} fg=${resolvedFg ?: "<null>"}"
            )
            val detRes = deterministicBackend.proposeNextAction(request)
            // Only fall through to LiteRT-LM if deterministic returned an unexpected UNSUPPORTED
            // for a non-allowlist, non-negated reason.
            if (!isExplicitUnauthorizedTarget && !isNegated && isRuleMissUnsupported(detRes)) {
                diagnosticLogger("[HybridLocal] FAST_PATH rule miss -> delegating to LiteRT-LM")
                return liteRtBackend.proposeNextAction(request)
            }
            return detRes
        }

        diagnosticLogger(
            "[HybridLocal] LITERT_PATH intent=${classification.category.name} fg=${resolvedFg ?: "<null>"} reason='${classification.confidenceReason}'"
        )
        return liteRtBackend.proposeNextAction(request)
    }

    private fun isRuleMissUnsupported(response: NextActionBackendResponse): Boolean {
        if (response !is NextActionBackendResponse.JsonProposal) return false
        val json = response.json
        if (!json.contains("\"UNSUPPORTED\"")) return false
        return json.contains("Cloud Brain", ignoreCase = true) ||
            json.contains("does not match", ignoreCase = true) ||
            json.contains("not visible on the current screen", ignoreCase = true)
    }

    companion object {
        const val BACKEND_ID = "hybrid-local-brain"
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    }
}
