package top.tobyprime.mcedia_mtv.client.worldui;

import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import top.tobyprime.mcedia_core.client.renderer.McediaRenderer;
import top.tobyprime.mcedia_core.client.renderer.PlayerScreenEntityRenderer;
import top.tobyprime.mcedia_mtv.client.entityplayer.EntityPlayerManager;
import top.tobyprime.mcedia_mtv.client.entityplayer.MtvScreenPeripheral;

/** 26.3 entry shim: hooks the level render pass and submits the video layer; all control drawing lives in {@link WorldUiRenderer}. */
public final class MtvWorldUiRenderer {
    private static final PlayerScreenEntityRenderer.State REUSABLE_VIDEO_STATE = PlayerScreenEntityRenderer.createRenderState();
    private static boolean initialized;

    private MtvWorldUiRenderer() { }

    public static WorldUiPresentationState presentation() {
        return WorldUiRenderer.presentation();
    }

    public static void initialize() {
        if (initialized) return;
        initialized = true;
        WorldUiRenderer.initializeResources();
        // 26.2+ prepares the feature frame before passes execute; AFTER_SOLID_FEATURES submits would land one frame late.
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> {
            var screens = EntityPlayerManager.getInstance().worldUiScreens();
            if (screens.isEmpty()) return;
            Vec3 position = context.levelState().cameraRenderState.pos;
            var collector = context.submitNodeCollector();
            var pose = context.poseStack();
            var cameraRenderState = context.levelState().cameraRenderState;
            var frustum = McediaRenderer.get().getCurrentFrustum();
            for (var screen : screens) {
                var peripheral = screen.peripheral();
                if (!peripheral.isAlive()) continue;
                if (frustum != null && !peripheral.isVisible(frustum)) continue;
                submitVideoLayer(collector, pose, cameraRenderState, position, peripheral);
                WorldUiRenderer.drawControls(collector, pose, position, screen);
            }
        });
    }

    /** Submits the media screen layer (video, danmaku, status); needs the version-specific camera state. */
    private static void submitVideoLayer(SubmitNodeCollector collector, PoseStack pose, CameraRenderState cameraRenderState,
                                         Vec3 camera, MtvScreenPeripheral peripheral) {
        var state = REUSABLE_VIDEO_STATE;
        WorldUiRenderer.fillVideoState(peripheral, state);
        var pos = peripheral.getPosition();
        pose.pushPose();
        try {
            pose.translate(pos.x - camera.x, pos.y - camera.y, pos.z - camera.z);
            PlayerScreenEntityRenderer.submit(state, pose, collector, cameraRenderState);
        } finally {
            pose.popPose();
            // Clear transient references so media/danmaku sessions are never retained across frames.
            state.media = null;
            state.danmakuSession = null;
            state.statusText = null;
            state.errorMessage = null;
            state.textureId = null;
            state.backgroundTextureId = null;
        }
    }
}
