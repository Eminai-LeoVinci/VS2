package org.valkyrienskies.mod.mixin.mod_compat.voxy;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.mod.compat.voxy.VoxyPerPixel;

/**
 * Undo the per-pixel Voxy LOD depth merge before Iris reads the depth buffer.
 *
 * <p>{@link VoxyPerPixel} merges Voxy's LOD depth into the shader depth buffer just before ship terrain draws,
 * so ships, entities and block entities depth-test against LOD hills. Iris's renderLevel inject at the
 * "translucent" profiler swap then calls {@code beginHand} (samples the centre depth for depth of field and
 * copies depthtex2), renders the solid hand, and calls {@code beginTranslucents} (copies depthtex1 and runs the
 * deferred passes). The merge is undone at the head of {@code beginHand}, before the first of those reads, so
 * none of the shaderpack's own passes ever see LOD depth. The {@code beginTranslucents} hook is a backup for a
 * pipeline that skips {@code beginHand}; restore() does nothing the second time in a frame.
 *
 * <p>String-targeted with no compile or runtime dependency on Iris, and non-required, so this is a silent no-op
 * without Iris, where the merge never runs either (Voxy writes LOD depth itself when no shaderpack is active).
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.IrisRenderingPipeline", remap = false)
public abstract class MixinIrisLodDepthRestore {

    @Inject(method = "beginHand", at = @At("HEAD"), require = 0, remap = false)
    private void valkyrienskies$restoreLodDepthBeforeHand(final CallbackInfo ci) {
        VoxyPerPixel.restore();
    }

    @Inject(method = "beginTranslucents", at = @At("HEAD"), require = 0, remap = false)
    private void valkyrienskies$restoreLodDepthBeforeTranslucents(final CallbackInfo ci) {
        VoxyPerPixel.restore();
    }
}
