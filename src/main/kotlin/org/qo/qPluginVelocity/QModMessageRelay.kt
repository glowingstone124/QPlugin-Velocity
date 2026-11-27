package org.qo.qPluginVelocity

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import net.kyori.adventure.text.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Routes QMod play channels only between a player and their current backend. */
class QModMessageRelay(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    companion object {
        val HELLO: MinecraftChannelIdentifier = MinecraftChannelIdentifier.from("qmod:hello")
        val REPLY: MinecraftChannelIdentifier = MinecraftChannelIdentifier.from("qmod:reply")
        val RENDER: MinecraftChannelIdentifier = MinecraftChannelIdentifier.from("qmod:render")
        val GROWTH: MinecraftChannelIdentifier = MinecraftChannelIdentifier.from("qmod:growth")
        private const val GROWTH_MAX_PACKET_BYTES = 16_384
        private const val GROWTH_MAX_UPDATES_PER_SEC = 10
        private const val GROWTH_MAX_BYTES_PER_SEC = 65_536
    }

    private data class Session(val player: Player, val backend: ServerConnection, val nonce: String,
        val received: Long, @Volatile var version: String? = null, @Volatile var renderVersion: Int = 0,
        var renderSequence: Long = 0, var renderWindow: Long = 0, var renderUpdates: Int = 0, var renderBytes: Int = 0)
    private data class GrowthRateState(val player: Player, val backend: ServerConnection,
        var windowStartMs: Long = 0L, var updates: Int = 0, var bytes: Int = 0)
    private val sessions = ConcurrentHashMap<UUID, Session>()
    private val growthRates = ConcurrentHashMap<UUID, GrowthRateState>()
    private fun now() = clock()

    fun register(owner: Any, server: ProxyServer) {
        server.channelRegistrar.register(HELLO, REPLY, RENDER, GROWTH)
        server.eventManager.register(owner, this)
        val command = object : SimpleCommand {
            override fun hasPermission(invocation: SimpleCommand.Invocation) = invocation.source().hasPermission("qplugin.qmodstatus")

            override fun execute(invocation: SimpleCommand.Invocation) {
                val player = invocation.arguments().firstOrNull()?.let { server.getPlayer(it).orElse(null) }
                    ?: (invocation.source() as? Player).takeIf { invocation.arguments().isEmpty() }
                val message = if (player == null) "用法：/qmodproxy <在线玩家>" else {
                    val version = modVersion(player)
                    "${player.username}: " + (version?.let { "QMod $it 已响应" }
                        ?: "当前后端未收到 QMod 响应（可能未安装或链路未通）")
                }
                invocation.source().sendMessage(Component.text(message))
            }

            override fun suggest(invocation: SimpleCommand.Invocation): List<String> =
                if (invocation.arguments().size <= 1) server.allPlayers.map { it.username }
                    .filter { it.startsWith(invocation.arguments().firstOrNull().orEmpty(), ignoreCase = true) } else emptyList()
        }
        server.commandManager.register(server.commandManager.metaBuilder("qmodproxy").plugin(owner).build(), command)
    }

    fun hasQMod(player: Player): Boolean = modVersion(player) != null

    fun modVersion(player: Player): String? = sessions[player.uniqueId]?.takeIf {
        it.player === player && player.currentServer.orElse(null) === it.backend
    }?.version

    @Subscribe
    fun onMessage(event: PluginMessageEvent) {
        if (event.identifier == RENDER) { render(event); return }
        if (event.identifier == GROWTH) { growth(event); return }
        val fromBackend = event.identifier == HELLO
        if (!fromBackend && event.identifier != REPLY) return
        // Default-deny before examining source or bytes; wrong-direction client packets cannot impersonate a backend.
        event.result = PluginMessageEvent.ForwardResult.handled()
        val player: Player
        val backend: ServerConnection
        if (fromBackend) {
            backend = event.source as? ServerConnection ?: return
            player = event.target as? Player ?: return
        } else {
            player = event.source as? Player ?: return
            backend = event.target as? ServerConnection ?: return
        }
        if (!player.isActive || backend.player !== player || player.currentServer.orElse(null) !== backend) return
        val json = QModRelayWire.decode(event.data, fromBackend) ?: return
        val nonce = QModRelayWire.string(json, "nonce")!!
        val op = QModRelayWire.string(json, "op")!!
        if (fromBackend && op == "probe") {
            sessions.compute(player.uniqueId) { _, previous ->
                previous?.takeIf { it.player === player && it.backend === backend && it.nonce == nonce }
                    ?: Session(player, backend, nonce, now())
            }
        } else {
            val session = sessions[player.uniqueId] ?: return
            if (session.player !== player || session.backend !== backend || session.nonce != nonce ||
                now() - session.received !in 0 until 60_000) return
            if (!fromBackend && op == "hello") {
                session.version = QModRelayWire.string(json, "modVersion")
                session.renderVersion = json.get("renderVersion")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    ?.toString()?.toIntOrNull() ?: 0
            }
        }
        // Forward the original bytes once. QAPI authentication remains owned by the backend node token.
        event.result = PluginMessageEvent.ForwardResult.forward()
    }

    private fun render(event: PluginMessageEvent) {
        event.result = PluginMessageEvent.ForwardResult.handled()
        val backend = event.source as? ServerConnection ?: return
        val player = event.target as? Player ?: return
        if (!player.isActive || backend.player !== player || player.currentServer.orElse(null) !== backend) return
        val session = sessions[player.uniqueId] ?: return
        if (session.player !== player || session.backend !== backend || session.renderVersion != 1 || session.version == null) return
        if (event.data.size !in 1..30_000) return
        synchronized(session) {
            val time = now()
            if (time - session.renderWindow >= 1_000) {
                session.renderWindow = time; session.renderUpdates = 0; session.renderBytes = 0
            }
            session.renderUpdates++
            session.renderBytes += event.data.size
            if (session.renderUpdates > 20 || session.renderBytes > 128_000) return
            val root = runCatching { JsonParser.parseString(event.data.decodeToString(throwOnInvalidSequence = true)).asJsonObject }
                .getOrNull() ?: return
            if (root.get("version")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.toString() != "1" ||
                QModRelayWire.string(root, "nonce") != session.nonce || QModRelayWire.string(root, "op") !in setOf("put", "remove", "clear")) return
            val sequence = root.get("sequence")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.toString()?.toLongOrNull() ?: return
            if (sequence !in 1..9_007_199_254_740_991L || sequence <= session.renderSequence) return
            session.renderSequence = sequence
            event.result = PluginMessageEvent.ForwardResult.forward()
        }
    }

    private fun growth(event: PluginMessageEvent) {
        event.result = PluginMessageEvent.ForwardResult.handled()
        val backend = event.source as? ServerConnection ?: return
        val player = event.target as? Player ?: return
        if (!player.isActive || backend.player !== player || player.currentServer.orElse(null) !== backend) return
        if (event.data.size !in 1..GROWTH_MAX_PACKET_BYTES) return
        val root = runCatching { JsonParser.parseString(event.data.decodeToString(throwOnInvalidSequence = true)).asJsonObject }
            .getOrNull() ?: return
        if (root.get("version")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.toString() != "1") return
        if (QModRelayWire.string(root, "op") !in setOf("snapshot", "delta")) return
        val rate = growthRates.compute(player.uniqueId) { _, existing ->
            existing?.takeIf { it.player === player && it.backend === backend } ?: GrowthRateState(player, backend)
        } ?: return
        synchronized(rate) {
            val time = now()
            if (time - rate.windowStartMs >= 1_000L) {
                rate.windowStartMs = time
                rate.updates = 0
                rate.bytes = 0
            }
            rate.updates++
            rate.bytes += event.data.size
            if (rate.updates > GROWTH_MAX_UPDATES_PER_SEC || rate.bytes > GROWTH_MAX_BYTES_PER_SEC) return
            event.result = PluginMessageEvent.ForwardResult.forward()
        }
    }

    @Subscribe
    fun onSwitch(event: ServerPostConnectEvent) {
        sessions.computeIfPresent(event.player.uniqueId) { _, session ->
            session.takeUnless { it.player === event.player && event.player.currentServer.orElse(null) !== it.backend }
        }
        growthRates.computeIfPresent(event.player.uniqueId) { _, state ->
            state.takeUnless { it.player === event.player && event.player.currentServer.orElse(null) !== it.backend }
        }
    }

    @Subscribe
    fun onDisconnect(event: DisconnectEvent) {
        sessions.computeIfPresent(event.player.uniqueId) { _, session -> session.takeUnless { it.player === event.player } }
        growthRates.computeIfPresent(event.player.uniqueId) { _, state -> state.takeUnless { it.player === event.player } }
    }

    fun clear() {
        sessions.clear()
        growthRates.clear()
    }
}

