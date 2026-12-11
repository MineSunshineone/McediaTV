package top.tobyprime.mcedia_mtv_plugin.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia_mtv_plugin.bilibili.BilibiliMultiPartService;
import top.tobyprime.mcedia_mtv_plugin.manager.MtvPlayerManager;
import top.tobyprime.mcedia_mtv_plugin.model.ManagedMtvPlayer;
import top.tobyprime.mcedia_mtv_plugin.util.MediaUrlNormalizer;

import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

public final class MtvChannelService {
    private static final Logger LOGGER = LoggerFactory.getLogger(MtvChannelService.class);
    private static final long DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS = 2_000L;
    private static final long DEFAULT_WRITE_COALESCE_MS = 50L;
    static final long DEFAULT_LOADING_TIMEOUT_MS = 8_000L;

    private final MtvPlayerManager manager;
    private final Map<String, ChannelRuntimeState> channelStates = new ConcurrentHashMap<>();
    private final AudienceSessionManager audienceSessionManager = new AudienceSessionManager();
    private final ChannelRepository repository;
    private final AsyncWriteBehind writeBehind;
    private volatile long loadingTimeoutMs = DEFAULT_LOADING_TIMEOUT_MS;
    private volatile boolean allStatesLoaded;
    private volatile boolean closed;
    private volatile Consumer<String> changeListener = channelId -> {};
    private volatile Consumer<String> playlistChangeListener = channelId -> {};
    private volatile Consumer<String> removeListener = channelId -> {};

    public MtvChannelService(MtvPlayerManager manager) {
        this(manager, createRepository(manager), true, DEFAULT_WRITE_COALESCE_MS, DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS);
    }

    MtvChannelService(MtvPlayerManager manager, ChannelRepository repository, boolean asyncPersistence) {
        this(manager, repository, asyncPersistence, DEFAULT_WRITE_COALESCE_MS, DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS);
    }

    MtvChannelService(MtvPlayerManager manager, ChannelRepository repository, boolean asyncPersistence,
                      long coalesceMs, long shutdownFlushTimeoutMs) {
        this.manager = manager;
        this.repository = repository;
        this.writeBehind = asyncPersistence
                ? new AsyncWriteBehind(repository, coalesceMs, shutdownFlushTimeoutMs)
                : null;
    }

    private static ChannelRepository createRepository(MtvPlayerManager manager) {
        try {
            return new SqLiteChannelRepository(manager.getPlugin());
        } catch (Exception e) {
            LOGGER.error("Failed to initialize SQLite repository, falling back to filesystem", e);
            return new FileSystemChannelRepository(manager.getPlugin());
        }
    }

    public void loadPersistedStates() {
        int loaded = 0;
        for (var state : repository.list()) {
            if (channelStates.putIfAbsent(state.getChannelId(), state) == null) {
                loaded++;
            }
        }
        allStatesLoaded = true;
        String backend = repository instanceof SqLiteChannelRepository ? "SQLite" : "filesystem";
        LOGGER.info("Loaded MTV channel states from {}: count={}", backend, loaded);
    }

    public void setChangeListener(Consumer<String> changeListener) {
        this.changeListener = changeListener == null ? channelId -> {} : changeListener;
    }

    public void setRemoveListener(Consumer<String> removeListener) {
        this.removeListener = removeListener == null ? channelId -> {} : removeListener;
    }

    public void setPlaylistChangeListener(Consumer<String> playlistChangeListener) {
        this.playlistChangeListener = playlistChangeListener == null ? channelId -> {} : playlistChangeListener;
    }

    public MtvChannelBinding resolveBinding(ManagedMtvPlayer player) {
        var binding = player.getChannelBinding();
        if (binding == null) {
            binding = MtvChannelBinding.self();
        }
        return binding.resolveRuntime(player.getUuid());
    }

    public boolean mutatePlayback(String channelId, Function<ChannelRuntimeState, Boolean> mutation) {
        if (closed) {
            return false;
        }
        var state = ensureChannelState(channelId);
        if (state == null) {
            return false;
        }
        boolean playlistChanged;
        ChannelRuntimeState snapshotToPersist;
        synchronized (state) {
            var previousPlaylist = List.copyOf(state.getPlaylist());
            int previousCursor = state.getNormalizedPlaylistCursor();
            ChannelPlayOrderMode previousPlayOrder = state.getPlayOrderMode();
            boolean changed = Boolean.TRUE.equals(mutation.apply(state));
            if (!changed) {
                return false;
            }
            state.touch();
            playlistChanged = playlistMetadataChanged(state, previousPlaylist, previousCursor, previousPlayOrder);
            snapshotToPersist = state.copy();
        }
        enqueuePersist(snapshotToPersist);
        onChannelChanged(channelId);
        if (playlistChanged) {
            playlistChangeListener.accept(channelId);
        }
        return true;
    }

