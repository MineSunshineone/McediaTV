package top.tobyprime.mcedia_mtv_plugin.channel;

import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MtvChannelServiceShutdownAndPersistenceTest {

    @Test
    void asyncWriteBehindCoalescesAndFlushesOnShutdown() throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite::memory:");
             var repo = new SqLiteChannelRepository(conn)) {
            var service = new MtvChannelService(null, repo, true, 30L, 2_000L);
            UUID entityId = UUID.randomUUID();
            var state = service.createSelfChannelState(entityId);
            String channelId = state.getChannelId();

            for (int i = 0; i < 20; i++) {
                service.appendPlaylistItem(channelId, "https://example.test/v" + i);
            }
            service.shutdown();

            var persisted = repo.load(channelId);
            assertNotNull(persisted);
            assertEquals(20, persisted.getPlaylist().size());
            assertEquals("https://example.test/v19", persisted.getPlaylist().get(19).mediaUrl());
        }
    }

    @Test
    void shutdownNeverHangsWhenRepositoryBlocks() {
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);

        ChannelRepository blockingRepo = new ChannelRepository() {
            @Override public ChannelRuntimeState load(String channelId) { return null; }
            @Override public void save(ChannelRuntimeState state) { block(); }
            @Override public void delete(String channelId) { block(); }
            @Override public Collection<ChannelRuntimeState> list() { return List.of(); }
            @Override public void applyBatch(Collection<ChannelRuntimeState> saves, Collection<String> deletes) { block(); }

            private void block() {
                writeStarted.countDown();
                try {
                    releaseWrite.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        var service = new MtvChannelService(null, blockingRepo, true, 0L, 150L);
        service.createSelfChannelState(UUID.randomUUID());

        try {
            assertTrue(writeStarted.await(2, TimeUnit.SECONDS), "writer should begin flushing");
            long startNs = System.nanoTime();
            service.shutdown();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertTrue(elapsedMs < 1_000L, "shutdown must be strictly bounded, took " + elapsedMs + "ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(e);
        } finally {
            releaseWrite.countDown();
        }
    }

    @Test
    void ensureChannelStateSkipsRepositoryAfterLoadPersistedStates() {
        AtomicInteger loadCalls = new AtomicInteger();
        ChannelRepository countingRepo = new ChannelRepository() {
            @Override public ChannelRuntimeState load(String channelId) {
                loadCalls.incrementAndGet();
                return null;
            }
            @Override public void save(ChannelRuntimeState state) {}
            @Override public void delete(String channelId) {}
            @Override public Collection<ChannelRuntimeState> list() { return List.of(); }
        };

        var service = new MtvChannelService(null, countingRepo, false);
        service.loadPersistedStates();

        assertNull(service.ensureChannelState("missing:channel"));
        assertNull(service.getPublicChannel("missing:public"));
        assertEquals(0, loadCalls.get(), "should not hit repository on cache miss once all states are loaded");
    }

    @Test
    void tryAdvanceOrPauseNotifiesPlaylistChangeListenerAndGuardsRevision() {
        var memory = new ConcurrentHashMap<String, ChannelRuntimeState>();
        ChannelRepository repo = inMemoryRepo(memory);
        var service = new MtvChannelService(null, repo, false);

        List<String> playlistEvents = new ArrayList<>();
        List<String> changeEvents = new ArrayList<>();
        service.setPlaylistChangeListener(playlistEvents::add);
        service.setChangeListener(changeEvents::add);

        UUID entityId = UUID.randomUUID();
        var state = service.createSelfChannelState(entityId);
        String channelId = state.getChannelId();
        service.appendPlaylistItem(channelId, "https://example.test/1");
        service.appendPlaylistItem(channelId, "https://example.test/2");

        long revBeforeStart = state.getRevision();
        assertFalse(service.tryStartLoadedChannel(channelId, revBeforeStart - 1, 1_000L));
        assertTrue(service.tryStartLoadedChannel(channelId, revBeforeStart, 1_000L));
        assertEquals(ChannelPlaybackStatus.PLAYING, state.getPlayState().getState());

        playlistEvents.clear();
        long playingRev = state.getRevision();
        assertFalse(service.tryAdvanceOrPauseCompletedChannel(channelId, playingRev - 1, 5_000L, 6_000L));
        assertTrue(service.tryAdvanceOrPauseCompletedChannel(channelId, playingRev, 5_000L, 6_000L));
        // Duplicate completion for the old revision must not advance twice.
        assertFalse(service.tryAdvanceOrPauseCompletedChannel(channelId, playingRev, 5_000L, 6_001L));

        assertEquals(1, state.getNormalizedPlaylistCursor());
        assertEquals("https://example.test/2", state.getPlayState().getMediaUrl());
        assertEquals(List.of(channelId), playlistEvents);
        assertFalse(changeEvents.isEmpty());
    }

    @Test
    void concurrentPlaylistMutationsAreThreadSafe() throws Exception {
        var memory = new ConcurrentHashMap<String, ChannelRuntimeState>();
        var service = new MtvChannelService(null, inMemoryRepo(memory), true, 10L, 2_000L);
        var state = service.createSelfChannelState(UUID.randomUUID());
        String channelId = state.getChannelId();

        var pool = Executors.newFixedThreadPool(4);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < 4; t++) {
                int threadId = t;
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < 25; i++) {
                        service.appendPlaylistItem(channelId, "https://example.test/" + threadId + "/" + i);
                    }
                }));
            }
            for (var f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            service.shutdown();
        }

        var persisted = memory.get(channelId);
        assertNotNull(persisted);
        assertEquals(100, persisted.getPlaylist().size());
    }

    private static ChannelRepository inMemoryRepo(Map<String, ChannelRuntimeState> map) {
        return new ChannelRepository() {
            @Override public ChannelRuntimeState load(String channelId) { return map.get(channelId); }
            @Override public void save(ChannelRuntimeState state) { map.put(state.getChannelId(), state); }
            @Override public void delete(String channelId) { map.remove(channelId); }
            @Override public Collection<ChannelRuntimeState> list() { return List.copyOf(map.values()); }
        };
    }
}
