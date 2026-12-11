package top.tobyprime.mcedia_mtv.client.channel;

import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.player.MediaPlay;
import top.tobyprime.mcedia.api.resolver.MediaResolvers;
import top.tobyprime.mcedia.player.config.Configs;
import top.tobyprime.mcedia.player.core.SingleMediaPlayer;
import top.tobyprime.mcedia_core.client.player.MediaPlayerHostManager;
import top.tobyprime.mcedia_core.client.player.PlayerHost;

import java.lang.reflect.Method;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;

public final class ClientChannelSession {
    private static final Logger LOGGER = LoggerFactory.getLogger(ClientChannelSession.class);
    private static final long HEARTBEAT_INTERVAL_MS = 5_000L;
    private static final long DECODER_TIMEOUT_US = 10_000_000L;
    private static final @Nullable Method IS_DECODER_SUSPENDED_METHOD = resolveIsDecoderSuspendedMethod();

    private final String channelId;
    private final PlayerHost host;
    private final AtomicLong loadGeneration = new AtomicLong();
    private final AtomicLong seekGeneration = new AtomicLong();
    private final ClientChannelSyncController syncController = new ClientChannelSyncController();
    private volatile ClientChannelPlaybackSnapshot snapshot = ClientChannelPlaybackSnapshot.EMPTY;
    private @Nullable String playingUrl;
    private double lastAppliedSpeed = Double.NaN;
    private int attachments;
    private boolean hasSentHeartbeat;
    private long lastHeartbeatAtMs;
    private boolean lastReportedLoaded;
    private boolean lastReportedCompleted;
    private boolean lastReportedSuspended;
    private volatile boolean heartbeatImmediateRequested;
    private volatile boolean loadingMedia;
    private volatile boolean seekInFlight;
    private volatile boolean errorMedia;
    private volatile boolean forceResyncRequested;
    private boolean lastDecoderSuspended;
    private boolean wasBuffering;
    private long bufferingStartedAtMs;
    private volatile long failedResolverStateRevision = -1L;

    public ClientChannelSession(String channelId) {
        this.channelId = channelId;
        var handle = MediaPlayerHostManager.get().createHostAndGetId(createDecoderConfiguration());
        this.host = handle.host();
        LOGGER.info("Created MTV channel session: channel={}, hostId={}", channelId, handle.hostId());
    }

    static DecoderConfiguration createDecoderConfiguration() {
        long cacheDurationUs = Configs.clampFirstPrebufferMs(Configs.FIRST_PREBUFFER_MS) * 1_000L;
        // Leave httpPrefetchBytes unset (not explicitly overridden) so MediaPlayImpl dynamically
        // applies Configs.HTTP_PREFETCH_MB from /mcedia config buffer on every media open.
        return new DecoderConfiguration.Builder()
                .timeout(DECODER_TIMEOUT_US)
                .cacheDuration(cacheDurationUs)
                .build();
    }

    public String getChannelId() {
        return channelId;
    }

    public ClientChannelPlaybackSnapshot getSnapshot() {
        return snapshot;
    }

    public PlayerHost getHost() {
        return host;
    }

    public void attach() {
        attachments++;
        LOGGER.debug("Attached MTV channel consumer: channel={}, attachments={}", channelId, attachments);
    }

    public void detach() {
        attachments = Math.max(0, attachments - 1);
        LOGGER.debug("Detached MTV channel consumer: channel={}, attachments={}", channelId, attachments);
    }

    public boolean isUnused() {
        return attachments == 0;
    }

    public void updateSnapshot(ClientChannelPlaybackSnapshot snapshot, boolean forceResync) {
        if (snapshot == null) {
            return;
        }
        var current = this.snapshot;
        boolean revisionChanged = current.revision() != snapshot.revision();
        if (revisionChanged
                || !current.mediaUrl().equals(snapshot.mediaUrl())
                || current.paused() != snapshot.paused()
                || current.audienceSuspended() != snapshot.audienceSuspended()
                || Double.compare(current.speed(), snapshot.speed()) != 0) {
            forceResyncRequested = true;
        }
        if (revisionChanged && snapshot.hasMedia()) {
            heartbeatImmediateRequested = true;
        }
        if (forceResync) {
            forceResyncRequested = true;
        }
        this.snapshot = snapshot;
    }