    /** Atomically transitions a LOADING channel to PLAYING if revision still matches. */
    public boolean tryStartLoadedChannel(String channelId, long expectedRevision, long nowMs) {
        if (closed) {
            return false;
        }
        var state = getChannelState(channelId);
        if (state == null) {
            return false;
        }
        ChannelRuntimeState snapshotToPersist;
        synchronized (state) {
            if (state.getRevision() != expectedRevision
                    || state.getPlayState().getState() != ChannelPlaybackStatus.LOADING) {
                return false;
            }
            ChannelTimelineCalculator.play(state.getPlayState(), nowMs);
            state.touch();
            snapshotToPersist = state.copy();
        }
        enqueuePersist(snapshotToPersist);
        onChannelChanged(channelId);
        return true;
    }

    public void setLoadingTimeoutMs(long loadingTimeoutMs) {
        this.loadingTimeoutMs = Math.max(0L, loadingTimeoutMs);
    }

    public long getLoadingTimeoutMs() {
        return loadingTimeoutMs;
    }

    /**
     * Checks active channels stuck in LOADING and starts any that either now have a loaded
     * majority (e.g. after a blocking viewer disconnected/expired) or have exceeded the
     * fallback loading timeout while still having at least one active eligible viewer.
     */
    public int advanceLoadingChannels(long nowMs) {
        if (closed) {
            return 0;
        }
        int started = 0;
        long timeoutMs = this.loadingTimeoutMs;
        for (String channelId : audienceSessionManager.getActiveChannelIds(nowMs)) {
            var state = getChannelState(channelId);
            if (state == null) {
                continue;
            }
            long revision;
            long loadingStartedAtMs;
            synchronized (state) {
                var playState = state.getPlayState();
                if (!playState.hasMedia() || playState.getState() != ChannelPlaybackStatus.LOADING) {
                    continue;
                }
                revision = state.getRevision();
                loadingStartedAtMs = playState.getPlayTimeMs();
            }
            var audience = audienceSessionManager.summarize(channelId, revision, nowMs);
            boolean timedOut = timeoutMs > 0L && nowMs - loadingStartedAtMs >= timeoutMs;
            if ((audience.majorityLoaded() || (timedOut && audience.hasActiveEligible()))
                    && tryStartLoadedChannel(channelId, revision, nowMs)) {
                started++;
                LOGGER.debug("Started LOADING MTV channel ({}): channel={}, revision={}",
                        audience.majorityLoaded() ? "majority-loaded" : "loading-timeout", channelId, revision);
            }
        }
        return started;
    }

    /** Atomically advances or pauses a completed channel if revision still matches and notifies playlist listeners. */
    public boolean tryAdvanceOrPauseCompletedChannel(String channelId, long expectedRevision, long resolvedDurationMs, long nowMs) {
        if (closed) {
            return false;
        }
        var state = getChannelState(channelId);
        if (state == null) {
            return false;
        }
        boolean playlistChanged;
        ChannelRuntimeState snapshotToPersist;
        synchronized (state) {
            if (state.getRevision() != expectedRevision || state.isPaused()) {
                return false;
            }
            var previousPlaylist = List.copyOf(state.getPlaylist());
            int previousCursor = state.getNormalizedPlaylistCursor();
            ChannelPlayOrderMode previousPlayOrder = state.getPlayOrderMode();
            state.setDurationMs(Math.max(0L, resolvedDurationMs));
            ChannelPlaylistAdvancer.advanceOrPause(state, nowMs);
            state.touch();
            playlistChanged = playlistMetadataChanged(state, previousPlaylist, previousCursor, previousPlayOrder);
            snapshotToPersist = state.copy();
        }
        enqueuePersist(snapshotToPersist);
        onChannelChanged(channelId);
        if (playlistChanged) {
            playlistChangeListener.accept(channelId);
        }
        return true;
    }

    static boolean playlistMetadataChanged(ChannelRuntimeState state,
                                           List<ChannelPlaylistItem> previousPlaylist,
                                           int previousCursor,
                                           ChannelPlayOrderMode previousPlayOrder) {
        return !state.getPlaylist().equals(previousPlaylist)
                || state.getNormalizedPlaylistCursor() != previousCursor
                || state.getPlayOrderMode() != previousPlayOrder;
    }

    public boolean updateMediaUrl(String channelId, String mediaUrl) {
        return mutatePlayback(channelId, state -> {
            var normalized = MediaUrlNormalizer.normalize(mediaUrl);
            if (normalized.equals(state.getPlayState().getMediaUrl())) {
                return false;
            }
            ChannelTimelineCalculator.setMedia(state.getPlayState(), normalized, state.getPlayState().getMediaTimeMs(), System.currentTimeMillis(), normalized.isBlank() ? ChannelPlaybackStatus.STOPPED : ChannelPlaybackStatus.LOADING);
            state.getPlaylist().clear();
            if (!normalized.isBlank()) {
                state.getPlaylist().add(new ChannelPlaylistItem(normalized));
            }
            state.setPlaylistCursor(0);
            state.setDurationMs(0L);
            return true;
        });
    }

