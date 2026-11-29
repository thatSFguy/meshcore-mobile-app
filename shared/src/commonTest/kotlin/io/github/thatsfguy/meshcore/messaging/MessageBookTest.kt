package io.github.thatsfguy.meshcore.messaging

import io.github.thatsfguy.meshcore.crypto.Sha256
import io.github.thatsfguy.meshcore.protocol.MeshCoreOneReactions
import io.github.thatsfguy.meshcore.protocol.Reactions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessageBookTest {

    private var clock = 1_000L
    private fun book(keep: Int = MessageBook.DEFAULT_KEEP_PER_THREAD) =
        MessageBook(keepPerThread = keep, nowMs = { clock++ })

    private val dm = "dm|aabbccddeeff"
    private val ch = "ch|0"

    @Test
    fun anInboundMessageBecomesARowAndCountsAsUnread() {
        val b = book()
        assertEquals(MessageBook.Inbound.Added, b.receive(dm, false, null, "hello", 100, "k1"))
        assertEquals(listOf("hello"), b.thread(dm).map { it.text })
        assertEquals(1, b.unread.value[dm])
        assertEquals(1, b.unreadTotal())
    }

    @Test
    fun aRetriedMessageIsOneRowWithTwoCopies() {
        val b = book()
        b.receive(dm, false, null, "hello", 100, "k1")
        assertEquals(MessageBook.Inbound.Duplicate, b.receive(dm, false, null, "hello", 100, "k1", hops = 3))
        val rows = b.thread(dm)
        assertEquals(1, rows.size)
        assertEquals(2, rows[0].copies)
        // The later copy fills in what the first did not know.
        assertEquals(3, rows[0].hops)
        assertEquals(1, b.unread.value[dm], "a copy must not count as another unread")
    }

    @Test
    fun aMessageWithNoKeyIsNeverMergedWithAnother() {
        // A null key cannot be deduped; two of them are two messages.
        val b = book()
        b.receive(dm, false, null, "same", 100, null)
        b.receive(dm, false, null, "same", 100, null)
        assertEquals(2, b.thread(dm).size)
    }

    @Test
    fun theEchoOfOurOwnChannelPostIsNotANewMessage() {
        val b = book()
        val id = b.addOutgoing(ch, "Me", "hi all", 200, contentKey = "ck")
        assertEquals(MessageBook.Inbound.Duplicate, b.receive(ch, true, "Me", "hi all", 200, "ck"))
        val row = b.thread(ch).single()
        assertEquals(id, row.id)
        assertTrue(row.outgoing)
        assertEquals(1, row.copies)
        assertNull(b.unread.value[ch])
    }

    @Test
    fun theOpenThreadAccruesNoUnread() {
        val b = book()
        b.activeThread = dm
        b.receive(dm, false, null, "hello", 100, "k1")
        assertNull(b.unread.value[dm])
        b.receive(ch, true, "Bob", "elsewhere", 100, "k2")
        assertEquals(1, b.unread.value[ch])
    }

    @Test
    fun openingAThreadMarksItRead() {
        val b = book()
        b.receive(dm, false, null, "a", 100, "k1")
        b.receive(dm, false, null, "b", 101, "k2")
        assertEquals(2, b.unread.value[dm])
        b.activeThread = dm
        assertNull(b.unread.value[dm])
    }

    @Test
    fun aReactionAttachesToItsTargetInsteadOfBecomingText() {
        val b = book()
        b.receive(ch, true, "Bob", "lunch at noon?", 1_700_000_000, "k1")
        val hash = Reactions.targetHash(1_700_000_000, "Bob", "lunch at noon?")
        val wire = Reactions.encode(hash, Reactions.ALL[0])!!
        assertEquals(MessageBook.Inbound.Reacted, b.receive(ch, true, "Ann", wire, 1_700_000_005, "r1"))
        val rows = b.thread(ch)
        assertEquals(1, rows.size, "the reaction must not land as a line of text")
        assertEquals(mapOf(Reactions.ALL[0] to 1), rows[0].reactions)
    }

    @Test
    fun meshCoreOneReactionsAttachInBothChannelOrders() {
        // iOS reads reactions only through this book; MeshCore One sends
        // "@[Bob]👍\nhash" since its 1.4.1 and "👍@[Bob]\nhash" before.
        val b = book()
        b.receive(ch, true, "Bob", "lunch at noon?", 1_700_000_000, "k1")
        val hash = MeshCoreOneReactions.targetHash("lunch at noon?", 1_700_000_000, Sha256::hash)
        assertEquals(MessageBook.Inbound.Reacted, b.receive(ch, true, "Ann", "@[Bob]👍\n$hash", 1_700_000_005, "r1"))
        assertEquals(MessageBook.Inbound.Reacted, b.receive(ch, true, "Cy", "👍@[Bob]\n$hash", 1_700_000_006, "r2"))
        val rows = b.thread(ch)
        assertEquals(1, rows.size, "the reactions must not land as lines of text")
        assertEquals(mapOf("👍" to 2), rows[0].reactions)
    }

    @Test
    fun aMeshCoreOneReactionNamingAnotherAuthorIsConsumedWithoutLanding() {
        val b = book()
        b.receive(ch, true, "Bob", "lunch at noon?", 1_700_000_000, "k1")
        val hash = MeshCoreOneReactions.targetHash("lunch at noon?", 1_700_000_000, Sha256::hash)
        assertEquals(MessageBook.Inbound.Consumed, b.receive(ch, true, "Ann", "@[Dee]👍\n$hash", 1_700_000_005, "r1"))
        assertEquals(emptyMap(), b.thread(ch).single().reactions)
    }

    @Test
    fun aMeshCoreOneDirectReactionAttaches() {
        val b = book()
        b.receive(dm, false, null, "ok?", 1_700_000_000, "k1")
        val hash = MeshCoreOneReactions.targetHash("ok?", 1_700_000_000, Sha256::hash)
        assertEquals(MessageBook.Inbound.Reacted, b.receive(dm, false, null, "🔥\n$hash", 1_700_000_005, "r1"))
        assertEquals(mapOf("🔥" to 1), b.thread(dm).single().reactions)
    }

    @Test
    fun aRetriedReactionCountsOnce() {
        val b = book()
        b.receive(dm, false, null, "ok?", 1_700_000_000, "k1")
        val wire = Reactions.encode(Reactions.targetHash(1_700_000_000, null, "ok?"), Reactions.ALL[1])!!
        b.receive(dm, false, null, wire, 1_700_000_005, "r1")
        assertEquals(MessageBook.Inbound.Consumed, b.receive(dm, false, null, wire, 1_700_000_005, "r1"))
        assertEquals(1, b.thread(dm).single().reactions[Reactions.ALL[1]])
    }

    @Test
    fun aReactionToNothingWeHoldIsConsumedSilently() {
        val b = book()
        val wire = Reactions.encode("abcd", Reactions.ALL[0])!!
        assertEquals(MessageBook.Inbound.Consumed, b.receive(dm, false, null, wire, 1, "r1"))
        assertTrue(b.thread(dm).isEmpty())
        assertNull(b.unread.value[dm])
    }

    @Test
    fun deliveredNeverMovesBackwards() {
        val b = book()
        val id = b.addOutgoing(dm, null, "hi", 100)
        b.updateStatus(id, MessageStatus.Delivered, ackHash = 7)
        b.updateStatus(id, MessageStatus.Failed)
        assertEquals(MessageStatus.Delivered, b.thread(dm).single().status)
        assertEquals(7L, b.thread(dm).single().ackHash)
    }

    @Test
    fun retentionDropsOnlyTheOldestOfTheSameThread() {
        val b = book(keep = 3)
        b.receive(ch, true, "x", "quiet dm neighbour", 1, "q")
        b.receive(dm, false, null, "keep me", 1, "d")
        for (i in 0 until 5) b.receive(ch, true, "x", "m$i", 10L + i, "c$i")
        assertEquals(listOf("m2", "m3", "m4"), b.thread(ch).map { it.text })
        assertEquals(listOf("keep me"), b.thread(dm).map { it.text })
    }

    @Test
    fun summariesAreMostRecentFirstWithUnread() {
        val b = book()
        b.receive(dm, false, null, "older", 1, "a")
        b.receive(ch, true, "x", "newer", 2, "b")
        val s = b.summaries()
        assertEquals(listOf(ch, dm), s.map { it.threadKey })
        assertEquals("newer", s[0].last?.text)
        assertEquals(1, s[0].unread)
    }

    @Test
    fun aSnapshotRoundTripsThroughJson() {
        val b = book()
        b.receive(dm, false, "Room: Al", "hi", 100, "k1", snr = 7.5, hops = 2)
        val out = b.addOutgoing(dm, null, "yo", 101)
        b.updateStatus(out, MessageStatus.Delivered, ackHash = 0xFFFF_FFFFL, attempts = 2)
        val restored = MessageBook.fromJson(b.toJson(), nowMs = { 0 })
        assertEquals(b.messages.value, restored.messages.value)
        assertEquals(b.unread.value, restored.unread.value)
        // New ids continue past the restored ones rather than colliding.
        val next = restored.addOutgoing(dm, null, "again", 102)
        assertTrue(next > b.messages.value.maxOf { it.id })
    }

    @Test
    fun aPendingRowFromAPreviousRunIsRestoredAsFailed() {
        val b = book()
        b.addOutgoing(dm, null, "never answered", 100)
        val sent = b.addOutgoing(dm, null, "radio took it", 101)
        b.updateStatus(sent, MessageStatus.Sent, ackHash = 9)
        val restored = MessageBook.fromJson(b.toJson(), nowMs = { 0 })
        assertEquals(
            listOf(MessageStatus.Failed, MessageStatus.Sent),
            restored.thread(dm).map { it.status },
        )
    }

    @Test
    fun anUnreadableFileGivesAnEmptyBookNotACrash() {
        for (bad in listOf(null, "", "{", "[]", "{\"messages\":7}", "\u0000\u0001")) {
            val restored = MessageBook.fromJson(bad, nowMs = { 0 })
            assertTrue(restored.messages.value.isEmpty(), "input: $bad")
        }
    }

    @Test
    fun readabilityIsJudgedBeforeLoading() {
        assertTrue(MessageBook.isReadable(null))
        assertTrue(MessageBook.isReadable("  "))
        assertTrue(MessageBook.isReadable(book().toJson()), "an empty book's own output")
        val b = book(); b.receive(dm, false, null, "x", 1, "k")
        assertTrue(MessageBook.isReadable(b.toJson()))
        for (bad in listOf("{", "[]", "{\"messages\":7}", "\u0000")) {
            kotlin.test.assertFalse(MessageBook.isReadable(bad), "input: $bad")
        }
    }

    @Test
    fun idsStayUniqueWhenTheFileUnderstatesNextId() {
        // A hand-edited or older file whose nextId lags its rows must not
        // hand out an id already in use — updateStatus would hit the
        // wrong message.
        val json = """{"nextId":1,"messages":[{"id":5,"threadKey":"$dm","outgoing":true,"text":"x","timestamp":1,"receivedAtMs":1,"status":"Sent"}]}"""
        val restored = MessageBook.fromJson(json, nowMs = { 0 })
        assertEquals(6L, restored.addOutgoing(dm, null, "y", 2))
    }

    @Test
    fun retentionByDaysJudgesAgeByOurClockNotTheSenders() {
        val day = 86_400_000L
        clock = 100 * day
        val b = book()
        // Arrived just now, but the sender's RTC says 2020.
        b.receive(dm, false, null, "fresh, wrong clock", 1_577_836_800L, "a")
        clock = 100 * day - 40 * day
        b.receive(dm, false, null, "really old", 1_900_000_000L, "b")
        clock = 100 * day
        val removed = b.applyRetention(io.github.thatsfguy.meshcore.protocol.Retention.Policy(
            io.github.thatsfguy.meshcore.protocol.Retention.Mode.Days, 30), nowMs = 100 * day)
        assertEquals(1, removed)
        assertEquals(listOf("fresh, wrong clock"), b.thread(dm).map { it.text })
    }

    @Test
    fun retentionByCountKeepsTheNewestOfEachThread() {
        val b = book()
        for (i in 0 until 5) b.receive(dm, false, null, "d$i", i.toLong(), "d$i")
        for (i in 0 until 2) b.receive(ch, true, "x", "c$i", i.toLong(), "c$i")
        val policy = io.github.thatsfguy.meshcore.protocol.Retention.Policy(
            io.github.thatsfguy.meshcore.protocol.Retention.Mode.Count, 3)
        assertEquals(2, b.applyRetention(policy, nowMs = clock))
        assertEquals(listOf("d2", "d3", "d4"), b.thread(dm).map { it.text })
        assertEquals(listOf("c0", "c1"), b.thread(ch).map { it.text })
    }

    @Test
    fun keepEverythingRemovesNothing() {
        val b = book()
        b.receive(dm, false, null, "x", 1, "k")
        assertEquals(0, b.applyRetention(io.github.thatsfguy.meshcore.protocol.Retention.Policy(), nowMs = Long.MAX_VALUE))
        assertEquals(1, b.thread(dm).size)
    }

    @Test
    fun aThreadEmptiedByRetentionLeavesNoUnread() {
        val b = book()
        b.receive(dm, false, null, "x", 1, "k")
        val policy = io.github.thatsfguy.meshcore.protocol.Retention.Policy(
            io.github.thatsfguy.meshcore.protocol.Retention.Mode.Days, 1)
        b.applyRetention(policy, nowMs = clock + 2 * 86_400_000L)
        assertTrue(b.thread(dm).isEmpty())
        assertEquals(0, b.unreadTotal())
    }

    // --- routes and repeats (iOS Phase 4) ------------------------------------

    @Test
    fun aRoutedArrivalKeepsItsMinusOneRatherThanLookingDirect() {
        val b = book()
        b.receive(dm, false, null, "hi", 1, "k", hops = -1)
        assertEquals(-1, b.thread(dm).single().hops)
    }

    @Test
    fun anArrivalRouteIsKeptAndNeverOverwrittenByALaterCopy() {
        val b = book()
        // b389c985: the real 2-byte-width route pinned by the heard-via suite.
        b.receive(dm, false, null, "hi", 1, "k", hops = 2, arrivalPathHex = "b389c985", arrivalHashWidth = 2)
        b.receive(dm, false, null, "hi", 1, "k", hops = 3, arrivalPathHex = "11112222", arrivalHashWidth = 2)
        val row = b.thread(dm).single()
        assertEquals("b389c985", row.arrivalPathHex)
        assertEquals(2, row.arrivalHashWidth)
        assertEquals(2, row.copies)
        assertEquals(2, row.hops)
    }

    @Test
    fun aLaterCopyFillsARouteTheFirstLacked() {
        val b = book()
        b.receive(ch, true, "Bob", "hey", 1, "c1", hops = 2)
        b.receive(ch, true, "Bob", "hey", 1, "c1", hops = 2, arrivalPathHex = "b389c985", arrivalHashWidth = 2)
        assertEquals("b389c985", b.thread(ch).single().arrivalPathHex)
        assertEquals("hey", b.latestArrival(ch)?.text)
    }

    @Test
    fun aRealCountReplacesRoutedButRoutedNeverReplacesACount() {
        val b = book()
        b.receive(dm, false, null, "a", 1, "k1", hops = -1)
        b.receive(dm, false, null, "a", 1, "k1", hops = 3)
        assertEquals(3, b.thread(dm).single().hops)
        b.receive(dm, false, null, "b", 2, "k2", hops = 3)
        b.receive(dm, false, null, "b", 2, "k2", hops = -1)
        assertEquals(3, b.thread(dm).last().hops)
    }

    @Test
    fun aMalformedRouteIsNotStored() {
        val b = book()
        b.receive(dm, false, null, "hi", 1, "k", hops = 1, arrivalPathHex = "b389", arrivalHashWidth = 9)
        assertNull(b.thread(dm).single().arrivalPathHex)
        assertNull(b.thread(dm).single().arrivalHashWidth)
    }

    @Test
    fun ourOwnChannelPostHeardBackRecordsWhoRepeatedIt() {
        val b = book()
        b.addOutgoing(ch, "Me", "hello", 1, "own")
        b.receive(ch, true, "Me", "hello", 1, "own", hops = 1, arrivalPathHex = "b389", arrivalHashWidth = 2)
        b.receive(ch, true, "Me", "hello", 1, "own", hops = 2, arrivalPathHex = "b389c985", arrivalHashWidth = 2)
        val row = b.thread(ch).single()
        assertEquals("b389c985", row.repeatHopsHex, "distinct relays, first-seen order")
        assertNull(row.arrivalPathHex, "our own post did not ARRIVE from anyone")
        assertEquals(1, row.copies)
    }

    @Test
    fun aHeardDmRepeatIsCreditedToTheRecentSendToThatRecipient() {
        val b = book()
        val id = b.addOutgoing(dm, null, "hi", 1)
        // dm thread key "aabbccddeeff": recipient hash 0xaa.
        assertTrue(b.noteDirectRepeat(0xaa, "c985", 2))
        assertEquals("c985", b.message(id)?.repeatHopsHex)
        // A different recipient byte credits nothing.
        assertTrue(!b.noteDirectRepeat(0x11, "b389", 2))
    }

    @Test
    fun twoSendsTooCloseToTellApartAreNeitherCredited() {
        val b = book()
        b.addOutgoing(dm, null, "one", 1)
        b.addOutgoing(dm, null, "two", 2)
        assertTrue(!b.noteDirectRepeat(0xaa, "c985", 2))
    }

    @Test
    fun aRepeatLongAfterTheSendIsNotCredited() {
        val b = book()
        b.addOutgoing(dm, null, "hi", 1)
        clock += MessageBook.DM_REPEAT_WINDOW_MS + 1
        assertTrue(!b.noteDirectRepeat(0xaa, "c985", 2))
    }

    @Test
    fun oldHistoryWithoutTheNewFieldsStillLoads() {
        val json = """{"version":1,"nextId":2,"messages":[{"id":1,"threadKey":"dm|aa","outgoing":false,"text":"x","timestamp":1,"receivedAtMs":1,"status":"Delivered","hops":2}]}"""
        val b = MessageBook.fromJson(json, { 1L })
        assertEquals(2, b.thread("dm|aa").single().hops)
        assertNull(b.thread("dm|aa").single().arrivalPathHex)
    }

    @Test
    fun channelSendersAreNewestFirstAndOnceEach() {
        val b = book()
        b.receive(ch, true, "Bob", "a", 1, "c1")
        b.receive(ch, true, "Amy", "b", 2, "c2")
        b.receive(ch, true, "Bob", "c", 3, "c3")
        b.addOutgoing(ch, "Me", "mine", 4, "c4")
        assertEquals(listOf("Bob", "Amy"), b.senderNames(ch))
    }

    @Test
    fun markingUnreadNeverLowersACountAndSparesTheOpenThread() {
        val b = book()
        b.markUnread(dm)
        assertEquals(1, b.unread.value[dm])
        b.receive(ch, true, "Bob", "a", 1, "c1")
        b.receive(ch, true, "Bob", "b", 2, "c2")
        b.markUnread(ch)
        assertEquals(2, b.unread.value[ch], "never fewer than it already had")
        b.markRead(dm)
        b.activeThread = dm
        b.markUnread(dm)
        assertNull(b.unread.value[dm], "the thread on screen accrues no unread")
    }

    @Test
    fun namesSeenCountsEachNameAndPutsTheLatestFirst() {
        val b = book()
        b.receive(ch, true, "Bob", "a", 1, "k1")
        b.receive(ch, true, "Ann", "b", 2, "k2")
        b.receive(ch, true, " Bob ", "c", 3, "k3")
        b.receive(dm, false, null, "d", 4, "k4")
        val seen = b.senders(ch)
        assertEquals(listOf("Bob", "Ann"), seen.map { it.name })
        assertEquals(2, seen.first().messageCount)
        assertTrue(seen.first().lastSeenAtMs > seen.last().lastSeenAtMs)
        assertTrue(b.senders(dm).isEmpty(), "a DM names no author")
    }
}