    public void tick() {
        if (attachments == 0) {
            stopMediaIfIdle();
            return;
        }
        long now = currentMonotonicMs();
        var currentSnapshot = this.snapshot;
        if (!currentSnapshot.hasMedia()) {
            stopMediaIfIdle();
            if (!hasSentHeartbeat || heartbeatImmediateRequested || now - lastHeartbeatAtMs >= HEARTBEAT_INTERVAL_MS) {
                heartbeatImmediateRequested = false;
                sendHeartbeat(currentSnapshot, now);
            }
            return;
        }
        applySnapshot(currentSnapshot, now);
        if (shouldSendHeartbeat(now)) {
            heartbeatImmediateRequested = false;
            sendHeartbeat(currentSnapshot, now);
        }
    }

    public void suspend() {
        loadGeneration.incrementAndGet();
        seekGeneration.incrementAndGet();
        syncController.reset();
        snapshot = ClientChannelPlaybackSnapshot.EMPTY;
        playingUrl = null;
        loadingMedia = false;
        seekInFlight = false;
        errorMedia = false;
        forceResyncRequested = false;
        lastDecoderSuspended = false;
        wasBuffering = false;
        bufferingStartedAtMs = 0L;
        lastAppliedSpeed = Double.NaN;
        hasSentHeartbeat = false;
        lastHeartbeatAtMs = 0L;
        lastReportedLoaded = false;
        lastReportedCompleted = false;
        lastReportedSuspended = false;
        heartbeatImmediateRequested = false;
        failedResolverStateRevision = -1L;
        stopMedia();
    }

    public void destroy() {
        LOGGER.info("Destroying MTV channel session: channel={}, attachments={}, hasMedia={}",
                channelId, attachments, snapshot.hasMedia());
        suspend();
        // Detach/close peripherals before marking host for destroy so renderers never hit a closing host.
        host.clearPeripherals();
        MediaPlayerHostManager.get().requestDestroy(host);
    }

    private void stopMediaIfIdle() {
        if (playingUrl == null && !loadingMedia) {
            return;
        }
        LOGGER.debug("Stop MTV media because channel has no active snapshot: channel={}, playingUrl={}", channelId, playingUrl);
        loadGeneration.incrementAndGet();
        seekGeneration.incrementAndGet();
        syncController.reset();
        playingUrl = null;
        loadingMedia = false;
        seekInFlight = false;
        errorMedia = false;
        wasBuffering = false;
        bufferingStartedAtMs = 0L;
        lastAppliedSpeed = Double.NaN;
        lastReportedLoaded = false;
        lastReportedCompleted = false;
        lastReportedSuspended = false;
        failedResolverStateRevision = -1L;
        stopMedia();
    }

