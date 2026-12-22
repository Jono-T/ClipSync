package com.example.sync

import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What message forwarding is doing right now, shown on the Message Forwarding card so problems
 * (listener not running, Firestore refusing writes, app not enabled) are visible instead of
 * failing silently. In memory only: it resets when the app process restarts.
 */
object MessageForwardingStatus {
    data class State(
        val listenerConnected: Boolean = false,
        /** "WhatsApp · Family: forwarded" or "Slack: not turned on", newest notification seen. */
        val lastNotification: String? = null,
        val lastNotificationAt: Long = 0L,
        val lastForwardedAt: Long = 0L,
        val lastError: String? = null,
        val lastErrorAt: Long = 0L
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun setConnected(connected: Boolean) = _state.update { it.copy(listenerConnected = connected) }

    fun noteNotification(summary: String) = _state.update {
        it.copy(lastNotification = summary.take(120), lastNotificationAt = System.currentTimeMillis())
    }

    fun noteForwarded() = _state.update { it.copy(lastForwardedAt = System.currentTimeMillis(), lastError = null) }

    fun noteError(error: Throwable) = noteError(describe(error))

    fun noteError(message: String) = _state.update {
        it.copy(lastError = message.take(300), lastErrorAt = System.currentTimeMillis())
    }

    /** A short, actionable explanation of a forwarding failure. */
    fun describe(error: Throwable): String {
        val firestore = generateSequence(error) { it.cause }.filterIsInstance<FirebaseFirestoreException>().firstOrNull()
        return when (firestore?.code) {
            FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                "Firestore refused the message. Deploy the latest firestore.rules " +
                    "(firebase deploy --only firestore:rules)."
            FirebaseFirestoreException.Code.UNAVAILABLE -> "Couldn't reach Firestore. Check the phone's connection."
            else -> error.message ?: error.javaClass.simpleName
        }
    }
}
