package com.aidevices.voicetablet

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single orchestrator handling utterance routing, action execution, optional Gemini multi-step loop,
 * confirmation gate, and cancellation.
 */
class AgentController(
    private val prefs: AgentPrefs,
    private val executor: ActionExecutor,
    private val screenProvider: () -> ScreenSnapshot,
    private val appIndex: AppIndex,
    private val speaker: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val aiExecutor = Executors.newSingleThreadExecutor()
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var pendingConfirmAction: DeviceAction? = null

    fun handleUtterance(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            AgentStateStore.update(AgentPhase.IDLE, "")
            return
        }

        val routed = CommandRouter.route(
            raw = trimmed,
            awaitingConfirm = pendingConfirmAction != null,
            geminiConfigured = prefs.isGeminiConfigured
        )

        when (routed) {
            DeviceAction.CancelAll -> {
                cancelAll()
                speaker("Cancelled")
                AgentStateStore.update(AgentPhase.IDLE, "Cancelled")
            }
            DeviceAction.ConfirmPending -> {
                val pending = pendingConfirmAction ?: return
                pendingConfirmAction = null
                runSingle(pending)
            }
            is DeviceAction.UseAi -> {
                pendingConfirmAction = null
                runAiLoop(routed.utterance)
            }
            is DeviceAction.AskConfirm -> {
                pendingConfirmAction = routed.action
                AgentStateStore.update(AgentPhase.AWAITING_CONFIRM, routed.prompt)
                speaker(routed.prompt)
            }
            else -> {
                pendingConfirmAction = null
                runSingle(routed)
            }
        }
    }

    fun cancelAll() {
        cancelled.set(true)
        pendingConfirmAction = null
        AgentStateStore.update(AgentPhase.IDLE, "Stopped")
    }

    fun shutdown() {
        cancelled.set(true)
        aiExecutor.shutdownNow()
    }

    private fun runSingle(action: DeviceAction) {
        cancelled.set(false)
        AgentStateStore.update(AgentPhase.EXECUTING, "Working...")
        val res = executor.execute(action)
        val phase = if (res.ok) AgentPhase.IDLE else AgentPhase.ERROR
        AgentStateStore.update(phase, res.spokenFeedback)
        if (res.spokenFeedback.isNotBlank()) {
            speaker(res.spokenFeedback)
        }
    }

    private fun runAiLoop(goal: String) {
        cancelled.set(false)
        AgentStateStore.update(AgentPhase.THINKING, "Thinking...")
        val planner = GeminiPlanner(prefs)
        val history = mutableListOf<String>()

        aiExecutor.execute {
            for (step in 1..MAX_AI_STEPS) {
                if (cancelled.get()) return@execute

                val screenJson = screenProvider().toCompactJson()
                val plan = planner.nextStep(goal, screenJson, appIndex.getApps(), history)
                if (cancelled.get()) return@execute

                if (plan.action is DeviceAction.AskConfirm) {
                    val confirm = plan.action
                    pendingConfirmAction = confirm.action
                    mainHandler.post {
                        AgentStateStore.update(AgentPhase.AWAITING_CONFIRM, confirm.prompt)
                        speaker(confirm.prompt)
                    }
                    return@execute
                }

                if (plan.done) {
                    val msg = (plan.action as? DeviceAction.Speak)?.text ?: plan.note.ifBlank { "Done" }
                    mainHandler.post {
                        AgentStateStore.update(AgentPhase.IDLE, msg)
                        speaker(msg)
                    }
                    return@execute
                }

                var stepResult = ActionResult(false, "")
                val latch = java.util.concurrent.CountDownLatch(1)
                mainHandler.post {
                    if (!cancelled.get()) {
                        AgentStateStore.update(AgentPhase.EXECUTING, plan.note.ifBlank { "Step $step" })
                        stepResult = executor.execute(plan.action)
                    }
                    latch.countDown()
                }
                latch.await()
                history.add("step $step: ${plan.action.javaClass.simpleName} -> ok=${stepResult.ok} (${stepResult.spokenFeedback})")
                Thread.sleep(750L)
            }

            if (!cancelled.get()) {
                mainHandler.post {
                    AgentStateStore.update(AgentPhase.IDLE, "Reached step limit")
                    speaker("I stopped after $MAX_AI_STEPS steps.")
                }
            }
        }
    }

    companion object {
        private const val MAX_AI_STEPS = 8
    }
}