    private void applySnapshot(ClientChannelPlaybackSnapshot snapshot, long nowMs) {
        if (!snapshot.hasMedia()) {
            stopMediaIfIdle();
            return;
        }
        boolean mediaChanged = !snapshot.mediaUrl().equals(playingUrl);
        long resolverStateRevision = MediaResolvers.getStateRevision();
        boolean localResolverStateChanged = errorMedia && failedResolverStateRevision >= 0L && resolverStateRevision != failedResolverStateRevision;
        boolean shouldRetryFailedMedia = errorMedia && !loadingMedia && (localResolverStateChanged || forceResyncRequested);
        if (mediaChanged || shouldRetryFailedMedia) {
            LOGGER.debug("Load MTV media from snapshot: channel={}, revision={}, mediaUrl={}, retry={}",
                    snapshot.channelId(), snapshot.revision(), snapshot.mediaUrl(), shouldRetryFailedMedia);
            forceResyncRequested = false;
            playingUrl = snapshot.mediaUrl();
            loadingMedia = true;
            seekInFlight = false;
            errorMedia = false;
            wasBuffering = false;
            bufferingStartedAtMs = 0L;
            lastReportedLoaded = false;
            lastReportedCompleted = false;
            failedResolverStateRevision = -1L;
            syncController.reset();
            loadMediaFromChannel(snapshot);
            return;
        }

        var player = host.getPlayer();
        if (!(player instanceof SingleMediaPlayer singlePlayer)) {
            return;
        }

        var media = singlePlayer.getMedia();
        boolean buffering = media != null && media.isBuffering();
        if (loadingMedia || seekInFlight) {
            if (buffering && !wasBuffering) {
                wasBuffering = true;
                bufferingStartedAtMs = nowMs;
            }
            return;
        }
        if (buffering) {
            if (!wasBuffering) {
                wasBuffering = true;
                bufferingStartedAtMs = nowMs;
            }
            // Background periodic sync stays suppressed while buffering; explicit server updates
            // (e.g. consecutive +5s seeks or progress drags) fall through so they supersede stale prebuffering.
            if (!forceResyncRequested) {
                return;
            }
        } else if (wasBuffering) {
            long bufferedDurationMs = Math.max(0L, nowMs - bufferingStartedAtMs);
            wasBuffering = false;
            bufferingStartedAtMs = 0L;
            syncController.recordBufferingEnded(nowMs, bufferedDurationMs);
        }

        boolean forceResync = forceResyncRequested;
        forceResyncRequested = false;

        long target = computeTargetPositionUs(snapshot);
        long localPos = resolveMediaClockUs(media);
        long mediaDurationUs = media != null ? Math.max(0L, media.getDuration()) : 0L;
        long durationUs = mediaDurationUs > 0L ? mediaDurationUs : Math.max(0L, snapshot.resolvedDurationUs());
        var decision = syncController.evaluate(
                target,
                localPos,
                durationUs,
                snapshot.speed(),
                snapshot.paused(),
                forceResync,
                false,
                false,
                buffering,
                nowMs
        );
        if (decision.isSuppressed()) {
            return;
        }
        if (decision.shouldSeek()) {
            startSeek(singlePlayer, decision.seekTargetUs());
        }
        boolean stateMismatch = snapshot.paused() != singlePlayer.isPaused();
        if (stateMismatch) {
            singlePlayer.setPaused(snapshot.paused());
        }
        applySpeedIfNeeded(singlePlayer, decision.targetSpeed(), snapshot.speed());
    }

    private void applySpeedIfNeeded(SingleMediaPlayer singlePlayer, double desiredSpeed, double baseSpeed) {
        if (ClientChannelSyncController.shouldApplySpeed(lastAppliedSpeed, desiredSpeed, baseSpeed)) {
            lastAppliedSpeed = desiredSpeed;
            singlePlayer.setSpeed(desiredSpeed);
        }
    }

    private void startSeek(SingleMediaPlayer singlePlayer, long targetUs) {
        long seekGen = seekGeneration.incrementAndGet();
        long loadGen = loadGeneration.get();
        seekInFlight = true;
        singlePlayer.seekAsync(targetUs).whenComplete((ignored, throwable) -> {
            if (throwable != null && !isCancellation(throwable)) {
                LOGGER.warn("Failed to seek MTV channel media: channel={}, targetUs={}", channelId, targetUs, throwable);
            }
            Runnable finishSeek = () -> {
                if (seekGeneration.get() == seekGen && loadGeneration.get() == loadGen) {
                    seekInFlight = false;
                }
            };
            var mc = Minecraft.getInstance();
            if (mc != null) {
                mc.execute(finishSeek);
            } else {
                finishSeek.run();
            }
        });
    }