    public boolean updateMediaUrlAsCurrentOnly(String channelId, String mediaUrl) {
        return mutatePlayback(channelId, state -> {
            var normalized = MediaUrlNormalizer.normalize(mediaUrl);
            boolean alreadySingle = state.getPlayOrderMode() == ChannelPlayOrderMode.CURRENT_ONLY
                    && state.getPlaylist().size() == (normalized.isBlank() ? 0 : 1)
                    && state.getPlaylistCursor() == 0
                    && normalized.equals(state.getPlayState().getMediaUrl());
            if (alreadySingle) {
                return false;
            }
            ChannelTimelineCalculator.setMedia(state.getPlayState(), normalized, 0L, System.currentTimeMillis(), normalized.isBlank() ? ChannelPlaybackStatus.STOPPED : ChannelPlaybackStatus.LOADING);
            state.getPlaylist().clear();
            if (!normalized.isBlank()) {
                state.getPlaylist().add(new ChannelPlaylistItem(normalized));
            }
            state.setPlaylistCursor(0);
            state.setPlayOrderMode(ChannelPlayOrderMode.CURRENT_ONLY);
            state.setDurationMs(0L);
            return true;
        });
    }

    public boolean updateSpeed(String channelId, float speed) {
        return mutatePlayback(channelId, state -> {
            float normalized = Math.max(0.25F, Math.min(4.0F, speed));
            if (Double.compare(normalized, state.getPlayState().getSpeed()) == 0) {
                return false;
            }
            ChannelTimelineCalculator.setSpeed(state.getPlayState(), normalized, System.currentTimeMillis());
            return true;
        });
    }

    public boolean updateStartAt(String channelId, long startAt) {
        return mutatePlayback(channelId, state -> {
            long nowMs = System.currentTimeMillis();
            long normalizedMs = Math.max(0L, startAt) / 1000L;
            if (state.getPlayState().getMediaUrl().isBlank()) {
                return false;
            }
            long currentMs = state.computeCurrentMediaTimeMs(nowMs);
            if (normalizedMs == currentMs) {
                return false;
            }
            ChannelTimelineCalculator.seek(state.getPlayState(), normalizedMs, nowMs);
            return true;
        });
    }

    public boolean seekRelative(String channelId, long deltaUs) {
        return mutatePlayback(channelId, state -> {
            if (state.getPlayState().getMediaUrl().isBlank()) {
                return false;
            }
            long newPosMs = Math.max(0L, state.computeCurrentMediaTimeMs(System.currentTimeMillis()) + (deltaUs / 1000L));
            ChannelTimelineCalculator.seek(state.getPlayState(), newPosMs, System.currentTimeMillis());
            return true;
        });
    }

    public boolean togglePause(String channelId) {
        return mutatePlayback(channelId, state -> {
            if (state.getPlayState().getMediaUrl().isBlank()) {
                return false;
            }
            if (state.getPlayState().getState() == ChannelPlaybackStatus.PLAYING) {
                ChannelTimelineCalculator.pause(state.getPlayState(), System.currentTimeMillis());
            } else {
                ChannelTimelineCalculator.play(state.getPlayState(), System.currentTimeMillis());
            }
            return true;
        });
    }

    public boolean playPlaylistIndex(String channelId, int index) {
        return mutatePlayback(channelId, state -> selectPlaylistIndex(state, index, System.currentTimeMillis()));
    }

    public boolean playNextManual(String channelId) {
        return mutatePlayback(channelId, state -> {
            long nowMs = System.currentTimeMillis();
            return selectPlaylistIndex(state, state.getNormalizedPlaylistCursor() + 1, nowMs);
        });
    }

    public boolean playPreviousManual(String channelId) {
        return mutatePlayback(channelId, state -> {
            long nowMs = System.currentTimeMillis();
            return selectPlaylistIndex(state, state.getNormalizedPlaylistCursor() - 1, nowMs);
        });
    }

    public boolean appendPlaylistItem(String channelId, String mediaUrl) {
        return mutatePlayback(channelId, state -> addPlaylistItem(state, mediaUrl, false));
    }

    /** Appends every non-blank URL of a resolved collection; returns false when nothing was added. */
    public boolean appendCollectionPlaylistItems(String channelId, java.util.List<String> mediaUrls) {
        return mutatePlayback(channelId, state -> {
            var normalized = new java.util.ArrayList<ChannelPlaylistItem>();
            for (String mediaUrl : mediaUrls) {
                var value = MediaUrlNormalizer.normalize(mediaUrl);
                if (!value.isBlank()) {
                    normalized.add(new ChannelPlaylistItem(value));
                }
            }
            if (normalized.isEmpty()) {
                return false;
            }
            state.getPlaylist().addAll(normalized);
            if (state.getPlayState().getMediaUrl().isBlank()) {
                return selectPlaylistIndex(state, 0, System.currentTimeMillis());
            }
            return true;
        });
    }

