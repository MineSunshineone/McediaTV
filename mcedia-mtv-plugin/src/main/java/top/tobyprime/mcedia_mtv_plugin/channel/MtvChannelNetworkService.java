package top.tobyprime.mcedia_mtv_plugin.channel;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;

import top.tobyprime.mcedia_mtv_plugin.bilibili.BilibiliMultiPartService;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiCapabilities;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiControlDispatcher;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiControlRequest;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiControlResult;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiControlError;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiControlState;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiPlaylistPageRequest;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiPlaylistPublisher;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiRateLimiter;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiWatchRegistry;
import top.tobyprime.mcedia_mtv_plugin.channel.worldui.WorldUiWatchRequest;
import top.tobyprime.mcedia_mtv_plugin.manager.MtvPlayerManager;

public final class MtvChannelNetworkService implements PluginMessageListener, Listener {
    private static final Logger LOGGER = LoggerFactory.getLogger(MtvChannelNetworkService.class);
    static final long ERROR_SYNC_COOLDOWN_MS = 10_000L;

    @FunctionalInterface
    interface PacketDispatcher {
        void send(Player player, String channel, byte[] payload, String actionName);
    }

    private final Plugin plugin;
    private final MtvChannelService channelService;
    private final WorldUiPlaylistPublisher playlistPublisher;
    private final WorldUiRateLimiter worldUiRateLimiter;
    private final WorldUiControlDispatcher worldUiControlDispatcher;
    private final WorldUiWatchRegistry worldUiWatchRegistry = new WorldUiWatchRegistry();
    private final Map<UUID, String> watchedChannelsByMtv = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, WorldUiControlState>> lastControlStatesByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Long>> lastErrorSyncAtByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastBiliPartsReportAtByPlayer = new ConcurrentHashMap<>();
    private volatile BilibiliMultiPartService multiPartService;
    private final Function<UUID, Player> playerLookup;
    private final PacketDispatcher packetDispatcher;
    private final LongSupplier clockMs;
    private volatile boolean closed;

    public MtvChannelNetworkService(Plugin plugin, MtvChannelService channelService) {
        this.plugin = plugin;
        this.channelService = channelService;
        var config = plugin.getConfig();
        this.worldUiRateLimiter = new WorldUiRateLimiter(new WorldUiRateLimiter.Limits(
                positiveConfigValue(config.getInt("world-ui.rate-limits.control-per-second", 10), 10),
                positiveConfigValue(config.getInt("world-ui.rate-limits.page-per-second", 4), 4),
                positiveConfigValue(config.getInt("world-ui.rate-limits.watch-per-second", 2), 2)
        ));
        this.playlistPublisher = new WorldUiPlaylistPublisher(plugin, channelService);
        this.worldUiControlDispatcher = new WorldUiControlDispatcher(channelService.getManager(), worldUiRateLimiter);
        this.playerLookup = Bukkit::getPlayer;
        this.packetDispatcher = (player, channel, payload, actionName) ->
                runOnPlayer(player, actionName, () -> player.sendPluginMessage(plugin, channel, payload));
        this.clockMs = System::currentTimeMillis;
        registerChannels();
    }

    /** Package-private constructor for unit tests without a running Bukkit server. */
    MtvChannelNetworkService(MtvChannelService channelService,
                             Function<UUID, Player> playerLookup,
                             PacketDispatcher packetDispatcher,
                             LongSupplier clockMs) {
        this.plugin = null;
        this.channelService = channelService;
        this.worldUiRateLimiter = new WorldUiRateLimiter();
        this.playlistPublisher = null;
        this.worldUiControlDispatcher = null;
        this.playerLookup = playerLookup;
        this.packetDispatcher = packetDispatcher;
        this.clockMs = clockMs;
    }

    public void setMultiPartService(BilibiliMultiPartService multiPartService) {
        this.multiPartService = multiPartService;
    }

