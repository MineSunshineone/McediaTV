package top.tobyprime.mcedia_mtv_plugin.channel;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AudienceSessionManagerTest {

    @Test
    void tracksActiveChannelsSubscribersAndSummary() {
        var manager = new AudienceSessionManager();
        manager.setActiveTimeoutMs(10_000L);

        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();

        manager.subscribe(p1, "ch:1", 1_000L);
        manager.subscribe(p2, "ch:1", 2_000L);
        manager.subscribe(p1, "ch:stale", 1_000L);

        manager.touch(p1, "ch:1", 3L, true, false, false, false, 60_000L, 5_000L);
        manager.touch(p2, "ch:1", 3L, true, true, false, false, 60_000L, 6_000L);

        assertEquals(2, manager.getSubscriberIds("ch:1").size());
        assertEquals(2, manager.countAudience("ch:1", 10_000L));
        assertEquals(List.of("ch:1"), manager.getActiveChannelIds(12_000L));

        var summary = manager.summarize("ch:1", 3L, 10_000L);
        assertEquals(60_000L, summary.resolvedDurationMs());
        assertTrue(summary.majorityLoaded());
        assertFalse(summary.completed());
        assertFalse(summary.majoritySuspended());

        var pruned = manager.pruneExpired(12_000L);
        assertEquals(List.of("ch:stale"), pruned);
        assertTrue(manager.getSubscriberIds("ch:stale").isEmpty());
    }
}