    public boolean insertNextPlaylistItem(String channelId, String mediaUrl) {
        return mutatePlayback(channelId, state -> {
            var normalized = MediaUrlNormalizer.normalize(mediaUrl);
            if (normalized.isBlank()) return false;

            var item = new ChannelPlaylistItem(normalized);
            if (state.getPlaylist().isEmpty()) {
                state.getPlaylist().add(item);
                if (state.getPlayState().getMediaUrl().isBlank()) {
                    return selectPlaylistIndex(state, 0, System.currentTimeMillis());
                }
                return true;
            }

            int cursor = state.getPlaylistCursor();
            int insertPos = Math.min(cursor + 1, state.getPlaylist().size());
            state.getPlaylist().add(insertPos, item);
            return true;
        });
    }

    public boolean prependPlaylistItem(String channelId, String mediaUrl) {
        return mutatePlayback(channelId, state -> addPlaylistItem(state, mediaUrl, true));
    }

    public boolean removePlaylistItem(String channelId, int index) {
        return mutatePlayback(channelId, state -> {
            if (index < 0 || index >= state.getPlaylist().size()) {
                return false;
            }
            long nowMs = System.currentTimeMillis();
            int cursor = state.getNormalizedPlaylistCursor();
            state.getPlaylist().remove(index);
            if (state.getPlaylist().isEmpty()) {
                state.setPlaylistCursor(0);
                state.setDurationMs(0L);
                ChannelTimelineCalculator.stop(state.getPlayState(), nowMs);
                state.getPlayState().setMediaUrl("");
                return true;
            }
            if (index < cursor) {
                state.setPlaylistCursor(cursor - 1);
            } else if (index == cursor) {
                int nextCursor = Math.min(cursor, state.getPlaylist().size() - 1);
                return selectPlaylistIndex(state, nextCursor, nowMs);
            }
            return true;
        });
    }

    public boolean insertNextAndPlay(String channelId, String mediaUrl) {
        return mutatePlayback(channelId, state -> {
            var normalized = MediaUrlNormalizer.normalize(mediaUrl);
            if (normalized.isBlank()) return false;

            long nowMs = System.currentTimeMillis();
            var item = new ChannelPlaylistItem(normalized);

            if (state.getPlaylist().isEmpty()) {
                state.getPlaylist().add(item);
                return selectPlaylistIndex(state, 0, nowMs);
            }

            int cursor = state.getPlaylistCursor();
            int insertPos = Math.min(cursor + 1, state.getPlaylist().size());
            state.getPlaylist().add(insertPos, item);
            return selectPlaylistIndex(state, insertPos, nowMs);
        });
    }

    /**
     * 切换到 B 站多 P 视频的指定分 P：
     * 1) 若播放列表中已存在该分 P，则直接跳转至对应索引以保留连播顺序；
     * 2) 否则若当前播放项属于同一 BV 视频（或单一 b23.tv 短链），原地替换为目标分 P，避免列表堆积；
     * 3) 否则插入到当前播放项之后并立即播放。
     */
    public boolean switchToPart(String channelId, String partUrl) {
        return mutatePlayback(channelId, state -> {
            var normalized = MediaUrlNormalizer.normalize(partUrl);
            if (normalized.isBlank()) {
                return false;
            }
            long nowMs = System.currentTimeMillis();
            var playlist = state.getPlaylist();
            for (int i = 0; i < playlist.size(); i++) {
                String existingUrl = playlist.get(i).mediaUrl();
                if (normalized.equals(existingUrl) || BilibiliMultiPartService.sameVideoPart(existingUrl, normalized)) {
                    if (!normalized.equals(existingUrl)) {
                        playlist.set(i, new ChannelPlaylistItem(normalized));
                    }
                    return selectPlaylistIndex(state, i, nowMs);
                }
            }
            if (!playlist.isEmpty()) {
                int cursor = state.getNormalizedPlaylistCursor();
                String currentUrl = playlist.get(cursor).mediaUrl();
                String currentBvid = BilibiliMultiPartService.extractBvid(currentUrl);
                String targetBvid = BilibiliMultiPartService.extractBvid(normalized);
                boolean sameBvid = currentBvid != null && currentBvid.equals(targetBvid);
                boolean singleShortLink = playlist.size() == 1 && BilibiliMultiPartService.isB23ShortUrl(currentUrl);
                if (sameBvid || singleShortLink) {
                    playlist.set(cursor, new ChannelPlaylistItem(normalized));
                    return selectPlaylistIndex(state, cursor, nowMs);
                }
            }
            var item = new ChannelPlaylistItem(normalized);
            if (playlist.isEmpty()) {
                playlist.add(item);
                return selectPlaylistIndex(state, 0, nowMs);
            }
            int cursor = state.getNormalizedPlaylistCursor();
            int insertPos = Math.min(cursor + 1, playlist.size());
            playlist.add(insertPos, item);
            return selectPlaylistIndex(state, insertPos, nowMs);
        });
    }

