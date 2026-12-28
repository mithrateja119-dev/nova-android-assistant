package com.skyagent.agent

import java.util.Collections

/**
 * Test-only [PlanningBackend] supporting scripted responses and injected exceptions.
 * Records all received [PlanningRequest] instances for assertion.
 */
class FakePlanningBackend(
    override val backendId: String = "fake-backend",
    private val defaultResponse: RawPlanResponse = RawPlanResponse.Unsupported(
        reason = "No scripted response configured.",
        backendId = backendId
    )
) : PlanningBackend {

    private val scriptedResponses = ArrayDeque<RawPlanResponse>()
    private val _receivedRequests = mutableListOf<PlanningRequest>()

    @Volatile
    var exceptionToThrow: Throwable? = null

    val receivedRequests: List<PlanningRequest>
        get() = Collections.unmodifiableList(_receivedRequests.toList())

    val callCount: Int
        get() = _receivedRequests.size

    val wasCalled: Boolean
        get() = _receivedRequests.isNotEmpty()

    val lastRequest: PlanningRequest?
        get() = _receivedRequests.lastOrNull()

    fun enqueueResponse(response: RawPlanResponse) {
        scriptedResponses.addLast(response)
    }

    override suspend fun plan(request: PlanningRequest): RawPlanResponse {
        _receivedRequests.add(request)
        exceptionToThrow?.let { throw it }
        return if (scriptedResponses.isNotEmpty()) {
            scriptedResponses.removeFirst()
        } else {
            defaultResponse
        }
    }
}
