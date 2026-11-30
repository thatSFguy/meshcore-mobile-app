package io.github.thatsfguy.meshcore.engine

import io.github.thatsfguy.meshcore.model.Contact
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ledger behind the `[Air]` diagnostics lines. What it must get right
 * is the one claim it makes: that starting a request while another is
 * still waiting means the radio will drop the earlier one's reply
 * (`companion_radio/MyMesh.h:192`, `clearPendingReqs()`).
 */
class AirRequestsTest {

    private val node = ByteArray(32) { (it + 0x10).toByte() }
    private val other = ByteArray(32) { (it + 0x60).toByte() }

    private class Rig {
        val lines = ArrayList<String>()
        var nowMs = 0L
        val air = AirRequests(log = { lines += it }, clockMs = { nowMs })
    }

    @Test
    fun aRequestStartedWhileAnotherWaitsNamesTheOneItCancels() {
        // The positive control. Every other test here passes if the
        // ledger never says "replaces" at all; this one does not.
        val r = Rig()
        val status = r.air.begin("status", node)
        r.nowMs = 8_200
        val neighbours = r.air.begin("neighbours (offset 0)", node)

        val line = r.lines.single { "replaces" in it }
        assertEquals(
            "[Air] #${neighbours.id} neighbours (offset 0) replaces #${status.id} status → 10111213 (8.2 s in): " +
                "the radio keeps one pending reply, so a late answer to #${status.id} is now dropped",
            line,
        )
    }

    @Test
    fun requestsOneAfterAnotherNeverClaimToReplaceAnything() {
        val r = Rig()
        r.air.finish(r.air.begin("status", node), AirRequests.ANSWERED)
        r.air.finish(r.air.begin("neighbours (offset 0)", node), AirRequests.NO_ANSWER)
        assertTrue(r.lines.none { "replaces" in it }, r.lines.joinToString("\n"))
    }

    @Test
    fun everyRequestStillWaitingIsNamedNotJustTheNewest() {
        // Two recovery ladders plus a fetch is three requests deep; the
        // log has to show all of what was lost, on any node.
        val r = Rig()
        r.air.begin("status", node)
        r.air.begin("login (blank password)", other)
        r.air.begin("neighbours (offset 0)", node)
        val replaced = r.lines.filter { it.startsWith("[Air] #3 neighbours (offset 0) replaces") }
        assertEquals(2, replaced.size)
        assertTrue(replaced[0].contains("#1 status → 10111213"))
        assertTrue(replaced[1].contains("#2 login (blank password) → 60616263"))
    }

    @Test
    fun aFinishedRequestIsNoLongerWaitingAndIsReportedOnce() {
        val r = Rig()
        val t = r.air.begin("status", node)
        r.nowMs = 4_100
        r.air.finish(t, AirRequests.ANSWERED)
        r.air.finish(t, AirRequests.CANCELLED)   // e.g. a finally after a normal end

        assertTrue(r.air.waiting.isEmpty())
        assertEquals(listOf("[Air] #1 answered after 4.1 s"), r.lines.filter { "after" in it })
    }

    @Test
    fun theSentLineSaysHowTheRadioSentItAndHowLongWeWillWait() {
        val r = Rig()
        val t = r.air.begin("status", node)
        r.air.sent(t, isFlood = true, estimateMs = 3_400, waitMs = 20_000)
        r.air.sent(t, isFlood = false, estimateMs = 900, waitMs = 20_000)
        assertEquals(
            listOf(
                "[Air] #1 sent as a flood · radio estimate 3400 ms · waiting 20000 ms",
                "[Air] #1 sent direct · radio estimate 900 ms · waiting 20000 ms",
            ),
            r.lines.filter { "sent" in it },
        )
    }

    @Test
    fun nodeLabelsAreShortEnoughToSurviveRedaction() {
        // DiagnosticsLog blanks runs of 32+ hex characters. A full key
        // would vanish from exactly the lines this exists for.
        assertEquals("10111213", AirRequests.nodeLabel(node))
        assertEquals("0a", AirRequests.nodeLabel(byteArrayOf(0x0A)))
        assertEquals("", AirRequests.nodeLabel(ByteArray(0)))
    }

    @Test
    fun secondsFormatting() {
        assertEquals("0.0 s", AirRequests.seconds(0))
        assertEquals("0.0 s", AirRequests.seconds(-500))   // a clock step backwards
        assertEquals("4.1 s", AirRequests.seconds(4_199))
        assertEquals("90.0 s", AirRequests.seconds(90_000))
    }

    private fun contact(pathLen: Int, path: ByteArray) = Contact(
        publicKey = node, type = 2, flags = 0, pathLen = pathLen, path = path + ByteArray(64 - path.size),
        name = "n", timestamp = 0, latitude = null, longitude = null, lastModified = 0,
    )

    @Test
    fun aRouteIsSplitAtTheMeshesOwnHashWidth() {
        // 0x42 = 2 hops at 2-byte hashes, the author's mesh, with the real
        // hops from the capture. Splitting by 1 byte would show four
        // "hops" — the codebase's recurring defect.
        val c = contact(0x42, byteArrayOf(0x7f, 0x3c, 0xb3.toByte(), 0x89.toByte()))
        assertEquals("direct, 2 hops: 7f3c › b389", AirRequests.route(c))
    }

    @Test
    fun routeEdgeCases() {
        assertEquals("no stored route, so requests flood", AirRequests.route(contact(0xFF, ByteArray(0))))
        assertEquals("direct, 0 hops (in range)", AirRequests.route(contact(0x40, ByteArray(0))))
        assertEquals("direct, 1 hop: 0a", AirRequests.route(contact(0x01, byteArrayOf(0x0A))))
    }
}
