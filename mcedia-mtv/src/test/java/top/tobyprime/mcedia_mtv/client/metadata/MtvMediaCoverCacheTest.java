package top.tobyprime.mcedia_mtv.client.metadata;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MtvMediaCoverCacheTest {
    private static final Executor DIRECT = Runnable::run;

    @Test
    void decodesValidImageAndPreservesDimensions() throws Exception {
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB);
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);

        var cover = MtvMediaCoverCache.decode("https://example.test/cover.png", output.toByteArray());

        assertEquals(MtvMediaCover.Status.RESOLVED, cover.status());
        assertEquals(3, cover.width());
        assertEquals(2, cover.height());
    }

    @Test
    void reEncodesJpegCoversAsPngSoMinecraftCanLoadThem() throws Exception {
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", output);

        var cover = MtvMediaCoverCache.decode("https://example.test/cover.jpg", output.toByteArray());

        assertEquals(MtvMediaCover.Status.RESOLVED, cover.status());
        byte[] bytes = cover.bytes();
        assertEquals(0x89, bytes[0] & 0xFF);
        assertEquals('P', bytes[1]);
        assertEquals('N', bytes[2]);
        assertEquals('G', bytes[3]);
    }

    @Test
    void downscalesOversizedCoversToTheDimensionLimit() throws Exception {
        var image = new BufferedImage(3000, 2000, BufferedImage.TYPE_INT_RGB);
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", output);

        var cover = MtvMediaCoverCache.decode("https://example.test/cover-large.jpg", output.toByteArray());

        assertEquals(MtvMediaCover.Status.RESOLVED, cover.status());
        assertEquals(1024, cover.width());
        assertEquals(683, cover.height());
    }

    @Test
    void rejectsNonImageBytes() {
        assertThrows(Exception.class, () -> MtvMediaCoverCache.decode("https://example.test/cover", new byte[] {1, 2, 3}));
    }

    @Test
    void blankUrlFailsWithoutStartingARequest() {
        var cache = new MtvMediaCoverCache(2, DIRECT);
        var result = cache.loadAsync(" ").join();
        assertEquals(MtvMediaCover.Status.FAILED, result.status());
    }

    @Test
    void clearCancelsQueuedCoverDownloadBeforeItStarts() {
        var queued = new ArrayList<Runnable>();
        var cache = new MtvMediaCoverCache(2, queued::add);

        var future = cache.loadAsync("ftp://unsupported.example/cover.png");
        cache.clear();
        assertEquals(1, queued.size());
        queued.getFirst().run();

        var result = future.join();
        assertEquals(MtvMediaCover.Status.FAILED, result.status());
        assertEquals("cover request cancelled", result.errorReason());
        assertNull(cache.cached("ftp://unsupported.example/cover.png"));
    }

    @Test
    void rejectedExecutorDoesNotLeakInFlightEntry() {
        var attempts = new AtomicInteger();
        Executor rejectingOnce = task -> {
            if (attempts.getAndIncrement() == 0) {
                throw new RejectedExecutionException("executor stopped");
            }
            task.run();
        };
        var cache = new MtvMediaCoverCache(2, rejectingOnce);

        var first = cache.loadAsync("ftp://unsupported.example/retry.png").join();
        assertEquals(MtvMediaCover.Status.FAILED, first.status());

        var second = cache.loadAsync("ftp://unsupported.example/retry.png").join();
        assertEquals(MtvMediaCover.Status.FAILED, second.status());
        assertEquals("cover scheme is unsupported", second.errorReason());
    }
}
