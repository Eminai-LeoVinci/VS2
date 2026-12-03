package org.valkyrienskies.mod.fabric.mixin.compat.sodium;

import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.mod.mixinducks.mod_compat.sodium.ShipOpaqueDrawOrderDuck;

/**
 * VS-VOXY-ORDER: brackets every Sodium {@code drawChunkLayer} call so ship opaque terrain held back by
 * MixinRenderSectionManager is drawn at the END of the call, after Voxy's LOD pass.
 *
 * <p>priority 1500 is load-bearing: Voxy renders its LOD from its own {@code drawChunkLayer} TAIL inject at
 * the default priority (1000). Mixin applies lower priorities first and each TAIL callback is inserted just
 * before the final return, so ours runs AFTER Voxy's -- i.e. once the LOD (and, without shaders, its depth)
 * is in the framebuffer. The handlers take only the CallbackInfo, so no descriptor naming a Minecraft type
 * is involved (that is what broke Voxy's own hook under remap=false).
 */
@Mixin(value = SodiumWorldRenderer.class, remap = false, priority = 1500)
public abstract class MixinSodiumWorldRendererShipOrder {

    @Shadow
    private RenderSectionManager renderSectionManager;

    @Inject(method = "drawChunkLayer", at = @At("HEAD"))
    private void vs$beginShipDrawOrder(final CallbackInfo ci) {
        if (this.renderSectionManager instanceof ShipOpaqueDrawOrderDuck) {
            ((ShipOpaqueDrawOrderDuck) this.renderSectionManager).vs_beginChunkLayer();
        }
    }

    @Inject(method = "drawChunkLayer", at = @At("TAIL"))
    private void vs$drawDeferredShipOpaque(final CallbackInfo ci) {
        if (this.renderSectionManager instanceof ShipOpaqueDrawOrderDuck) {
            ((ShipOpaqueDrawOrderDuck) this.renderSectionManager).vs_endChunkLayer();
        }
    }
}
