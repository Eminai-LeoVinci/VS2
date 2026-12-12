package org.valkyrienskies.mod.mixin.mod_compat.voxy;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.mod.compat.voxy.VoxyGbufferBridge;
import org.valkyrienskies.mod.compat.voxy.VoxyLodOnly;

/**
 * Capture Iris's gbuffer framebuffer id for the per-pixel ship/LOD occlusion fix.
 *
 * <p>String-targeted (no compile/runtime dependency on Voxy); only applies when Voxy is installed,
 * and is non-required so its absence is a silent no-op. Voxy's {@code renderOpaque} runs during
 * Sodium's chunk pass with Iris's gbuffer framebuffer bound, so the currently-bound draw framebuffer
 * here is exactly the gbuffer VS2's hull is later drawn into -- the one framebuffer VS2 can't read at
 * any of its own hooks (Blaze3D unbinds between encoder passes). We stash it for {@link VoxyPerPixel}.
 *
 * <p>This may also fire for a shadow-pass invocation (wrong, smaller framebuffer); the main pass runs
 * after the shadow pass each frame, so the last capture before the hull draw is the correct gbuffer.
 * {@code VoxyPerPixel} additionally validates the framebuffer's depth size against the render size, so
 * a stale/shadow capture can never be used.
 *
 * <p>(N44) It also keeps Voxy's normal near plane while VS2 has Voxy drawing LOD only with Voxy's shaderpack
 * pipeline, and makes it 4 blocks instead of Voxy's 0.1 with the plain one. See {@code VoxyLodOnly.projectionLodOnly}
 * and {@code VoxyLodOnly.lodOnlyNearPlane}.
 */
@Mixin(targets = "me.cortex.voxy.client.core.VoxyRenderSystem", remap = false)
public abstract class MixinVoxyRenderSystem {

    @Inject(method = "renderOpaque", at = @At("HEAD"), require = 0, remap = false)
    private void valkyrienskies$captureGbufferFbo(final CallbackInfo ci) {
        VoxyGbufferBridge.captureGbufferFbo(GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING));
    }

    // (N44) computeProjectionMat reads Voxy's LOD-only switch to pick a 0.1 near plane. Hand it the answer
    // VoxyLodOnly gives for the projection. That keeps the normal near plane while VS2 holds LOD only on with
    // Voxy's shaderpack pipeline. Non-required: VoxyLodOnly logs a one-shot near plane line when it runs.
    @ModifyExpressionValue(method = "computeProjectionMat", at = @At(value = "INVOKE",
        target = "Lme/cortex/voxy/client/VoxyClient;disableSodiumChunkRender()Z", remap = false),
        require = 0, remap = false)
    private static boolean valkyrienskies$keepNearPlane(final boolean lodOnly) {
        return VoxyLodOnly.projectionLodOnly(lodOnly);
    }

    // (N44) The near plane on that LOD only branch, which only Voxy's plain pipeline takes. VoxyLodOnly makes it 4
    // blocks instead of Voxy's 0.1, so Voxy's far depth stays fine. Non-required: VoxyLodOnly logs a one-shot line
    // when it runs, and without it Voxy keeps its 0.1.
    @ModifyConstant(method = "computeProjectionMat", constant = @Constant(floatValue = 0.1f), require = 0,
        remap = false)
    private static float valkyrienskies$lodOnlyNearPlane(final float voxyNear) {
        return VoxyLodOnly.lodOnlyNearPlane(voxyNear);
    }
}