    private void loadMediaFromChannel(ClientChannelPlaybackSnapshot requestedSnapshot) {
        var player = host.getPlayer();
        if (!(player instanceof SingleMediaPlayer singlePlayer)) {
            LOGGER.warn("Host player is not SingleMediaPlayer for channel={}", requestedSnapshot.channelId());
            loadingMedia = false;
            return;
        }
        long generation = loadGeneration.incrementAndGet();
        seekGeneration.incrementAndGet();
        seekInFlight = false;
        long resolverStateRevision = MediaResolvers.getStateRevision();
        String requestedUrl = requestedSnapshot.mediaUrl();
        // Pre-apply paused & speed before playAsync so LOADING tracks never briefly auto-play on ioExecutor.
        singlePlayer.setPaused(requestedSnapshot.paused());
        singlePlayer.setSpeed(requestedSnapshot.speed());
        lastAppliedSpeed = requestedSnapshot.speed();
        try {
            singlePlayer.playAsync(() -> {
                        var media = MediaResolvers.resolve(requestedUrl);
                        MtvBilibiliPartsReporter.reportIfPresent(media);
                        return media;
                    })
                    .whenComplete((mediaPlay, throwable) -> {
                        if (loadGeneration.get() != generation) {
                            return;
                        }
                        if (throwable != null && isCancellation(throwable)) {
                            return;
                        }
                        Runnable finishOnClientThread = () -> {
                            if (loadGeneration.get() != generation) {
                                return;
                            }
                            var latestSnapshot = this.snapshot;
                            var activeSnapshot = requestedUrl.equals(latestSnapshot.mediaUrl())
                                    ? latestSnapshot : requestedSnapshot;
                            if (throwable == null && mediaPlay != null) {
                                loadingMedia = false;
                                errorMedia = false;
                                failedResolverStateRevision = -1L;
                                long nowMs = currentMonotonicMs();
                                long target = computeTargetPositionUs(activeSnapshot);
                                long duration = Math.max(0L, mediaPlay.getDuration());
                                singlePlayer.setSpeed(activeSnapshot.speed());
                                singlePlayer.setPaused(activeSnapshot.paused());
                                lastAppliedSpeed = activeSnapshot.speed();
                                if (ClientChannelSyncController.shouldSeekAfterOpen(target)) {
                                    long seekTarget = ClientChannelSyncController.computeCompensatedSeekTargetUs(
                                            target, duration, activeSnapshot.speed(), activeSnapshot.paused());
                                    syncController.recordSeek(nowMs);
                                    startSeek(singlePlayer, seekTarget);
                                }
                                heartbeatImmediateRequested = false;
                                sendHeartbeat(activeSnapshot, nowMs);
                            } else {
                                loadingMedia = false;
                                errorMedia = true;
                                failedResolverStateRevision = resolverStateRevision;
                                LOGGER.error("Failed to load media from channel: {}", requestedUrl, throwable);
                                heartbeatImmediateRequested = false;
                                sendHeartbeat(activeSnapshot, currentMonotonicMs());
                            }
                        };
                        var mc = Minecraft.getInstance();
                        if (mc != null) {
                            mc.execute(finishOnClientThread);
                        }
                    });
        } catch (Exception e) {
            if (loadGeneration.get() != generation) {
                return;
            }
            loadingMedia = false;
            errorMedia = true;
            failedResolverStateRevision = resolverStateRevision;
            LOGGER.error("Failed to start media load from channel: {}", requestedUrl, e);
            heartbeatImmediateRequested = false;
            sendHeartbeat(requestedSnapshot, currentMonotonicMs());
        }
    }

    private static boolean isCancellation(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor instanceof CompletionException && cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        return cursor instanceof CancellationException;
    }

    private long computeTargetPositionUs(ClientChannelPlaybackSnapshot snapshot) {
        long target = snapshot.anchorMediaTimeUs();
        if (!snapshot.paused()) {
            target += (long) (Math.max(0L, snapshot.elapsedTimeMs()) * 1000L * snapshot.speed());
            target += (long) (Math.max(0L, currentMonotonicMs() - snapshot.receivedAtMonotonicMs()) * 1000L * snapshot.speed());
        }
        if (snapshot.resolvedDurationUs() > 0L) {
            target = Math.min(target, snapshot.resolvedDurationUs());
        }
        return Math.max(0L, target);
    }

