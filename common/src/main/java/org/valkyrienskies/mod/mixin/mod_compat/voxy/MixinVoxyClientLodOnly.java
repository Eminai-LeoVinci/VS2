package org.valkyrienskies.mod.mixin.mod_compat.voxy;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.mod.compat.voxy.VoxyLodOnly;

/**
 * (N44) Answer Voxy's own "draw LOD only?" switch from VS2's frame check, {@link VoxyLodOnly}.
 *
 * <p>Stock Voxy's {@code VoxyClient.disableSodiumChunkRender()} is a debug switch that always says no. In Voxy
 * 0.2.16 three places read it, all inside LevelRenderer.renderLevel:
 * <ul>
 *     <li>VoxyRenderSystem.renderOpaque: clear the cut around the loaded chunks instead of drawing it.</li>
 *     <li>VoxyRenderSystem.computeProjectionMat: near plane 0.1. MixinVoxyRenderSystem keeps the normal one
 *     with Voxy's shaderpack pipeline and makes it 4 blocks with the plain one.</li>
 *     <li>Voxy's MixinDefaultChunkRenderer: cancel every Sodium terrain draw, Voxy's LOD still drawn in the
 *     cutout pass. Not in the Iris shadow pass: VoxyLodOnly answers no there.</li>
 * </ul>
 *
 * <p>Pseudo and string-targeted, so VS2 has no compile or runtime dependency on Voxy, and non-required, so a
 * Voxy without this method is a silent no-op. VoxyLodOnly logs the first yes once, as proof the hook is live.
 */
@Pseudo
@Mixin(targets = "me.cortex.voxy.client.VoxyClient", remap = false)
public abstract class MixinVoxyClientLodOnly {

    @Inject(method = "disableSodiumChunkRender", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void valkyrienskies$lodOnlyOutsideLoadedChunks(final CallbackInfoReturnable<Boolean> cir) {
        if (VoxyLodOnly.answerVoxy()) {
            cir.setReturnValue(true);
        }
    }
}
