package top.tobyprime.mcedia_mtv.client.channel;

import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.resolver.MediaResolvers;
import top.tobyprime.mcedia.player.core.SingleMediaPlayer;
import top.tobyprime.mcedia_core.client.player.MediaPlayerHostManager;
import top.tobyprime.mcedia_core.client.player.PlayerHost;

import java.lang.reflect.Method;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;

public final class ClientChannelSession {
    private static final Logger LOGGER = LoggerFactory.getLogger(ClientChannelSession.class);
    private static final long PERIODIC_SYNC_THRESHOLD_US = 3_000_000L;
    private static final long FORCED_SYNC_THRESHOLD_US = 1_000_000L;
    private static final long HEARTBEAT_INTERVAL_MS = 5_000L;
    private static final @Nullable Method IS_DECODER_SUSPENDED_METHOD = resolveIsDecoderSuspendedMethod();

    private final String channelId;
    private final PlayerHost host;
    private final AtomicLong loadGeneration = new AtomicLong();
    private volatile ClientChannelPlaybackSnapshot snapshot = ClientChannelPlaybackSnapshot.EMPTY;
    private @Nullable String playingUrl;
    private double lastAppliedSpeed = Double.NaN;
    private int attachments;
    private boolean hasSentHeartbeat;
    private long lastHeartbeatAtMs;
    private volatile boolean loadingMedia;
    private volatile boolean errorMedia;
    private volatile boolean forceResyncRequested;
    private boolean lastDecoderSuspended;
    private volatile long failedResolverStateRevision = -1L;

    public ClientChannelSession(String channelId) {
        this.channelId = channelId;
        var handle = MediaPlayerHostManager.get().createHostAndGetId(new DecoderConfiguration.Builder().build());
        this.host = handle.host();
        LOGGER.info("Created MTV channel session: channel={}, hostId={}", channelId, handle.hostId());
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
        if (current.revision() != snapshot.revision()
                || !current.mediaUrl().equals(snapshot.mediaUrl())
                || current.paused() != snapshot.paused()
                || current.audienceSuspended() != snapshot.audienceSuspended()
                || Double.compare(current.speed(), snapshot.speed()) != 0) {
            forceResyncRequested = true;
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
            if (!hasSentHeartbeat || now - lastHeartbeatAtMs >= HEARTBEAT_INTERVAL_MS) {
                sendHeartbeat(currentSnapshot, now);
            }
            return;
        }
        applySnapshot(currentSnapshot);
        if (!hasSentHeartbeat || now - lastHeartbeatAtMs >= HEARTBEAT_INTERVAL_MS) {
            sendHeartbeat(currentSnapshot, now);
        }
    }

    public void suspend() {
        loadGeneration.incrementAndGet();
        snapshot = ClientChannelPlaybackSnapshot.EMPTY;
        playingUrl = null;
        loadingMedia = false;
        errorMedia = false;
        forceResyncRequested = false;
        lastDecoderSuspended = false;
        lastAppliedSpeed = Double.NaN;
        hasSentHeartbeat = false;
        lastHeartbeatAtMs = 0L;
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
        playingUrl = null;
        loadingMedia = false;
        errorMedia = false;
        lastAppliedSpeed = Double.NaN;
        failedResolverStateRevision = -1L;
        stopMedia();
    }

    private void applySnapshot(ClientChannelPlaybackSnapshot snapshot) {
        if (!snapshot.hasMedia()) {
            stopMediaIfIdle();
            return;
        }
        boolean forceResync = forceResyncRequested;
        forceResyncRequested = false;
        boolean speedChanged = Double.compare(lastAppliedSpeed, snapshot.speed()) != 0;
        if (speedChanged) {
            lastAppliedSpeed = snapshot.speed();
        }
        boolean mediaChanged = !snapshot.mediaUrl().equals(playingUrl);
        long resolverStateRevision = MediaResolvers.getStateRevision();
        boolean localResolverStateChanged = errorMedia && failedResolverStateRevision >= 0L && resolverStateRevision != failedResolverStateRevision;
        boolean shouldRetryFailedMedia = errorMedia && !loadingMedia && (localResolverStateChanged || forceResync);
        if (mediaChanged || shouldRetryFailedMedia) {
            LOGGER.debug("Load MTV media from snapshot: channel={}, revision={}, mediaUrl={}, retry={}",
                    snapshot.channelId(), snapshot.revision(), snapshot.mediaUrl(), shouldRetryFailedMedia);
            playingUrl = snapshot.mediaUrl();
            loadingMedia = true;
            errorMedia = false;
            failedResolverStateRevision = -1L;
            loadMediaFromChannel(snapshot);
            return;
        }

        var player = host.getPlayer();
        if (!(player instanceof SingleMediaPlayer singlePlayer)) {
            return;
        }

        long target = computeTargetPositionUs(snapshot);
        long localPos = singlePlayer.getMedia() == null ? -1L : singlePlayer.getMedia().getEstimatedTime();
        long deltaUs = localPos >= 0 ? Math.abs(target - localPos) : Long.MAX_VALUE;
        boolean stateMismatch = snapshot.paused() != singlePlayer.isPaused();
        boolean shouldSeek = localPos >= 0 && ((forceResync && deltaUs > FORCED_SYNC_THRESHOLD_US) || deltaUs > PERIODIC_SYNC_THRESHOLD_US || stateMismatch);
        if (shouldSeek) {
            singlePlayer.seekAsync(target);
        }
        if (stateMismatch) {
            singlePlayer.setPaused(snapshot.paused());
        }
        if (speedChanged) {
            singlePlayer.setSpeed(snapshot.speed());
        }
    }

    private void loadMediaFromChannel(ClientChannelPlaybackSnapshot requestedSnapshot) {
        var player = host.getPlayer();
        if (!(player instanceof SingleMediaPlayer singlePlayer)) {
            LOGGER.warn("Host player is not SingleMediaPlayer for channel={}", requestedSnapshot.channelId());
            loadingMedia = false;
            return;
        }
        long generation = loadGeneration.incrementAndGet();
        long resolverStateRevision = MediaResolvers.getStateRevision();
        String requestedUrl = requestedSnapshot.mediaUrl();
        try {
            singlePlayer.playAsync(() -> MediaResolvers.resolve(requestedUrl))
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
                                long target = computeTargetPositionUs(activeSnapshot);
                                var duration = mediaPlay.getDuration();
                                long seekTarget = duration > 0 ? Math.min(target, duration) : target;
                                singlePlayer.seekAsync(seekTarget);
                                singlePlayer.setSpeed(activeSnapshot.speed());
                                singlePlayer.setPaused(activeSnapshot.paused());
                                lastAppliedSpeed = activeSnapshot.speed();
                                sendHeartbeat(activeSnapshot, currentMonotonicMs());
                            } else {
                                loadingMedia = false;
                                errorMedia = true;
                                failedResolverStateRevision = resolverStateRevision;
                                LOGGER.error("Failed to load media from channel: {}", requestedUrl, throwable);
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
        boolean loaded = false;
        boolean completed = false;
        if (media != null) {
            long localPositionUs = Math.max(0L, media.getEstimatedTime());
            resolvedDurationUs = Math.max(0L, media.getDuration());
            loaded = !suspended;
            completed = loaded && resolvedDurationUs > 0L && localPositionUs >= resolvedDurationUs;
        }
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
