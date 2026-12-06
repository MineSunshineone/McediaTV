package top.tobyprime.mcedia_mtv.client.worldui;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import top.tobyprime.mcedia_mtv.client.metadata.MtvCoverTextureRegistry;
import top.tobyprime.mcedia_mtv.client.metadata.MtvMediaCover;
import top.tobyprime.mcedia_mtv.client.metadata.MtvMediaCoverCache;

import java.io.ByteArrayInputStream;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Render-thread bridge from the bounded Cover byte cache to dynamic textures.
 * Reuses a fixed pool of dynamic texture IDs so memoized RenderType caches stay bounded.
 */
final class MtvWorldUiCoverTextures {
    private static final Logger LOGGER = LoggerFactory.getLogger(MtvWorldUiCoverTextures.class);
    private static final int CAPACITY = 64;
    private static final Set<String> LOGGED_COVER_PROBLEMS = ConcurrentHashMap.newKeySet();
    private static final ArrayDeque<Identifier> FREE_SLOTS = createSlotPool(CAPACITY + 1);
    private static final MtvCoverTextureRegistry<CoverTexture> TEXTURES = new MtvCoverTextureRegistry<>(CAPACITY,
            MtvWorldUiCoverTextures::releaseEntry);

    record CoverTexture(Identifier textureId, int width, int height) { }

    private MtvWorldUiCoverTextures() { }

    static Identifier texture(String coverUrl) {
        CoverTexture entry = coverTexture(coverUrl);
        return entry == null ? null : entry.textureId();
    }

    static CoverTexture coverTexture(String coverUrl) {
        if (coverUrl == null || coverUrl.isBlank()) {
            return null;
        }
        String normalizedUrl = coverUrl.trim();
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || !minecraft.isSameThread()) {
            return null;
        }
        CoverTexture existing = TEXTURES.get(normalizedUrl);
        if (existing != null) {
            return existing;
        }
        MtvMediaCover cover = MtvMediaCoverCache.getInstance().cached(normalizedUrl);
        if (cover == null) {
            // Still loading or never requested; the download layer logs its own result.
            return null;
        }
        if (cover.status() != MtvMediaCover.Status.RESOLVED) {
            if (LOGGED_COVER_PROBLEMS.add(normalizedUrl)) {
                LOGGER.debug("MTV cover unusable: url={}, reason={}", normalizedUrl, cover.errorReason());
            }
            return null;
        }
        Identifier slotId = FREE_SLOTS.pollFirst();
        if (slotId == null) {
            return null;
        }
        NativeImage image = null;
        boolean registered = false;
        try (var input = new ByteArrayInputStream(cover.bytes())) {
            image = NativeImage.read(input);
            int width = cover.width() > 0 ? cover.width() : image.getWidth();
            int height = cover.height() > 0 ? cover.height() : image.getHeight();
            minecraft.getTextureManager().register(slotId, new DynamicTexture(() -> "mtv-world-ui-cover", image));
            registered = true;
            CoverTexture entry = new CoverTexture(slotId, width, height);
            TEXTURES.put(cover.url(), entry);
            return entry;
        } catch (Exception e) {
            if (image != null && !registered) {
                image.close();
            }
            if (!registered) {
                FREE_SLOTS.addFirst(slotId);
            } else {
                releaseTextureId(slotId);
            }
            if (LOGGED_COVER_PROBLEMS.add(normalizedUrl)) {
                LOGGER.info("MTV cover texture creation failed: url={}, reason={}", normalizedUrl, String.valueOf(e.getMessage()));
            }
            return null;
        }
    }

    static void clear() {
        LOGGED_COVER_PROBLEMS.clear();
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return;
        }
        if (minecraft.isSameThread()) {
            TEXTURES.clear();
        } else {
            minecraft.execute(TEXTURES::clear);
        }
    }

    private static ArrayDeque<Identifier> createSlotPool(int count) {
        var pool = new ArrayDeque<Identifier>(count);
        for (int i = 0; i < count; i++) {
            pool.addLast(Identifier.fromNamespaceAndPath("mcedia_mtv", "dynamic/world_ui_cover_" + i));
        }
        return pool;
    }

    private static void releaseEntry(CoverTexture entry) {
        releaseTextureId(entry.textureId());
    }

    private static void releaseTextureId(Identifier textureId) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft != null && minecraft.getTextureManager() != null) {
            minecraft.getTextureManager().release(textureId);
        }
        FREE_SLOTS.addLast(textureId);
    }
}
