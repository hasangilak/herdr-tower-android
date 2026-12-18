package dev.herdertower.phone.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The bug spaces' line (herder-tower docs/mobile-api.md, "Bugs waiting for
 * a space"): bug spaces work a few at a time, and a finding published while
 * they are full waits here, first first, with no space yet. Every `missions`
 * value carries it as `findings`; a tower without it sends none.
 */
@Serializable
data class BugLine(
    /** At most this many bug spaces at work at once; 0: no cap. */
    val cap: Long = 0,
    /** At most this many live sessions before a bug space opens; 0: off. */
    @SerialName("session_cap") val sessionCap: Long = 0,
    /** The live sessions, when they were counted (a session cap is set). */
    val sessions: Long? = null,
    /** The bug spaces at work, those opening included. */
    @SerialName("at_work") val atWork: Long = 0,
    /** Why none opens now ("5 bug spaces at work, at most 4 at once"); null: one may. */
    val full: String? = null,
    /** The user paused the line: no bug space opens by itself until Play (`full` says so first). */
    val paused: Boolean = false,
    /** Since when it is paused (ms; 0: it plays). */
    @SerialName("paused_at") val pausedAt: Long = 0,
    /** What still holds it once it plays (the caps, memory, Herdr): null, nothing. */
    @SerialName("room_full") val roomFull: String? = null,
    val queued: List<WaitingFinding> = emptyList(),
)

/** A finding waiting for a space of its own. */
@Serializable
data class WaitingFinding(
    /** Its number in line, 1 first. */
    val place: Int = 0,
    /** `f12`. */
    val id: String = "",
    val title: String = "",
    /** The space it was found in, and the session that found it. */
    val space: String = "",
    val session: String = "",
    @SerialName("session_name") val sessionName: String = "",
    /** Its write-up's link (claude.ai). */
    val url: String = "",
    @SerialName("queued_at") val queuedAt: Long = 0,
    /** How many more found it while it waited. */
    val again: Int = 0,
    /** Why its space didn't open, the last time it was its turn ("": it hasn't failed). */
    val error: String = "",
    val tries: Int = 0,
    /** Its space didn't open too many times: its turn is skipped until it is bumped. */
    val stuck: Boolean = false,
)

/** `POST /v1/findings/{id}/bump` or `/drop`: its state now (`queued`, `dropped`) and the line after. */
@Serializable
data class FindingMoved(val id: String = "", val state: String = "", val line: JsonElement? = null)

/** `POST /v1/findings/queue/pause` or `/play`: paused now or not, whether that changed it, and the line after. */
@Serializable
data class QueuePaused(val paused: Boolean = false, val changed: Boolean = false, val line: JsonElement? = null)

/** First (to the front of the line) or Drop (out of it: its space never opens). */
enum class FindingMove(val path: String) { First("bump"), Drop("drop") }

object FindingsApi {
    /**
     * The line from a `missions` value's `findings`, read leniently: a tower
     * without it, or one this app can't read, gives null (nothing shown, the
     * spaces untouched); a waiting finding that can't be read is left out.
     */
    fun parse(e: JsonElement?): BugLine? {
        val o = e as? JsonObject ?: return null
        val head = runCatching { TowerJson.decodeFromJsonElement(BugLine.serializer(), JsonObject(o - "queued")) }.getOrNull() ?: return null
        val queued = (o["queued"] as? JsonArray).orEmpty().mapNotNull { q ->
            runCatching { TowerJson.decodeFromJsonElement(WaitingFinding.serializer(), q) }.getOrNull()?.takeIf { it.id.isNotBlank() }
        }
        return head.copy(queued = queued)
    }
}