    private void registerChannels() {
        var messenger = plugin.getServer().getMessenger();
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_SNAPSHOT);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_SYNC);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_REMOVE);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_HUD_BINDING);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.WORLD_UI_CAPABILITIES);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_PLAYLIST_MANIFEST);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_PLAYLIST_PAGE);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_CONTROL_RESULT);
        messenger.registerOutgoingPluginChannel(plugin, MtvChannelProtocol.WORLD_UI_CONTROL_STATE);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_SUBSCRIBE, this);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_UNSUBSCRIBE, this);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_HEARTBEAT, this);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_PLAYLIST_PAGE_REQUEST, this);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_CONTROL_REQUEST, this);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_WORLD_UI_WATCH, this);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_WORLD_UI_UNWATCH, this);
        messenger.registerIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_BILIBILI_PARTS_REPORT, this);
    }

    public void shutdown() {
        if (closed) {
            return;
        }
        closed = true;
        var messenger = plugin.getServer().getMessenger();
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_SUBSCRIBE, this);
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_UNSUBSCRIBE, this);
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_HEARTBEAT, this);
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_PLAYLIST_PAGE_REQUEST, this);
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_CONTROL_REQUEST, this);
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_WORLD_UI_WATCH, this);
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_WORLD_UI_UNWATCH, this);
        messenger.unregisterIncomingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_BILIBILI_PARTS_REPORT, this);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_SNAPSHOT);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_SYNC);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_REMOVE);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_HUD_BINDING);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.WORLD_UI_CAPABILITIES);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_PLAYLIST_MANIFEST);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_PLAYLIST_PAGE);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.CHANNEL_CONTROL_RESULT);
        messenger.unregisterOutgoingPluginChannel(plugin, MtvChannelProtocol.WORLD_UI_CONTROL_STATE);
        worldUiRateLimiter.clear();
        worldUiWatchRegistry.clear();
        watchedChannelsByMtv.clear();
        lastControlStatesByPlayer.clear();
        lastErrorSyncAtByPlayer.clear();
        lastBiliPartsReportAtByPlayer.clear();
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (closed) {
            return;
        }
        runOnPlayer(player, "receive " + channel, () -> {
            if (MtvChannelProtocol.CHANNEL_SUBSCRIBE.equals(channel)) {
                handleSubscribe(player, message);
                return;
            }
            if (MtvChannelProtocol.CHANNEL_UNSUBSCRIBE.equals(channel)) {
                handleUnsubscribe(player, message);
                return;
            }
            if (MtvChannelProtocol.CHANNEL_HEARTBEAT.equals(channel)) {
                handleHeartbeat(player, message);
                return;
            }
            if (MtvChannelProtocol.CHANNEL_PLAYLIST_PAGE_REQUEST.equals(channel)) {
                handlePlaylistPageRequest(player, message);
                return;
            }
            if (MtvChannelProtocol.CHANNEL_CONTROL_REQUEST.equals(channel)) {
                handleControlRequest(player, message);
                return;
            }
            if (MtvChannelProtocol.CHANNEL_WORLD_UI_WATCH.equals(channel)) {
                handleWorldUiWatch(player, message, true);
                return;
            }
            if (MtvChannelProtocol.CHANNEL_WORLD_UI_UNWATCH.equals(channel)) {
                handleWorldUiWatch(player, message, false);
                return;
            }
            if (MtvChannelProtocol.CHANNEL_BILIBILI_PARTS_REPORT.equals(channel)) {
                handleBilibiliPartsReport(player, message);
            }
        });
    }

    private void handleBilibiliPartsReport(Player player, byte[] message) {
        var service = this.multiPartService;
        if (service == null || player == null) {
            return;
        }
        long nowMs = clockMs.getAsLong();
        Long lastAt = lastBiliPartsReportAtByPlayer.get(player.getUniqueId());
        if (lastAt != null && nowMs - lastAt < 500L) {
            return;
        }
        lastBiliPartsReportAtByPlayer.put(player.getUniqueId(), nowMs);
        try {
            var report = MtvChannelProtocol.decodeBilibiliPartsReport(message);
            if (!channelService.isBvidReferencedByAnyChannel(report.bvid())) {
                LOGGER.debug("Ignored Bilibili parts report for unreferenced bvid={} from player={}", report.bvid(), player.getName());
                return;
            }
            service.acceptClientReportedParts(report);
        } catch (Exception e) {
            LOGGER.debug("Rejected invalid Bilibili parts report from player={}: {}", player.getName(), e.getMessage());
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        lastBiliPartsReportAtByPlayer.remove(event.getPlayer().getUniqueId());
        unregisterClient(event.getPlayer());
    }

    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        worldUiWatchRegistry.unwatch(player.getUniqueId());
        removeEmptyWatchedChannels();
        lastControlStatesByPlayer.remove(player.getUniqueId());
        LOGGER.debug("Cleared MTV world UI watch after world change: player={}", player.getName());
    }

    public void publishSnapshot(String channelId) {
        if (closed) {
            return;
        }
        var state = channelService.getChannelState(channelId);
        if (state == null) {
            return;
        }
        long nowMs = clockMs.getAsLong();
        publishSnapshot(state, summarizeAudience(state, nowMs));
    }

    public void publishPeriodicUpdates() {
        if (closed) {
            return;
        }
        long nowMs = clockMs.getAsLong();
        for (String channelId : channelService.getAudienceSessionManager().getActiveChannelIds(nowMs)) {
            var state = channelService.getChannelState(channelId);
            if (state == null) {
                continue;
            }
            boolean activelyPlaying;
            synchronized (state) {
                var playState = state.getPlayState();
                activelyPlaying = playState.hasMedia()
                        && playState.getState() == ChannelPlaybackStatus.PLAYING;
            }
            if (!activelyPlaying) {
                continue;
            }
            publishSnapshot(state, summarizeAudience(state, nowMs));
        }
    }

    public void publishSnapshotTo(Player player, String channelId) {
        if (closed || player == null || channelId == null || channelId.isBlank()) {
            return;
        }
        var state = channelService.ensureChannelState(channelId);
        if (state == null) {
            LOGGER.debug("Skip MTV channel snapshot publish: missing channel state for channel={}, player={}", channelId, player.getName());
            return;
        }
        long nowMs = clockMs.getAsLong();
        var snapshot = toSnapshot(state, summarizeAudience(state, nowMs), nowMs);
        byte[] encoded = MtvChannelProtocol.encodeSnapshot(snapshot);
        sendEncoded(player, MtvChannelProtocol.CHANNEL_SYNC, encoded, "send sync");
        LOGGER.debug("Published MTV channel sync to player: player={}, channel={}, revision={}, mediaUrl={}, paused={}, completed={}, audienceSuspended={}",
                player.getName(), snapshot.channelId(), snapshot.revision(), snapshot.mediaUrl(), snapshot.paused(), snapshot.completed(), snapshot.audienceSuspended());
    }

    public void invalidateChannel(String channelId) {
        if (closed || channelId == null || channelId.isBlank()) {
            return;
        }
        int recipients = broadcastRemove(channelId);
        LOGGER.debug("Invalidated MTV channel: channel={}, recipients={}", channelId, recipients);
        for (var entry : watchedChannelsByMtv.entrySet()) {
            if (channelId.equals(entry.getValue())) clearMtvWatch(entry.getKey());
        }
        for (var cooldowns : lastErrorSyncAtByPlayer.values()) {
            cooldowns.remove(channelId);
        }
        channelService.getAudienceSessionManager().invalidateChannel(channelId);
    }

    private void handleSubscribe(Player player, byte[] message) {
        MtvChannelSubscriptionRequest request;
        try {
            request = MtvChannelProtocol.decodeSubscription(message);
        } catch (Exception e) {
            LOGGER.warn("Failed to decode MTV subscribe from {}", player.getName(), e);
            return;
        }
        try {
            channelService.getAudienceSessionManager().subscribe(player.getUniqueId(), request.channelId(), System.currentTimeMillis());
            sendCapabilities(player);
            publishSnapshotTo(player, request.channelId());
            playlistPublisher.publishManifest(request.channelId());
        } catch (Exception e) {
            LOGGER.warn("Failed to handle MTV subscribe: player={}, channel={}", player.getName(), request.channelId(), e);
        }
    }

    public void publishPlaylistManifest(String channelId) {
        playlistPublisher.publishManifest(channelId);
    }

    private void handlePlaylistPageRequest(Player player, byte[] message) {
        WorldUiPlaylistPageRequest request;
        try {
            request = MtvChannelProtocol.decodePlaylistPageRequest(message);
        } catch (Exception e) {
            LOGGER.warn("Failed to decode MTV playlist page request from {}", player.getName(), e);
            return;
        }
        if (!worldUiRateLimiter.tryAcquire(player.getUniqueId(), WorldUiRateLimiter.RequestType.PAGE)) {
            return;
        }
        if (!channelService.getAudienceSessionManager().isSubscribed(player.getUniqueId(), request.channelId())) {
            return;
        }
        var state = channelService.ensureChannelState(request.channelId());
        if (state == null || state.getRevision() != request.knownRevision()) {
            playlistPublisher.publishManifest(request.channelId());
            return;
        }
        try {
            playlistPublisher.publishPage(player, request.channelId(), request.offset());
        } catch (Exception e) {
            LOGGER.warn("Failed to send MTV playlist page: player={}, channel={}, offset={}", player.getName(), request.channelId(), request.offset(), e);
        }
    }

    private void handleControlRequest(Player player, byte[] message) {
        WorldUiControlRequest request;
        try {
            request = MtvChannelProtocol.decodeControlRequest(message);
        } catch (Exception e) {
            LOGGER.warn("Failed to decode MTV world UI control request from {}", player.getName(), e);
            return;
        }
        worldUiControlDispatcher.dispatch(player, request, result -> {
            sendControlResult(player, result);
            if (!result.accepted() && result.error() == WorldUiControlError.STALE_REVISION) {
                publishPlaylistManifest(request.channelId());
            }
            if (result.accepted()) {
                publishControlState(request.targetMtvUuid(), request.screenId());
                // Always force-sync state back to the requester for screen/volume controls
                // so rapid or multi-screen toggles (like danmaku/brightness) never desync.
                if (!worldUiWatchRegistry.watchers(request.targetMtvUuid()).contains(player.getUniqueId())
                        || !request.operation().changesChannelRevision()) {
                    sendControlStateTo(player, request.targetMtvUuid(), request.screenId());
                }
            }
        });
    }

    private void handleWorldUiWatch(Player player, byte[] message, boolean watch) {
        WorldUiWatchRequest request;
        try {
            request = MtvChannelProtocol.decodeWatchRequest(message);
        } catch (Exception e) {
            LOGGER.warn("Failed to decode MTV world UI watch request from {}", player.getName(), e);
            return;
        }
        if (!watch) {
            worldUiWatchRegistry.unwatch(player.getUniqueId());
            removeEmptyWatchedChannels();
            lastControlStatesByPlayer.remove(player.getUniqueId());
            return;
        }
        if (!worldUiRateLimiter.tryAcquire(player.getUniqueId(), WorldUiRateLimiter.RequestType.WATCH)) {
            return;
        }
        // Capture player's world on the player's own region thread before hopping to the MTV entity's region.
        String playerWorldName = player.getWorld() != null ? player.getWorld().getName() : null;
        channelService.getManager().withManagedPlayer(request.targetMtvUuid(), target -> {
            if (!target.isPowered()) {
                return Boolean.FALSE;
            }
            var binding = channelService.resolveBinding(target);
            if (playerWorldName == null || !playerWorldName.equals(target.getWorld())
                    || !WorldUiControlDispatcher.canWatchTarget(player, target, binding)) {
                return Boolean.FALSE;
            }
            worldUiWatchRegistry.watch(player.getUniqueId(), request.targetMtvUuid());
            removeEmptyWatchedChannels();
            watchedChannelsByMtv.put(request.targetMtvUuid(), binding.channelId());
            sendAllScreenControlStates(player, target, true);
            return Boolean.TRUE;
        }, ignored -> { });
    }

    /** Publishes only to players currently watching this MTV; callers invoke this after an actual state change. */
    public void publishControlState(UUID mtvUuid) {
        publishControlState(mtvUuid, null);
    }

    public void publishControlState(UUID mtvUuid, String screenId) {
        if (closed || mtvUuid == null) return;
        var watcherIds = worldUiWatchRegistry.watchers(mtvUuid);
        if (watcherIds.isEmpty()) return;
        channelService.getManager().withManagedPlayer(mtvUuid, target -> {
            if (!target.isPowered()) {
                return Boolean.TRUE;
            }
            var binding = channelService.resolveBinding(target);
            var channel = channelService.ensureChannelState(binding.channelId());
            if (channel == null) {
                return Boolean.TRUE;
            }
            long revision;
            synchronized (channel) {
                revision = channel.getRevision();
            }
            if (screenId != null) {
                var screen = target.findScreen(screenId);
                if (screen == null) screen = target.getScreen();
                for (UUID playerId : watcherIds) {
                    Player player = Bukkit.getPlayer(playerId);
                    if (player == null) continue;
                    sendControlState(player, target, binding, channel, screen, revision, false);
                }
            } else {
                var screens = target.getScreens().isEmpty() ? java.util.List.of(target.getScreen()) : target.getScreens();
                for (UUID playerId : watcherIds) {
                    Player player = Bukkit.getPlayer(playerId);
                    if (player == null) continue;
                    for (var screen : screens) {
                        sendControlState(player, target, binding, channel, screen, revision, false);
                    }
                }
            }
            return Boolean.TRUE;
        }, found -> {
            if (!Boolean.TRUE.equals(found)) {
                clearMtvWatch(mtvUuid);
            }
        });
    }

    /**
     * Always sends the current control state to one player (the requester of an
     * accepted control), bypassing the watch registry and dedup. The watch
     * registry can drop a player on a transient entity read failure; without
     * this the local UI would never observe its own accepted changes.
     */
    private void sendControlStateTo(Player player, UUID mtvUuid, String screenId) {
        if (closed || player == null || mtvUuid == null) return;
        channelService.getManager().withManagedPlayer(mtvUuid, target -> {
            if (!target.isPowered()) {
                return Boolean.FALSE;
            }
            sendControlState(player, target, true, screenId);
            return Boolean.TRUE;
        }, ignored -> { });
    }

    /** Clears world UI watchers and cached state when an MTV entity is deleted. */
    public void onMtvRemoved(UUID mtvUuid) {
        clearMtvWatch(mtvUuid);
    }

    private void sendAllScreenControlStates(Player player, top.tobyprime.mcedia_mtv_plugin.model.ManagedMtvPlayer target, boolean force) {
        if (player == null || target == null) return;
        var binding = channelService.resolveBinding(target);
        var channel = channelService.ensureChannelState(binding.channelId());
        if (channel == null) return;
        long revision;
        synchronized (channel) {
            revision = channel.getRevision();
        }
        var screens = target.getScreens().isEmpty() ? java.util.List.of(target.getScreen()) : target.getScreens();
        for (var screen : screens) {
            sendControlState(player, target, binding, channel, screen, revision, force);
        }
    }

    private void sendControlState(Player player, top.tobyprime.mcedia_mtv_plugin.model.ManagedMtvPlayer target, boolean force, String screenId) {
        if (player == null || target == null) return;
        var binding = channelService.resolveBinding(target);
        var channel = channelService.ensureChannelState(binding.channelId());
        if (channel == null) return;
        var screen = screenId == null ? null : target.findScreen(screenId);
        if (screen == null) screen = target.getScreen();
        long revision;
        synchronized (channel) {
            revision = channel.getRevision();
        }
        sendControlState(player, target, binding, channel, screen, revision, force);
    }

    private void sendControlState(Player player,
                                  top.tobyprime.mcedia_mtv_plugin.model.ManagedMtvPlayer target,
                                  MtvChannelBinding binding,
                                  ChannelRuntimeState channel,
                                  top.tobyprime.mcedia_mtv_plugin.model.ScreenPeripheralConfigModel screen,
                                  long revision,
                                  boolean force) {
        var state = new WorldUiControlState(target.getUuid(), binding.channelId(), target.getMasterVolume(),
                MtvPlayerManager.canControlPlayer(player, target) && channelService.canControlChannelPlayback(player, channel),
                revision, screen.getId(), screen.getMinBrightness(), screen.isDanmakuVisible());
        // State is per-screen (brightness/danmaku), so the dedup key must be too;
        // otherwise two equal states for different screens of the same entity collide.
        String stateKey = target.getUuid() + ":" + screen.getId();
        var playerStates = lastControlStatesByPlayer.computeIfAbsent(player.getUniqueId(), ignored -> new ConcurrentHashMap<>());
        WorldUiControlState previous = playerStates.put(stateKey, state);
        if (!force && state.equals(previous)) return;
        byte[] payload = MtvChannelProtocol.encodeWorldUiControlState(state);
        sendEncoded(player, MtvChannelProtocol.WORLD_UI_CONTROL_STATE, payload, "send world UI control state");
    }

    private void handleUnsubscribe(Player player, byte[] message) {
        MtvChannelSubscriptionRequest request;
        try {
            request = MtvChannelProtocol.decodeSubscription(message);
        } catch (Exception e) {
            LOGGER.warn("Failed to decode MTV unsubscribe from {}", player.getName(), e);
            return;
        }
        try {
            channelService.getAudienceSessionManager().unsubscribe(player.getUniqueId(), request.channelId());
            var cooldowns = lastErrorSyncAtByPlayer.get(player.getUniqueId());
            if (cooldowns != null) {
                cooldowns.remove(request.channelId());
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to handle MTV unsubscribe: player={}, channel={}", player.getName(), request.channelId(), e);
        }
    }

    void handleHeartbeat(Player player, byte[] message) {
        MtvAudienceHeartbeat heartbeat;
        try {
            heartbeat = MtvChannelProtocol.decodeHeartbeat(message);
        } catch (Exception e) {
            LOGGER.warn("Failed to decode MTV heartbeat from {}", player.getName(), e);
            return;
        }
        try {
            var audienceSessionManager = channelService.getAudienceSessionManager();
            if (!audienceSessionManager.isSubscribed(player.getUniqueId(), heartbeat.channelId())) {
                LOGGER.debug("Ignoring MTV heartbeat for unsubscribed channel: player={}, channel={}", player.getName(), heartbeat.channelId());
                return;
            }
            long nowMs = clockMs.getAsLong();
            var touch = audienceSessionManager.touch(
                    player.getUniqueId(),
                    heartbeat.channelId(),
                    heartbeat.revision(),
                    heartbeat.loaded(),
                    heartbeat.completed(),
                    heartbeat.error(),
                    heartbeat.suspended(),
                    Math.max(0L, heartbeat.durationUs() / 1000L),
                    nowMs
            );
            if (!touch.stateChanged()) {
                return;
            }
            var state = channelService.getChannelState(heartbeat.channelId());
            if (state == null) {
                return;
            }
            long currentRevision;
            synchronized (state) {
                currentRevision = state.getRevision();
            }
            var audience = channelService.getAudienceSessionManager().summarize(state.getChannelId(), currentRevision, nowMs);
            maybeStartLoadedChannel(state, currentRevision, nowMs, audience);
            if (touch.durationChanged()) {
                publishSnapshot(state, audience);
            }
            if (heartbeat.error()) {
                maybePublishErrorSyncTo(player, state, audience, nowMs);
            }
            if (heartbeat.completed()) {
                maybePauseCompletedChannel(state, currentRevision, nowMs, audience);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to handle MTV heartbeat: player={}, channel={}, revision={}", player.getName(), heartbeat.channelId(), heartbeat.revision(), e);
        }
    }

    private AudienceSessionManager.AudienceSummary summarizeAudience(ChannelRuntimeState state, long nowMs) {
        long revision;
        synchronized (state) {
            revision = state.getRevision();
        }
        return channelService.getAudienceSessionManager().summarize(state.getChannelId(), revision, nowMs);
    }

    private ChannelSnapshot toSnapshot(ChannelRuntimeState state, AudienceSessionManager.AudienceSummary audience, long nowMs) {
        long audienceDurationUs = Math.max(0L, audience.resolvedDurationMs() * 1000L);
        synchronized (state) {
            // After a seek the channel revision bumps but audience sessions still carry the old
            // revision, so the majority resolution briefly reads 0. Keep the last known media
            // duration cached on the channel state instead of showing "--:--" in the client.
            long cachedDurationUs = Math.max(0L, state.getDurationMs()) * 1000L;
            long durationUs = audienceDurationUs > 0L ? audienceDurationUs : cachedDurationUs;
            if (audienceDurationUs > 0L) {
                state.setDurationMs(audienceDurationUs / 1000L);
            }
            return state.toSnapshot(nowMs, durationUs, audience.completed(), audience.majoritySuspended());
        }
    }

    private void maybeStartLoadedChannel(ChannelRuntimeState state, long expectedRevision, long nowMs, AudienceSessionManager.AudienceSummary audience) {
        if (!audience.majorityLoaded()) {
            return;
        }
        if (channelService.tryStartLoadedChannel(state.getChannelId(), expectedRevision, nowMs)) {
            LOGGER.debug("Started MTV channel after majority loaded current revision: channel={}, revision={}", state.getChannelId(), state.getRevision());
        }
    }

    private void maybePauseCompletedChannel(ChannelRuntimeState state, long expectedRevision, long nowMs, AudienceSessionManager.AudienceSummary audience) {
        if (!audience.completed()) {
            return;
        }
        long resolvedDurationMs = Math.max(0L, audience.resolvedDurationMs());
        if (channelService.tryAdvanceOrPauseCompletedChannel(state.getChannelId(), expectedRevision, resolvedDurationMs, nowMs)) {
            LOGGER.debug("Advanced or paused completed MTV channel after majority ended: channel={}, revision={}, resolvedDurationMs={}, playlistCursor={}, paused={}",
                    state.getChannelId(), state.getRevision(), resolvedDurationMs, state.getPlaylistCursor(), state.isPaused());
        }
    }

    private void publishSnapshot(ChannelRuntimeState state, AudienceSessionManager.AudienceSummary audience) {
        publish(state, audience, MtvChannelProtocol.CHANNEL_SNAPSHOT, "send snapshot");
    }

    /**
     * Sends a targeted CHANNEL_SYNC only to the erroring player, rate-limited by cooldown,
     * so one failing client never forces a resync on healthy viewers or enters a retry storm.
     */
    private void maybePublishErrorSyncTo(Player player, ChannelRuntimeState state, AudienceSessionManager.AudienceSummary audience, long nowMs) {
        if (closed || player == null || state == null) {
            return;
        }
        String channelId = state.getChannelId();
        var playerCooldowns = lastErrorSyncAtByPlayer.computeIfAbsent(player.getUniqueId(), ignored -> new ConcurrentHashMap<>());
        AtomicBoolean shouldSend = new AtomicBoolean(false);
        playerCooldowns.compute(channelId, (ignored, previous) -> {
            if (previous != null && nowMs - previous < ERROR_SYNC_COOLDOWN_MS) {
                return previous;
            }
            shouldSend.set(true);
            return nowMs;
        });
        if (!shouldSend.get()) {
            return;
        }
        var snapshot = toSnapshot(state, audience, nowMs);
        byte[] payload = MtvChannelProtocol.encodeSnapshot(snapshot);
        sendEncoded(player, MtvChannelProtocol.CHANNEL_SYNC, payload, "send error sync");
    }

    private void publish(ChannelRuntimeState state, AudienceSessionManager.AudienceSummary audience, String protocolChannel, String actionName) {
        long nowMs = clockMs.getAsLong();
        var subscribers = channelService.getAudienceSessionManager().getSubscriberIds(state.getChannelId());
        if (subscribers.isEmpty()) {
            return;
        }
        var snapshot = toSnapshot(state, audience, nowMs);
        byte[] payload = MtvChannelProtocol.encodeSnapshot(snapshot);
        for (UUID playerId : subscribers) {
            Player player = playerLookup.apply(playerId);
            if (player == null) {
                continue;
            }
            sendEncoded(player, protocolChannel, payload, actionName);
        }
    }

    private int broadcastRemove(String channelId) {
        var subscribers = channelService.getAudienceSessionManager().getSubscriberIds(channelId);
        if (subscribers.isEmpty()) {
            return 0;
        }
        byte[] payload = MtvChannelProtocol.encodeRemove(channelId);
        int recipients = 0;
        for (UUID playerId : subscribers) {
            Player player = playerLookup.apply(playerId);
            if (player == null) {
                continue;
            }
            sendEncoded(player, MtvChannelProtocol.CHANNEL_REMOVE, payload, "send remove");
            recipients++;
        }
        return recipients;
    }

    private void sendEncoded(Player player, String channel, byte[] payload, String actionName) {
        packetDispatcher.send(player, channel, payload, actionName);
    }

    private void sendControlResult(Player player, WorldUiControlResult result) {
        byte[] payload = MtvChannelProtocol.encodeControlResult(result);
        sendEncoded(player, MtvChannelProtocol.CHANNEL_CONTROL_RESULT, payload, "send world UI control result");
    }

    private void sendCapabilities(Player player) {
        var capabilities = new WorldUiCapabilities(MtvChannelProtocol.WORLD_UI_PROTOCOL_VERSION, MtvChannelProtocol.MAX_PLAYLIST_PAGE_ITEMS, 0L);
        byte[] payload = MtvChannelProtocol.encodeCapabilities(capabilities);
        sendEncoded(player, MtvChannelProtocol.WORLD_UI_CAPABILITIES, payload, "send world UI capabilities");
    }

    private void runOnPlayer(Player player, String actionName, Runnable action) {
        if (closed || player == null || action == null || !plugin.isEnabled()) {
            return;
        }
        player.getScheduler().run(plugin, task -> {
            if (closed || !plugin.isEnabled()) {
                return;
            }
            try {
                action.run();
            } catch (Exception e) {
                LOGGER.warn("Failed to {} for player={}", actionName, player.getName(), e);
            }
        }, null);
    }

    private void unregisterClient(Player player) {
        channelService.getAudienceSessionManager().unregisterClient(player.getUniqueId());
        worldUiRateLimiter.clear(player.getUniqueId());
        worldUiWatchRegistry.unwatch(player.getUniqueId());
        removeEmptyWatchedChannels();
        lastControlStatesByPlayer.remove(player.getUniqueId());
        lastErrorSyncAtByPlayer.remove(player.getUniqueId());
        LOGGER.debug("Unregistered MTV client: player={}", player.getName());
    }

    private void clearMtvWatch(UUID mtvUuid) {
        if (mtvUuid == null) return;
        worldUiWatchRegistry.unwatchMtv(mtvUuid);
        watchedChannelsByMtv.remove(mtvUuid);
        String prefix = mtvUuid + ":";
        for (var playerStates : lastControlStatesByPlayer.values()) {
            playerStates.keySet().removeIf(key -> key.startsWith(prefix));
        }
    }

    private void removeEmptyWatchedChannels() {
        watchedChannelsByMtv.entrySet().removeIf(entry -> worldUiWatchRegistry.watchers(entry.getKey()).isEmpty());
    }

    private static int positiveConfigValue(int configured, int defaultValue) {
        return configured > 0 ? configured : defaultValue;
    }
}