    /**
     * 将多 P 视频的全部分 P 导入当前频道播放列表，并在 CURRENT_ONLY 模式下自动切换为列表顺序连播。
     * 若当前正在播放目标起始分 P，则保持当前播放进度不中断。
     */
    public boolean importPartsAndPlay(String channelId, List<String> partUrls, int startIndex) {
        return mutatePlayback(channelId, state -> {
            if (partUrls == null || partUrls.isEmpty()) {
                return false;
            }
            var normalized = new ArrayList<ChannelPlaylistItem>(partUrls.size());
            for (String url : partUrls) {
                var value = MediaUrlNormalizer.normalize(url);
                if (!value.isBlank()) {
                    normalized.add(new ChannelPlaylistItem(value));
                }
            }
            if (normalized.isEmpty()) {
                return false;
            }
            long nowMs = System.currentTimeMillis();
            int clampedStart = Math.max(0, Math.min(startIndex, normalized.size() - 1));
            var targetItem = normalized.get(clampedStart);
            String currentUrl = state.getPlayState().getMediaUrl();
            boolean keepCurrentPlayback = state.getPlayState().getState() != ChannelPlaybackStatus.STOPPED
                    && !currentUrl.isBlank()
                    && (currentUrl.equals(targetItem.mediaUrl())
                    || BilibiliMultiPartService.sameVideoPart(currentUrl, targetItem.mediaUrl()));

            state.getPlaylist().clear();
            state.getPlaylist().addAll(normalized);
            if (state.getPlayOrderMode() == ChannelPlayOrderMode.CURRENT_ONLY) {
                state.setPlayOrderMode(ChannelPlayOrderMode.SEQUENTIAL);
            }
            if (keepCurrentPlayback) {
                state.setPlaylistCursor(clampedStart);
                return true;
            }
            return selectPlaylistIndex(state, clampedStart, nowMs);
        });
    }

    public boolean movePlaylistItemToFront(String channelId, int index) {
        return mutatePlayback(channelId, state -> movePlaylistItem(state, index, 0));
    }

    public boolean movePlaylistItemToBack(String channelId, int index) {
        return mutatePlayback(channelId, state -> movePlaylistItem(state, index, state.getPlaylist().size() - 1));
    }

    public boolean movePlaylistItemUp(String channelId, int index) {
        return mutatePlayback(channelId, state -> movePlaylistItem(state, index, index - 1));
    }

    public boolean movePlaylistItemDown(String channelId, int index) {
        return mutatePlayback(channelId, state -> movePlaylistItem(state, index, index + 1));
    }

    public boolean cyclePlayOrderMode(String channelId) {
        return mutatePlayback(channelId, state -> {
            state.setPlayOrderMode(state.getPlayOrderMode().next());
            return true;
        });
    }

    public boolean setPlayOrderMode(String channelId, ChannelPlayOrderMode playOrderMode) {
        if (playOrderMode == null) {
            return false;
        }
        return mutatePlayback(channelId, state -> {
            if (state.getPlayOrderMode() == playOrderMode) {
                return false;
            }
            state.setPlayOrderMode(playOrderMode);
            return true;
        });
    }

    public ChannelRuntimeState createPublicChannel(Player player, String channelName, String description) {
        if (closed || player == null || !player.hasPermission("mtv.channel.create")) {
            return null;
        }
        String normalizedName = channelName == null ? "" : channelName.trim();
        if (normalizedName.isBlank()) {
            return null;
        }
        String channelId = "public:" + UUID.randomUUID();
        var state = new ChannelRuntimeState(channelId, MtvChannelType.BROADCAST);
        state.setCreatorName(player.getName());
        state.setCreatorUuid(player.getUniqueId().toString());
        state.setChannelName(normalizedName);
        state.setDescription(description == null ? "" : description.trim());
        state.setDiscoverable(true);
        state.setCreatedAtMs(System.currentTimeMillis());
        channelStates.put(channelId, state);
        persistState(state);
        return state;
    }

    public List<ChannelRuntimeState> searchPublicChannels(String query, UUID creatorUuid, boolean ownOnly, PublicChannelSort sort) {
        String normalized = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String creatorUuidStr = creatorUuid == null ? null : creatorUuid.toString();
        var candidates = new ArrayList<ChannelRuntimeState>();
        for (var state : channelStates.values()) {
            if (!state.isPublicChannel()) {
                continue;
            }
            if (ownOnly && (creatorUuidStr == null || !creatorUuidStr.equals(state.getCreatorUuid()))) {
                continue;
            }
            if (!normalized.isBlank()
                    && !state.getChannelName().toLowerCase(Locale.ROOT).contains(normalized)
                    && !state.getDescription().toLowerCase(Locale.ROOT).contains(normalized)
                    && !state.getCreatorName().toLowerCase(Locale.ROOT).contains(normalized)) {
                continue;
            }
            candidates.add(state);
        }

        PublicChannelSort resolvedSort = sort == null ? PublicChannelSort.RELEVANCE : sort;
        Comparator<ChannelRuntimeState> comparator;
        switch (resolvedSort) {
            case CREATED_NEWEST:
                comparator = Comparator.comparingLong(ChannelRuntimeState::getCreatedAtMs).reversed();
                break;
            case CREATED_OLDEST:
                comparator = Comparator.comparingLong(ChannelRuntimeState::getCreatedAtMs);
                break;
            case MOST_VIEWERS:
                long nowMs = System.currentTimeMillis();
                var counts = new HashMap<String, Integer>(candidates.size());
                for (var candidate : candidates) {
                    counts.put(candidate.getChannelId(), audienceSessionManager.countAudience(candidate.getChannelId(), nowMs));
                }
                comparator = Comparator
                        .<ChannelRuntimeState, Integer>comparing(
                                state -> counts.getOrDefault(state.getChannelId(), 0))
                        .reversed()
                        .thenComparing(ChannelRuntimeState::getChannelName, String.CASE_INSENSITIVE_ORDER);
                break;
            case NAME_A_Z:
                comparator = Comparator.comparing(ChannelRuntimeState::getChannelName, String.CASE_INSENSITIVE_ORDER);
                break;
            default: // RELEVANCE
                comparator = Comparator
                        .<ChannelRuntimeState, Integer>comparing(state -> matchRank(state, normalized))
                        .thenComparing(ChannelRuntimeState::getUpdatedAtMs, Comparator.reverseOrder())
                        .thenComparing(ChannelRuntimeState::getChannelName, String.CASE_INSENSITIVE_ORDER);
                break;
        }
        candidates.sort(comparator);
        return candidates;
    }

