package com.aidevices.voicetablet

enum class AgentPhase {
    IDLE,
    LISTENING,
    THINKING,
    EXECUTING,
    AWAITING_CONFIRM,
    ERROR
}

data class AgentSnapshot(
    val phase: AgentPhase = AgentPhase.IDLE,
    val message: String = "",
    val serviceConnected: Boolean = false,
    val audioLevel: Float = 0f,
    val visionPulseAtMs: Long = 0L
)

/**
 * Single source of truth for agent UI state, observed by MainActivity and StatusPillOverlay.
 */
object AgentStateStore {
    private val listeners = mutableSetOf<(AgentSnapshot) -> Unit>()

    @Volatile
    var snapshot: AgentSnapshot = AgentSnapshot()
        private set

    fun addListener(listener: (AgentSnapshot) -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
        listener(snapshot)
    }

    fun removeListener(listener: (AgentSnapshot) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    fun update(
        phase: AgentPhase = snapshot.phase,
        message: String = snapshot.message,
        serviceConnected: Boolean = snapshot.serviceConnected,
        audioLevel: Float = snapshot.audioLevel,
        visionPulseAtMs: Long = snapshot.visionPulseAtMs
    ) {
        val next = AgentSnapshot(
            phase = phase,
            message = message,
            serviceConnected = serviceConnected,
            audioLevel = audioLevel.coerceIn(0f, 1f),
            visionPulseAtMs = visionPulseAtMs
        )
        snapshot = next
        val copy = synchronized(listeners) { listeners.toList() }
        copy.forEach { it(next) }
    }

    fun pulseVision() {
        update(visionPulseAtMs = System.currentTimeMillis())
    }
}
