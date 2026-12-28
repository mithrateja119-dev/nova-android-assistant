package com.skyagent.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Compact READ-ONLY preview of the latest [AgentCoordinator] planning outcome
 * inside the debug Voice Test tab. Never executes Android accessibility actions.
 */
@Composable
fun AgentPlanPreviewCard(
    preview: AgentPlanPreview,
    onConfirmPlan: (generation: Long, planId: String) -> Unit,
    onRejectPlan: (generation: Long, planId: String) -> Unit,
    onCancelPlanning: () -> Unit
) {
    val containerColor = when (preview.coordinatorState) {
        "PLAN_READY" -> Color(0xFFE6F4EA)
        "AWAITING_CONFIRMATION", "AWAITING_CLARIFICATION" -> Color(0xFFFEF7E0)
        "REJECTED", "FAILED" -> Color(0xFFFCE8E6)
        else -> MaterialTheme.colorScheme.surfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "Agent Plan Preview (Read-Only)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            PreviewRow("State", preview.coordinatorState)
            PreviewRow("Transcript", preview.acceptedTranscript?.let { truncateForDisplay(it) } ?: "-")
            PreviewRow("Source", preview.transcriptSource?.name ?: "-")
            PreviewRow("Intent", preview.intent?.name ?: "-")
            PreviewRow("Routing Tier", preview.routingTier?.name ?: "-")
            PreviewRow("Backend", preview.backendId ?: "-")
            PreviewRow("Generation / Req", "${preview.turnGeneration} / ${preview.requestId ?: "-"}")
            PreviewRow("Safety Outcome", preview.safetyOutcome ?: "-")

            preview.plan?.let { plan ->
                PreviewRow("Plan Goal", plan.goal)
                PreviewRow("Target App", plan.targetAppId ?: "<none>")
                PreviewRow(
                    "Est. Action Cost",
                    "${plan.estimatedStateChangingActions} / ${SafetyPolicy.MAX_STATE_CHANGING_ACTIONS}"
                )
                Text(
                    text = "Steps:",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold
                )
                plan.steps.forEachIndexed { index, step ->
                    Text(
                        text = "${index + 1}. [${step.stepId}] ${describeStep(step)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            if (preview.coordinatorState == "PLAN_READY") {
                Text(
                    text = "Validated plan ready for future execution (no Android action executed).",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF137333),
                    fontWeight = FontWeight.Medium
                )
            }

            preview.clarificationQuestion?.let { question ->
                Text(
                    text = "Clarification: $question",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium
                )
            }

            preview.rejectionOrErrorMessage?.let { msg ->
                Text(
                    text = "Detail: $msg",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (preview.coordinatorState == "AWAITING_CONFIRMATION") {
                        Color(0xFF8A5300)
                    } else {
                        Color(0xFFC5221F)
                    }
                )
            }

            if (preview.coordinatorState == "PLANNING") {
                OutlinedButton(
                    onClick = onCancelPlanning,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Cancel Planning")
                }
            }

            val pendingPlan = preview.plan
            if (preview.coordinatorState == "AWAITING_CONFIRMATION" && pendingPlan != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onConfirmPlan(preview.turnGeneration, pendingPlan.planId) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Confirm Plan")
                    }
                    Button(
                        onClick = { onRejectPlan(preview.turnGeneration, pendingPlan.planId) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC5221F)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reject Plan")
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace
        )
    }
}

private fun describeStep(step: PlanStep): String = when (step) {
    is PlanStep.OpenApplication -> "${step.stepType} (${step.appId})"
    is PlanStep.SearchInApp -> "${step.stepType} (${step.appId}: \"${truncateForDisplay(step.query, 40)}\")"
    is PlanStep.NavigateInApp -> "${step.stepType} (${step.appId}: ${step.destination})"
    is PlanStep.GoBack -> step.stepType
    is PlanStep.AnswerQuestion -> step.stepType
    is PlanStep.AskClarification -> step.stepType
}

private fun truncateForDisplay(text: String, maxLen: Int = 120): String =
    if (text.length > maxLen) text.take(maxLen - 3) + "..." else text
