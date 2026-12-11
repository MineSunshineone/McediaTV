package top.tobyprime.mcedia_mtv_plugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import top.tobyprime.mcedia_mtv_plugin.bilibili.BilibiliMultiPartService;
import top.tobyprime.mcedia_mtv_plugin.channel.HudBindingService;
import top.tobyprime.mcedia_mtv_plugin.channel.MigrationHelper;
import top.tobyprime.mcedia_mtv_plugin.channel.MtvChannelNetworkService;
import top.tobyprime.mcedia_mtv_plugin.channel.SqLiteChannelRepository;
import top.tobyprime.mcedia_mtv_plugin.command.MtvCommand;
import top.tobyprime.mcedia_mtv_plugin.controller.MtvPeripheralController;
import top.tobyprime.mcedia_mtv_plugin.controller.MtvPlaybackController;
import top.tobyprime.mcedia_mtv_plugin.gui.MtvGui;
import top.tobyprime.mcedia_mtv_plugin.listener.MtvChatListener;
import top.tobyprime.mcedia_mtv_plugin.listener.MtvGuiListener;
import top.tobyprime.mcedia_mtv_plugin.listener.MtvRemoteControlListener;
import top.tobyprime.mcedia_mtv_plugin.manager.MtvPlayerManager;
import top.tobyprime.mcedia_mtv_plugin.selector.MtvPlayerSelector;

public final class McediaMtvPlugin extends JavaPlugin {
    private static final long AUDIENCE_TIMEOUT_MS = 30_000L;
    public static final long CHANNEL_SYNC_INTERVAL_TICKS = 200L;

    private MtvPlayerManager manager;
    private MtvGui gui;
    private MtvChannelNetworkService networkService;
    private HudBindingService hudBindingService;
    private BilibiliMultiPartService multiPartService;
    private ScheduledTask audiencePruneTask;
    private ScheduledTask channelSyncTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.manager = new MtvPlayerManager(this);
        var channelService = manager.getChannelService();

        // One-time migration from JSON filesystem storage to SQLite
        var repo = channelService.getRepository();
        if (repo instanceof SqLiteChannelRepository sqliteRepo) {
            MigrationHelper.migrateIfNeeded(this, sqliteRepo);
        }

        channelService.loadPersistedStates();
        channelService.getAudienceSessionManager().setActiveTimeoutMs(AUDIENCE_TIMEOUT_MS);
        this.networkService = new MtvChannelNetworkService(this, channelService);
        manager.setPlayerStateChangeListener(networkService::publishControlState);
        manager.setPlayerRemovedListener(networkService::onMtvRemoved);
        channelService.setChangeListener(networkService::publishSnapshot);
        channelService.setPlaylistChangeListener(networkService::publishPlaylistManifest);
        channelService.setRemoveListener(networkService::invalidateChannel);

        this.hudBindingService = new HudBindingService(this);
        this.multiPartService = new BilibiliMultiPartService(getConfig().getString("bilibili.cookie", ""));
        this.networkService.setMultiPartService(multiPartService);

        var controller = new MtvPeripheralController(manager);
        var playbackController = new MtvPlaybackController(manager);
        var selector = new MtvPlayerSelector(this, manager);
        this.gui = new MtvGui(this, manager, controller, playbackController, selector, hudBindingService, multiPartService);
        this.multiPartService.setPartsUpdatedListener(bvid -> {
            var currentGui = this.gui;
            if (currentGui != null) {
                currentGui.refreshPlayersViewingMultiPart(bvid);
            }
        });

        var mtvCommand = new MtvCommand(gui);
        var command = getCommand("mtv");
        if (command == null) {
            throw new IllegalStateException("未在 plugin.yml 中声明 /mtv 命令");
        }
        command.setExecutor(mtvCommand);
        command.setTabCompleter(mtvCommand);

        this.audiencePruneTask = getServer().getGlobalRegionScheduler().runAtFixedRate(this, task -> {
            long nowMs = System.currentTimeMillis();
            channelService.getAudienceSessionManager().pruneExpired(nowMs);
            channelService.advanceLoadingChannels(nowMs);
        }, 20L, 20L);
        this.channelSyncTask = getServer().getGlobalRegionScheduler().runAtFixedRate(this, task ->
                        networkService.publishPeriodicUpdates(),
                CHANNEL_SYNC_INTERVAL_TICKS, CHANNEL_SYNC_INTERVAL_TICKS);

        PluginManager pluginManager = getServer().getPluginManager();
        pluginManager.registerEvents(networkService, this);
        pluginManager.registerEvents(new MtvGuiListener(gui), this);
        pluginManager.registerEvents(new MtvRemoteControlListener(gui), this);
        pluginManager.registerEvents(new MtvChatListener(this, gui), this);
        pluginManager.registerEvents(hudBindingService, this);
    }

    @Override
    public void onDisable() {
        var currentManager = this.manager;
        if (audiencePruneTask != null) {
            try {
                audiencePruneTask.cancel();
            } catch (Exception e) {
                getLogger().warning("Failed to cancel audience prune task: " + e.getMessage());
            }
            audiencePruneTask = null;
        }
        if (channelSyncTask != null) {
            try {
                channelSyncTask.cancel();
            } catch (Exception e) {
                getLogger().warning("Failed to cancel channel sync task: " + e.getMessage());
            }
            channelSyncTask = null;
        }
        if (currentManager != null) {
            currentManager.getChannelService().setChangeListener(null);
            currentManager.getChannelService().setPlaylistChangeListener(null);
            currentManager.getChannelService().setRemoveListener(null);
            currentManager.setPlayerStateChangeListener(null);
            currentManager.setPlayerRemovedListener(null);
        }
        if (hudBindingService != null) {
            hudBindingService.shutdown();
            hudBindingService = null;
        }
        if (networkService != null) {
            try {
                networkService.shutdown();
            } catch (Exception e) {
                getLogger().warning("Failed to shut down MTV network service: " + e.getMessage());
            }
            networkService = null;
        }
        if (gui != null) {
            try {
                gui.shutdown();
            } catch (Exception e) {
                getLogger().warning("Failed to shut down MTV GUI: " + e.getMessage());
            }
            gui = null;
        }
        if (multiPartService != null) {
            try {
                multiPartService.shutdown();
            } catch (Exception e) {
                getLogger().warning("Failed to shut down Bilibili multi-part service: " + e.getMessage());
            }
            multiPartService = null;
        }
        if (currentManager != null) {
            try {
                currentManager.getChannelService().shutdown();
            } catch (Exception e) {
                getLogger().warning("Failed to shut down MTV channel service: " + e.getMessage());
            }
            // Close SQLite connection after write-behind flush completes (or times out).
            var repo = currentManager.getChannelService().getRepository();
            if (repo instanceof SqLiteChannelRepository sqliteRepo) {
                try {
                    sqliteRepo.close();
                } catch (Exception e) {
                    getLogger().warning("Failed to close SQLite connection: " + e.getMessage());
                }
            }
            manager = null;
        }
    }

}
