package top.tobyprime.mcedia_mtv.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import top.tobyprime.mcedia.runtime.NativeRuntime;
import top.tobyprime.mcedia_mtv.client.channel.ClientChannelPlaybackManager;
import top.tobyprime.mcedia_mtv.client.channel.MtvClientChannelPayloads;
import top.tobyprime.mcedia_mtv.client.channel.worldui.WorldUiCapabilityState;
import top.tobyprime.mcedia_mtv.client.channel.worldui.WorldUiControlSender;
import top.tobyprime.mcedia_mtv.client.channel.worldui.WorldUiControlStateCache;
import top.tobyprime.mcedia_mtv.client.channel.worldui.WorldUiPlaylistCache;
import top.tobyprime.mcedia_mtv.client.command.MtvHudCommand;
import top.tobyprime.mcedia_mtv.client.entityplayer.EntityPlayerManager;
import top.tobyprime.mcedia_mtv.client.metadata.MtvMediaCoverCache;
import top.tobyprime.mcedia_mtv.client.metadata.MtvMediaMetadataCache;
import top.tobyprime.mcedia_mtv.client.worldui.MtvWorldUiInputHook;
import top.tobyprime.mcedia_mtv.client.worldui.MtvWorldUiRenderResources;
import top.tobyprime.mcedia_mtv.client.worldui.MtvWorldUiRenderer;
import top.tobyprime.mcedia_mtv.client.worldui.WorldUiAddMediaModel;

public class EntityPlayerClientEntryPoint implements ClientModInitializer {
    private static final String NATIVE_VERSION = "1.3.3";
    private static final String NATIVE_DOWNLOAD_BASE =
            "https://github.com/tobyprime/McediaTV/releases/download/v1.4.8";
    private boolean nativeNoticeShown;

    @Override
    public void onInitializeClient() {
        MtvClientChannelPayloads.register();
        ClientChannelPlaybackManager.getInstance().clear();
        MtvHudCommand.register();
        EntityPlayerManager.getInstance().onInitialize();
        MtvWorldUiRenderer.initialize();
        MtvWorldUiInputHook.initialize();

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            EntityPlayerManager.getInstance().shutdown();
            WorldUiCapabilityState.getInstance().clear();
            WorldUiControlSender.getInstance().clearResult();
            WorldUiPlaylistCache.getInstance().clear();
            WorldUiControlStateCache.getInstance().clear();
            MtvWorldUiRenderResources.getInstance().clear();
            MtvMediaMetadataCache.shutdown();
            MtvMediaCoverCache.shutdown();
            WorldUiAddMediaModel.shutdown();
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            HudChannelPlayer.getInstance().onClientTick();
            if (!nativeNoticeShown) {
                nativeNoticeShown = true;
                NativeRuntime.configure(FabricLoader.getInstance().getGameDir(), NATIVE_VERSION, NATIVE_DOWNLOAD_BASE, "");
                if (!NativeRuntime.isAvailable()) {
                    MtvNativeRuntimeScreen.open(client);
                }
            }
        });
    }
}