    public ChannelRuntimeState getPublicChannel(String channelId) {
        var state = ensureChannelState(channelId);
        return state != null && state.isPublicChannel() ? state : null;
    }

    public boolean updatePublicChannelName(Player player, String channelId, String channelName) {
        return mutatePublicChannel(player, channelId, state -> {
            String normalized = channelName == null ? "" : channelName.trim();
            if (normalized.isBlank() || normalized.equals(state.getChannelName())) {
                return false;
            }
            state.setChannelName(normalized);
            return true;
        });
    }

    public boolean updatePublicChannelDescription(Player player, String channelId, String description) {
        return mutatePublicChannel(player, channelId, state -> {
            String normalized = description == null ? "" : description.trim();
            if (normalized.equals(state.getDescription())) {
                return false;
            }
            state.setDescription(normalized);
            return true;
        });
    }

    public boolean deletePublicChannel(Player player, String channelId) {
        if (closed) {
            return false;
        }
        var state = getPublicChannel(channelId);
        if (state == null || !canManagePublicChannel(player, state)) {
            return false;
        }
        channelStates.remove(channelId);
        enqueueDelete(channelId);
        removeListener.accept(channelId);
        audienceSessionManager.invalidateChannel(channelId);
        return true;
    }

    public boolean canManagePublicChannel(Player player, ChannelRuntimeState state) {
        if (state == null || !state.isPublicChannel()) {
            return true;
        }
        if (player == null) {
            return false;
        }
        return player.getUniqueId().toString().equals(state.getCreatorUuid())
                || player.hasPermission("mtv.channel.manage.others");
    }

    public boolean canControlChannelPlayback(Player player, ChannelRuntimeState state) {
        if (state == null || !state.isPublicChannel()) {
            return true;
        }
        if (player == null) {
            return false;
        }
        if (player.getUniqueId().toString().equals(state.getCreatorUuid())
                || player.hasPermission("mtv.channel.control.others")) {
            return true;
        }
        return state.isPublicControl();
    }

    public boolean clearPlaylist(Player player, String channelId) {
        var state = ensureChannelState(channelId);
        if (state == null || !canControlChannelPlayback(player, state)) {
            return false;
        }
        return mutatePlayback(channelId, s -> {
            if (s.getPlaylist().isEmpty()) {
                return false;
            }
            s.getPlaylist().clear();
            s.setPlaylistCursor(0);
            s.setDurationMs(0L);
            ChannelTimelineCalculator.stop(s.getPlayState(), System.currentTimeMillis());
            s.getPlayState().setMediaUrl("");
            return true;
        });
    }

    public boolean setPublicControl(Player player, String channelId, boolean publicControl) {
        return mutatePublicChannel(player, channelId, state -> {
            if (state.isPublicControl() == publicControl) {
                return false;
            }
            state.setPublicControl(publicControl);
            return true;
        });
    }

    public int getAudienceCount(String channelId) {
        return audienceSessionManager.countAudience(channelId);
    }

    private boolean mutatePublicChannel(Player player, String channelId, Function<ChannelRuntimeState, Boolean> mutation) {
        if (closed) {
            return false;
        }
        var state = getPublicChannel(channelId);
        if (state == null || !canManagePublicChannel(player, state)) {
            return false;
        }
        ChannelRuntimeState snapshotToPersist;
        synchronized (state) {
            boolean changed = Boolean.TRUE.equals(mutation.apply(state));
            if (!changed) {
                return false;
            }
            state.touch();
            snapshotToPersist = state.copy();
        }
        enqueuePersist(snapshotToPersist);
        onChannelChanged(channelId);
        return true;
    }

    private int matchRank(ChannelRuntimeState state, String normalizedQuery) {
        if (normalizedQuery.isBlank()) {
            return 2;
        }
        String name = state.getChannelName().toLowerCase();
        if (name.equals(normalizedQuery)) {
            return 0;
        }
        if (name.contains(normalizedQuery)) {
            return 1;
        }
        return 2;
    }