internal object QModRelayWire {
    fun string(json: JsonObject, key: String): String? = json.get(key)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    fun decode(bytes: ByteArray, fromBackend: Boolean): JsonObject? {
        if (bytes.size !in 1..4096) return null
        val json = runCatching { JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject }.getOrNull() ?: return null
        val version = json.get("version")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
        if (version?.toString() != "1" || string(json, "nonce")?.matches(Regex("[A-Za-z0-9_-]{43}")) != true) return null
        val op = string(json, "op")
        if (fromBackend) return when (op) {
            "probe" -> json
            "challenge" -> json.takeIf {
                string(it, "challenge")?.matches(Regex("GC-[A-Za-z0-9_-]{43}")) == true &&
                    string(it, "username")?.matches(Regex("[A-Za-z0-9_]{1,16}")) == true &&
                    string(it, "playerUuid")?.let { value -> runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false) } == true &&
                    it.get("nodeId")?.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isNumber }
                        ?.toString()?.toIntOrNull()?.let { node -> node >= 0 } == true
            }
            "status" -> json.takeIf { string(it, "status") in setOf("detected", "authenticating", "authenticated", "password_required") }
            else -> null
        }
        return when (op) {
            "hello" -> json.takeIf { string(it, "modVersion")?.let { version ->
                version.length in 1..64 && version.none(Char::isISOControl) } == true &&
                it.get("autoLogin")?.let { value -> value.isJsonPrimitive && value.asJsonPrimitive.isBoolean } == true }
            "proof" -> json.takeIf { string(it, "challenge")?.matches(Regex("GC-[A-Za-z0-9_-]{43}")) == true &&
                string(it, "ticket")?.matches(Regex("GP-[A-Za-z0-9_-]{43}")) == true }
            "decline" -> json
            else -> null
        }
    }
}
