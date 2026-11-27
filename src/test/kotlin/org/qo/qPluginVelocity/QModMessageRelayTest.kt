package org.qo.qPluginVelocity

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import java.lang.reflect.Proxy
import java.util.Optional
import java.util.UUID
import kotlin.test.*

class QModMessageRelayTest {
    private val nonce = "A".repeat(43)
    private val nextNonce = "B".repeat(43)

    private class Peer(val id: UUID = UUID.randomUUID()) {
        var active = true
        var current: ServerConnection? = null
        val player: Player = stub { method -> when (method) {
            "getUniqueId" -> id
            "getCurrentServer" -> Optional.ofNullable(current)
            "getUsername" -> "Player"
            "isActive" -> active
            else -> error("Unexpected Player call: $method")
        } }
        fun backend(): ServerConnection = stub { method -> when (method) {
            "getPlayer" -> player
            else -> error("Unexpected backend call: $method")
        } }
        init { current = backend() }
    }

    private fun packet(op: String, nonce: String = this.nonce, fields: String = "") =
        """{"version":1,"op":"$op","nonce":"$nonce"$fields}""".toByteArray()

    private fun probe(relay: QModMessageRelay, peer: Peer, nonce: String = this.nonce): PluginMessageEvent =
        PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.HELLO, packet("probe", nonce)).also { relay.onMessage(it) }

    private fun hello(relay: QModMessageRelay, peer: Peer, nonce: String = this.nonce): PluginMessageEvent =
        PluginMessageEvent(peer.player, peer.current!!, QModMessageRelay.REPLY,
            packet("hello", nonce, """, "modVersion":"1.0.0", "autoLogin":true""")).also { relay.onMessage(it) }

    @Test fun `probe hello challenge proof and status traverse the actual Velocity event API`() {
        val relay = QModMessageRelay()
        val peer = Peer()
        assertTrue(probe(relay, peer).result.isAllowed)
        assertFalse(relay.hasQMod(peer.player))
        assertTrue(hello(relay, peer).result.isAllowed)
        assertEquals("1.0.0", relay.modVersion(peer.player))
        val challenge = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.HELLO, packet("challenge", fields =
            ", \"username\":\"Player\", \"playerUuid\":\"${peer.id}\", \"nodeId\":1, \"challenge\":\"GC-${"C".repeat(43)}\""))
        relay.onMessage(challenge)
        assertTrue(challenge.result.isAllowed)
        val proof = PluginMessageEvent(peer.player, peer.current!!, QModMessageRelay.REPLY, packet("proof", fields =
            ", \"challenge\":\"GC-${"C".repeat(43)}\", \"ticket\":\"GP-${"D".repeat(43)}\""))
        relay.onMessage(proof)
        assertTrue(proof.result.isAllowed)
        val status = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.HELLO,
            packet("status", fields = ", \"status\":\"authenticated\""))
        relay.onMessage(status)
        assertTrue(status.result.isAllowed)
        assertTrue(probe(relay, peer).result.isAllowed)
        assertTrue(relay.hasQMod(peer.player), "Duplicate probe preserves a valid detection")
    }

    @Test fun `unprobed hello wrong directions and another players backend are blocked`() {
        val relay = QModMessageRelay()
        val peer = Peer()
        assertFalse(hello(relay, peer).result.isAllowed)
        probe(relay, peer)
        val forged = PluginMessageEvent(peer.player, peer.current!!, QModMessageRelay.HELLO, packet("probe"))
        relay.onMessage(forged)
        assertFalse(forged.result.isAllowed)
        val reverse = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.REPLY, packet("hello"))
        relay.onMessage(reverse)
        assertFalse(reverse.result.isAllowed)
        val other = Peer()
        val crossed = PluginMessageEvent(other.current!!, peer.player, QModMessageRelay.HELLO, packet("probe"))
        relay.onMessage(crossed)
        assertFalse(crossed.result.isAllowed)
        assertFalse(relay.hasQMod(peer.player))
    }

    @Test fun `fast server switch clears detection and rejects the previous servers nonce`() {
        val relay = QModMessageRelay()
        val peer = Peer()
        val firstBackend = peer.current!!
        probe(relay, peer)
        hello(relay, peer)
        peer.current = peer.backend()
        relay.onSwitch(ServerPostConnectEvent(peer.player, null))
        assertFalse(relay.hasQMod(peer.player))
        val stale = PluginMessageEvent(firstBackend, peer.player, QModMessageRelay.HELLO, packet("probe"))
        relay.onMessage(stale)
        assertFalse(stale.result.isAllowed)
        assertTrue(probe(relay, peer, nextNonce).result.isAllowed)
        assertFalse(hello(relay, peer).result.isAllowed)
        assertTrue(hello(relay, peer, nextNonce).result.isAllowed)
        assertTrue(relay.hasQMod(peer.player))
        relay.onDisconnect(DisconnectEvent(peer.player, DisconnectEvent.LoginStatus.values().first()))
        assertFalse(relay.hasQMod(peer.player))
    }

    @Test fun `malformed oversized and backwards messages are rejected without forwarding`() {
        val valid = packet("hello", fields = """, "modVersion":"1.0.0", "autoLogin":false""")
        assertNotNull(QModRelayWire.decode(valid, false))
        assertNull(QModRelayWire.decode(valid, true))
        assertNull(QModRelayWire.decode(valid.toString(Charsets.UTF_8).replace("\"version\":1,", "").toByteArray(), false))
        assertNull(QModRelayWire.decode(valid.toString(Charsets.UTF_8).replace("false", "\"false\"").toByteArray(), false))
        assertNull(QModRelayWire.decode(ByteArray(4097), false))
        assertNull(QModRelayWire.decode("[]".toByteArray(), false))
        assertNull(QModRelayWire.decode(packet("proof", fields = ", \"challenge\":\"GC-${"C".repeat(43)}\", \"ticket\":\"GC-${"D".repeat(43)}\""), false))
        assertNull(QModRelayWire.decode(packet("challenge"), true))
        assertNull(QModRelayWire.decode(packet("status", fields = ", \"status\":\"unknown\""), true))
    }

    @Test fun `events queued by a disconnected player cannot clear their replacement session`() {
        val relay = QModMessageRelay()
        val old = Peer()
        probe(relay, old)
        hello(relay, old)
        old.active = false
        val replacement = Peer(old.id)
        probe(relay, replacement, nextNonce)
        hello(relay, replacement, nextNonce)
        old.current = old.backend()
        relay.onSwitch(ServerPostConnectEvent(old.player, null))
        relay.onDisconnect(DisconnectEvent(old.player, DisconnectEvent.LoginStatus.values().first()))
        assertTrue(relay.hasQMod(replacement.player))
        assertFalse(probe(relay, old).result.isAllowed)
        assertTrue(relay.hasQMod(replacement.player))
    }

    private fun render(relay: QModMessageRelay, peer: Peer, sequence: Long = 1, nonce: String = this.nonce): PluginMessageEvent =
        PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.RENDER,
            packet("clear", nonce, ",\"sequence\":$sequence")).also { relay.onMessage(it) }

    private fun renderHello(relay: QModMessageRelay, peer: Peer, nonce: String = this.nonce) {
        probe(relay, peer, nonce)
        val response = PluginMessageEvent(peer.player, peer.current!!, QModMessageRelay.REPLY,
            packet("hello", nonce, """, "modVersion":"1.1.0", "autoLogin":false, "renderVersion":1"""))
        relay.onMessage(response)
        assertTrue(response.result.isAllowed)
    }

    @Test fun `render capability is optional and survives login handshake expiry but not a backend switch`() {
        var time = 1_000L
        val relay = QModMessageRelay { time }
        val peer = Peer()
        assertFalse(render(relay, peer).result.isAllowed)
        probe(relay, peer); hello(relay, peer)
        assertFalse(render(relay, peer).result.isAllowed, "Old QMod clients do not negotiate rendering")
        renderHello(relay, peer)
        time += 61_000
        assertTrue(render(relay, peer).result.isAllowed, "Rendering lasts for the connection, not the login window")
        assertFalse(render(relay, peer).result.isAllowed, "Replayed sequence")
        assertFalse(render(relay, peer, 2, nextNonce).result.isAllowed, "Old or fabricated nonce")
        val previous = peer.current!!
        peer.current = peer.backend()
        relay.onSwitch(ServerPostConnectEvent(peer.player, null))
        val stale = PluginMessageEvent(previous, peer.player, QModMessageRelay.RENDER, packet("clear", fields = ",\"sequence\":2"))
        relay.onMessage(stale)
        assertFalse(stale.result.isAllowed)
        assertFalse(render(relay, peer, 2).result.isAllowed)
        renderHello(relay, peer, nextNonce)
        assertTrue(render(relay, peer, 1, nextNonce).result.isAllowed)
    }

    @Test fun `render client spoofing cross-player traffic large payloads and excessive rates are blocked`() {
        val relay = QModMessageRelay()
        val peer = Peer()
        renderHello(relay, peer)
        val spoof = PluginMessageEvent(peer.player, peer.current!!, QModMessageRelay.RENDER, packet("clear", fields = ",\"sequence\":1"))
        relay.onMessage(spoof)
        assertFalse(spoof.result.isAllowed)
        val other = Peer()
        val crossed = PluginMessageEvent(other.current!!, peer.player, QModMessageRelay.RENDER, packet("clear", fields = ",\"sequence\":1"))
        relay.onMessage(crossed)
        assertFalse(crossed.result.isAllowed)
        val large = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.RENDER, ByteArray(30_001))
        relay.onMessage(large)
        assertFalse(large.result.isAllowed)
        repeat(20) { assertTrue(render(relay, peer, it + 1L).result.isAllowed) }
        assertFalse(render(relay, peer, 21).result.isAllowed)
    }

    @Test fun `growth channel forwards valid backend snapshot and delta while blocking spoofing invalid json oversize and rate overflow`() {
        var time = 10_000L
        val relay = QModMessageRelay { time }
        val peer = Peer()

        val snapshot = """{"version":1,"op":"snapshot","seasonId":"2026-S3","tracks":{}}""".toByteArray()
        val delta = """{"version":1,"op":"delta","track":"mining","xpDelta":12}""".toByteArray()

        val fwdSnapshot = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.GROWTH, snapshot)
        relay.onMessage(fwdSnapshot)
        assertTrue(fwdSnapshot.result.isAllowed)

        val fwdDelta = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.GROWTH, delta)
        relay.onMessage(fwdDelta)
        assertTrue(fwdDelta.result.isAllowed)

        // Client spoofing blocked
        val spoof = PluginMessageEvent(peer.player, peer.current!!, QModMessageRelay.GROWTH, snapshot)
        relay.onMessage(spoof)
        assertFalse(spoof.result.isAllowed)

        // Wrong op / invalid JSON / oversized blocked
        val badOp = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.GROWTH, """{"version":1,"op":"admin"}""".toByteArray())
        relay.onMessage(badOp)
        assertFalse(badOp.result.isAllowed)

        val oversize = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.GROWTH, ByteArray(16_385))
        relay.onMessage(oversize)
        assertFalse(oversize.result.isAllowed)

        // Rate limit: 2 already sent in this 1s window, 8 more allowed, 11th blocked
        repeat(8) {
            val evt = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.GROWTH, delta)
            relay.onMessage(evt)
            assertTrue(evt.result.isAllowed)
        }
        val overflow = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.GROWTH, delta)
        relay.onMessage(overflow)
        assertFalse(overflow.result.isAllowed)

        // Next second resets rate window, server switch cleans stale backend
        time += 1_100L
        val previous = peer.current!!
        peer.current = peer.backend()
        relay.onSwitch(ServerPostConnectEvent(peer.player, null))
        val stale = PluginMessageEvent(previous, peer.player, QModMessageRelay.GROWTH, snapshot)
        relay.onMessage(stale)
        assertFalse(stale.result.isAllowed)
        val fresh = PluginMessageEvent(peer.current!!, peer.player, QModMessageRelay.GROWTH, snapshot)
        relay.onMessage(fresh)
        assertTrue(fresh.result.isAllowed)
    }
}

private inline fun <reified T> stub(crossinline answer: (String) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { instance, method, args ->
        when (method.name) {
            "equals" -> instance === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(instance)
            "toString" -> T::class.java.simpleName
            else -> answer(method.name)
        }
    } as T
