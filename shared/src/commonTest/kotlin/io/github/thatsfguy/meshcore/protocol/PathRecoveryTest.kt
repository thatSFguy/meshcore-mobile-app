package io.github.thatsfguy.meshcore.protocol

import io.github.thatsfguy.meshcore.protocol.PathRecovery.Stage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The escalation when a signed-in repeater goes quiet: ask, then clear
 * the route and ask again by flood. What carries the suite is that it
 * terminates — the engine loops on escalate() — and that the count it
 * promises is the count the walk actually takes.
 */
class PathRecoveryTest {

    @Test
    fun theOneRepairIsTheFlood() {
        assertEquals(Stage.Flooded, PathRecovery.escalate(Stage.Initial))
        assertEquals(Stage.Exhausted, PathRecovery.escalate(Stage.Flooded))
    }

    @Test
    fun aRequestThatAlreadyFloodedIsNotFloodedAgain() {
        // Captured: right after a ladder gave up, the route was clear, so
        // the next request flooded — and the ladder flooded it again.
        assertEquals(Stage.Exhausted, PathRecovery.escalate(Stage.Initial, sentAsFlood = true))
        assertEquals(Stage.Flooded, PathRecovery.escalate(Stage.Initial, sentAsFlood = false))
    }

    @Test
    fun escalationTerminatesAndExhaustedIsAbsorbing() {
        for (start in Stage.entries) {
            var stage = start
            var steps = 0
            while (stage != Stage.Exhausted) {
                stage = PathRecovery.escalate(stage)
                steps++
                assertTrue(steps <= Stage.entries.size, "no fixed point from $start")
            }
        }
        assertEquals(Stage.Exhausted, PathRecovery.escalate(Stage.Exhausted))
    }

    @Test
    fun escalationNeverGoesBackwards() {
        for (from in Stage.entries) {
            assertTrue(
                PathRecovery.escalate(from).ordinal > from.ordinal || from == Stage.Exhausted,
                "$from went backwards or sideways",
            )
        }
    }

    @Test
    fun theAttemptCountIsTheWalk() {
        // One request per stage before Exhausted. Derived from the walk,
        // not restated, so the constant cannot drift from the ladder.
        var stage = Stage.Initial
        var requests = 0
        while (stage != Stage.Exhausted) {
            requests++
            stage = PathRecovery.escalate(stage)
        }
        assertEquals(requests, PathRecovery.REQUEST_ATTEMPTS)
        assertEquals(PathRecovery.REQUEST_ATTEMPTS, BinaryRequestBudget.RECOVERY_ATTEMPTS)
    }

    @Test
    fun onlyTheRepairIsNarrated() {
        assertNull(PathRecovery.progressLabel(Stage.Initial))
        assertNull(PathRecovery.progressLabel(Stage.Exhausted))
        assertNotNull(PathRecovery.progressLabel(Stage.Flooded))
    }

    @Test
    fun theMessagesDoNotBlameTheSession() {
        // There is no session to expire — the ACL entry is permanent and
        // survives reboot.
        val all: List<String> = Stage.entries.mapNotNull { PathRecovery.progressLabel(it) } +
            listOf(PathRecovery.EXHAUSTED_MESSAGE)
        for (text in all) {
            val lower = text.lowercase()
            assertFalse(lower.contains("session"), "blames the session: $text")
            assertFalse(lower.contains("expired"), "claims expiry: $text")
            assertFalse(lower.contains("logged out"), "claims a logout: $text")
        }
    }

    @Test
    fun theRepairLabelSaysWhatIsActuallyDone() {
        // Not "signing in again": nothing signs in any more.
        val label = PathRecovery.progressLabel(Stage.Flooded)!!.lowercase()
        assertTrue(label.contains("flood"), label)
        assertFalse(label.contains("sign"), label)
    }

    @Test
    fun aPinnedRouteIsNotRecovered() {
        // The repair clears the stored route; for a pinned one that is
        // overwriting the user's choice.
        assertFalse(PathRecovery.shouldAttempt(pinned = true))
        assertTrue(PathRecovery.shouldAttempt(pinned = false))
    }

    @Test
    fun thePinnedMessageNamesTheFix() {
        val text = PathRecovery.PINNED_MESSAGE
        assertTrue(text.contains("pinned"), text)
        assertTrue(text.contains("Auto"), text)
        val lower = text.lowercase()
        assertFalse(lower.contains("session"), "blames the session: $text")
        assertFalse(lower.contains("logged out"), "claims a logout: $text")
    }
}
