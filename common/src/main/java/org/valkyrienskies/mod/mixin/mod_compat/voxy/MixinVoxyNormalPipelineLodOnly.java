package org.valkyrienskies.mod.mixin.mod_compat.voxy;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.mod.compat.voxy.VoxyLodOnlyWater;

/**
 * (N44, no shaderpack) Keep Voxy's LOD water out of the depth VS2 draws ships against while Voxy draws LOD only.
 * See {@link VoxyLodOnlyWater}.
 *
 * <p>Voxy 0.2.16's plain pipeline (NormalRenderPipeline, used without a shaderpack), in the order
 * AbstractRenderPipeline.runPipeline calls it:
 * <ul>
 *     <li>the opaque LOD, then postOpaquePreTranslucent: shading (SSAO), and bind the framebuffer the water is drawn
 *     into. VS2 copies the depth at its end.</li>
 *     <li>renderTranslucent: the LOD water, with depth writes on.</li>
 *     <li>finish: transformBlitDepth blits the LOD colour and depth into the main framebuffer, all Voxy's own. Right
 *     after it VS2 writes the copy into the main depth wherever the copy has opaque LOD farther back, so the seabed's
 *     depth lies under the water. Voxy's fog gate skips both.</li>
 *     <li>free, when Voxy drops the pipeline: VS2 deletes its copy.</li>
 * </ul>
 *
 * <p>Pseudo and string-targeted, so VS2 has no compile or runtime dependency on Voxy, and non-required, so a Voxy
 * without these methods is a silent no-op. VoxyLodOnly only uses LOD only with this pipeline once both of the
 * first two hooks were seen running, and VoxyLodOnlyWater logs the first merge once.
 */
@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.NormalRenderPipeline", remap = false)
public abstract class MixinVoxyNormalPipelineLodOnly {

    @Inject(method = "postOpaquePreTranslucent", at = @At("TAIL"), require = 0, remap = false)
    private void valkyrienskies$copyDepthBeforeLodWater(final CallbackInfo ci) {
        VoxyLodOnlyWater.afterOpaqueLod();
    }

    @Inject(method = "finish", at = @At(value = "INVOKE",
        target = "Lme/cortex/voxy/client/core/AbstractRenderPipeline;transformBlitDepth("
            + "Lme/cortex/voxy/client/core/rendering/post/FullscreenBlit;IILme/cortex/voxy/client/core/rendering/"
            + "Viewport;Lorg/joml/Matrix4f;)V", shift = At.Shift.AFTER, remap = false), require = 0, remap = false)
    private void valkyrienskies$seabedDepthUnderLodWater(final CallbackInfo ci) {
        VoxyLodOnlyWater.afterBlit();
    }

    @Inject(method = "free", at = @At("HEAD"), require = 0, remap = false)
    private void valkyrienskies$dropDepthCopy(final CallbackInfo ci) {
        VoxyLodOnlyWater.pipelineFreed();
    }
}