    private boolean selectPlaylistIndex(ChannelRuntimeState state, int index, long nowMs) {
        if (index < 0 || index >= state.getPlaylist().size()) {
            return false;
        }
        var item = state.getPlaylist().get(index);
        state.setPlaylistCursor(index);
        state.setDurationMs(0L);
        ChannelTimelineCalculator.setMedia(state.getPlayState(), item.mediaUrl(), 0L, nowMs, ChannelPlaybackStatus.LOADING);
        return true;
    }

    private boolean addPlaylistItem(ChannelRuntimeState state, String mediaUrl, boolean prepend) {
        var normalized = MediaUrlNormalizer.normalize(mediaUrl);
        if (normalized.isBlank()) {
            return false;
        }
        long nowMs = System.currentTimeMillis();
        var item = new ChannelPlaylistItem(normalized);
        if (prepend) {
            state.getPlaylist().add(0, item);
            if (state.getPlaylist().size() > 1) {
                state.setPlaylistCursor(state.getNormalizedPlaylistCursor() + 1);
            }
        } else {
            state.getPlaylist().add(item);
        }
        if (state.getPlaylist().size() == 1 || state.getPlayState().getMediaUrl().isBlank()) {
            return selectPlaylistIndex(state, 0, nowMs);
        }
        return true;
    }

    private boolean movePlaylistItem(ChannelRuntimeState state, int fromIndex, int toIndex) {
        if (fromIndex < 0 || fromIndex >= state.getPlaylist().size() || toIndex < 0 || toIndex >= state.getPlaylist().size() || fromIndex == toIndex) {
            return false;
        }
        var item = state.getPlaylist().remove(fromIndex);
        state.getPlaylist().add(toIndex, item);
        int cursor = state.getNormalizedPlaylistCursor();
        if (cursor == fromIndex) {
            state.setPlaylistCursor(toIndex);
        } else if (fromIndex < cursor && toIndex >= cursor) {
            state.setPlaylistCursor(cursor - 1);
        } else if (fromIndex > cursor && toIndex <= cursor) {
            state.setPlaylistCursor(cursor + 1);
        }
        return true;
    }

    public void persistState(ChannelRuntimeState state) {
        if (closed || state == null) {
            return;
        }
        ChannelRuntimeState snapshot;
        synchronized (state) {
            snapshot = state.copy();
        }
        enqueuePersist(snapshot);
    }

    private void enqueuePersist(ChannelRuntimeState snapshot) {
        if (closed || snapshot == null || snapshot.getChannelId() == null || snapshot.getChannelId().isBlank()) {
            return;
        }
        if (writeBehind != null) {
            writeBehind.enqueueSave(snapshot);
        } else {
            repository.save(snapshot);
        }
    }

    private void enqueueDelete(String channelId) {
        if (closed || channelId == null || channelId.isBlank()) {
            return;
        }
        if (writeBehind != null) {
            writeBehind.enqueueDelete(channelId);
        } else {
            repository.delete(channelId);
        }
    }

    public void onChannelChanged(String channelId) {
        changeListener.accept(channelId);
    }

    public ChannelRuntimeState getChannelState(String channelId) {
        if (channelId == null || channelId.isBlank()) {
            return null;
        }
        return channelStates.get(channelId);
    }