    private boolean shouldSendHeartbeat(long nowMs) {
        if (!hasSentHeartbeat || heartbeatImmediateRequested || nowMs - lastHeartbeatAtMs >= HEARTBEAT_INTERVAL_MS) {
            return true;
        }
        var player = host.getPlayer();
        if (!(player instanceof SingleMediaPlayer singlePlayer)) {
            return false;
        }
        var media = singlePlayer.getMedia();
        boolean suspended = isDecoderSuspended(singlePlayer);
        boolean prebuffered = media != null && media.isPrebuffered();
        boolean loaded = ClientChannelSyncController.isMediaLoaded(loadingMedia, media != null, suspended, prebuffered);
        long resolvedDurationUs = media != null ? Math.max(0L, media.getDuration()) : 0L;
        long localPositionUs = Math.max(0L, resolveMediaClockUs(media));
        boolean completed = ClientChannelSyncController.isMediaCompleted(loaded, resolvedDurationUs, localPositionUs);
        return loaded != lastReportedLoaded
                || completed != lastReportedCompleted
                || suspended != lastReportedSuspended;
    }

    private static long resolveMediaClockUs(@Nullable MediaPlay media) {
        if (media == null) {
            return -1L;
        }
        return ClientChannelSyncController.resolveMediaClockUs(media.getTime(), media.getEstimatedTime());
    }

    private void sendHeartbeat(ClientChannelPlaybackSnapshot snapshot, long nowMs) {
        reportPlayback(snapshot);
        hasSentHeartbeat = true;
        lastHeartbeatAtMs = nowMs;
    }

    private void reportPlayback(ClientChannelPlaybackSnapshot snapshot) {
        var player = host.getPlayer();
        if (!(player instanceof SingleMediaPlayer singlePlayer)) {
            return;
        }
        var mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            return;
        }
        var media = singlePlayer.getMedia();
        long resolvedDurationUs = 0L;
        boolean suspended = isDecoderSuspended(singlePlayer);
        if (lastDecoderSuspended && !suspended) {
            forceResyncRequested = true;
        }
        lastDecoderSuspended = suspended;
        boolean prebuffered = media != null && media.isPrebuffered();
        boolean loaded = ClientChannelSyncController.isMediaLoaded(loadingMedia, media != null, suspended, prebuffered);
        boolean completed = false;
        if (media != null) {
            long localPositionUs = Math.max(0L, resolveMediaClockUs(media));
            resolvedDurationUs = Math.max(0L, media.getDuration());
            completed = ClientChannelSyncController.isMediaCompleted(loaded, resolvedDurationUs, localPositionUs);
        }
        lastReportedLoaded = loaded;
        lastReportedCompleted = completed;
        lastReportedSuspended = suspended;
        MtvChannelHeartbeatSender.send(new MtvAudienceHeartbeat(
                resolveHeartbeatChannelId(snapshot),
                resolveHeartbeatRevision(snapshot),
                loaded,
                completed,
                resolvedDurationUs,
                errorMedia,
                suspended
        ));
    }

    private String resolveHeartbeatChannelId(ClientChannelPlaybackSnapshot snapshot) {
        return snapshot.channelId() == null || snapshot.channelId().isBlank() ? channelId : snapshot.channelId();
    }

    private long resolveHeartbeatRevision(ClientChannelPlaybackSnapshot snapshot) {
        return resolveHeartbeatChannelId(snapshot).equals(snapshot.channelId()) ? snapshot.revision() : 0L;
    }

    private void stopMedia() {
        var player = host.getPlayer();
        if (player instanceof SingleMediaPlayer singlePlayer) {
            singlePlayer.close();
        }
    }

    private static @Nullable Method resolveIsDecoderSuspendedMethod() {
        try {
            return SingleMediaPlayer.class.getMethod("isDecoderSuspended");
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private boolean isDecoderSuspended(SingleMediaPlayer singlePlayer) {
        if (IS_DECODER_SUSPENDED_METHOD == null) {
            return false;
        }
        try {
            Object result = IS_DECODER_SUSPENDED_METHOD.invoke(singlePlayer);
            return result instanceof Boolean value && value;
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    static long currentMonotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }
}
