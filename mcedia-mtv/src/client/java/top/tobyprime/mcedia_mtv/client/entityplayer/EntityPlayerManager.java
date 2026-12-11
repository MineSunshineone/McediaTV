package top.tobyprime.mcedia_mtv.client.entityplayer;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.Display;
import net.minecraft.world.item.component.CustomData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia_mtv.client.HudChannelPlayer;
import top.tobyprime.mcedia_mtv.client.channel.ClientChannelPlaybackManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

public final class EntityPlayerManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(EntityPlayerManager.class);
    private static final EntityPlayerManager INSTANCE = new EntityPlayerManager();
    private static final int MAX_CUSTOM_DATA_PROBE_CACHE_SIZE = 256;

    public static final String PLAYER_TAG = "mcedia_mtv";
    public static final String LEGACY_PLAYER_TAG = "mcedia_interaction_player";
    public static final String CONFIG_KEY = "mcedia_mtv";
    public static final String LEGACY_CONFIG_KEY = "mcedia_interaction_player";
    public static final String ENTITY_CONFIG_KEY = "entity_config";

    private static final Object PROBE_CACHE_LOCK = new Object();
    private static final IdentityHashMap<CustomData, Boolean> CUSTOM_DATA_CONFIG_CACHE = new IdentityHashMap<>();

    private static final int SCAN_INTERVAL_IDLE_TICKS = 2;
    private static final int SCAN_INTERVAL_ACTIVE_TICKS = 5;

    private final Map<Display.ItemDisplay, EntityPlayerHandle> activePlayers = new HashMap<>();
    private ClientLevel currentLevel;
    private int scanTickCounter;
    private boolean initialized;

    private record ConfigProbe(boolean emptyItemStack, boolean missingCustomData, boolean missingConfigCompound) {
    }

    public static EntityPlayerManager getInstance() {
        return INSTANCE;
    }

    private EntityPlayerManager() {
    }

    public void onInitialize() {
        if (initialized) {
            return;
        }
        initialized = true;
        LOGGER.debug("EntityPlayerManager initialized");
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> onDisconnectOrStop("disconnect"));
    }

    /** Called on client shutdown so hosts, peripherals, and channel sessions are torn down immediately. */
    public void shutdown() {
        onDisconnectOrStop("client stopping");
    }

    private void onDisconnectOrStop(String reason) {
        clearAll(false, reason);
        HudChannelPlayer.getInstance().cleanup();
        ClientChannelPlaybackManager.getInstance().clear();
        currentLevel = null;
        clearProbeCache();
    }

    public List<EntityPlayerHandle.WorldUiScreen> worldUiScreens() {
        int size = activePlayers.size();
        if (size == 0) {
            return List.of();
        }
        if (size == 1) {
            return activePlayers.values().iterator().next().worldUiScreens();
        }
        var screens = new ArrayList<EntityPlayerHandle.WorldUiScreen>(size);
        for (var handle : activePlayers.values()) {
            screens.addAll(handle.worldUiScreens());
        }
        return screens;
    }

    /** Fast, zero-copy per-frame check used by {@code MixinItemDisplayRenderer} and entity scanning. */
    public static boolean isMcediaDisplay(Display.ItemDisplay display) {
        return hasPlayerConfig(display);
    }

    private void onClientTick(Minecraft client) {
        var level = client.level;
        if (level != currentLevel) {
            clearAll(level != null, "level changed");
            clearProbeCache();
            currentLevel = level;
            scanTickCounter = 0;
            return;
        }
        if (level == null) return;

        int scanInterval = activePlayers.isEmpty() ? SCAN_INTERVAL_IDLE_TICKS : SCAN_INTERVAL_ACTIVE_TICKS;
        if (scanTickCounter++ % scanInterval == 0) {
            scanForPlayers(level);
        }
        ClientChannelPlaybackManager.getInstance().onClientTick(client);

        var iterator = activePlayers.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var display = entry.getKey();
            var handle = entry.getValue();

            if (display.isRemoved()) {
                LOGGER.info("Destroy MTV handle because host display was removed: entityId={}, uuid={}, removalReason={}", display.getId(), display.getUUID(), display.getRemovalReason());
                handle.destroy("host display removed");
                iterator.remove();
                continue;
            }

            if (!hasPlayerConfig(display)) {
                var probe = probeConfig(display);
                LOGGER.info(
                        "Destroy MTV handle because host display config is unavailable: entityId={}, uuid={}, emptyItemStack={}, missingCustomData={}, missingConfigCompound={}",
                        display.getId(),
                        display.getUUID(),
                        probe.emptyItemStack(),
                        probe.missingCustomData(),
                        probe.missingConfigCompound()
                );
                handle.destroy("host display config unavailable");
                iterator.remove();
                continue;
            }

            handle.tick();
        }
    }

    private void scanForPlayers(ClientLevel level) {
        for (var entity : level.entitiesForRendering()) {
            if (!(entity instanceof Display.ItemDisplay display)) {
                continue;
            }
            if (display.isRemoved() || activePlayers.containsKey(display)) {
                continue;
            }
            if (!hasPlayerConfig(display)) {
                continue;
            }

            LOGGER.info("Track MTV host display: entityId={}, uuid={}, pos={}", display.getId(), display.getUUID(), display.position());
            var handle = new EntityPlayerHandle(display);
            activePlayers.put(display, handle);
        }
    }

    private static boolean hasPlayerConfig(Display.ItemDisplay display) {
        var itemStack = display.getSlot(0).get();
        if (itemStack.isEmpty()) {
            return false;
        }
        var customData = itemStack.get(DataComponents.CUSTOM_DATA);
        if (customData == null || customData.isEmpty()) {
            return false;
        }
        return hasPlayerConfigCompound(customData);
    }

    private static boolean hasPlayerConfigCompound(CustomData customData) {
        synchronized (PROBE_CACHE_LOCK) {
            Boolean cached = CUSTOM_DATA_CONFIG_CACHE.get(customData);
            if (cached != null) {
                return cached;
            }
        }
        var tag = customData.copyTag();
        boolean hasConfigCompound = tag.contains(ENTITY_CONFIG_KEY) || tag.contains(CONFIG_KEY) || tag.contains(LEGACY_CONFIG_KEY);
        synchronized (PROBE_CACHE_LOCK) {
            if (CUSTOM_DATA_CONFIG_CACHE.size() >= MAX_CUSTOM_DATA_PROBE_CACHE_SIZE) {
                CUSTOM_DATA_CONFIG_CACHE.clear();
            }
            CUSTOM_DATA_CONFIG_CACHE.put(customData, hasConfigCompound);
        }
        return hasConfigCompound;
    }

    private static ConfigProbe probeConfig(Display.ItemDisplay display) {
        var itemStack = display.getSlot(0).get();
        if (itemStack.isEmpty()) {
            return new ConfigProbe(true, true, true);
        }
        var customData = itemStack.get(DataComponents.CUSTOM_DATA);
        if (customData == null || customData.isEmpty()) {
            return new ConfigProbe(false, true, true);
        }
        boolean hasConfigCompound = hasPlayerConfigCompound(customData);
        return new ConfigProbe(false, false, !hasConfigCompound);
    }

    private static void clearProbeCache() {
        synchronized (PROBE_CACHE_LOCK) {
            CUSTOM_DATA_CONFIG_CACHE.clear();
        }
    }

    private void clearAll(boolean notifyServer, String reason) {
        for (var handle : activePlayers.values()) {
            handle.destroy("manager clearAll (" + reason + ")", notifyServer);
        }
        activePlayers.clear();
        LOGGER.debug("Cleared all item display players: reason={}", reason);
    }
}
