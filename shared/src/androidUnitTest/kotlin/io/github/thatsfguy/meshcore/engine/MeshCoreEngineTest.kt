package io.github.thatsfguy.meshcore.engine

import io.github.thatsfguy.meshcore.model.Channel
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.protocol.BufferWriter
import io.github.thatsfguy.meshcore.protocol.ChannelCrypto
import io.github.thatsfguy.meshcore.protocol.AccessList
import io.github.thatsfguy.meshcore.protocol.RadioDefaultScope
import io.github.thatsfguy.meshcore.protocol.BinaryRequestBudget
import io.github.thatsfguy.meshcore.protocol.PathRecovery
import io.github.thatsfguy.meshcore.protocol.Advert
import io.github.thatsfguy.meshcore.protocol.Codes
import io.github.thatsfguy.meshcore.protocol.HeardRepeats
import io.github.thatsfguy.meshcore.protocol.ShareUri
import io.github.thatsfguy.meshcore.protocol.MeshIdentity
import io.github.thatsfguy.meshcore.protocol.RoutingMode
import io.github.thatsfguy.meshcore.util.toHex
import io.github.thatsfguy.meshcore.transport.IncomingFrame
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Engine-level tests against a scripted fake radio: every frame the
 * engine sends is answered the way MeshCore firmware would, so the
 * handshake → sync → messaging pipeline is exercised end-to-end without
 * hardware.
 */
class MeshCoreEngineTest {

    private val crypto = AndroidCryptoProvider()

    private class FakeRadio : Transport {
        override val state = MutableStateFlow(TransportState.Disconnected)
        private val _incoming = MutableSharedFlow<IncomingFrame>(extraBufferCapacity = 256)
        override val incoming: Flow<IncomingFrame> = _incoming.asSharedFlow()

        val sentFrames = ArrayList<ByteArray>()
        var responder: (ByteArray) -> List<ByteArray> = { emptyList() }

        override suspend fun connect() { state.value = TransportState.Connected }
        override suspend fun disconnect() { state.value = TransportState.Disconnected }

        override suspend fun send(frame: ByteArray) {
            sentFrames.add(frame)
            for (reply in responder(frame)) push(reply)
        }

        fun push(frame: ByteArray) {
            check(_incoming.tryEmit(IncomingFrame(frame))) { "test flow overflow" }
        }
    }

    private fun selfInfoFrame(pubKey: ByteArray, name: String = "MyNode"): ByteArray {
        val w = BufferWriter()
        w.writeByte(Codes.RESP_CODE_SELF_INFO)
        w.writeByte(Codes.ADV_TYPE_CHAT)
        w.writeByte(22); w.writeByte(30)
        w.writeBytes(pubKey)
        w.writeInt32LE(0); w.writeInt32LE(0)
        w.writeByte(1); w.writeByte(1); w.writeByte(0); w.writeByte(1)
        w.writeUInt32LE(910_525L); w.writeUInt32LE(250_000L)
        w.writeByte(10); w.writeByte(5)
        w.writeString(name); w.writeByte(0)
        return w.toBytes()
    }

    private fun deviceInfoFrame(maxChannels: Int = 4): ByteArray {
        val f = ByteArray(4)
        f[0] = Codes.RESP_CODE_DEVICE_INFO.toByte()
        f[1] = 10          // fw ver
        f[2] = 100         // max contacts / 2
        f[3] = maxChannels.toByte()
        return f
    }

    private fun channelInfoFrame(index: Int, name: String, psk: ByteArray): ByteArray {
        val w = BufferWriter()
        w.writeByte(Codes.RESP_CODE_CHANNEL_INFO)
        w.writeByte(index)
        w.writeFixedCString(name, 32)
        w.writeBytesPadded(psk, 16)
        return w.toBytes()
    }

    private fun currTimeFrame(ts: Long): ByteArray {
        val w = BufferWriter()
        w.writeByte(Codes.RESP_CODE_CURR_TIME)
        w.writeUInt32LE(ts)
        return w.toBytes()
    }

    private fun contactFrame(
        pubKey: ByteArray,
        name: String,
        outPath: ByteArray = ByteArray(0),
        lastModified: Long = 1L,
        latMicros: Int = 0,
        lonMicros: Int = 0,
    ): ByteArray {
        val w = BufferWriter()
        w.writeByte(Codes.RESP_CODE_CONTACT)
        w.writeBytes(pubKey)
        w.writeByte(Codes.ADV_TYPE_CHAT)
        w.writeByte(0)
        w.writeByte(outPath.size)
        w.writeBytesPadded(outPath, 64)
        w.writeFixedCString(name, 32)
        w.writeUInt32LE(1L)
        w.writeInt32LE(latMicros); w.writeInt32LE(lonMicros)
        w.writeUInt32LE(lastModified)
        return w.toBytes()
    }

    private val now = 1_700_000_000L
    private val selfKey = ByteArray(32) { 1 }
    private val peerKey = ByteArray(32) { (it + 40).toByte() }
    private val psk = ChannelCrypto.PUBLIC_CHANNEL_PSK

