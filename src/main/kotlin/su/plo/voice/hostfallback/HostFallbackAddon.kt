package su.plo.voice.hostfallback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import su.plo.slib.api.entity.player.McPlayer
import su.plo.slib.api.event.player.McPlayerQuitEvent
import su.plo.slib.api.logging.McLoggerFactory
import su.plo.slib.api.permission.PermissionDefault
import su.plo.voice.api.addon.AddonInitializer
import su.plo.voice.api.addon.AddonLoaderScope
import su.plo.voice.api.addon.annotation.Addon
import su.plo.voice.api.addon.injectPlasmoVoice
import su.plo.voice.api.event.EventSubscribe
import su.plo.voice.api.proxy.PlasmoVoiceProxy
import su.plo.voice.api.proxy.event.config.VoiceProxyConfigReloadedEvent
import su.plo.voice.api.proxy.event.connection.TcpPacketSendEvent
import su.plo.voice.api.server.event.connection.UdpClientConnectedEvent
import su.plo.voice.api.server.player.VoicePlayer
import su.plo.voice.hostfallback.store.JsonPlayerHostStore
import su.plo.voice.hostfallback.store.PlayerHostStore
import su.plo.voice.proto.packets.tcp.clientbound.ConnectionPacket
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

@Addon(
    id = "pv-addon-host-fallback",
    scope = AddonLoaderScope.PROXY,
    version = BuildConstants.VERSION,
    authors = ["Apehum"],
)
class HostFallbackAddon : AddonInitializer {
    private val connectionJobs: MutableMap<UUID, Job> = ConcurrentHashMap()
    private val currentHosts: MutableMap<UUID, String> = ConcurrentHashMap()
    private val mainHosts: MutableMap<UUID, String> = ConcurrentHashMap()
    private val triedHosts: MutableMap<UUID, Set<String>> = ConcurrentHashMap()

    private val voiceProxy: PlasmoVoiceProxy by injectPlasmoVoice()
    private val minecraftProxy by lazy { voiceProxy.minecraftServer }

    private val logger = McLoggerFactory.createLogger("pv-addon-host-fallback")

    private lateinit var config: AddonConfig
    private lateinit var playerHostStore: PlayerHostStore

    init {
        McPlayerQuitEvent.registerListener(::onPlayerQuit)
    }

    override fun onAddonInitialize() {
        playerHostStore =
            JsonPlayerHostStore(
                File(getAddonFolder(), "player-hosts.json"),
            )

        reloadConfig()
        loadPlayerHosts()

        minecraftProxy.permissionManager.register(
            "pv.addon.hostfallback.connect",
            PermissionDefault.OP,
        )
    }

    override fun onAddonShutdown() {
        connectionJobs.values.forEach { it.cancel() }
        connectionJobs.clear()
        mainHosts.clear()
        triedHosts.clear()

        playerHostStore.save(currentHosts)
    }

    @EventSubscribe
    fun onConfigReload(event: VoiceProxyConfigReloadedEvent) {
        reloadConfig()
    }

    @EventSubscribe
    fun onClientConnected(event: UdpClientConnectedEvent) {
        val player = event.connection.player.instance
        val uuid = player.uuid
        currentHosts[uuid]?.let { host ->
            logger.info("${player.name} connected to fallback $host")
        }

        clearAttemptState(uuid)
    }

    @EventSubscribe
    fun onConnectionPacket(event: TcpPacketSendEvent) {
        val (voicePlayer, packet) = event
        if (packet !is ConnectionPacket) return

        val player = voicePlayer.instance
        if (!player.hasPermission("pv.addon.hostfallback.connect")) return

        val uuid = player.uuid
        val packetHost = "${packet.ip}:${packet.port}"
        val tried = triedHosts[uuid].orEmpty()

        if (packetHost !in config.fallbackHosts) {
            mainHosts[uuid] = packetHost

            val savedHost = currentHosts[uuid]
            if (savedHost != null && savedHost in config.fallbackHosts && savedHost !in tried) {
                event.isCancelled = true
                connectionJobs.remove(uuid)?.cancel()
                triedHosts[uuid] = tried + savedHost
                logger.info("Trying to connect ${player.name} to $savedHost")
                voicePlayer.sendConnectionPacket(packet.secret, savedHost)
                return
            }

            triedHosts[uuid] = tried + packetHost
        } else {
            triedHosts[uuid] = tried + packetHost
        }

        connectionJobs.remove(uuid)?.cancel()
        connectionJobs[uuid] =
            CoroutineScope(Dispatchers.Default).launch {
                delay(config.connectionWindowSeconds.seconds)
                if (!player.isOnline || voicePlayer.hasVoiceChat()) {
                    clearAttemptState(uuid)
                    return@launch
                }

                val currentTried = triedHosts[uuid].orEmpty()
                val nextFallback = config.fallbackHosts.firstOrNull { it !in currentTried }
                if (nextFallback != null) {
                    logger.info("Trying to connect ${player.name} to $nextFallback")

                    currentHosts[uuid] = nextFallback
                    triedHosts[uuid] = currentTried + nextFallback

                    voicePlayer.sendConnectionPacket(packet.secret, nextFallback)
                    return@launch
                }

                val mainHost = mainHosts[uuid]
                if (mainHost != null && mainHost !in currentTried) {
                    logger.info("Fallback hosts failed for ${player.name}, trying main host $mainHost")

                    currentHosts.remove(uuid)
                    triedHosts[uuid] = currentTried + mainHost

                    voicePlayer.sendConnectionPacket(packet.secret, mainHost)
                    return@launch
                }

                logger.warn("Failed to connect player ${player.name} to any host")
                currentHosts.remove(uuid)
                clearAttemptState(uuid)
            }
    }

    private fun onPlayerQuit(player: McPlayer) {
        clearAttemptState(player.uuid)
    }

    private fun clearAttemptState(uuid: UUID) {
        connectionJobs.remove(uuid)?.cancel()
        triedHosts.remove(uuid)
        mainHosts.remove(uuid)
    }

    private fun reloadConfig() {
        this.config = AddonConfig.loadConfig(getAddonFolder())

        currentHosts.entries.removeIf { (_, host) -> host !in config.fallbackHosts }
    }

    private fun loadPlayerHosts() {
        try {
            currentHosts.putAll(
                playerHostStore
                    .load()
                    .filter { (_, host) -> host in config.fallbackHosts },
            )
        } catch (e: Throwable) {
            logger.error("Failed to load players host store", e)
        }
    }

    private fun VoicePlayer.sendConnectionPacket(
        secret: UUID,
        host: String,
    ) {
        val ip = host.substringBefore(":")
        val port = host.substringAfter(":").toInt()

        sendPacket(
            ConnectionPacket(secret, ip, port),
        )
    }

    private fun getAddonFolder(): File = File(minecraftProxy.configsFolder, "pv-addon-host-fallback")
}