    /** 检查指定 BV 号是否正被当前任意已加载频道的当前媒体或播放列表引用（用于校验客户端分 P 上报）。 */
    public boolean isBvidReferencedByAnyChannel(String bvid) {
        if (bvid == null || bvid.isBlank()) {
            return false;
        }
        for (var state : channelStates.values()) {
            synchronized (state) {
                String currentUrl = state.getPlayState().getMediaUrl();
                if (currentUrl.contains(bvid)) {
                    return true;
                }
                for (var item : state.getPlaylist()) {
                    if (item.mediaUrl().contains(bvid)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public ChannelRuntimeState ensureChannelState(String channelId) {
        var state = getChannelState(channelId);
        if (state != null || allStatesLoaded || closed || channelId == null || channelId.isBlank()) {
            return state;
        }
        var persisted = repository.load(channelId);
        if (persisted != null) {
            var existing = channelStates.putIfAbsent(channelId, persisted);
            return existing != null ? existing : persisted;
        }
        return null;
    }

    /**
     * Create a fresh {@link ChannelRuntimeState} for a self (private) channel
     * and persist it immediately.  Should be called when the entity is created
     * so the state exists before any peripheral tries to subscribe.
     */
    public ChannelRuntimeState createSelfChannelState(UUID entityUuid) {
        String channelId = MtvChannelBinding.runtimeSelfChannelId(entityUuid);
        var state = new ChannelRuntimeState(channelId, MtvChannelType.SELF);
        channelStates.put(channelId, state);
        persistState(state);
        return state;
    }

    public Collection<ChannelRuntimeState> getChannelStates() {
        return List.copyOf(channelStates.values());
    }

    public MtvPlayerManager getManager() {
        return manager;
    }

    public AudienceSessionManager getAudienceSessionManager() {
        return audienceSessionManager;
    }

    public ChannelRepository getRepository() {
        return repository;
    }

    public void unregister(UUID entityUuid) {
        if (entityUuid == null) {
            return;
        }

        // Self channel state was created in createSelfChannelState when the
        // entity was created — always clean it up regardless of cached binding.
        String channelId = MtvChannelBinding.runtimeSelfChannelId(entityUuid);
        channelStates.remove(channelId);
        enqueueDelete(channelId);
        removeListener.accept(channelId);
        audienceSessionManager.invalidateChannel(channelId);
    }

    public void shutdown() {
        if (closed) {
            return;
        }
        closed = true;
        setChangeListener(null);
        setPlaylistChangeListener(null);
        setRemoveListener(null);
        if (writeBehind != null) {
            writeBehind.shutdown();
        }
        audienceSessionManager.clear();
        channelStates.clear();
    }

    /**
     * Single-threaded daemon write-behind queue that coalesces rapid channel state
     * mutations into batched repository transactions off the server tick thread,
     * and flushes with a strict bounded timeout on shutdown so it can never trigger
     * a server watchdog timeout.
     */
    private static final class AsyncWriteBehind {
        private static final Object DELETE_TOMBSTONE = new Object();

        private final ChannelRepository repository;
        private final long coalesceMs;
        private final long shutdownFlushTimeoutMs;
        private final Object lock = new Object();
        private final Map<String, Object> pending = new HashMap<>();
        private Thread worker;
        private boolean stopping;

        AsyncWriteBehind(ChannelRepository repository, long coalesceMs, long shutdownFlushTimeoutMs) {
            this.repository = repository;
            this.coalesceMs = Math.max(0L, coalesceMs);
            this.shutdownFlushTimeoutMs = Math.max(1L, shutdownFlushTimeoutMs);
        }

        void enqueueSave(ChannelRuntimeState snapshot) {
            synchronized (lock) {
                if (stopping) {
                    return;
                }
                pending.put(snapshot.getChannelId(), snapshot);
                ensureWorkerStartedLocked();
                lock.notifyAll();
            }
        }

        void enqueueDelete(String channelId) {
            synchronized (lock) {
                if (stopping) {
                    return;
                }
                pending.put(channelId, DELETE_TOMBSTONE);
                ensureWorkerStartedLocked();
                lock.notifyAll();
            }
        }

        void shutdown() {
            Thread threadToJoin;
            synchronized (lock) {
                stopping = true;
                threadToJoin = worker;
                lock.notifyAll();
            }
            if (threadToJoin == null) {
                return;
            }
            try {
                threadToJoin.join(shutdownFlushTimeoutMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (threadToJoin.isAlive()) {
                LOGGER.warn("MTV async persistence writer did not finish within {}ms during shutdown; interrupting daemon writer",
                        shutdownFlushTimeoutMs);
                threadToJoin.interrupt();
            }
        }

        private void ensureWorkerStartedLocked() {
            if (worker != null) {
                return;
            }
            Thread t = new Thread(this::runLoop, "mcedia-mtv-db-writer");
            t.setDaemon(true);
            worker = t;
            t.start();
        }

        private void runLoop() {
            while (true) {
                List<ChannelRuntimeState> saves;
                List<String> deletes;
                synchronized (lock) {
                    while (pending.isEmpty() && !stopping) {
                        try {
                            lock.wait();
                        } catch (InterruptedException e) {
                            if (stopping) {
                                break;
                            }
                        }
                    }
                    if (!stopping && coalesceMs > 0L && !pending.isEmpty()) {
                        long deadline = System.nanoTime() + coalesceMs * 1_000_000L;
                        while (!stopping) {
                            long remainingNs = deadline - System.nanoTime();
                            if (remainingNs <= 0L) {
                                break;
                            }
                            long ms = remainingNs / 1_000_000L;
                            int ns = (int) (remainingNs % 1_000_000L);
                            try {
                                lock.wait(ms, ns);
                            } catch (InterruptedException e) {
                                break;
                            }
                        }
                    }
                    if (pending.isEmpty()) {
                        if (stopping) {
                            return;
                        }
                        continue;
                    }
                    saves = new ArrayList<>();
                    deletes = new ArrayList<>();
                    for (var entry : pending.entrySet()) {
                        if (entry.getValue() == DELETE_TOMBSTONE) {
                            deletes.add(entry.getKey());
                        } else {
                            saves.add((ChannelRuntimeState) entry.getValue());
                        }
                    }
                    pending.clear();
                }

                try {
                    repository.applyBatch(saves, deletes);
                } catch (Exception e) {
                    LOGGER.warn("Failed to flush MTV channel persistence batch: saves={}, deletes={}",
                            saves.size(), deletes.size(), e);
                }

                synchronized (lock) {
                    if (stopping && pending.isEmpty()) {
                        return;
                    }
                }
            }
        }
    }
}