    /** Standard firmware behavior for the handshake + initial syncs. */
    private fun standardResponder(radio: FakeRadio): (ByteArray) -> List<ByteArray> = { frame ->
        when (frame[0].toInt() and 0xFF) {
            Codes.CMD_APP_START -> listOf(selfInfoFrame(selfKey))
            Codes.CMD_DEVICE_QUERY -> listOf(deviceInfoFrame())
            Codes.CMD_GET_DEVICE_TIME -> listOf(currTimeFrame(now))
            Codes.CMD_GET_CHANNEL -> {
                val idx = frame[1].toInt()
                if (idx == 0) listOf(channelInfoFrame(0, "Public", psk))
                else listOf(channelInfoFrame(idx, "", ByteArray(16)))
            }
            Codes.CMD_GET_CONTACTS -> listOf(
                byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 1, 0, 0, 0),
                contactFrame(peerKey, "peer"),
                byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
            )
            Codes.CMD_GET_BATT_AND_STORAGE -> listOf(
                byteArrayOf(Codes.RESP_CODE_BATT_AND_STORAGE.toByte(), 0x9A.toByte(), 0x0F, 0, 0, 0, 0, 0, 0, 0, 0),
            )
            Codes.CMD_GET_CUSTOM_VAR -> listOf(
                byteArrayOf(Codes.RESP_CODE_CUSTOM_VARS.toByte(), 0),
            )
            Codes.CMD_SYNC_NEXT_MESSAGE -> listOf(
                byteArrayOf(Codes.RESP_CODE_NO_MORE_MESSAGES.toByte()),
            )
            Codes.CMD_SEND_TXT_MSG, Codes.CMD_SEND_CHANNEL_TXT_MSG -> {
                val w = BufferWriter()
                w.writeByte(Codes.RESP_CODE_SENT)
                w.writeByte(0)
                w.writeUInt32LE(0xABCD1234L)
                w.writeUInt32LE(3000L)
                listOf(w.toBytes())
            }
            Codes.CMD_SEND_LOGIN -> listOf(loginSentFrame(), loginSuccessPush())
            // Firmware without a saved default answers the unknown command
            // with an error. defaultScopeResponder models firmware with one.
            Codes.CMD_GET_DEFAULT_FLOOD_SCOPE, Codes.CMD_SET_DEFAULT_FLOOD_SCOPE ->
                listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 1))
            else -> listOf(byteArrayOf(Codes.RESP_CODE_OK.toByte()))
        }
    }

    /**
     * Firmware that keeps a saved default scope, answering 63/64 the way
     * companion_radio/MyMesh.cpp:1940-1966 does — including taking the
     * name only when 0 < strlen < 31 and treating a short frame as "clear".
     */
    private class DefaultScopeRadio(var name: String? = null, var key: ByteArray? = null)

    private fun defaultScopeResponder(
        radio: FakeRadio,
        held: DefaultScopeRadio,
    ): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        return { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_GET_DEFAULT_FLOOD_SCOPE -> {
                    val n = held.name
                    val k = held.key
                    if (n.isNullOrEmpty() || k == null) {
                        listOf(byteArrayOf(Codes.RESP_CODE_DEFAULT_FLOOD_SCOPE.toByte()))
                    } else {
                        val w = BufferWriter()
                        w.writeByte(Codes.RESP_CODE_DEFAULT_FLOOD_SCOPE)
                        w.writeBytesPadded(n.encodeToByteArray(), 31)
                        w.writeBytes(k)
                        listOf(w.toBytes())
                    }
                }
                Codes.CMD_SET_DEFAULT_FLOOD_SCOPE -> {
                    if (frame.size >= 1 + 31 + 16) {
                        val raw = frame.copyOfRange(1, 32)
                        val end = raw.indexOfFirst { it.toInt() == 0 }.let { if (it < 0) 31 else it }
                        if (end in 1..30) {
                            held.name = raw.copyOfRange(0, end).decodeToString()
                            held.key = frame.copyOfRange(32, 48)
                            listOf(byteArrayOf(Codes.RESP_CODE_OK.toByte()))
                        } else {
                            listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 6))
                        }
                    } else {
                        held.name = null
                        held.key = null
                        listOf(byteArrayOf(Codes.RESP_CODE_OK.toByte()))
                    }
                }
                else -> base(frame)
            }
        }
    }

    private fun FakeRadio.framesOf(cmd: Int): List<ByteArray> =
        sentFrames.filter { it[0].toInt() and 0xFF == cmd }


    /**
     * The 10-byte frame the firmware actually answers CMD_SEND_LOGIN
     * with: `RESP_CODE_SENT`, is_flood, the first 4 bytes of the peer
     * key as a correlation tag, then its own airtime estimate
     * (`companion_radio/MyMesh.cpp`, CMD_SEND_LOGIN branch).
     *
     * The fake used to reply with the success push alone, which is not
     * a thing the firmware ever does. Nothing noticed until the client
     * started reading the estimate — a fake that disagrees with the
     * hardware is the failure LESSONS §8 is about, and this one was
     * written by the same hand as the code it was testing.
     */
    private fun loginSentFrame(estTimeoutMs: Long = 3_000L, flood: Boolean = false): ByteArray {
        val w = BufferWriter()
        w.writeByte(Codes.RESP_CODE_SENT)
        w.writeByte(if (flood) 1 else 0)
        w.writeBytes(peerKey.copyOfRange(0, 4))
        w.writeUInt32LE(estTimeoutMs)
        return w.toBytes()
    }

    private fun loginSuccessPush(isAdmin: Boolean = true): ByteArray {
        val w = BufferWriter()
        w.writeByte(Codes.PUSH_CODE_LOGIN_SUCCESS)
        w.writeByte(if (isAdmin) 1 else 0)
        w.writeBytes(peerKey.copyOfRange(0, 6))
        w.writeUInt32LE(now)
        return w.toBytes()
    }

    private fun loginFailPush(): ByteArray =
        byteArrayOf(Codes.PUSH_CODE_LOGIN_FAIL.toByte())

    /** Standard firmware, except login answers per attempt index. */
    private fun loginResponder(
        radio: FakeRadio,
        outPath: ByteArray = ByteArray(0),
        replies: (Int) -> List<ByteArray>,
    ): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        var attempts = 0
        return { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_LOGIN -> replies(attempts++)
                Codes.CMD_GET_CONTACTS -> listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 1, 0, 0, 0),
                    contactFrame(peerKey, "peer", outPath),
                    byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                )
                else -> base(frame)
            }
        }
    }

    private fun FakeRadio.countOf(cmd: Int): Int =
        sentFrames.count { (it[0].toInt() and 0xFF) == cmd }

    private suspend fun MeshCoreEngine.awaitReady() {
        withTimeout(10_000) { state.first { it == EngineState.Ready } }
        // Let the post-handshake sync sequence finish.
        withTimeout(10_000) {
            meshEvents.first { it is MeshEvent.ContactsSynced }
        }
    }

    @Test
    fun handshakeReachesReadyAndSyncs() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()

        engine.awaitReady()
        assertEquals("MyNode", engine.selfInfo.value?.name)
        assertEquals(4, engine.deviceInfo.value?.maxChannels)
        assertEquals(1, engine.channels.value.size)
        assertEquals("Public", engine.channels.value[0].name)
        assertEquals(1, engine.contacts.value.size)
        assertEquals("peer", engine.contacts.value.values.first().name)
        // Battery refresh runs after the contact sync — await the flow.
        val battery = withTimeout(10_000) { engine.battery.first { it != null } }
        assertEquals(3994, battery?.batteryMillivolts)
    }

    @Test
    fun sendDirectMessageReturnsAckHash() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val sent = engine.sendDirectMessage(peerKey, "hello")
        assertNotNull(sent)
        assertEquals(0xABCD1234L, sent.ackHash)

        // Delivery confirmation push resolves as MessageDelivered.
        val w = BufferWriter()
        w.writeByte(Codes.PUSH_CODE_SEND_CONFIRMED)
        w.writeUInt32LE(0xABCD1234L)
        w.writeUInt32LE(210L)
        val delivered = async {
            withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.MessageDelivered } }
        }
        yield()
        radio.push(w.toBytes())
        val ev = delivered.await() as MeshEvent.MessageDelivered
        assertEquals(210L, ev.tripMs)
    }

    @Test
    fun channelSendAcceptsGenericOk() = runTest {
        // Real firmware answers a group send with RESP_CODE_OK, not
        // RESP_CODE_SENT (first-hardware-session finding, 2026-07-31).
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_CHANNEL_TXT_MSG ->
                    listOf(byteArrayOf(Codes.RESP_CODE_OK.toByte()))
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertTrue(engine.sendChannelMessage(0, "hello", now))
        // Frame carries the caller's timestamp so echo dedup keys match.
        val frame = radio.sentFrames.last { it[0].toInt() == Codes.CMD_SEND_CHANNEL_TXT_MSG }
        val r = io.github.thatsfguy.meshcore.protocol.BufferReader(frame)
        r.skipBytes(3)
        assertEquals(now, r.readUInt32LE())

        // Same inputs → same content key (what the echo will hash to).
        assertEquals(
            engine.channelContentKey(0, now, "MyNode", "hello"),
            engine.channelContentKey(0, now, "MyNode", "hello"),
        )
    }

    @Test
    fun cliQueryAwaitsTheRepeatersTextReply() = runTest {
        // The form-based admin UI depends on: send "get freq" → radio
        // ACKs (RESP_CODE_SENT) → repeater's reply arrives later as a
        // contact message from that node → returned as the value.
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_TXT_MSG -> {
                    val sent = BufferWriter().apply {
                        writeByte(Codes.RESP_CODE_SENT)
                        writeByte(0)
                        writeUInt32LE(1L)
                        writeUInt32LE(1000L)
                    }.toBytes()
                    val reply = BufferWriter().apply {
                        writeByte(Codes.RESP_CODE_CONTACT_MSG_RECV)
                        writeBytes(peerKey.copyOfRange(0, 6))
                        writeByte(0)
                        writeByte(Codes.TXT_TYPE_CLI_DATA)
                        writeUInt32LE(now)
                        writeString("> 910.525")
                        writeByte(0)
                    }.toBytes()
                    listOf(sent, reply)
                }
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val reply = engine.sendCliAndAwaitReply(peerKey, "get freq")
        assertEquals("> 910.525", reply)
        assertEquals(
            "910.525",
            io.github.thatsfguy.meshcore.protocol.CliReplies.extractGetValue(reply!!),
        )
    }

    // ------------------------------------------------------------------
    // CLI exchanges: resend, and keeping an answer with its question
    // ------------------------------------------------------------------

    private fun cliReplyFrame(text: String): ByteArray = BufferWriter().apply {
        writeByte(Codes.RESP_CODE_CONTACT_MSG_RECV)
        writeBytes(peerKey.copyOfRange(0, 6))
        writeByte(0)
        writeByte(Codes.TXT_TYPE_CLI_DATA)
        writeUInt32LE(now)
        writeString(text)
        writeByte(0)
    }.toBytes()

    /** The command text of a CMD_SEND_TXT_MSG frame (Frames.sendCliCommand). */
    private fun cliCommandOf(frame: ByteArray): String =
        frame.copyOfRange(13, frame.size).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()

    /**
     * A repeater that answers the [n]th send of each command (0-based)
     * with whatever [answers] returns — nothing, or several replies,
     * including late answers to earlier commands.
     */
    private fun cliRadio(answers: (command: String, n: Int) -> List<String>): FakeRadio {
        val radio = FakeRadio()
        val sends = HashMap<String, Int>()
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_SEND_TXT_MSG) {
                val command = cliCommandOf(frame)
                val n = sends[command] ?: 0
                sends[command] = n + 1
                standardResponder(radio)(frame) + answers(command, n).map { cliReplyFrame(it) }
            } else {
                standardResponder(radio)(frame)
            }
        }
        return radio
    }

    private fun FakeRadio.cliSends(command: String): Int = sentFrames.count {
        (it[0].toInt() and 0xFF) == Codes.CMD_SEND_TXT_MSG && cliCommandOf(it) == command
    }

    @Test
    fun aReadTheNodeIgnoredIsAskedAgain() = runTest {
        // The first send's answer is lost; the second is answered.
        val radio = cliRadio { command, n ->
            if (command == "get flood.max.unscoped" && n == 1) listOf("> 3") else emptyList()
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertEquals("> 3", engine.sendCliAndAwaitReply(peerKey, "get flood.max.unscoped"))
        assertEquals(2, radio.cliSends("get flood.max.unscoped"))
    }

    @Test
    fun aSilentReadStopsAtThreeSends() = runTest {
        val radio = cliRadio { _, _ -> emptyList() }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertNull(engine.sendCliAndAwaitReply(peerKey, "ver"))
        assertEquals(3, radio.cliSends("ver"))
    }

    @Test
    fun aWriteIsNeverSentTwice() = runTest {
        val radio = cliRadio { _, _ -> emptyList() }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertNull(engine.sendCliAndAwaitReply(peerKey, "set flood.max.unscoped 3"))
        assertEquals(1, radio.cliSends("set flood.max.unscoped 3"))
    }

    @Test
    fun aLateAnswerToAnotherCommandIsNotTakenAsThisOnes() = runTest {
        // The Regions-screen failure: `ver`'s answer arrives while the
        // hop limit is being asked for. Taken positionally it becomes
        // the hop limit's answer, which holds no number.
        val radio = cliRadio { command, _ ->
            if (command == "get flood.max.unscoped") {
                listOf("v1.16.0-07a3ca9 (Build: 06-Jun-2026)", "> 3")
            } else {
                emptyList()
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertEquals("> 3", engine.sendCliAndAwaitReply(peerKey, "get flood.max.unscoped"))
        assertEquals(1, radio.cliSends("get flood.max.unscoped"))
    }

    @Test
    fun theSecondAnswerToAResentReadIsNotTakenByTheNext() = runTest {
        // `get a` answers only on its resend; the first send's answer
        // was merely slow and lands while `get b` is waiting.
        val radio = cliRadio { command, n ->
            when {
                command == "get a" && n == 1 -> listOf("> 5")
                command == "get b" -> listOf("> 5", "> 7")
                else -> emptyList()
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertEquals("> 5", engine.sendCliAndAwaitReply(peerKey, "get a"))
        assertEquals("> 7", engine.sendCliAndAwaitReply(peerKey, "get b"))
    }

    @Test
    fun concurrentQueriesEachGetTheirOwnAnswer() = runTest {
        // The settings form launches its writes without waiting for each
        // other. Interleaved, the second waiter took the first's answer.
        val radio = cliRadio { command, _ ->
            when (command) {
                "get radio" -> listOf("> 910.525,250,10,5")
                "get tx" -> listOf("> 22")
                else -> emptyList()
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val a = async { engine.sendCliAndAwaitReply(peerKey, "get radio") }
        val b = async { engine.sendCliAndAwaitReply(peerKey, "get tx") }
        assertEquals("> 910.525,250,10,5", a.await())
        assertEquals("> 22", b.await())
    }

    @Test
    fun loginSucceedsAgainstFakeRepeater() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val outcome = engine.sendLogin(peerKey, "secret")
        assertTrue(outcome.accepted)
        assertTrue(outcome.answered)
    }

    /**
     * A rejected password must be sent exactly once.
     *
     * Retrying cannot change the answer, and CMD_SEND_LOGIN carries the
     * password in CLEARTEXT (§12) — two more transmissions to be told
     * "no" again is airtime spent putting a secret on the air.
     */
    @Test
    fun aRejectedLoginIsNotRetried() = runTest {
        val radio = FakeRadio()
        radio.responder = loginResponder(radio) { listOf(loginSentFrame(), loginFailPush()) }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val outcome = engine.sendLoginWithRetry(peerKey, "wrong")
        assertFalse(outcome.accepted)
        // The node spoke. That is the difference between "wrong
        // password" and "out of range", and the UI says different
        // things for each.
        assertTrue(outcome.answered)
        assertEquals(1, radio.countOf(Codes.CMD_SEND_LOGIN))
    }

    /** Silence is the failure retrying exists for. */
    @Test
    fun aLoginThatIsNeverAnsweredIsRetried() = runTest {
        val radio = FakeRadio()
        radio.responder = loginResponder(radio) { listOf(loginSentFrame()) }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val outcome = engine.sendLoginWithRetry(peerKey, "secret")
        assertFalse(outcome.accepted)
        assertFalse(outcome.answered)
        assertEquals(3, radio.countOf(Codes.CMD_SEND_LOGIN))
    }

    @Test
    fun aLoginThatSucceedsOnRetryStopsThere() = runTest {
        val radio = FakeRadio()
        radio.responder = loginResponder(radio) { attempt ->
            if (attempt == 0) listOf(loginSentFrame())
            else listOf(loginSentFrame(), loginSuccessPush())
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertTrue(engine.sendLoginWithRetry(peerKey, "secret").accepted)
        assertEquals(2, radio.countOf(Codes.CMD_SEND_LOGIN))
    }

    /**
     * The last attempt clears the stored path, which is what makes a
     * login survive a repeater going away — the firmware routes a login
     * over `out_path` exactly like a text message
     * (`BaseChatMesh::sendLogin`), so it inherits the same stale-path
     * failure and the same remedy.
     */
    @Test
    fun aContactWithNoPathIsNeverReset() = runTest {
        // Already flooding — there is nothing to clear, and spending a
        // round trip to reach the state we are in is not a fallback.
        val radio = FakeRadio()
        radio.responder = loginResponder(radio) { listOf(loginSentFrame()) }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        engine.sendLoginWithRetry(peerKey, "secret")
        assertEquals(0, radio.countOf(Codes.CMD_RESET_PATH))
    }

    @Test
    fun theFloodFallbackCanBeTurnedOff() = runTest {
        val radio = FakeRadio()
        radio.responder = loginResponder(radio, outPath = byteArrayOf(0x11, 0x22)) {
            listOf(loginSentFrame())
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        engine.sendLoginWithRetry(peerKey, "secret", floodFallbackEnabled = false)
        assertEquals(3, radio.countOf(Codes.CMD_SEND_LOGIN))
        assertEquals(0, radio.countOf(Codes.CMD_RESET_PATH))
    }

    @Test
    fun rxLogChannelMessageDecrypts() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        // Build a GRP_TXT RX-log push encrypted with the Public PSK.
        val pw = BufferWriter()
        pw.writeUInt32LE(1234L)
        pw.writeByte(0)
        pw.writeString("carol: off grid")
        pw.writeByte(0)
        val encrypted = ChannelCrypto.encryptForTest(crypto, psk, pw.toBytes())
        val header = (Codes.PAYLOAD_TYPE_GRP_TXT shl 2) or 0x01
        val packet = byteArrayOf(header.toByte(), 0x00) +
            byteArrayOf(ChannelCrypto.channelHash(crypto, psk).toByte()) + encrypted
        val push = byteArrayOf(Codes.PUSH_CODE_LOG_RX_DATA.toByte(), 40, 0xB0.toByte()) + packet

        val waiter = async {
            withTimeout(5_000) {
                engine.meshEvents.first { it is MeshEvent.ChannelMessageReceived }
            }
        }
        yield()
        radio.push(push)
        val msg = waiter.await() as MeshEvent.ChannelMessageReceived
        assertEquals("carol", msg.senderName)
        assertEquals("off grid", msg.text)
        assertEquals(0, msg.channelIndex)
    }

    @Test
    fun radioStatsReadBothSubtypesFromTheRadio() = runTest {
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_STATS) {
                when (frame[1].toInt()) {
                    Codes.STATS_TYPE_RADIO -> listOf(
                        byteArrayOf(24, 1, 0x90.toByte(), 0xFF.toByte(), (-87).toByte(), 26) +
                            ByteArray(8),
                    )
                    Codes.STATS_TYPE_PACKETS -> listOf(
                        byteArrayOf(24, 2) + ByteArray(28).also { it[0] = 12; it[24] = 3 },
                    )
                    else -> listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 6))
                }
            } else {
                base(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val s = assertIs<MeshCoreEngine.Stats.Reading>(engine.getRadioStats())
        assertEquals(-112, s.radio.noiseFloorDbm)
        assertEquals(-87, s.radio.lastRssiDbm)
        assertEquals(6.5, s.radio.lastSnrDb)
        assertEquals(12, s.packets?.received)
        assertEquals(3, s.packets?.receiveErrors)
    }

    @Test
    fun olderFirmwareRefusingStatsIsUnsupportedNotSilence() = runTest {
        // Pre-v8 firmware has no CMD_GET_STATS and answers with an error.
        // That must read as "not supported" — a definite answer — so the
        // screen stops asking, rather than as a radio that went quiet.
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_STATS) {
                listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 1))
            } else {
                base(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertEquals(MeshCoreEngine.Stats.Unsupported, engine.getRadioStats())
    }

    @Test
    fun radioStatsWithoutPacketCountersStillShowTheRadioReading() = runTest {
        // The packet counters are a second request. If that one goes
        // unanswered, the noise floor already in hand must not be thrown
        // away with it.
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_STATS) {
                if (frame[1].toInt() == Codes.STATS_TYPE_RADIO) {
                    listOf(byteArrayOf(24, 1, 0x90.toByte(), 0xFF.toByte(), (-87).toByte(), 26) + ByteArray(8))
                } else {
                    emptyList() // PACKETS: silence
                }
            } else {
                base(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val s = assertIs<MeshCoreEngine.Stats.Reading>(engine.getRadioStats())
        assertEquals(-112, s.radio.noiseFloorDbm)
        assertNull(s.packets)
    }

    @Test
    fun aSilentRadioIsNoReadingNotUnsupported() = runTest {
        // Silence is not a refusal: Unsupported would make the screen stop
        // asking for good, over what may be one dropped frame.
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_STATS) emptyList() else base(frame)
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertNull(engine.getRadioStats())
    }

    @Test
    fun aQueuedChannelMessageKeepsItsSnr() = runTest {
        // The same message reaches the app two ways: decrypted from the RX
        // log (which always carried SNR) or as RESP_CODE_CHANNEL_MSG_RECV_V3,
        // whose byte 1 is `(int8_t)(pkt->getSNR() * 4)`
        // (companion_radio/MyMesh.cpp:563). The parser skipped that byte,
        // so which route won decided whether the bubble showed a signal.
        // This pins it all the way through to the event the UI stores.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val w = BufferWriter()
        w.writeByte(Codes.RESP_CODE_CHANNEL_MSG_RECV_V3)
        w.writeByte(0xE6)            // -26 quarter-dB = -6.5 dB
        w.writeByte(0)               // reserved1
        w.writeByte(0)               // reserved2
        w.writeByte(0)               // channel 0
        w.writeByte(0x02)            // flooded, 2 hops, 1-byte hashes
        w.writeByte(Codes.TXT_TYPE_PLAIN)
        w.writeUInt32LE(4321L)
        w.writeString("dave: queued")
        w.writeByte(0)

        val waiter = async {
            withTimeout(5_000) {
                engine.meshEvents.first { it is MeshEvent.ChannelMessageReceived }
            }
        }
        yield()
        radio.push(w.toBytes())
        val msg = waiter.await() as MeshEvent.ChannelMessageReceived
        assertEquals("queued", msg.text)
        assertEquals(2, msg.hops)
        assertEquals(-6.5, msg.snr)
    }

    @Test
    fun rxLogForgedAdvertIsDropped() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        var advertEvents = 0
        val collector = launch {
            engine.meshEvents.collect { if (it is MeshEvent.VerifiedAdvertHeard) advertEvents++ }
        }
        yield()

        // A structurally-valid advert with a garbage signature.
        val forged = ByteArray(101)
        forged[100] = 0x81.toByte() // flags: chat + has_name (no name bytes → fine)
        val header = (Codes.PAYLOAD_TYPE_ADVERT shl 2) or 0x01
        val packet = byteArrayOf(header.toByte(), 0x00) + forged
        radio.push(byteArrayOf(Codes.PUSH_CODE_LOG_RX_DATA.toByte(), 0, 0) + packet)
        yield(); yield()

        assertEquals(0, advertEvents)
        collector.cancel()
    }

    // ------------------------------------------------------------------
    // Regions / flood scope (PARITY §8)
    // ------------------------------------------------------------------

    /** SET_FLOOD_SCOPE payloads in send order; null = "cleared". */
    private fun FakeRadio.scopeFrames(): List<ByteArray?> =
        sentFrames.filter { it[0].toInt() and 0xFF == Codes.CMD_SET_FLOOD_SCOPE }
            .map { if (it.size > 2) it.copyOfRange(2, it.size) else null }

    /**
     * Scope + channel-send frames in order. Background syncs (battery,
     * custom vars) keep running after the handshake and would otherwise
     * show up between them; they are unrelated to the scope window.
     */
    private fun FakeRadio.scopeAndSendKinds(): List<Int> =
        sentFrames.map { it[0].toInt() and 0xFF }
            .filter { it == Codes.CMD_SET_FLOOD_SCOPE || it == Codes.CMD_SEND_CHANNEL_TXT_MSG }

    @Test
    fun aRestoredScopeIsAssertedOnConnect() = runTest {
        // The app's stored region, seeded before the radio connects, must
        // reach the radio: a region that lives only in the process is
        // lost to the next app restart and radio reboot.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.restoreFloodScope("mi")
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        withTimeout(10_000) { while (radio.scopeFrames().isEmpty()) kotlinx.coroutines.delay(10) }
        assertContentEquals(ChannelCrypto.floodScopeHash(crypto, "mi"), radio.scopeFrames().first())
        assertEquals("mi", engine.floodScopeRegion.value)
    }

    @Test
    fun aScopeNeverSetIsNeverSent() = runTest {
        // Firmware predating CMD_SET_FLOOD_SCOPE must not be sent one
        // just for connecting.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.restoreFloodScope(null)
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        assertEquals(emptyList(), radio.scopeFrames())
    }

    @Test
    fun aClearedScopeIsAssertedAsCleared() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.restoreFloodScope("")
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (radio.scopeFrames().isEmpty()) kotlinx.coroutines.delay(10) }
        assertEquals(listOf<ByteArray?>(null), radio.scopeFrames())
    }

    // --- radios that keep a saved default scope ----------------------------

    @Test
    fun connectReadsTheRadiosDefaultAndTakesItAsTheAppScope() = runTest {
        val radio = FakeRadio()
        val held = DefaultScopeRadio("mi", ChannelCrypto.floodScopeHash(crypto, "mi"))
        radio.responder = defaultScopeResponder(radio, held)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (radio.scopeFrames().isEmpty()) kotlinx.coroutines.delay(10) }

        assertEquals(RadioDefaultScope.Set("mi", isPublicRegion = true), engine.radioDefaultScope.value)
        assertEquals("mi", engine.floodScopeRegion.value)
        // The override is cleared, never set: the default is what floods use.
        assertEquals(listOf<ByteArray?>(null), radio.scopeFrames())
    }

    @Test
    fun settingTheScopeSavesItAsTheRadiosDefault() = runTest {
        val radio = FakeRadio()
        val held = DefaultScopeRadio()
        radio.responder = defaultScopeResponder(radio, held)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (engine.radioDefaultScope.value == RadioDefaultScope.NotRead) kotlinx.coroutines.delay(10) }
        radio.sentFrames.clear()

        assertTrue(engine.setFloodScope("grr"))

        assertEquals("grr", held.name)
        assertContentEquals(ChannelCrypto.floodScopeHash(crypto, "grr"), held.key)
        // Not the override: no keyed CMD_SET_FLOOD_SCOPE went out.
        assertTrue(radio.scopeFrames().all { it == null })
        assertEquals(RadioDefaultScope.Set("grr", isPublicRegion = true), engine.radioDefaultScope.value)
        assertEquals("grr", engine.floodScopeRegion.value)
    }

    @Test
    fun clearingTheScopeClearsTheRadiosDefault() = runTest {
        // The defect this fixes: clearing only the override left a radio
        // with a saved default still tagging floods while the screen said
        // "no scope". Clearing must reach the default.
        val radio = FakeRadio()
        val held = DefaultScopeRadio("mi", ChannelCrypto.floodScopeHash(crypto, "mi"))
        radio.responder = defaultScopeResponder(radio, held)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (engine.radioDefaultScope.value == RadioDefaultScope.NotRead) kotlinx.coroutines.delay(10) }
        radio.sentFrames.clear()

        assertTrue(engine.setFloodScope(null))

        assertContentEquals(byteArrayOf(63), radio.framesOf(Codes.CMD_SET_DEFAULT_FLOOD_SCOPE).single())
        assertNull(held.name)
        assertEquals(RadioDefaultScope.None, engine.radioDefaultScope.value)
        assertEquals("", engine.floodScopeRegion.value)
    }

    @Test
    fun aChannelScopeIsReleasedToTheDefaultNotReassertedAsAnOverride() = runTest {
        val radio = FakeRadio()
        val held = DefaultScopeRadio("mi", ChannelCrypto.floodScopeHash(crypto, "mi"))
        radio.responder = defaultScopeResponder(radio, held)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (engine.floodScopeRegion.value == null) kotlinx.coroutines.delay(10) }
        radio.sentFrames.clear()

        assertTrue(engine.sendChannelMessage(0, "hello", now, region = "bayarea"))

        val scopes = radio.scopeFrames()
        assertContentEquals(ChannelCrypto.floodScopeHash(crypto, "bayarea"), scopes[0])
        // Released by clearing: the radio falls back to its saved "mi".
        assertNull(scopes[1])
        assertEquals("mi", held.name)
    }

    @Test
    fun aRegionSetBeforeDefaultsExistedIsSavedOnce() = runTest {
        val radio = FakeRadio()
        val held = DefaultScopeRadio()
        radio.responder = defaultScopeResponder(radio, held)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.restoreFloodScope("mi")
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (held.name == null) kotlinx.coroutines.delay(10) }
        assertEquals("mi", held.name)
        assertEquals("mi", engine.floodScopeRegion.value)
    }

    @Test
    fun aRadioWithItsOwnDefaultIsNotOverwrittenByTheAppsMemory() = runTest {
        val radio = FakeRadio()
        val held = DefaultScopeRadio("grr", ChannelCrypto.floodScopeHash(crypto, "grr"))
        radio.responder = defaultScopeResponder(radio, held)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.restoreFloodScope("mi")
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (engine.floodScopeRegion.value != "grr") kotlinx.coroutines.delay(10) }
        assertEquals("grr", held.name)
        assertTrue(radio.framesOf(Codes.CMD_SET_DEFAULT_FLOOD_SCOPE).isEmpty())
    }

    @Test
    fun olderFirmwareKeepsTheOverride() = runTest {
        // Positive control for the legacy path: an error to the read means
        // no default slot, so setting a scope must still set the override.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        withTimeout(10_000) { while (engine.radioDefaultScope.value == RadioDefaultScope.NotRead) kotlinx.coroutines.delay(10) }
        assertEquals(RadioDefaultScope.Unsupported, engine.radioDefaultScope.value)
        radio.sentFrames.clear()

        assertTrue(engine.setFloodScope("mi"))
        assertContentEquals(ChannelCrypto.floodScopeHash(crypto, "mi"), radio.scopeFrames().single())
        assertTrue(radio.framesOf(Codes.CMD_SET_DEFAULT_FLOOD_SCOPE).isEmpty())
    }

    @Test
    fun aStoredNameThatNoLongerCanonicalisesIsDropped() {
        val engine = MeshCoreEngine(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), crypto, { now })
        engine.restoreFloodScope("bay area")
        assertEquals(null, engine.floodScopeRegion.value)
        engine.restoreFloodScope("#MI")
        assertEquals("mi", engine.floodScopeRegion.value)
    }

    @Test
    fun regionScopedChannelSendWrapsTheSendInAScopeWindow() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        radio.sentFrames.clear()

        assertTrue(engine.sendChannelMessage(0, "hello", now, region = "bayarea"))

        // Scope set, message sent, scope released — in that order. The
        // radio must never be left holding a region after the send.
        assertEquals(
            listOf(
                Codes.CMD_SET_FLOOD_SCOPE,
                Codes.CMD_SEND_CHANNEL_TXT_MSG,
                Codes.CMD_SET_FLOOD_SCOPE,
            ),
            radio.scopeAndSendKinds(),
        )
        val scopes = radio.scopeFrames()
        assertEquals(2, scopes.size)
        assertContentEquals(ChannelCrypto.floodScopeHash(crypto, "bayarea"), scopes[0])
        assertEquals(null, scopes[1])
    }

    @Test
    fun anUnscopedChannelSendNeverTouchesTheFloodScope() = runTest {
        // Plain channels must keep working against firmware that predates
        // CMD_SET_FLOOD_SCOPE.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        radio.sentFrames.clear()

        assertTrue(engine.sendChannelMessage(0, "hello", now))
        assertTrue(engine.sendChannelMessage(0, "hello", now, region = "  "))
        assertEquals(listOf(Codes.CMD_SEND_CHANNEL_TXT_MSG, Codes.CMD_SEND_CHANNEL_TXT_MSG), radio.scopeAndSendKinds())
    }

    @Test
    fun aScopedSendRestoresTheUsersGlobalScopeRatherThanClearingIt() = runTest {
        // The Settings screen owns the global scope; a per-channel send
        // must put it back, not quietly blank it.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertTrue(engine.setFloodScope("socal"))
        radio.sentFrames.clear()

        assertTrue(engine.sendChannelMessage(0, "hello", now, region = "bayarea"))
        val scopes = radio.scopeFrames()
        assertContentEquals(ChannelCrypto.floodScopeHash(crypto, "bayarea"), scopes[0])
        assertContentEquals(ChannelCrypto.floodScopeHash(crypto, "socal"), scopes[1])
        assertEquals("socal", engine.floodScopeRegion.value)
    }

    @Test
    fun aRefusedScopeAbortsTheSendInsteadOfUsingTheWrongRegion() = runTest {
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SET_FLOOD_SCOPE -> listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 1))
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        radio.sentFrames.clear()

        // Sending anyway would put the message on whatever scope the
        // radio happens to hold — a different region, silently.
        assertTrue(!engine.sendChannelMessage(0, "hello", now, region = "bayarea"))
        assertTrue(radio.scopeAndSendKinds().none { it == Codes.CMD_SEND_CHANNEL_TXT_MSG })
    }

    @Test
    fun setFloodScopeRefusesANameThatIsNotARegion() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        radio.sentFrames.clear()

        // Hashing junk would scope traffic to a region nobody uses.
        assertTrue(!engine.setFloodScope("bay area"))
        assertTrue(!engine.setFloodScope("b".repeat(31)))
        assertTrue(radio.scopeFrames().isEmpty())

        // "#BayArea" is the same region as "bayarea" once canonicalised.
        assertTrue(engine.setFloodScope("#BayArea"))
        assertEquals("bayarea", engine.floodScopeRegion.value)
        assertContentEquals(
            ChannelCrypto.floodScopeHash(crypto, "bayarea"),
            radio.scopeFrames().last(),
        )
    }

    @Test
    fun requestRegionsCorrelatesTheReplyByTag() = runTest {
        val radio = FakeRadio()
        val ackHash = 0x0BADF00DL
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_ANON_REQ -> {
                    val sent = BufferWriter().apply {
                        writeByte(Codes.RESP_CODE_SENT)
                        writeByte(1)
                        writeUInt32LE(ackHash)
                        writeUInt32LE(4000L)
                    }.toBytes()
                    // A reply for someone else's request first — it must
                    // not be mistaken for ours.
                    val decoy = BufferWriter().apply {
                        writeByte(Codes.PUSH_CODE_BINARY_RESPONSE)
                        writeByte(0)
                        writeUInt32LE(0xDEADBEEFL)
                        writeUInt32LE(0)
                        writeString("elsewhere")
                    }.toBytes()
                    val reply = BufferWriter().apply {
                        writeByte(Codes.PUSH_CODE_BINARY_RESPONSE)
                        writeByte(0)
                        writeUInt32LE(ackHash)
                        writeUInt32LE(0) // 4-byte body header
                        writeString("bayarea,socal,BAD NAME")
                    }.toBytes()
                    listOf(sent, decoy, reply)
                }
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val regions = engine.requestRegions(peerKey)
        assertEquals(listOf("bayarea", "socal"), regions)

        // The request must carry the anon req type and a 0-hop reply path.
        val frame = radio.sentFrames.last { it[0].toInt() and 0xFF == Codes.CMD_SEND_ANON_REQ }
        assertEquals(Codes.ANON_REQ_TYPE_REGIONS, frame[33].toInt() and 0xFF)
        assertEquals(0, frame[34].toInt() and 0xFF)
    }

    @Test
    fun requestRegionsReturnsNullWhenTheNodeNeverAnswers() = runTest {
        // "no answer" and "answered with nothing" are different facts and
        // the UI has to be able to tell them apart.
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_ANON_REQ -> listOf(
                    BufferWriter().apply {
                        writeByte(Codes.RESP_CODE_SENT)
                        writeByte(1)
                        writeUInt32LE(1L)
                        writeUInt32LE(1000L)
                    }.toBytes(),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertEquals(null, engine.requestRegions(peerKey))
    }

    @Test
    fun floodRegionsKeepTheWildcardAndUseTheStoredPathsOwnWidth() = runTest {
        // Two things pinned at once. The positive control: a real-shaped
        // reply — [now u32] then exportNamesTo's "*,name," list
        // (simple_repeater/MyMesh.cpp:157-160, RegionMap.cpp:316-340) —
        // must come back with the '*' kept, which requestRegions drops.
        // And the builder: the reply path is written at the STORED path's
        // width, not the radio's. This fake radio reports no width, so
        // the engine's fallback is 1; a 2-byte path encoded at 1 is the
        // hop-hash-width defect this codebase keeps producing.
        val radio = FakeRadio()
        val ackHash = 0x0A0B0C0DL
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_ANON_REQ -> listOf(
                    BufferWriter().apply {
                        writeByte(Codes.RESP_CODE_SENT)
                        writeByte(0)
                        writeUInt32LE(ackHash)
                        writeUInt32LE(1000L)
                    }.toBytes(),
                    BufferWriter().apply {
                        writeByte(Codes.PUSH_CODE_BINARY_RESPONSE)
                        writeByte(0)
                        writeUInt32LE(ackHash)
                        writeUInt32LE(0x66F9A2B0L) // the repeater's clock
                        writeString("*,grr,kent,")
                        writeBytes(ByteArray(5))   // cipher padding
                    }.toBytes(),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        // Stored out-path: two hops, 2-byte hashes — aabb then ccdd.
        val list = engine.requestFloodRegions(
            peerKey,
            replyPath = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
            replyHopCount = 2,
            replyPathHashWidth = 2,
        )

        assertEquals(listOf("grr", "kent"), list?.regions)
        assertEquals(true, list?.untaggedFloods)

        val frame = radio.sentFrames.last { it[0].toInt() and 0xFF == Codes.CMD_SEND_ANON_REQ }
        assertEquals(Codes.ANON_REQ_TYPE_REGIONS, frame[33].toInt() and 0xFF)
        // ((width - 1) << 6) | hops = (1 << 6) | 2
        assertEquals(0x42, frame[34].toInt() and 0xFF)
        // Hop order reversed for the way back; each 2-byte hash intact.
        assertContentEquals(
            byteArrayOf(0xCC.toByte(), 0xDD.toByte(), 0xAA.toByte(), 0xBB.toByte()),
            frame.copyOfRange(35, frame.size),
        )
    }

    @Test
    fun floodRegionsSilenceIsNull() = runTest {
        // Rate-limited (4 per 3 min) and flooded requests are dropped
        // without a reply; that must not read as "floods nothing".
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_ANON_REQ -> listOf(
                    BufferWriter().apply {
                        writeByte(Codes.RESP_CODE_SENT)
                        writeByte(0)
                        writeUInt32LE(7L)
                        writeUInt32LE(1000L)
                    }.toBytes(),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertNull(engine.requestFloodRegions(peerKey, ByteArray(0), 0))
    }

    @Test
    fun discoveryCollectsOnlyRepliesCarryingOurOwnTag() = runTest {
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_CONTROL_DATA -> {
                    // Echo the tag the engine chose back in two responses,
                    // plus one carrying a stranger's tag.
                    val r = io.github.thatsfguy.meshcore.protocol.BufferReader(frame)
                    r.skipBytes(3)
                    val tag = r.readUInt32LE()
                    fun resp(t: Long, prefix: ByteArray) = BufferWriter().apply {
                        writeByte(Codes.PUSH_CODE_CONTROL_DATA)
                        writeByte(10); writeByte(0xB0); writeByte(0)
                        writeByte((Codes.CONTROL_SUBTYPE_DISCOVER_RESP shl 4) or Codes.ADV_TYPE_REPEATER)
                        writeByte(12)
                        writeUInt32LE(t)
                        writeBytes(prefix)
                    }.toBytes()
                    listOf(
                        resp(tag, byteArrayOf(0xAA.toByte(), 0xBB.toByte())),
                        resp(tag + 1, byteArrayOf(0x11, 0x22)),
                        resp(tag, byteArrayOf(0xCC.toByte(), 0xDD.toByte())),
                    )
                }
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val prefixes = engine.discoverNodePrefixes()
        assertEquals(setOf("aabb", "ccdd"), prefixes)
    }

    @Test
    fun setChannelWritesAndResyncs() = runTest {
        val radio = FakeRadio()
        val channels = HashMap<Int, Channel>()
        channels[0] = Channel(0, "Public", psk)
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SET_CHANNEL -> {
                    val idx = frame[1].toInt()
                    val name = frame.copyOfRange(2, 34).takeWhile { it.toInt() != 0 }
                        .toByteArray().decodeToString()
                    channels[idx] = Channel(idx, name, frame.copyOfRange(34, 50))
                    listOf(byteArrayOf(Codes.RESP_CODE_OK.toByte()))
                }
                Codes.CMD_GET_CHANNEL -> {
                    val idx = frame[1].toInt()
                    val ch = channels[idx]
                    listOf(
                        if (ch != null) channelInfoFrame(ch.index, ch.name, ch.psk)
                        else channelInfoFrame(idx, "", ByteArray(16)),
                    )
                }
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val newPsk = ChannelCrypto.hashtagPsk(crypto, "#rescue")
        assertTrue(engine.setChannel(1, "#rescue", newPsk))
        assertEquals(2, engine.channels.value.size)
        assertEquals("#rescue", engine.channels.value[1].name)
        assertEquals(2, engine.nextFreeChannelIndex())
    }

    // ------------------------------------------------------------------
    // Heard-via: the route a message arrived on (PARITY §2, §13)
    // ------------------------------------------------------------------

    /** `path_len_enc` for [hops] hops at [width] bytes each. */
    private fun pathLenEnc(hops: Int, width: Int): Int = ((width - 1) shl 6) or (hops and 0x3F)

    /** A two-hop route through b389 then c985, as this mesh encodes it. */
    private val twoHopPath = byteArrayOf(0xb3.toByte(), 0x89.toByte(), 0xc9.toByte(), 0x85.toByte())

    private fun rxLogPush(packet: ByteArray): ByteArray =
        byteArrayOf(Codes.PUSH_CODE_LOG_RX_DATA.toByte(), 40, 0xB0.toByte()) + packet

    /** A TXT_MSG packet we CANNOT decrypt — only its route and src_hash. */
    private fun encryptedDmPacket(
        srcHash: Int,
        path: ByteArray = twoHopPath,
        width: Int = 2,
    ): ByteArray {
        val header = (Codes.PAYLOAD_TYPE_TXT_MSG shl 2) or 0x01
        val hops = if (width > 0) path.size / width else 0
        // dest_hash, src_hash, 2-byte MAC, then ciphertext we can't read.
        val payload = byteArrayOf(0x01, srcHash.toByte(), 0x11, 0x22) + ByteArray(16) { 0x5A }
        return byteArrayOf(header.toByte(), pathLenEnc(hops, width).toByte()) + path + payload
    }

    private fun contactMsgFrame(hops: Int, width: Int, text: String): ByteArray =
        BufferWriter().apply {
            writeByte(Codes.RESP_CODE_CONTACT_MSG_RECV)
            writeBytes(peerKey.copyOfRange(0, 6))
            writeByte(((width - 1) shl 6) or (hops and 0x3F))
            writeByte(0)
            writeUInt32LE(now)
            writeString(text)
            writeByte(0)
        }.toBytes()

    @Test
    fun aChannelMessageCarriesTheFullRouteItArrivedOn() = runTest {
        // The exact case: the engine decrypts this very packet, so its
        // path IS the message's path — no correlation involved.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val pw = BufferWriter()
        pw.writeUInt32LE(1234L)
        pw.writeByte(0)
        pw.writeString("carol: off grid")
        pw.writeByte(0)
        val encrypted = ChannelCrypto.encryptForTest(crypto, psk, pw.toBytes())
        val header = (Codes.PAYLOAD_TYPE_GRP_TXT shl 2) or 0x01
        val packet = byteArrayOf(header.toByte(), pathLenEnc(2, 2).toByte()) + twoHopPath +
            byteArrayOf(ChannelCrypto.channelHash(crypto, psk).toByte()) + encrypted

        val waiter = async {
            withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.ChannelMessageReceived } }
        }
        yield()
        radio.push(rxLogPush(packet))
        val msg = waiter.await() as MeshEvent.ChannelMessageReceived
        assertEquals("off grid", msg.text)
        assertEquals("b389c985", msg.arrivalPathHex)
        assertEquals(2, msg.arrivalHashWidth)
        // And the count still agrees with the route it just reported.
        assertEquals(2, msg.hops)
    }

    @Test
    fun aDirectMessageIsCreditedToTheOnePacketThatCouldHaveCarriedIt() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val waiter = async {
            withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.DirectMessageReceived } }
        }
        yield()
        // The raw packet is heard first (a push), then the radio hands
        // over the decrypted message from its queue.
        radio.push(rxLogPush(encryptedDmPacket(srcHash = peerKey[0].toInt() and 0xFF)))
        yield(); yield()
        radio.push(contactMsgFrame(hops = 2, width = 2, text = "on my way"))

        val msg = waiter.await() as MeshEvent.DirectMessageReceived
        assertEquals("on my way", msg.text)
        assertEquals("b389c985", msg.arrivalPathHex)
        assertEquals(2, msg.arrivalHashWidth)
    }

    @Test
    fun twoPlausiblePacketsLeaveTheRouteUnknownRatherThanGuessed() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val waiter = async {
            withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.DirectMessageReceived } }
        }
        yield()
        val src = peerKey[0].toInt() and 0xFF
        // Same sender byte, same hop count, different routes. We cannot
        // say which one carried the message — so we say nothing rather
        // than draw a route that looks exactly as confident as a right one.
        radio.push(rxLogPush(encryptedDmPacket(src, twoHopPath)))
        radio.push(
            rxLogPush(
                encryptedDmPacket(
                    src,
                    byteArrayOf(0xd0.toByte(), 0xce.toByte(), 0x90.toByte(), 0xa8.toByte()),
                ),
            ),
        )
        yield(); yield()
        radio.push(contactMsgFrame(hops = 2, width = 2, text = "ambiguous"))

        val msg = waiter.await() as MeshEvent.DirectMessageReceived
        assertEquals("ambiguous", msg.text)
        assertNull(msg.arrivalPathHex)
        // The hop COUNT is still known — the frame states it directly.
        assertEquals(2, msg.hops)
    }

    @Test
    fun aPacketFromSomeoneElseIsNotCreditedToThisSender() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val waiter = async {
            withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.DirectMessageReceived } }
        }
        yield()
        radio.push(rxLogPush(encryptedDmPacket(srcHash = 0x99)))
        yield(); yield()
        radio.push(contactMsgFrame(hops = 2, width = 2, text = "not theirs"))

        val msg = waiter.await() as MeshEvent.DirectMessageReceived
        assertNull(msg.arrivalPathHex)
    }

    @Test
    fun aPacketIsConsumedSoASecondMessageCannotClaimItToo() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val seen = ArrayList<MeshEvent.DirectMessageReceived>()
        val collector = launch {
            engine.meshEvents.collect { if (it is MeshEvent.DirectMessageReceived) seen.add(it) }
        }
        yield()
        radio.push(rxLogPush(encryptedDmPacket(srcHash = peerKey[0].toInt() and 0xFF)))
        yield(); yield()
        radio.push(contactMsgFrame(hops = 2, width = 2, text = "first"))
        yield(); yield()
        radio.push(contactMsgFrame(hops = 2, width = 2, text = "second"))
        yield(); yield()

        assertEquals(2, seen.size)
        assertEquals("b389c985", seen[0].arrivalPathHex)
        // One packet carried ONE message. Handing the same route to the
        // next message would be inventing evidence.
        assertNull(seen[1].arrivalPathHex)
        collector.cancel()
    }

    @Test
    fun aDisagreeingHopCountIsNotCredited() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val waiter = async {
            withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.DirectMessageReceived } }
        }
        yield()
        // A 2-hop packet, but the message frame says it travelled 3.
        radio.push(rxLogPush(encryptedDmPacket(srcHash = peerKey[0].toInt() and 0xFF)))
        yield(); yield()
        radio.push(contactMsgFrame(hops = 3, width = 2, text = "mismatch"))

        val msg = waiter.await() as MeshEvent.DirectMessageReceived
        assertNull(msg.arrivalPathHex)
    }

    // ------------------------------------------------------------------
    // Heard repeats — our own advert coming back off the mesh
    //
    // The firmware hands the client EVERY demodulated packet
    // (`Dispatcher::checkRecv` logs before the seen-table check), so a
    // repeater's rebroadcast of our own advert reaches us even though
    // the mesh layer discards it as a duplicate. That returning copy is
    // the only packet that names, under a signature only we can produce,
    // which repeaters carry our traffic.
    // ------------------------------------------------------------------

    /** An ADVERT packet carrying [payload], relayed over [path]. */
    private fun advertPacket(
        payload: ByteArray,
        path: ByteArray = twoHopPath,
        width: Int = 2,
    ): ByteArray {
        val header = (Codes.PAYLOAD_TYPE_ADVERT shl 2) or 0x01
        val hops = if (width > 0) path.size / width else 0
        return byteArrayOf(header.toByte(), pathLenEnc(hops, width).toByte()) + path + payload
    }

    private fun signedAdvert(identity: MeshIdentity, name: String): ByteArray =
        Advert.build(
            crypto,
            identity.seed,
            timestamp = now,
            appData = Advert.buildAppData(Codes.ADV_TYPE_CHAT, name, null, null),
        )

    /** A responder whose SELF_INFO reports [identity]'s real public key. */
    private fun responderFor(radio: FakeRadio, identity: MeshIdentity): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        return { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_APP_START) {
                listOf(selfInfoFrame(identity.publicKey))
            } else {
                base(frame)
            }
        }
    }

    @Test
    fun ourOwnAdvertRelayedBackNamesTheRepeatersThatCarriedIt() = runTest {
        // The positive control. Every other test in this group asserts
        // that something is NOT counted, and all of them would pass if
        // the feature recorded nothing at all.
        val me = MeshIdentity.fromSeed(crypto, ByteArray(32) { 7 })
        val radio = FakeRadio()
        radio.responder = responderFor(radio, me)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        radio.push(rxLogPush(advertPacket(signedAdvert(me, "MyNode"))))
        val echoes = withTimeout(5_000) { engine.heardRepeats.first { it.isNotEmpty() } }

        assertEquals(1, echoes.size)
        assertEquals("b389c985", echoes.single().pathHex)
        assertEquals(2, echoes.single().hashWidth)

        val relays = HeardRepeats.tally(echoes)
        assertEquals(listOf("b389", "c985"), relays.map { it.hashHex }.sorted())
        // b389 is hop 0: it pulled our transmission out of the air.
        val first = relays.single { it.hashHex == "b389" }
        assertTrue(first.heardUs)
        assertFalse(first.reachedUs)
        // c985 transmitted the copy we demodulated, so the SNR is its
        // link to us and nobody else's.
        val last = relays.single { it.hashHex == "c985" }
        assertTrue(last.reachedUs)
        assertEquals(10.0, last.bestSnr)   // rxLogPush encodes snr*4 = 40
        assertNull(first.bestSnr)
    }

    @Test
    fun anAdvertSaysHowManyHopsItCame() = runTest {
        // Zero hops is a node within this radio's own range — the "heard
        // direct" signal for deciding which repeaters to add.
        val me = MeshIdentity.fromSeed(crypto, ByteArray(32) { 7 })
        val near = MeshIdentity.fromSeed(crypto, ByteArray(32) { 11 })
        val far = MeshIdentity.fromSeed(crypto, ByteArray(32) { 12 })
        val radio = FakeRadio()
        radio.responder = responderFor(radio, me)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val heard = mutableListOf<MeshEvent.VerifiedAdvertHeard>()
        val collector = launch {
            engine.meshEvents.collect { if (it is MeshEvent.VerifiedAdvertHeard) heard += it }
        }
        yield()
        radio.push(rxLogPush(advertPacket(signedAdvert(near, "Near"), path = ByteArray(0))))
        radio.push(rxLogPush(advertPacket(signedAdvert(far, "Far"))))
        withTimeout(5_000) { while (heard.size < 2) yield() }
        collector.cancel()

        assertEquals(0, heard.single { it.advert.name == "Near" }.hops)
        assertEquals(2, heard.single { it.advert.name == "Far" }.hops)
    }

    @Test
    fun someoneElsesAdvertIsNotOurTraffic() = runTest {
        val me = MeshIdentity.fromSeed(crypto, ByteArray(32) { 7 })
        val them = MeshIdentity.fromSeed(crypto, ByteArray(32) { 9 })
        val radio = FakeRadio()
        radio.responder = responderFor(radio, me)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        radio.push(rxLogPush(advertPacket(signedAdvert(them, "Someone"))))
        // It is a perfectly good advert — it just isn't ours, so it goes
        // to the discovery inbox and not to the coverage list.
        withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.VerifiedAdvertHeard } }
        assertTrue(engine.heardRepeats.value.isEmpty())
    }

    @Test
    fun aForgedAdvertClaimingOurKeyIsNotCounted() = runTest {
        // The attack this feature would otherwise invite: anyone in
        // range could inflate — or invent — the list of repeaters
        // "carrying your traffic" by transmitting an advert with your
        // public key pasted in. The signature is over the key, so it
        // does not verify, and a packet that does not verify never
        // reaches the tally.
        val me = MeshIdentity.fromSeed(crypto, ByteArray(32) { 7 })
        val them = MeshIdentity.fromSeed(crypto, ByteArray(32) { 9 })
        val radio = FakeRadio()
        radio.responder = responderFor(radio, me)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val forged = signedAdvert(them, "Someone").copyOf()
        me.publicKey.copyInto(forged, 0)   // claim to be us; signature now wrong
        radio.push(rxLogPush(advertPacket(forged)))
        yield(); yield(); yield()

        assertTrue(engine.heardRepeats.value.isEmpty(), "a forged advert reached the tally")
    }

    @Test
    fun aRelayedAdvertWithNoPathProvesNothing() = runTest {
        // We cannot hear our own transmission, so a path-less copy of
        // our advert is not one repeater — it is zero, and recording it
        // would put a row on the screen for a relay that does not exist.
        val me = MeshIdentity.fromSeed(crypto, ByteArray(32) { 7 })
        val radio = FakeRadio()
        radio.responder = responderFor(radio, me)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        radio.push(rxLogPush(advertPacket(signedAdvert(me, "MyNode"), path = ByteArray(0))))
        yield(); yield(); yield()

        assertTrue(engine.heardRepeats.value.isEmpty())
    }

    // ------------------------------------------------------------------
    // Direct-message repeats, pinned to a live capture (2026-08-06)
    //
    // A DM sent to Kaylee was re-broadcast by two nodes and both copies
    // came back. Verbatim from the phone's log:
    //
    //   RX TXT_MSG route=1 hops=1 path=f0b3 dest=10 src=227 self=227
    //   RX TXT_MSG route=1 hops=1 path=b389 dest=10 src=227 self=227
    //
    // route=1 is ROUTE_TYPE_FLOOD, dest=10 is 0x0a (the recipient's
    // first key byte) and src=self=227 is ours. Pinning the real bytes
    // rather than a property: the DM half shipped twice looking correct
    // and doing nothing, and both times a property-shaped test passed.
    // ------------------------------------------------------------------

    /** A TXT_MSG packet carrying OUR src_hash — our own message echoed. */
    private fun ownDmEcho(
        destHash: Int,
        path: ByteArray,
        width: Int = 2,
        routeType: Int = 0x01,
    ): ByteArray {
        val header = (Codes.PAYLOAD_TYPE_TXT_MSG shl 2) or routeType
        val hops = path.size / width
        // dest_hash, src_hash (ours), 2-byte MAC, opaque ciphertext.
        val payload = byteArrayOf(destHash.toByte(), selfKey[0], 0x11, 0x22) +
            ByteArray(16) { 0x5A }
        return byteArrayOf(header.toByte(), pathLenEnc(hops, width).toByte()) + path + payload
    }

    @Test
    fun ourOwnDirectMessageComingBackIsReportedAsARepeat() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val waiter = async {
            withTimeout(5_000) {
                engine.meshEvents.first { it is MeshEvent.OwnDirectRepeatHeard }
            }
        }
        yield()
        radio.push(rxLogPush(ownDmEcho(0x0a, byteArrayOf(0xf0.toByte(), 0xb3.toByte()))))

        val event = waiter.await() as MeshEvent.OwnDirectRepeatHeard
        assertEquals(0x0a, event.destHash)
        assertEquals("f0b3", event.pathHex)
        assertEquals(2, event.hashWidth)
    }

    @Test
    fun someoneElsesDirectMessageIsNotOurTraffic() = runTest {
        // src_hash is theirs, so this is an ordinary inbound packet. It
        // must stay a HeardVia arrival and never become a repeat of ours
        // — the failure would credit our coverage with their traffic.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val seen = ArrayList<MeshEvent>()
        val job = launch { engine.meshEvents.collect { seen.add(it) } }
        yield()
        radio.push(rxLogPush(encryptedDmPacket(srcHash = peerKey[0].toInt() and 0xFF)))
        yield(); yield(); yield()
        job.cancel()

        assertTrue(
            seen.none { it is MeshEvent.OwnDirectRepeatHeard },
            "someone else's message was credited as our own traffic",
        )
    }

    @Test
    fun anEchoWithNoPathIsNotARepeat() = runTest {
        // Zero hops means nobody relayed it — we cannot hear our own
        // transmission, so this is not evidence of a repeat.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        val seen = ArrayList<MeshEvent>()
        val job = launch { engine.meshEvents.collect { seen.add(it) } }
        yield()
        radio.push(rxLogPush(ownDmEcho(0x0a, ByteArray(0))))
        yield(); yield(); yield()
        job.cancel()

        assertTrue(seen.none { it is MeshEvent.OwnDirectRepeatHeard })
    }

    // ------------------------------------------------------------------
    // Path recovery — what "sign out and sign back in" was really doing
    // ------------------------------------------------------------------

    private fun binarySentFrame(tag: Long, estTimeoutMs: Long = 3_000L, flood: Boolean = false): ByteArray =
        BufferWriter().apply {
            writeByte(Codes.RESP_CODE_SENT)
            writeByte(if (flood) 1 else 0)
            writeUInt32LE(tag)
            writeUInt32LE(estTimeoutMs)
        }.toBytes()

    private fun binaryResponseFrame(tag: Long, body: ByteArray): ByteArray =
        BufferWriter().apply {
            writeByte(Codes.PUSH_CODE_BINARY_RESPONSE)
            writeByte(0)   // reserved
            writeUInt32LE(tag)
            writeBytes(body)
        }.toBytes()

    /** One ACL row: 6-byte key prefix then the permissions byte. */
    private fun aclEntry(permissions: Int): ByteArray =
        ByteArray(AccessList.KEY_PREFIX_BYTES) { 0x11 } + byteArrayOf(permissions.toByte())

    /** The password carried by a CMD_SEND_LOGIN frame the fake received. */
    private fun loginPasswordOf(frame: ByteArray): String {
        val start = 1 + 32
        val end = frame.indexOfFirst(start) { it == 0.toByte() }
        return frame.copyOfRange(start, end).decodeToString()
    }

    private inline fun ByteArray.indexOfFirst(from: Int, pred: (Byte) -> Boolean): Int {
        for (i in from until size) if (pred(this[i])) return i
        return size
    }

    /**
     * Answers binary requests only after [failFirst] of them have gone
     * unanswered, so a test can stage "the route was dead, then it was
     * not" without any notion of time.
     */
    private fun flakyBinaryResponder(
        radio: FakeRadio,
        failFirst: Int,
        body: ByteArray,
        answerLogin: Boolean = true,
    ): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        var seen = 0
        val tag = 0x5150A11EL
        return { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ ->
                    if (seen++ < failFirst) {
                        listOf(binarySentFrame(tag))   // accepted, never answered
                    } else {
                        listOf(binarySentFrame(tag), binaryResponseFrame(tag, body))
                    }
                Codes.CMD_SEND_LOGIN ->
                    if (answerLogin) listOf(loginSentFrame(), loginSuccessPush())
                    else listOf(loginSentFrame())      // accepted, never answered
                else -> base(frame)
            }
        }
    }

    private suspend fun TestScope.readyEngine(radio: FakeRadio): MeshCoreEngine {
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        return engine
    }

    // ------------------------------------------------------------------
    // [Air] / [Login] / [Recovery] diagnostics
    // ------------------------------------------------------------------

    private suspend fun TestScope.loggingEngine(radio: FakeRadio): Pair<MeshCoreEngine, MutableList<String>> {
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val engine = MeshCoreEngine(backgroundScope, crypto, { now }, log = { lines += it })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        return engine to lines
    }

    /** Accepts every over-the-air request and never answers one. */
    private fun silentNodeResponder(radio: FakeRadio): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        return { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ, Codes.CMD_SEND_STATUS_REQ ->
                    listOf(binarySentFrame(0x0BADF00DL))
                Codes.CMD_SEND_LOGIN -> listOf(loginSentFrame())
                else -> base(frame)
            }
        }
    }

    @Test
    fun overlappingRequestsAreLoggedAsCancellingEachOther() = runTest {
        // The shape reported from the Status screen: status fetched on
        // entry, neighbours asked for while it is still out. The radio
        // clears its one pending slot for the second, so the log must say
        // the first one's answer is now lost — by number and by name.
        val radio = FakeRadio()
        radio.responder = silentNodeResponder(radio)
        val (engine, lines) = loggingEngine(radio)

        val status = async { engine.repeaterStatus(peerKey) }
        yield()
        val neighbours = async { engine.requestNeighbours(peerKey) }
        assertNull(status.await())
        assertNull(neighbours.await())

        val replaced = lines.filter { "replaces" in it }
        assertEquals(1, replaced.size, lines.joinToString("\n"))
        assertTrue(replaced[0].contains("neighbours"), replaced[0])
        assertTrue(replaced[0].contains("status → ${peerKey.copyOf(4).toHex()}"), replaced[0])
        assertEquals(2, lines.count { it.contains(AirRequests.NO_ANSWER) })
    }

    @Test
    fun requestsMadeOneAtATimeAreNotReportedAsOverlapping() = runTest {
        val radio = FakeRadio()
        radio.responder = silentNodeResponder(radio)
        val (engine, lines) = loggingEngine(radio)

        engine.repeaterStatus(peerKey)
        engine.requestNeighbours(peerKey)

        assertTrue(lines.none { "replaces" in it }, lines.joinToString("\n"))
        assertTrue(lines.any { it.contains("sent direct · radio estimate 3000 ms") })
    }

    @Test
    fun loginLinesDescribeTheAttemptAndNeverCarryThePassword() = runTest {
        val radio = FakeRadio()
        radio.responder = loginResponder(radio, outPath = byteArrayOf(0x11, 0x22)) { attempt ->
            if (attempt < 2) listOf(loginSentFrame()) else listOf(loginSentFrame(flood = true), loginSuccessPush())
        }
        val (engine, lines) = loggingEngine(radio)

        assertTrue(engine.sendLoginWithRetry(peerKey, "hunter2").accepted)

        assertTrue(lines.none { "hunter2" in it }, "the password reached the log")
        val node = peerKey.copyOf(4).toHex()
        assertEquals(
            listOf(
                "[Login] $node attempt 1/3 · over the stored path",
                "[Login] $node attempt 2/3 · path reset first, so it floods",
                "[Login] $node attempt 3/3 · no stored path, so it floods",
            ),
            lines.filter { it.startsWith("[Login]") },
        )
        assertTrue(lines.any { it.contains("login (password) → $node") })
        assertTrue(lines.any { it.contains("sent as a flood") })
        assertTrue(lines.any { it.contains("accepted as admin") })
    }

    @Test
    fun theRecoveryLadderLogsEveryRungItClimbs() = runTest {
        val radio = FakeRadio()
        radio.responder =
            flakyBinaryResponder(radio, failFirst = 99, body = aclEntry(3), answerLogin = false)
        val (engine, lines) = loggingEngine(radio)

        assertNull(engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) })

        val node = peerKey.copyOf(4).toHex()
        assertEquals(
            listOf(
                "[Recovery] $node request unanswered at Initial",
                "[Recovery] $node → Flooded: route cleared, asking again by flood",
                "[Recovery] $node request unanswered at Flooded",
                "[Recovery] $node exhausted",
            ),
            lines.filter { it.startsWith("[Recovery]") },
        )
    }

    @Test
    fun aLadderThatWorksSaysWhichRungFixedIt() = runTest {
        // Positive control for the ladder lines: the flood answers.
        val radio = FakeRadio()
        radio.responder = flakyBinaryResponder(radio, failFirst = 1, body = aclEntry(3))
        val (engine, lines) = loggingEngine(radio)

        assertEquals(1, engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) }?.size)

        val node = peerKey.copyOf(4).toHex()
        assertEquals(
            listOf(
                "[Recovery] $node request unanswered at Initial",
                "[Recovery] $node → Flooded: route cleared, asking again by flood",
                "[Recovery] $node answered after Flooded",
            ),
            lines.filter { it.startsWith("[Recovery]") },
        )
    }

    @Test
    fun theClockSkewIsLoggedEvenWhenItIsLeftAlone() = runTest {
        // A repeater's replay guard is shared between CLI text (phone
        // clock) and requests (radio clock), so a small uncorrected skew
        // is exactly the number to have in a log of silent requests.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val (_, lines) = loggingEngine(radio)
        assertTrue(
            lines.any { it == "Radio clock skew 0s (phone minus radio) — within ±30 s, left alone" },
            lines.joinToString("\n"),
        )
    }

    @Test
    fun anAdminRequestThatAnswersNeverTouchesTheRoute() = runTest {
        // The control. Recovery that fires on a healthy request would
        // flood the mesh every time you opened a screen.
        val radio = FakeRadio()
        radio.responder = flakyBinaryResponder(radio, failFirst = 0, body = aclEntry(3))
        val engine = readyEngine(radio)

        val acl = engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) }

        assertEquals(1, acl?.size)
        assertEquals(0, radio.countOf(Codes.CMD_RESET_PATH))
        assertEquals(1, radio.countOf(Codes.CMD_SEND_BINARY_REQ))
    }

    /**
     * A node only a flood can reach: it answers a request only once our
     * stored route has been cleared, which is when the radio floods it
     * (`BaseChatMesh::sendRequest`, `out_path_len == OUT_PATH_UNKNOWN`).
     * Models the captured failure — the direct route dead, the node fine.
     */
    private fun floodOnlyResponder(radio: FakeRadio, body: ByteArray): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        val tag = 0x5150A11EL
        var cleared = false
        return { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_RESET_PATH -> { cleared = true; listOf(byteArrayOf(Codes.RESP_CODE_OK.toByte())) }
                Codes.CMD_SEND_BINARY_REQ ->
                    if (cleared) listOf(binarySentFrame(tag), binaryResponseFrame(tag, body))
                    else listOf(binarySentFrame(tag))
                Codes.CMD_SEND_LOGIN -> listOf(loginSentFrame(), loginSuccessPush())
                else -> base(frame)
            }
        }
    }

    @Test
    fun anUnansweredRequestIsAskedAgainByFloodAfterTheRouteIsCleared() = runTest {
        // The whole feature, against a node that a direct request cannot
        // reach. The repair is the request itself, flooded: the route is
        // cleared FIRST, then the same request goes out, and it answers.
        val radio = FakeRadio()
        radio.responder = floodOnlyResponder(radio, aclEntry(3))
        val engine = readyEngine(radio)
        radio.sentFrames.clear()

        val acl = engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) }

        assertEquals(1, acl?.size, "the flooded retry must be what answers")
        val order = radio.sentFrames.map { it[0].toInt() and 0xFF }
            .filter { it == Codes.CMD_SEND_BINARY_REQ || it == Codes.CMD_RESET_PATH }
        assertEquals(
            listOf(Codes.CMD_SEND_BINARY_REQ, Codes.CMD_RESET_PATH, Codes.CMD_SEND_BINARY_REQ),
            order,
            "ask, clear the route, ask again",
        )
    }

    @Test
    fun recoveryNeverSignsIn() = runTest {
        // The old ladder's last two rungs were logins, the second with the
        // saved password. A login sent direct cannot change a route, and
        // the captured log showed one "working" while the request it was
        // meant to repair failed again over the same route.
        val radio = FakeRadio()
        radio.responder =
            flakyBinaryResponder(radio, failFirst = 99, body = aclEntry(3), answerLogin = true)
        val engine = readyEngine(radio)
        radio.sentFrames.clear()

        assertNull(engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) })

        assertEquals(0, radio.countOf(Codes.CMD_SEND_LOGIN), "no login, blank or otherwise")
        assertEquals(1, radio.countOf(Codes.CMD_RESET_PATH))
    }

    @Test
    fun aRequestThatAlreadyWentAsAFloodIsNotRepeated() = runTest {
        // How the radio SENT it decides, not what we expected: with no
        // stored route the request floods, which is the repair already.
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(binarySentFrame(0x0BADF00DL, flood = true))
                else -> base(frame)
            }
        }
        val (engine, lines) = loggingEngine(radio)
        radio.sentFrames.clear()

        assertNull(engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) })

        assertEquals(1, radio.countOf(Codes.CMD_SEND_BINARY_REQ), "one flood, not two")
        assertEquals(0, radio.countOf(Codes.CMD_RESET_PATH))
        assertTrue(
            lines.contains("[Recovery] ${peerKey.copyOf(4).toHex()} exhausted (it was already sent as a flood)"),
            lines.joinToString("\n"),
        )
    }

    @Test
    fun aSignInResetsAndFloodsOnItsSecondAttempt() = runTest {
        val radio = FakeRadio()
        radio.responder = loginResponder(radio, outPath = byteArrayOf(0x11, 0x22)) { listOf(loginSentFrame()) }
        val engine = readyEngine(radio)
        radio.sentFrames.clear()

        engine.sendLoginWithRetry(peerKey, "hunter2")

        val order = radio.sentFrames.map { it[0].toInt() and 0xFF }
            .filter { it == Codes.CMD_SEND_LOGIN || it == Codes.CMD_RESET_PATH }
        assertEquals(
            listOf(Codes.CMD_SEND_LOGIN, Codes.CMD_RESET_PATH, Codes.CMD_SEND_LOGIN, Codes.CMD_SEND_LOGIN),
            order,
            "direct once, then reset, then flood (and flood again: there is no route to reset)",
        )
    }

    @Test
    fun recoveryGivesUpInsteadOfLoopingForever() = runTest {
        // A node that is simply gone must not turn into an app that
        // floods it until the battery dies.
        val radio = FakeRadio()
        radio.responder =
            flakyBinaryResponder(radio, failFirst = 99, body = aclEntry(3), answerLogin = true)
        val engine = readyEngine(radio)

        assertNull(engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) })
        assertEquals(PathRecovery.REQUEST_ATTEMPTS, radio.countOf(Codes.CMD_SEND_BINARY_REQ))
    }

    @Test
    fun leavingTheScreenEndsTheLadderInsteadOfFeedingIt() = runTest {
        // Cancellation is not "no answer". Swallowed, it made every later
        // rung fail at once and the ladder report the node unreachable —
        // and a reset path for a request nobody was waiting for.
        val radio = FakeRadio()
        radio.responder = silentNodeResponder(radio)
        val (engine, lines) = loggingEngine(radio)
        radio.sentFrames.clear()

        val job = launch { engine.withPathRecovery(peerKey) { engine.requestAccessList(peerKey) } }
        advanceTimeBy(5_000)
        assertEquals(1, radio.countOf(Codes.CMD_SEND_BINARY_REQ), "the first request is out")
        job.cancelAndJoin()
        advanceTimeBy(200_000)

        assertEquals(1, radio.countOf(Codes.CMD_SEND_BINARY_REQ), "nothing more was asked")
        assertEquals(0, radio.countOf(Codes.CMD_RESET_PATH), "the route was left alone")
        // Not even "unanswered at Initial": a cancelled wait is not a
        // silent node, and logging it as one misreads the next capture.
        assertTrue(lines.none { it.startsWith("[Recovery]") }, lines.joinToString("\n"))
        assertTrue(lines.any { it.contains(AirRequests.CANCELLED) }, lines.joinToString("\n"))
    }

    @Test
    fun aCancelledSignInSendsNoFurtherAttempts() = runTest {
        // What the dialog's Cancel relies on: stopping the coroutine stops
        // the login, rather than the retry loop catching it and moving on
        // to attempt 2 and 3.
        val radio = FakeRadio()
        radio.responder = silentNodeResponder(radio)
        val engine = readyEngine(radio)
        radio.sentFrames.clear()

        val job = launch { engine.sendLoginWithRetry(peerKey, "hunter2") }
        advanceTimeBy(2_000)
        assertEquals(1, radio.countOf(Codes.CMD_SEND_LOGIN))
        job.cancelAndJoin()
        advanceTimeBy(200_000)
        assertEquals(1, radio.countOf(Codes.CMD_SEND_LOGIN))
    }

    @Test
    fun aLoginAnswerAfterTheRadiosEstimateIsStillTaken() = runTest {
        // Captured: radio estimate 4740 ms, and the app waited 5000 ms —
        // both nodes missed the first flood login and took the second
        // about three seconds later. Logins now get the same round-trip
        // budget as every other request (2 × estimate + 4 s, min 20 s).
        val radio = FakeRadio()
        radio.responder = loginResponder(radio) { listOf(loginSentFrame(estTimeoutMs = 4_740L, flood = true)) }
        val engine = readyEngine(radio)
        radio.sentFrames.clear()

        val login = async { engine.sendLoginWithRetry(peerKey, "hunter2") }
        advanceTimeBy(8_000)
        radio.push(loginSuccessPush())

        assertTrue(login.await().accepted, "an answer at 8 s was thrown away")
        assertEquals(1, radio.countOf(Codes.CMD_SEND_LOGIN), "and no second attempt went out")
    }

    @Test
    fun aRouteResetIsReflectedInOurCopyOfTheContact() = runTest {
        // The radio pushes nothing back for CMD_RESET_PATH, so without
        // this the app went on describing the old route — a login logged
        // "over the stored path" went out as a flood.
        val radio = FakeRadio()
        radio.responder = loginResponder(radio, outPath = byteArrayOf(0x11, 0x22)) { listOf(loginSentFrame()) }
        val (engine, lines) = loggingEngine(radio)
        val hex = peerKey.toHex()
        assertTrue(engine.contacts.value[hex]!!.storedPath.isNotEmpty(), "precondition: a stored route")

        assertTrue(engine.resetPath(peerKey))

        assertTrue(engine.contacts.value[hex]!!.pathInfo.isFlood)
        assertTrue(
            lines.contains(
                "[Route] ${peerKey.copyOf(4).toHex()} no stored route, so requests flood " +
                    "(was direct, 2 hops: 11 › 22)",
            ),
            lines.joinToString("\n"),
        )
    }

    @Test
    fun theLoginAfterAResetIsLoggedAsTheFloodItIs() = runTest {
        // The exact line from the capture: attempt 3 reset the path, and
        // the next sign-in's attempt 1 said "over the stored path".
        val radio = FakeRadio()
        radio.responder = loginResponder(radio, outPath = byteArrayOf(0x11, 0x22)) { listOf(loginSentFrame()) }
        val (engine, lines) = loggingEngine(radio)

        engine.sendLoginWithRetry(peerKey, "hunter2")   // all three unanswered
        lines.clear()
        engine.sendLoginWithRetry(peerKey, "hunter2")

        assertEquals(
            "[Login] ${peerKey.copyOf(4).toHex()} attempt 1/3 · no stored path, so it floods",
            lines.first { it.startsWith("[Login]") },
        )
    }

    /** A radio whose route to the peer changes; by-key reads return the current one. */
    private fun movingRouteResponder(radio: FakeRadio, route: () -> ByteArray): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        return { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_GET_CONTACTS -> listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 1, 0, 0, 0),
                    contactFrame(peerKey, "peer", route()),
                    byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                )
                Codes.CMD_GET_CONTACT_BY_KEY -> listOf(contactFrame(peerKey, "peer", route()))
                else -> base(frame)
            }
        }
    }

    private fun pathUpdatedPush(key: ByteArray): ByteArray =
        byteArrayOf(Codes.PUSH_CODE_PATH_UPDATED.toByte()) + key

    @Test
    fun aRouteTheRadioLearnsIsLoggedHopByHop() = runTest {
        var route = byteArrayOf(0x11, 0x22)
        val radio = FakeRadio()
        radio.responder = movingRouteResponder(radio) { route }
        val (engine, lines) = loggingEngine(radio)
        val node = peerKey.copyOf(4).toHex()

        route = byteArrayOf(0x33)
        radio.push(pathUpdatedPush(peerKey))
        advanceTimeBy(10_000)

        assertTrue(
            lines.contains("[Route] $node direct, 1 hop: 33 (was direct, 2 hops: 11 › 22)"),
            lines.joinToString("\n"),
        )
        assertContentEquals(byteArrayOf(0x33), engine.contacts.value[peerKey.toHex()]!!.storedPath)
    }

    @Test
    fun aSecondRouteChangeSoonAfterTheFirstIsNotLost() = runTest {
        // The old debounce DROPPED a refresh inside 30 s. Captured: two
        // path updates 23 s apart, and the app kept the first route while
        // the radio used the second. Now the second is read once its
        // window closes.
        var route = byteArrayOf(0x11, 0x22)
        val radio = FakeRadio()
        radio.responder = movingRouteResponder(radio) { route }
        val (engine, _) = loggingEngine(radio)

        route = byteArrayOf(0x33)
        radio.push(pathUpdatedPush(peerKey))
        advanceTimeBy(500)
        route = byteArrayOf(0x44, 0x55)
        radio.push(pathUpdatedPush(peerKey))
        advanceTimeBy(10_000)

        assertContentEquals(byteArrayOf(0x44, 0x55), engine.contacts.value[peerKey.toHex()]!!.storedPath)
    }

    @Test
    fun aBurstOfRouteChangesIsReadOnceNotOncePerPush() = runTest {
        // The bound the debounce exists for still holds: coalescing, not
        // one radio command per push.
        val radio = FakeRadio()
        radio.responder = movingRouteResponder(radio) { byteArrayOf(0x11) }
        readyEngine(radio)
        radio.sentFrames.clear()

        repeat(50) { radio.push(pathUpdatedPush(peerKey)) }
        advanceTimeBy(10_000)

        assertTrue(radio.countOf(Codes.CMD_GET_CONTACT_BY_KEY) <= 2, "${radio.countOf(Codes.CMD_GET_CONTACT_BY_KEY)} reads")
        assertTrue(radio.countOf(Codes.CMD_GET_CONTACT_BY_KEY) >= 1)
    }

    @Test
    fun theAccessListIgnoresAReplyTaggedForSomeoneElse() = runTest {
        // requestRegions has correlated by tag since it was written;
        // the ACL and neighbour requests took the first BinaryResponse
        // to arrive. Three of four agreeing and one not is this
        // project's recurring shape, and a mis-taken reply here parses
        // as a DIFFERENT node's access list — a security surface that
        // would look entirely plausible on screen.
        val radio = FakeRadio()
        val tag = 0x0BADCAFEL
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(
                    binarySentFrame(tag),
                    binaryResponseFrame(0xDEADBEEFL, aclEntry(3) + aclEntry(3)),
                    binaryResponseFrame(tag, aclEntry(2)),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        val acl = engine.requestAccessList(peerKey)
        assertEquals(1, acl?.size, "took the decoy: ${acl?.size} entries")
        assertEquals(AccessList.ROLE_READ_WRITE, acl?.first()?.role)
    }

    @Test
    fun ownerInfoSendsTheBareRequestTypeAndReadsTheTaggedReply() = runTest {
        // The builder, pinned against the firmware's READER: handleRequest
        // looks at payload[0] == REQ_TYPE_GET_OWNER_INFO (0x07) and nothing
        // else (simple_repeater/MyMesh.cpp:51, :375). The companion takes
        // the rest of the frame after the pubkey as the request
        // (companion_radio/MyMesh.cpp:1655-1657), so the frame must end
        // at that one byte.
        val radio = FakeRadio()
        val tag = 0x0A0B0C0DL
        val reply = "v1.16.0\nSpartaMI\nRob KD8\nGrand Rapids".encodeToByteArray() +
            ByteArray(9)   // cipher-block padding
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(
                    binarySentFrame(tag),
                    // A decoy for someone else's request must not be taken.
                    binaryResponseFrame(0x99999999L, "v0.0.1\nWrong\n".encodeToByteArray()),
                    binaryResponseFrame(tag, reply),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        val info = engine.requestOwnerInfo(peerKey)

        val sent = radio.sentFrames.single { (it[0].toInt() and 0xFF) == Codes.CMD_SEND_BINARY_REQ }
        assertContentEquals(
            byteArrayOf(Codes.CMD_SEND_BINARY_REQ.toByte()) + peerKey + byteArrayOf(0x07),
            sent,
        )
        assertEquals("v1.16.0", info?.firmwareVersion)
        assertEquals("SpartaMI", info?.nodeName)
        assertEquals("Rob KD8\nGrand Rapids", info?.ownerInfo)
    }

    @Test
    fun telemetryReadsTheBodyAfterTheTagAndStopsAtThePadding() = runTest {
        // Reconstructed from a live reply (MobileTruckBase, 2026-10-08) that
        // the app showed as "Digital out 150 / Temperature / Digital in 0":
        // the repeater writes its voltage first on channel 1, then the MCU
        // temperature (simple_repeater/MyMesh.cpp:244, :255), and the
        // companion pushes it as [0x8C][0][tag u32][body]
        // (companion_radio/MyMesh.cpp:740-746). The body carries the
        // cipher's zero padding, which LPPReader treats as end-of-data.
        val radio = FakeRadio()
        val tag = 0x51525354L
        val lpp = byteArrayOf(
            0x01, 0x74, 0x01, 0x96.toByte(),   // ch 1 voltage, 406 × 0.01 V
            0x01, 0x67, 0x00, 0xF2.toByte(),   // ch 1 temperature, 242 × 0.1 °C
            0, 0, 0, 0, 0, 0, 0, 0,            // padding
        )
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(
                    binarySentFrame(tag),
                    binaryResponseFrame(0x99999999L, byteArrayOf(0x01, 0x74, 0x00, 0x01)),
                    binaryResponseFrame(tag, lpp),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        val readings = engine.requestTelemetry(peerKey)

        val sent = radio.sentFrames.single { (it[0].toInt() and 0xFF) == Codes.CMD_SEND_BINARY_REQ }
        assertContentEquals(
            byteArrayOf(Codes.CMD_SEND_BINARY_REQ.toByte()) + peerKey + byteArrayOf(0x03, 0, 0, 0, 0),
            sent,
        )
        assertEquals(listOf("Voltage", "Temperature"), readings.map { it.label })
        assertEquals(4.06, readings[0].value, 1e-9)
        assertEquals(1, readings[0].channel)
        assertEquals(24.2, readings[1].value, 1e-9)
    }

    /**
     * The push as the firmware writes it (companion_radio/MyMesh.cpp:793-801):
     * `[0x8D][0][key prefix x6][out_len][out path][in_len][in path]`.
     */
    private fun pathDiscoveryFrame(
        key: ByteArray,
        outLen: Int,
        outPath: ByteArray,
        inLen: Int,
        inPath: ByteArray,
    ): ByteArray =
        byteArrayOf(Codes.PUSH_CODE_PATH_DISCOVERY_RESPONSE.toByte(), 0) +
            key.copyOf(6) + byteArrayOf(outLen.toByte()) + outPath +
            byteArrayOf(inLen.toByte()) + inPath

    @Test
    fun pathDiscoveryReturnsBothRoutesForTheNodeAsked() = runTest {
        // Positive control: a real answer must come through, with each
        // route at its own hash width. 0x42 = 2 hops of 2 bytes, 0x01 = 1
        // hop of 1 byte. An answer for another node (a stale discovery)
        // arrives first and must be skipped.
        val radio = FakeRadio()
        val other = ByteArray(32) { 7 }
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_PATH_DISCOVERY_REQ -> listOf(
                    binarySentFrame(0x01020304L),
                    pathDiscoveryFrame(other, 0x01, byteArrayOf(0x11), 0x00, ByteArray(0)),
                    pathDiscoveryFrame(
                        peerKey,
                        0x42, byteArrayOf(0xB3.toByte(), 0x89.toByte(), 0xC9.toByte(), 0x85.toByte()),
                        0x01, byteArrayOf(0x5A),
                    ),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        val found = assertNotNull(engine.discoverPath(peerKey))

        // Built as the firmware reads it: [52][0][pubkey] (MyMesh.cpp:1651-1652).
        val sent = radio.sentFrames.single { (it[0].toInt() and 0xFF) == Codes.CMD_SEND_PATH_DISCOVERY_REQ }
        assertContentEquals(byteArrayOf(52, 0) + peerKey, sent)
        assertEquals(peerKey.copyOf(6).toHex(), found.keyPrefixHex)
        assertEquals("b389c985", found.outPath.toHex())
        assertEquals(2, found.outHashWidth)
        assertEquals(2, found.outHops)
        assertEquals("5a", found.inPath.toHex())
        assertEquals(1, found.inHops)
    }

    @Test
    fun pathDiscoverySilenceIsNull() = runTest {
        // A person who doesn't share telemetry never answers
        // (BaseChatMesh.cpp:314-316). That must come back as "no answer",
        // and within the radio's own estimate, not hang.
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_PATH_DISCOVERY_REQ -> listOf(binarySentFrame(0x01020304L, estTimeoutMs = 2_000))
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        assertNull(engine.discoverPath(peerKey))
    }

    @Test
    fun ownerInfoSilenceIsNullNotAnEmptyOwner() = runTest {
        // A repeater older than FIRMWARE_VER_LEVEL 2 returns 0 from
        // handleRequest and sends nothing. That must not read as "no
        // owner set".
        val radio = FakeRadio()
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(binarySentFrame(0x12121212L))
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        assertNull(engine.requestOwnerInfo(peerKey, timeoutMs = 5_000))
    }

    @Test
    fun neighboursAlsoCorrelateByTag() = runTest {
        val radio = FakeRadio()
        val tag = 0x11223344L
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(
                    binarySentFrame(tag),
                    binaryResponseFrame(0x99999999L, ByteArray(64) { 0x7F }),
                    // total=0, count=0 — answered, knows nobody.
                    binaryResponseFrame(tag, byteArrayOf(0, 0, 0, 0)),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        // The tagged reply is an empty table: answered, knows nobody.
        // The decoy would have parsed as a table full of nonsense.
        val table = engine.requestNeighbours(peerKey)
        assertNotNull(table)
        assertTrue(table.entries.isEmpty())
    }

    @Test
    fun aFarNodesReplyIsStillAcceptedPastTheOldThirtySecondWait() = runTest {
        // The defect: every binary fetch waited a flat 30s while the
        // LOGIN to the same node used the radio's own estimate. On a far
        // repeater the login worked and the fetch always timed out.
        //
        // Here the radio reports a 25s one-way estimate — a long path —
        // and the node answers at 40s. The old fixed wait would have
        // given up ten seconds earlier.
        val radio = FakeRadio()
        val tag = 0x5150A11AL
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(binarySentFrame(tag, estTimeoutMs = 25_000L))
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        val table = async { engine.requestNeighbours(peerKey) }
        advanceTimeBy(40_000)
        radio.push(binaryResponseFrame(tag, byteArrayOf(0, 0, 0, 0)))
        val answer = table.await()

        assertNotNull(answer, "a reply at 40s was dropped; the wait is not using the estimate")
        assertTrue(answer.entries.isEmpty())
    }

    @Test
    fun eachNeighbourRequestCarriesFreshBytesSoTheMeshCannotDropItAsADuplicate() = runTest {
        // MeshCore dedups by packet hash, and a neighbour request's four
        // random bytes exist purely for that uniqueness. Path recovery
        // re-issues the request after a repair, so two goes at the same
        // node must not produce identical frames — that is the one
        // repeat the mesh is entitled to throw away.
        val radio = FakeRadio()
        val tag = 0xBEEF0001L
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_SEND_BINARY_REQ -> listOf(
                    binarySentFrame(tag),
                    binaryResponseFrame(tag, byteArrayOf(0, 0, 0, 0)),
                )
                else -> standardResponder(radio)(frame)
            }
        }
        val engine = readyEngine(radio)

        engine.requestNeighbours(peerKey)
        engine.requestNeighbours(peerKey)

        val requests = radio.sentFrames.filter { (it[0].toInt() and 0xFF) == Codes.CMD_SEND_BINARY_REQ }
        assertEquals(2, requests.size)
        assertFalse(
            requests[0].contentEquals(requests[1]),
            "two neighbour requests were byte-identical — the mesh may drop the second",
        )
    }

    // ------------------------------------------------------------------
    // Advert-QR import — the `meshcore://<hex>` form other clients emit
    // ------------------------------------------------------------------

    @Test
    fun anExportedContactBlobIsAPacketAndItsPayloadIsWhatGetsVerified() {
        // The defect. CMD_EXPORT_CONTACT returns a whole packet —
        // self-export is pkt->writeTo(), contact-export is
        // getBlobByKey(), commented "retrieve last raw advert packet" —
        // so the payload starts after the header, path_len and path.
        // Verifying the blob itself reads the HEADER byte as the first
        // byte of the public key, which can never verify.
        val them = MeshIdentity.generate(crypto)
        val payload = signedAdvert(them, "Someone")
        val blob = advertPacket(payload)

        val extracted = MeshCoreEngine.extractAdvertPayload(blob)
        assertNotNull(extracted)
        assertContentEquals(payload, extracted, "must return the payload, not the packet")
        assertTrue(Advert.verifySignature(crypto, extracted))

        // And the guard: the old behaviour, pinned as broken so it
        // cannot come back looking reasonable.
        assertFalse(
            Advert.verifySignature(crypto, blob),
            "the packet must NOT verify as a payload — if it does, this test proves nothing",
        )
    }

    @Test
    fun aZeroHopAdvertPacketWorksToo() {
        // The self-export case: no path at all, so the payload starts at
        // offset 2. An off-by-one here would pass the two-hop test above
        // and fail on the commonest code in circulation.
        val them = MeshIdentity.generate(crypto)
        val payload = signedAdvert(them, "Direct")
        val extracted = MeshCoreEngine.extractAdvertPayload(
            advertPacket(payload, path = ByteArray(0), width = 2),
        )
        assertContentEquals(payload, extracted)
    }

    @Test
    fun aNonAdvertPacketIsRefused() {
        // The firmware's own importContact() requires PAYLOAD_TYPE_ADVERT
        // and we should not hand it anything else — a text-message packet
        // whose bytes happen to be long enough is not a contact.
        val them = MeshIdentity.generate(crypto)
        val payload = signedAdvert(them, "Someone")
        val header = (Codes.PAYLOAD_TYPE_TXT_MSG shl 2) or 0x01
        val notAnAdvert = byteArrayOf(header.toByte(), 0) + payload
        assertNull(MeshCoreEngine.extractAdvertPayload(notAnAdvert))
    }

    @Test
    fun truncatedAndUndersizedBlobsAreRefusedNotThrown() {
        // Scanned QR data is attacker-controlled; every one of these
        // must produce null rather than an exception or a short read.
        assertNull(MeshCoreEngine.extractAdvertPayload(ByteArray(0)))
        assertNull(MeshCoreEngine.extractAdvertPayload(byteArrayOf(0x11)))
        // Well-formed header, payload one byte short of a signature.
        val header = (Codes.PAYLOAD_TYPE_ADVERT shl 2) or 0x01
        assertNull(
            MeshCoreEngine.extractAdvertPayload(
                byteArrayOf(header.toByte(), 0) + ByteArray(99),
            ),
        )
        // Claims more hops than it carries.
        assertNull(
            MeshCoreEngine.extractAdvertPayload(byteArrayOf(header.toByte(), 0x3F) + ByteArray(8)),
        )
    }

    @Test
    fun anAdvertCodeBecomesASignedCardToConfirmThenAnAddNotAnImport() = runTest {
        // End to end, the way another client's QR or link arrives: hex of a
        // raw advert packet behind the bare `meshcore://` scheme.
        //
        // This used to go to CMD_IMPORT_CONTACT, which the firmware replays
        // through its receive path, where the auto-add filter applies
        // (BaseChatMesh.cpp:588-595, :158-162). With auto-add off the node
        // is only noted as heard and the radio still answers OK, so the app
        // reported "Contact imported" for a contact that did not exist. The
        // old test pinned that: it asserted the OK. A fake radio cannot
        // show the silent decline, so what is pinned here is the command
        // that does not depend on it.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        val them = MeshIdentity.generate(crypto)
        val blob = advertPacket(signedAdvert(them, "Someone"))
        val decoded = assertIs<ShareUri.Decoded.Advert>(ShareUri.decode(ShareUri.encodeAdvert(blob)))

        val card = assertNotNull(engine.contactCardFromAdvert(decoded.blob))
        assertEquals(
            ShareUri.Decoded.Contact("Someone", them.publicKeyHex, Codes.ADV_TYPE_CHAT, signed = true),
            card,
        )
        // Decoding asked the radio for nothing: the user has not confirmed.
        assertTrue(radio.sentFrames.none { (it[0].toInt() and 0xFF) == Codes.CMD_IMPORT_CONTACT })

        assertTrue(engine.addContactFromCard(them.publicKey, card.name, card.type))
        val add = radio.sentFrames.last { (it[0].toInt() and 0xFF) == Codes.CMD_ADD_UPDATE_CONTACT }
        assertContentEquals(them.publicKey, add.copyOfRange(1, 33))
        assertTrue(radio.sentFrames.none { (it[0].toInt() and 0xFF) == Codes.CMD_IMPORT_CONTACT })
    }

    @Test
    fun aForgedAdvertCodeYieldsNoCard() = runTest {
        // Flip a byte in the signed region: extraction succeeds,
        // verification does not, and there is nothing to confirm.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        val them = MeshIdentity.generate(crypto)
        val payload = signedAdvert(them, "Someone").copyOf()
        payload[35] = (payload[35] + 1).toByte()   // last byte of the timestamp
        val blob = advertPacket(payload)
        assertNotNull(MeshCoreEngine.extractAdvertPayload(blob))
        assertNull(engine.contactCardFromAdvert(blob))
        // Garbage of every shape is refused rather than thrown.
        assertNull(engine.contactCardFromAdvert(ByteArray(0)))
        assertNull(engine.contactCardFromAdvert(byteArrayOf(0x11, 0x00)))
    }

    // ------------------------------------------------------------------
    // The channel sweep decides which slot a join overwrites
    // ------------------------------------------------------------------

    @Test
    fun aChannelSweepThatTimesOutKeepsWhatWeAlreadyKnew() = runTest {
        // The consequence, not the mechanism: a truncated sweep used to
        // be published, so an unanswered slot read erased Public from
        // the list, nextFreeChannelIndex answered 0, and the next join
        // wrote over a key the radio cannot give back.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        assertEquals(1, engine.channels.value.size, "Public should be in slot 0")
        assertEquals(1, engine.nextFreeChannelIndex(), "slot 0 is taken")

        // Now the radio stops answering channel reads.
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CHANNEL) emptyList() else base(frame)
        }
        engine.syncChannels()

        assertEquals(
            listOf(0),
            engine.channels.value.map { it.index },
            "an unfinished sweep must not be published",
        )
        assertEquals(1, engine.nextFreeChannelIndex(), "and slot 0 is still not free")
    }

    @Test
    fun anErrEndsTheSweepNormallyWhenTheSlotCountIsOnlyGuessed() = runTest {
        // The other half: where we are GUESSING how many slots the radio
        // has — pre-v3 firmware reports 0 and this app assumes 8 — an Err
        // is the firmware saying "past the end", and that IS a complete
        // sweep. Treating it like a timeout would leave the list
        // permanently unknown on any radio with fewer slots than we
        // assumed.
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            when {
                // No slot count reported: the sweep has to discover the
                // end for itself.
                (frame[0].toInt() and 0xFF) == Codes.CMD_DEVICE_QUERY ->
                    listOf(deviceInfoFrame(maxChannels = 0))

                (frame[0].toInt() and 0xFF) == Codes.CMD_GET_CHANNEL && frame[1].toInt() >= 2 ->
                    listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 1))

                else -> base(frame)
            }
        }
        val engine = readyEngine(radio)
        assertTrue(engine.channelsKnown)
        assertEquals(1, engine.nextFreeChannelIndex())
    }

    @Test
    fun anErrAtTheFirstSlotIsNotARadioWithNoChannels() = runTest {
        // Reported from the field: a flood advert, and every channel
        // vanished from Chats until the app was restarted — the threads
        // that had messages fell back to "Channel 0" and "Channel 1", the
        // rest disappeared.
        //
        // sendAndAwait resolves on ANY Err, because the protocol gives it
        // no way to tell whose an Err is. One belonging to something else,
        // arriving while a sweep was in flight, was read as "past the last
        // slot" at index 0 and published as an empty channel list.
        //
        // The firmware cannot mean that. BaseChatMesh::getChannel answers
        // RESP_CODE_CHANNEL_INFO for every index in 0..MAX_GROUP_CHANNELS-1
        // whether the slot is configured or not — an unused one comes back
        // blank and all-zero — and returns false, so ERR_CODE_NOT_FOUND,
        // only for an index past the end.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        assertEquals(1, engine.channels.value.size, "Public should be in slot 0")

        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CHANNEL) {
                listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 1))
            } else {
                base(frame)
            }
        }
        engine.syncChannels()

        assertEquals(
            listOf(0),
            engine.channels.value.map { it.index },
            "a stray Err emptied the channel list",
        )
        // The part that costs a key rather than a display: an empty list
        // plus channelsEverSynced means slot 0 reads as free, and the
        // next join overwrites Public with a PSK the radio cannot give
        // back.
        assertEquals(1, engine.nextFreeChannelIndex(), "slot 0 was offered to the next join")
    }

    @Test
    fun anErrBelowTheRadiosOwnMaximumIsNotTheEndOfTheSlots() = runTest {
        // Same defect, one slot along. A radio that reports 4 in
        // DEVICE_INFO answers all four — MyMesh.cpp sends
        // MAX_GROUP_CHANNELS verbatim, and getChannel covers exactly that
        // range — so an Err at slot 2 of 4 is not this command's answer
        // either, and truncating there would hand out slots 2 and 3 as
        // free while they are in use.
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CHANNEL && frame[1].toInt() == 0) {
                listOf(channelInfoFrame(0, "Public", psk))
            } else if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CHANNEL) {
                listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), 1))
            } else {
                base(frame)
            }
        }
        val engine = readyEngine(radio)

        assertFalse(
            engine.channelsKnown,
            "a sweep the radio refused part-way was published as complete",
        )
        assertNull(engine.nextFreeChannelIndex(), "slots were offered on an unfinished sweep")
    }

    @Test
    fun noSlotIsFreeUntilTheRadioHasBeenAsked() = runTest {
        // An empty channel list means two different things — "this
        // radio has no channels" and "we have not looked yet" — and
        // only one of them makes slot 0 free.
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        assertFalse(engine.channelsKnown)
        assertNull(engine.nextFreeChannelIndex())
    }

    // ------------------------------------------------------------------
    // path_len is packed; routingMode must decode it
    // ------------------------------------------------------------------

    /** A contact record carrying an explicit PACKED path_len byte. */
    private fun contactFrameWithPackedPathLen(
        pubKey: ByteArray,
        packed: Int,
        path: ByteArray = ByteArray(0),
    ): ByteArray {
        val w = BufferWriter()
        w.writeByte(Codes.RESP_CODE_CONTACT)
        w.writeBytes(pubKey)
        w.writeByte(Codes.ADV_TYPE_CHAT)
        w.writeByte(0)
        w.writeByte(packed)
        w.writeBytesPadded(path, 64)
        w.writeFixedCString("packed", 32)
        w.writeUInt32LE(1L)
        w.writeInt32LE(0); w.writeInt32LE(0)
        w.writeUInt32LE(1L)
        return w.toBytes()
    }

    @Test
    fun aZeroHopPathAtTwoByteHashesIsAutoNotManual() = runTest {
        // 0x40 is "0 hops, 2-byte hashes" — a direct contact on the
        // author's mesh. Compared raw it is 64, which `pathLen > 0`
        // called Manual, so every direct contact on a width-2 mesh
        // reported a pinned route it never had. The same record on a
        // width-1 mesh read Auto: the answer depended on the mesh, not
        // on the contact.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        val key = ByteArray(32) { (it + 90).toByte() }
        radio.push(contactFrameWithPackedPathLen(key, 0x40))
        yield()

        assertEquals(RoutingMode.Auto, engine.routingMode(key.toHex()))
    }

    @Test
    fun aRealTwoHopPathAtTwoByteHashesIsStillManual() = runTest {
        // The positive control. 0x42 is "2 hops, 2-byte hashes", which
        // IS a route — a decoder that answered Auto for everything
        // would pass the test above and break routing.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        val key = ByteArray(32) { (it + 91).toByte() }
        radio.push(contactFrameWithPackedPathLen(key, 0x42, byteArrayOf(0xB3.toByte(), 0x89.toByte(), 0xC9.toByte(), 0x85.toByte())))
        yield()

        assertEquals(RoutingMode.Manual, engine.routingMode(key.toHex()))
    }

    @Test
    fun theFloodSentinelIsStillFlood() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        val key = ByteArray(32) { (it + 92).toByte() }
        radio.push(contactFrameWithPackedPathLen(key, 0xFF))
        yield()

        assertEquals(RoutingMode.Flood, engine.routingMode(key.toHex()))
    }

    // ------------------------------------------------------------------
    // last_advert_timestamp is the firmware's replay guard
    // ------------------------------------------------------------------

    /** The `timestamp` field of a CMD_ADD_UPDATE_CONTACT frame. */
    private fun advertTimestampOf(frame: ByteArray): Long {
        // [0] cmd | [1..32] pubkey | type | flags | path_len | path x64 |
        // name cstr32 | timestamp u32
        val at = 1 + 32 + 3 + 64 + 32
        return (frame[at].toLong() and 0xFF) or
            ((frame[at + 1].toLong() and 0xFF) shl 8) or
            ((frame[at + 2].toLong() and 0xFF) shl 16) or
            ((frame[at + 3].toLong() and 0xFF) shl 24)
    }

    @Test
    fun favouritingAContactDoesNotRestampItsLastAdvert() = runTest {
        // The firmware copies this field into last_advert_timestamp and
        // then drops any advert with `timestamp <= last_advert_timestamp`
        // as a replay (BaseChatMesh.cpp). Writing the phone's clock here
        // future-stamps the record, and the node's real adverts stop
        // landing — silently, until its own clock overtakes ours.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        assertTrue(engine.setFavourite(peerKey, true))

        val sent = radio.sentFrames.last { (it[0].toInt() and 0xFF) == Codes.CMD_ADD_UPDATE_CONTACT }
        assertEquals(
            1L,
            advertTimestampOf(sent),
            "must carry the contact's own advert timestamp, not now()",
        )
        assertTrue(advertTimestampOf(sent) < now, "and certainly not the phone's clock")
    }

    @Test
    fun renamingAContactWritesTheNameAndKeepsItsLastAdvert() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        assertTrue(engine.renameContact(peerKey, "  Base camp "))

        val sent = radio.sentFrames.last { (it[0].toInt() and 0xFF) == Codes.CMD_ADD_UPDATE_CONTACT }
        assertContentEquals(peerKey, sent.copyOfRange(1, 33))
        // name cstr32 sits after cmd, key, type, flags, path_len and path x64.
        val nameAt = 1 + 32 + 3 + 64
        assertEquals("Base camp", sent.copyOfRange(nameAt, nameAt + 32).decodeToString().trimEnd('\u0000'))
        assertEquals(1L, advertTimestampOf(sent), "the contact's own timestamp, not now() — the replay guard")
        assertFalse(engine.renameContact(peerKey, "   "), "a blank name is refused, nothing sent")
    }

    @Test
    fun pinningARouteDoesNotRestampItsLastAdvert() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        assertTrue(engine.setRouting(peerKey, RoutingMode.Manual, byteArrayOf(0x1F)))

        val sent = radio.sentFrames.last { (it[0].toInt() and 0xFF) == Codes.CMD_ADD_UPDATE_CONTACT }
        assertEquals(1L, advertTimestampOf(sent))
    }

    @Test
    fun aContactFromAnUnsignedCardClaimsNoAdvertAtAll() = runTest {
        // Nothing has been heard from this node, so 0 is the honest
        // value — and it is also the only one that lets the node's very
        // first advert through the replay guard.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        val key = ByteArray(32) { (it + 70).toByte() }
        assertTrue(engine.addContactFromCard(key, "Scanned", Codes.ADV_TYPE_CHAT))

        val sent = radio.sentFrames.last { (it[0].toInt() and 0xFF) == Codes.CMD_ADD_UPDATE_CONTACT }
        assertEquals(0L, advertTimestampOf(sent))
    }

    // --- incremental contact re-read (CMD_GET_CONTACTS `since`) --------

    private val otherKey = ByteArray(32) { (it + 90).toByte() }

    /**
     * A radio holding two contacts, where a second GET_CONTACTS carrying
     * a `since` returns only the one that changed — which is what the
     * firmware does (`contact.lastmod > _iter_filter_since`,
     * `MyMesh.cpp:1764`).
     */
    private fun twoContactResponder(radio: FakeRadio): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        return { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                if (frame.size >= 5) {
                    // Incremental: only the record that moved — but the
                    // START still carries the TOTAL, 2: "total, NOT
                    // filtered count" (companion_radio/MyMesh.cpp). This
                    // fake used to send the filtered count, 1, which is
                    // exactly the mistake that let a partial read pass
                    // for the whole list.
                    listOf(
                        byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 2, 0, 0, 0),
                        contactFrame(
                            otherKey, "other-moved",
                            lastModified = 900L, latMicros = 42_963_400, lonMicros = -85_668_100,
                        ),
                        byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                    )
                } else {
                    listOf(
                        byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 2, 0, 0, 0),
                        contactFrame(peerKey, "peer", lastModified = 500L),
                        contactFrame(otherKey, "other", lastModified = 700L),
                        byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                    )
                }
            } else {
                base(frame)
            }
        }
    }

    @Test
    fun aReadShortOfTheRadiosCountIsNeverTheWholeList() = runTest {
        // The 2026-09-25 incident, from the radio's side: a read the app
        // took for a FULL one (the flag said so) delivered only the one
        // record that had changed. The radio's START said it holds two.
        // Publishing that as the whole list made the app forget every
        // other contact — favourites included — although the radio still
        // held them all.
        val radio = FakeRadio()
        val base = standardResponder(radio)
        var reads = 0
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                reads++
                if (reads == 1) {
                    listOf(
                        byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 2, 0, 0, 0),
                        contactFrame(peerKey, "peer", lastModified = 500L),
                        contactFrame(otherKey, "other", lastModified = 700L),
                        byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                    )
                } else {
                    // Asked as a full read; answered with one of two.
                    listOf(
                        byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 2, 0, 0, 0),
                        contactFrame(otherKey, "other-moved", lastModified = 900L),
                        byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                    )
                }
            } else {
                base(frame)
            }
        }
        val engine = readyEngine(radio)
        assertEquals(2, engine.contacts.value.size)
        val lists = mutableListOf<Set<String>>()
        val collector = launch {
            engine.meshEvents.collect { if (it is MeshEvent.ContactListComplete) lists += it.publicKeysHex }
        }
        yield()

        engine.syncContacts()

        assertTrue(lists.isEmpty(), "a one-of-two read told the store to forget: $lists")
        assertEquals(2, engine.contacts.value.size, "a contact the radio still holds was dropped")
        assertEquals("other-moved", engine.contacts.value[otherKey.toHex()]?.name)
        collector.cancel()
    }

    @Test
    fun aReadThatDeliversTheRadiosCountIsTheWholeList() = runTest {
        // The positive control: the rule must still let a real full read
        // drop a contact the radio no longer holds.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = readyEngine(radio)
        val lists = mutableListOf<Set<String>>()
        val collector = launch {
            engine.meshEvents.collect { if (it is MeshEvent.ContactListComplete) lists += it.publicKeysHex }
        }
        yield()
        engine.syncContacts()
        assertEquals(listOf(setOf(peerKey.toHex(), otherKey.toHex())), lists)
        collector.cancel()
    }

    @Test
    fun incrementalSyncMergesInsteadOfReplacing() = runTest {
        // THE trap. A full sweep is authoritative and replaces the map;
        // an incremental one returns only what changed, so replacing
        // would erase every contact that simply had not moved. The
        // failure would not look like a bug — it would look like the
        // radio forgetting everyone every fifteen minutes.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        assertEquals(2, engine.contacts.value.size)

        assertTrue(engine.syncContactsChangedOnly())

        assertEquals(2, engine.contacts.value.size)
        // The unchanged one survived...
        assertEquals("peer", engine.contacts.value[peerKey.toHex()]?.name)
        // ...and the changed one took its new position.
        val moved = engine.contacts.value[otherKey.toHex()]!!
        assertEquals("other-moved", moved.name)
        assertEquals(42.9634, moved.latitude!!, 1e-9)
    }

    @Test
    fun theSinceValueIsOneSecondBeforeTheNewestWeHold() = runTest {
        // Pinned as BYTES against the firmware's reader, not against our
        // own parser: CMD_GET_CONTACTS takes the parameter only when the
        // frame is 5 bytes or longer (`if (len >= 5)`) and compares with
        // a strict `>` on whole seconds. It used to send the newest
        // lastmod we hold, which skipped anything else changed in that
        // same second — on the test phone, four of six repeaters added in
        // quick succession never reached the app. One second back re-reads
        // that second; the merge absorbs the repeats.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        radio.sentFrames.clear()
        engine.syncContactsChangedOnly()

        val sent = radio.sentFrames.first { (it[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS }
        assertEquals(5, sent.size)
        // 699 = one less than 700, the newer of the two lastmod values,
        // little-endian.
        assertContentEquals(
            byteArrayOf(Codes.CMD_GET_CONTACTS.toByte(), 0xBB.toByte(), 0x02, 0x00, 0x00),
            sent,
        )
    }

    @Test
    fun aFullSweepAfterAnIncrementalStillReplaces() = runTest {
        // The incremental flag must not survive its own sweep. If it
        // did, the next FULL sync would merge instead of replacing and
        // quietly resurrect contacts the radio had dropped — which is
        // how a deleted contact comes back from the dead.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()
        engine.syncContactsChangedOnly()
        assertEquals(2, engine.contacts.value.size)

        // The radio now reports only one contact at all.
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 1, 0, 0, 0),
                    contactFrame(peerKey, "peer", lastModified = 500L),
                    byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                )
            } else {
                standardResponder(radio)(frame)
            }
        }
        engine.syncContacts()
        assertEquals(1, engine.contacts.value.size)
        assertNull(engine.contacts.value[otherKey.toHex()])
    }

    @Test
    fun withNoContactsThereIsNothingToBeIncrementalAbout() = runTest {
        // since = 0 would mean "everything", which is a full sweep
        // wearing an incremental sweep's merge semantics. The caller is
        // told to do a real full sweep instead.
        val radio = FakeRadio()
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 0, 0, 0, 0),
                    byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                )
            } else {
                standardResponder(radio)(frame)
            }
        }
        val engine = MeshCoreEngine(backgroundScope, crypto, { now })
        engine.attach(radio)
        radio.connect()
        engine.awaitReady()

        assertFalse(engine.syncContactsChangedOnly())
    }

    // --- the radio changing its contact table under us -----------------

    private fun contactDeletedPush(key: ByteArray) =
        byteArrayOf(Codes.PUSH_CODE_CONTACT_DELETED.toByte()) + key

    @Test
    fun aContactTheRadioOverwroteLeavesTheList() = runTest {
        // onContactOverwrite pushes the key and nothing else ever tells
        // us: an incremental re-read returns what changed, never what
        // went. The other contact is the control — a handler that
        // cleared the whole map would pass a single-contact test.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = readyEngine(radio)
        assertEquals(2, engine.contacts.value.size)

        val told = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000) { engine.meshEvents.first { it is MeshEvent.ContactDeletedByRadio } }
        }
        radio.push(contactDeletedPush(peerKey))

        val ev = told.await() as MeshEvent.ContactDeletedByRadio
        assertEquals(peerKey.toHex(), ev.publicKeyHex, "the store is told which one")
        assertNull(engine.contacts.value[peerKey.toHex()])
        assertNotNull(engine.contacts.value[otherKey.toHex()], "and only that one")
    }

    @Test
    fun aDeletionDuringAFullSweepIsNotUndoneByTheSweep() = runTest {
        // Pushes interleave with the contact stream (PR #3403, open, is
        // the firmware fix). A full sweep REPLACES the map at the end, so
        // a record that streamed past before its deletion would come back
        // with the replacement.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = readyEngine(radio)

        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 2, 0, 0, 0),
                    contactFrame(peerKey, "peer", lastModified = 500L),
                    contactDeletedPush(peerKey),
                    contactFrame(otherKey, "other", lastModified = 700L),
                    byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                )
            } else {
                base(frame)
            }
        }
        engine.syncContacts()

        assertNull(engine.contacts.value[peerKey.toHex()], "the sweep resurrected it")
        assertNotNull(engine.contacts.value[otherKey.toHex()])
    }

    @Test
    fun aRecordAfterItsDeletionInTheSameSweepIsKept() = runTest {
        // The other order. A record streamed AFTER the deletion is the
        // radio's current state, and dropping it would hide a contact
        // the radio holds until the next full sweep.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)

        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 1, 0, 0, 0),
                    contactDeletedPush(peerKey),
                    contactFrame(peerKey, "peer-again", lastModified = 800L),
                    byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                )
            } else {
                base(frame)
            }
        }
        engine.syncContacts()

        assertEquals("peer-again", engine.contacts.value[peerKey.toHex()]?.name)
    }

    @Test
    fun theFullFlagIsSetByThePushAndClearedByARemoval() = runTest {
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        assertFalse(engine.contactsFull.value)

        radio.push(byteArrayOf(Codes.PUSH_CODE_CONTACTS_FULL.toByte()))
        withTimeout(5_000) { engine.contactsFull.first { it } }

        // Removing a contact is the one thing we do that frees a slot.
        assertTrue(engine.removeContact(peerKey))
        assertFalse(engine.contactsFull.value)
    }

    // --- adding a node from the New tab --------------------------------

    private fun locatedAdvert(identity: MeshIdentity, name: String): ByteArray =
        Advert.build(
            crypto,
            identity.seed,
            timestamp = now - 3_600,
            appData = Advert.buildAppData(Codes.ADV_TYPE_REPEATER, name, 42.9634, -85.6681),
        )

    @Test
    fun anAddedNodeIsReadBackByKey() = runTest {
        // The test phone, 2026-09-25: six repeaters added in quick
        // succession, and four never appeared — the changed-only read that
        // followed each add filters on whole seconds and skipped ones
        // added in the same second as the one before. This radio answers
        // a changed-only read with nothing at all, as it did then; the
        // node must still arrive, because it is read back by its key.
        val them = MeshIdentity.generate(crypto)
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            when (frame[0].toInt() and 0xFF) {
                Codes.CMD_GET_CONTACT_BY_KEY ->
                    if (frame.copyOfRange(1, 33).contentEquals(them.publicKey)) {
                        listOf(contactFrame(them.publicKey, "Kent Hill", lastModified = 900L))
                    } else {
                        base(frame)
                    }
                Codes.CMD_GET_CONTACTS ->
                    if (frame.size >= 5) {
                        listOf(
                            byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 2, 0, 0, 0),
                            byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                        )
                    } else {
                        base(frame)
                    }
                else -> base(frame)
            }
        }
        val engine = readyEngine(radio)

        assertEquals(
            MeshCoreEngine.AddOutcome.Added,
            engine.addContactFromAdvert(locatedAdvert(them, "Kent Hill")),
        )

        assertEquals("Kent Hill", engine.contacts.value[them.publicKey.toHex()]?.name)
        assertTrue(
            radio.sentFrames.any { (it[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACT_BY_KEY },
            "the added node was not read back by key",
        )
    }

    @Test
    fun addingFromTheInboxWritesTheRecordDirectly() = runTest {
        // The positive control, pinned against the firmware's READER
        // (`updateContactFromFrame`): pubkey, type, flags, path_len,
        // path x64, name x32, last_advert_timestamp, then lat/lon as
        // i32 micro-degrees.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        val them = MeshIdentity.generate(crypto)
        val payload = locatedAdvert(them, "Kent Hill")

        assertEquals(MeshCoreEngine.AddOutcome.Added, engine.addContactFromAdvert(payload))

        assertTrue(
            radio.sentFrames.none { (it[0].toInt() and 0xFF) == Codes.CMD_IMPORT_CONTACT },
            "import replays through the auto-add filter that put this node in the inbox",
        )
        val sent = radio.sentFrames.last { (it[0].toInt() and 0xFF) == Codes.CMD_ADD_UPDATE_CONTACT }
        assertContentEquals(them.publicKey, sent.copyOfRange(1, 33))
        assertEquals(Codes.ADV_TYPE_REPEATER, sent[33].toInt())
        assertEquals(0, sent[34].toInt(), "flags")
        assertEquals(0xFF, sent[35].toInt() and 0xFF, "no route known: flood")
        assertEquals("Kent Hill", sent.copyOfRange(100, 132).decodeToString().trimEnd('\u0000'))
        assertEquals(now - 3_600, advertTimestampOf(sent), "the advert's own time, not now()")
        val lat = java.nio.ByteBuffer.wrap(sent, 136, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        val lon = java.nio.ByteBuffer.wrap(sent, 140, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        assertEquals(42_963_400, lat)
        assertEquals(-85_668_100, lon)
    }

    @Test
    fun theInboxStoresAPayloadThatImportCouldNeverTake() {
        // Why Add never worked, pinned so it cannot quietly come back:
        // the inbox keeps the advert PAYLOAD, and the import path needs
        // a whole packet.
        //
        // The key's first byte is chosen, not drawn. A payload starts
        // with the public key, and the import path reads that byte as a
        // packet header — payload type in bits 2-5 — so about one random
        // key in sixteen begins with a byte that says ADVERT, and some of
        // those parse all the way through. This test failed at random
        // for exactly that reason. 0x01 reads as a REQ header, so the
        // payload is refused for the reason the test is about: it is
        // not a packet.
        val identity = assertNotNull(MeshIdentity.generateWithPrefix(crypto, "01"))
        val payload = signedAdvert(identity, "Someone")
        assertNull(MeshCoreEngine.extractAdvertPayload(payload))
    }

    @Test
    fun aFullRadioSaysSo() = runTest {
        // `addContact` fails → writeErrFrame(ERR_CODE_TABLE_FULL).
        val radio = FakeRadio()
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_ADD_UPDATE_CONTACT) {
                listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), Codes.ERR_CODE_TABLE_FULL.toByte()))
            } else {
                base(frame)
            }
        }
        val engine = readyEngine(radio)
        val payload = locatedAdvert(MeshIdentity.generate(crypto), "Kent Hill")

        assertEquals(MeshCoreEngine.AddOutcome.TableFull, engine.addContactFromAdvert(payload))
        assertTrue(engine.contactsFull.value)
    }

    @Test
    fun aForgedAdvertIsNeverSent() = runTest {
        // This command takes our word for every field — the radio will
        // not check the signature, so we must.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        val payload = locatedAdvert(MeshIdentity.generate(crypto), "Kent Hill").copyOf()
        payload[35] = (payload[35] + 1).toByte()
        radio.sentFrames.clear()

        assertEquals(MeshCoreEngine.AddOutcome.Unverified, engine.addContactFromAdvert(payload))
        assertTrue(radio.sentFrames.isEmpty())
        // And truncated junk is refused rather than thrown.
        assertEquals(
            MeshCoreEngine.AddOutcome.Unverified,
            engine.addContactFromAdvert(payload.copyOf(40)),
        )
    }

    // --- "this is everything the radio holds" -------------------------

    /** Every ContactListComplete the engine emits, in order. */
    private fun TestScope.completeLists(engine: MeshCoreEngine): List<Set<String>> {
        val seen = ArrayList<Set<String>>()
        backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            engine.meshEvents.collect { if (it is MeshEvent.ContactListComplete) seen.add(it.publicKeysHex) }
        }
        return seen
    }

    @Test
    fun aFullSweepReportsTheRadiosWholeList() = runTest {
        // The positive control for everything below: the store prunes on
        // this, and a suite that only asserts "not emitted" would pass
        // against an engine that never emits it at all.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = readyEngine(radio)
        val lists = completeLists(engine)

        engine.syncContacts()

        assertEquals(listOf(setOf(peerKey.toHex(), otherKey.toHex())), lists)
    }

    @Test
    fun anIncrementalReadIsNeverTakenAsTheWholeList() = runTest {
        // It returns only what changed. Taken as complete, the store
        // would delete every contact that simply had not moved.
        val radio = FakeRadio()
        radio.responder = twoContactResponder(radio)
        val engine = readyEngine(radio)
        val lists = completeLists(engine)

        assertTrue(engine.syncContactsChangedOnly())

        assertTrue(lists.isEmpty(), "got $lists")
    }

    @Test
    fun aSweepThatNeverFinishesReportsNothing() = runTest {
        // A dropped link mid-sweep has told us about some contacts, not
        // all of them. Pruning on it would delete the rest.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        val lists = completeLists(engine)
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 2, 0, 0, 0),
                    contactFrame(peerKey, "peer"),
                    // ...and END never comes.
                )
            } else {
                base(frame)
            }
        }

        runCatching { engine.syncContacts() }

        assertTrue(lists.isEmpty(), "got $lists")
    }

    @Test
    fun aRadioThatReportsNoContactsReportsAnEmptyList() = runTest {
        // Empty is an answer, not an absence of one — a radio that was
        // reset holds nothing, and the store should say so. (Channels
        // were once gated on non-empty and kept stale rows for ever.)
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        val lists = completeLists(engine)
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                listOf(
                    byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 0, 0, 0, 0),
                    byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()),
                )
            } else {
                base(frame)
            }
        }

        engine.syncContacts()

        assertEquals(listOf(emptySet<String>()), lists)
    }

    @Test
    fun aSweepAbandonedForRunningLongReportsNothingEvenWhenItEnds() = runTest {
        // The engine stops accumulating past what the radio can hold (a
        // hostile link can stream records for ever) — and then END may
        // still arrive. What came before it is a fragment. This radio
        // reports 100 * 2 = 200 slots; send one more than that.
        val radio = FakeRadio()
        radio.responder = standardResponder(radio)
        val engine = readyEngine(radio)
        val lists = completeLists(engine)
        val base = standardResponder(radio)
        radio.responder = { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACTS) {
                listOf(byteArrayOf(Codes.RESP_CODE_CONTACTS_START.toByte(), 0xC9.toByte(), 0, 0, 0)) +
                    (0 until 201).map { i ->
                        contactFrame(ByteArray(32) { b -> (b + i).toByte() }.also { it[31] = i.toByte() }, "n$i")
                    } +
                    listOf(byteArrayOf(Codes.RESP_CODE_END_OF_CONTACTS.toByte()))
            } else {
                base(frame)
            }
        }

        engine.syncContacts()

        assertTrue(lists.isEmpty(), "got ${lists.map { it.size }}")
    }

    // --- PUSH_CODE_NEW_ADVERT is not "added" ----------------------------

    private val strangerKey = ByteArray(32) { (it + 150).toByte() }

    /** The push: writeContactRespFrame(PUSH_CODE_NEW_ADVERT, contact). */
    private fun newAdvertPush(key: ByteArray, name: String): ByteArray =
        contactFrame(key, name).also { it[0] = Codes.PUSH_CODE_NEW_ADVERT.toByte() }

    /** A radio answering CMD_GET_CONTACT_BY_KEY the way the firmware does. */
    private fun byKeyResponder(radio: FakeRadio, holds: Set<String>): (ByteArray) -> List<ByteArray> {
        val base = standardResponder(radio)
        return { frame ->
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACT_BY_KEY) {
                val key = frame.copyOfRange(1, 33)
                if (key.toHex() in holds) listOf(contactFrame(key, "held"))
                else listOf(byteArrayOf(Codes.RESP_CODE_ERR.toByte(), Codes.ERR_CODE_NOT_FOUND.toByte()))
            } else {
                base(frame)
            }
        }
    }

    @Test
    fun aNodeTheRadioDeclinedDoesNotBecomeAContact() = runTest {
        // Since v1.12 this push is sent ONLY for a node the radio did not
        // add (`is_new` — "true = not in contacts[]"). Taking it as a
        // contact made every declined node an app-side contact the radio
        // did not have, and pulled it out of the New tab. Found on
        // hardware with Companions auto-add turned off.
        val radio = FakeRadio()
        radio.responder = byKeyResponder(radio, holds = emptySet())
        val engine = readyEngine(radio)
        radio.sentFrames.clear()

        radio.push(newAdvertPush(strangerKey, "stranger"))
        withTimeout(5_000) {
            while (radio.sentFrames.none { (it[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACT_BY_KEY }) yield()
        }
        yield()

        val asked = radio.sentFrames.first { (it[0].toInt() and 0xFF) == Codes.CMD_GET_CONTACT_BY_KEY }
        assertContentEquals(strangerKey, asked.copyOfRange(1, 33), "the radio is asked about THIS node")
        assertNull(engine.contacts.value[strangerKey.toHex()])
        assertEquals(1, engine.contacts.value.size, "and nothing else changed")
    }

    @Test
    fun aNodeTheRadioDidAddIsPickedUpOnOlderFirmware() = runTest {
        // The positive control, and the pre-1.12 meaning: the same push
        // followed a successful auto-add. Asking the radio gets that
        // right too — the declined test alone would pass against an
        // engine that ignored the push entirely.
        val radio = FakeRadio()
        radio.responder = byKeyResponder(radio, holds = setOf(strangerKey.toHex()))
        val engine = readyEngine(radio)

        radio.push(newAdvertPush(strangerKey, "stranger"))

        val added = withTimeout(5_000) { engine.contacts.first { strangerKey.toHex() in it } }
        assertEquals("held", added[strangerKey.toHex()]?.name, "the RADIO's record, not the push's")
    }

}

/** Lowercase hex, local to the tests. */
private fun ByteArray.toHex(): String =
    joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }
