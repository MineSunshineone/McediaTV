package top.tobyprime.mcedia_mtv.client.mixin;

import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.entity.state.ItemDisplayEntityRenderState;
import net.minecraft.world.entity.Display.ItemDisplay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.tobyprime.mcedia_mtv.client.entityplayer.EntityPlayerManager;

@Mixin(DisplayRenderer.ItemDisplayRenderer.class)
public class MixinItemDisplayRenderer {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void clearItemForMcediaDisplay(ItemDisplay entity, ItemDisplayEntityRenderState state, float partialTicks, CallbackInfo ci) {
        if (EntityPlayerManager.isMcediaDisplay(entity)) {
            state.item.clear();
        }
    }
}
