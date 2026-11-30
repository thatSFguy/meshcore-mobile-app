package io.github.thatsfguy.meshcore.engine

import io.github.thatsfguy.meshcore.model.Contact
import io.github.thatsfguy.meshcore.util.toHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlin.time.TimeSource

/**
 * A diagnostics ledger of the requests that wait for a node to answer
 * over the air — logins, status, binary requests, anonymous requests,
 * path discovery.
 *
 * ## Why it exists
 *
 * The companion radio holds ONE pending reply. Every one of those six
 * commands calls `clearPendingReqs()` before it goes out
 * (`companion_radio/MyMesh.h:192`; call sites `MyMesh.cpp:1588`, `:1619`,
 * `:1639`, `:1669`, `:1689`, `:1730`), so a reply still on its way to an
 * earlier request is thrown away by the radio the moment a later one is
 * sent. Nothing in the app serialises these — the command mutex covers
 * the local send, not the wait — so two screens, or two recovery ladders,
 * can silently cancel each other's answers.
 *
 * A user reported exactly the symptom that would produce: on the Status
 * screen, fetching neighbours from a distant node, "multiple re-routes and
 * re-logins" in 60–90 s, none of which worked, while a manual sign-out and
 * sign-in did. One recovery ladder cannot do that in that time, two
 * overlapping ones can. This ledger is what makes the overlap visible in
 * the Diagnostics log instead of inferred: each request gets a number,
 * and starting one while another is still waiting says so by name.
 *
 * It records; it does not prevent. Serialising the requests is a
 * separate change, to be made once a log shows this is the failure.
 *
 * Node labels are the first 4 key bytes — short enough to survive the
 * diagnostics redaction of 32+ hex runs, long enough to tell nodes apart.
 * Nothing secret is ever passed in: a login's password is described only
 * as blank or not.
 */
internal class AirRequests(
    private val log: (String) -> Unit,
    private val clockMs: () -> Long = monotonicClock(),
) {
    class Ticket internal constructor(
        val id: Int,
        val kind: String,
        val node: String,
        internal val startedMs: Long,
    )

    private val counter = MutableStateFlow(0)
    private val inFlight = MutableStateFlow<List<Ticket>>(emptyList())

    /** Requests still waiting on the mesh, oldest first. */
    val waiting: List<Ticket> get() = inFlight.value

    /**
     * Record a request about to be handed to the radio. Any request still
     * waiting is named as superseded, because the radio is about to drop
     * its reply.
     */
    fun begin(kind: String, nodeKey: ByteArray): Ticket {
        val now = clockMs()
        val ticket = Ticket(counter.updateAndGet { it + 1 }, kind, nodeLabel(nodeKey), now)
        val others = inFlight.getAndUpdate { it + ticket }
        log("[Air] #${ticket.id} ${ticket.kind} → ${ticket.node}")
        for (o in others) {
            log(
                "[Air] #${ticket.id} ${ticket.kind} replaces #${o.id} ${o.kind} → ${o.node} " +
                    "(${seconds(now - o.startedMs)} in): the radio keeps one pending " +
                    "reply, so a late answer to #${o.id} is now dropped",
            )
        }
        return ticket
    }

    /** How the radio last sent a request to a node, and which one. */
    data class Sent(val ticketId: Int, val isFlood: Boolean)

    private val lastSentByNode = MutableStateFlow<Map<String, Sent>>(emptyMap())

    /** The most recent request to [nodeKey] the radio confirmed, if any. */
    fun lastSent(nodeKey: ByteArray): Sent? = lastSentByNode.value[nodeLabel(nodeKey)]

    /** The radio confirmed transmission and said how. */
    fun sent(ticket: Ticket, isFlood: Boolean, estimateMs: Long, waitMs: Long) {
        lastSentByNode.update { m ->
            // Bounded: a label per node this session talked to; drop all
            // rather than grow past a radio's worth of contacts.
            (if (m.size >= 512) emptyMap() else m) + (ticket.node to Sent(ticket.id, isFlood))
        }
        val how = if (isFlood) "as a flood" else "direct"
        log(
            "[Air] #${ticket.id} sent $how · radio estimate ${estimateMs} ms · " +
                "waiting ${waitMs} ms",
        )
    }

    /** The request is over, however it ended. Safe to call once per ticket. */
    fun finish(ticket: Ticket, outcome: String) {
        var removed = false
        inFlight.update { list ->
            removed = list.any { it === ticket }
            list.filterNot { it === ticket }
        }
        if (!removed) return
        log("[Air] #${ticket.id} $outcome after ${seconds(clockMs() - ticket.startedMs)}")
    }

    companion object {
        const val NOT_SENT = "radio did not confirm the send"
        const val ANSWERED = "answered"
        const val NO_ANSWER = "no answer"
        const val CANCELLED = "cancelled (the caller stopped waiting)"

        fun nodeLabel(key: ByteArray): String = key.copyOf(minOf(4, key.size)).toHex()

        /**
         * The route the radio holds for [contact], hop by hop, at the
         * width the record itself carries — never an assumed 1 byte
         * (the hop-hash width is a property of the mesh; see CLAUDE.md).
         */
        fun route(contact: Contact): String {
            val info = contact.pathInfo
            if (info.isFlood) return "no stored route, so requests flood"
            if (info.hops == 0) return "direct, 0 hops (in range)"
            val hops = contact.storedPath.toList()
                .chunked(info.hashWidth) { it.toByteArray().toHex() }
            val noun = if (info.hops == 1) "hop" else "hops"
            return "direct, ${info.hops} $noun: ${hops.joinToString(" › ")}"
        }

        /** "4.1 s" — common code has no String.format. */
        fun seconds(ms: Long): String {
            val clamped = if (ms < 0) 0 else ms
            return "${clamped / 1000}.${(clamped % 1000) / 100} s"
        }

        private fun monotonicClock(): () -> Long {
            val origin = TimeSource.Monotonic.markNow()
            return { origin.elapsedNow().inWholeMilliseconds }
        }
    }
}
