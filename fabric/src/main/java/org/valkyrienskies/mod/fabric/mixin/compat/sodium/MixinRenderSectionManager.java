package org.valkyrienskies.mod.fabric.mixin.compat.sodium;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.logging.LogUtils;
import net.caffeinemc.mods.sodium.client.gl.device.CommandList;
import net.caffeinemc.mods.sodium.client.gl.device.RenderDevice;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.mod.common.VSClientGameUtils;
import org.valkyrienskies.mod.compat.voxy.VoxyOcclusion;
import org.valkyrienskies.mod.compat.voxy.VoxyPerPixel;
import org.valkyrienskies.mod.mixinducks.mod_compat.sodium.RenderSectionManagerDuck;
import org.valkyrienskies.mod.mixinducks.mod_compat.sodium.ShipOpaqueDrawOrderDuck;

@Mixin(value = RenderSectionManager.class, remap = false)
public class MixinRenderSectionManager implements ShipOpaqueDrawOrderDuck {

    @Shadow
    @Final
    private ChunkRenderer chunkRenderer;

    // VS-VOXY-ORDER: ship SOLID/CUTOUT draws held back to the end of the current drawChunkLayer call.
    @Unique
    private boolean vs$inChunkLayer = false;
    @Unique
    private TerrainRenderPass[] vs$deferredPasses = new TerrainRenderPass[2];
    @Unique
    private int vs$deferredCount = 0;
    @Unique
    private ChunkRenderMatrices vs$deferredMatrices = null;
    @Unique
    private double vs$deferredCamX;
    @Unique
    private double vs$deferredCamY;
    @Unique
    private double vs$deferredCamZ;
    @Unique
    private static boolean vs$loggedDeferral; // one-shot latest.log marker that the deferral is active

    @Inject(at = @At(value = "INVOKE", target = "Lnet/caffeinemc/mods/sodium/client/gl/device/CommandList;flush()V"),
        method = "renderLayer")
    private void redirectRenderLayer(final ChunkRenderMatrices matrices, final TerrainRenderPass pass,
        final double camX, final double camY, final double camZ, final CallbackInfo ci, @Local final CommandList commandList) {

        if (((RenderSectionManagerDuck) this).vs_getShipRenderLists().isEmpty()) {
            return;
        }
        // VS-VOXY-ORDER: Sodium draws SOLID and CUTOUT inside drawChunkLayer(solid), and Voxy renders its LOD at
        // that call's TAIL. Voxy only draws LOD where the depth buffer is still EMPTY (its stencil setup marks
        // every already-drawn pixel as nearby vanilla terrain), so a hull drawn here -- before Voxy -- could never
        // be covered by a nearer LOD hill, and VoxyOcclusion read the ship's own pixels back as open sky. Hold
        // the ship opaque passes back and draw them at the END of the call (MixinSodiumWorldRendererShipOrder),
        // after Voxy: without shaders they then depth-test per-pixel against the LOD depth Voxy blits into the
        // main framebuffer; with shaders VoxyPerPixel merges Voxy's LOD depth into the shader depth buffer first.
        if (this.vs$inChunkLayer && this.vs$deferredCount < this.vs$deferredPasses.length
            && (pass == DefaultTerrainRenderPasses.SOLID || pass == DefaultTerrainRenderPasses.CUTOUT)
            && VoxyOcclusion.isVoxyRendering(Minecraft.getInstance().levelRenderer)) {
            this.vs$deferredPasses[this.vs$deferredCount++] = pass;
            this.vs$deferredMatrices = matrices;
            this.vs$deferredCamX = camX;
            this.vs$deferredCamY = camY;
            this.vs$deferredCamZ = camZ;
            if (!vs$loggedDeferral) {
                vs$loggedDeferral = true;
                LogUtils.getLogger().info("[vs voxy-order] Voxy active -> drawing ship SOLID/CUTOUT terrain after "
                    + "Voxy's LOD pass, so LOD terrain can occlude ships");
            }
            return;
        }
        this.vs$renderShips(matrices, pass, camX, camY, camZ, commandList);
    }

    @Unique
    private void vs$renderShips(final ChunkRenderMatrices matrices, final TerrainRenderPass pass,
        final double camX, final double camY, final double camZ, final CommandList commandList) {
        // VS-SHIP-FOG (0.1.4): asked once per pass, not once per ship (it is a reflective Iris call).
        final boolean shaderPack = VoxyOcclusion.shadersActive();
        ((RenderSectionManagerDuck) this).vs_getShipRenderLists().forEach((ship, renderList) -> {
            // VS-VOXY-OCCLUSION: skip a ship fully hidden behind Voxy LOD terrain (cached verdict,
            // Iris-only, self-disables without Voxy -- see VoxyOcclusion).
            if (VoxyOcclusion.isShipOccluded(Minecraft.getInstance().levelRenderer, ship)) {
                return;
            }
            // VS-SHIP-FOG (0.1.4): the ship-space point the hull is drawn relative to. Sodium takes the terrain
            // fog distance from the vertex position BEFORE the model-view matrix (block_layer_opaque.vsh:
            // getFragDistance(u_FogShape, position), where position = vertex - this point), so this point is
            // where the hull's fog is measured from. It used to be the ship's centre (getPositionInShip), so a
            // hull fogged by its distance from her own middle: almost none near the camera, wherever the camera
            // was, while her block entities (cannon barrels), mobs and the world around her fogged by the true
            // camera distance. Under water a sinking ship's barrels went flat water-blue next to a crisp hull,
            // and ships never faded at the render distance or under Blindness/Darkness.
            // Now it is the CAMERA, seen in ship space. The picture does not move: T(-cam) * shipToWorld *
            // T(camInShip) is just the ship's rotation and scale (the translations cancel, in doubles), so
            // gl_Position is the same as before, and position becomes the camera-to-vertex offset in ship axes,
            // i.e. the true camera distance (in ship units; cylindrical fog uses the ship's own axes, a tiny
            // difference on a heeled ship). Precision is kept: the point is computed in doubles and Sodium's
            // CameraTransform splits it into int + fraction for u_RegionOffset. Block face culling, the only
            // other use of the CameraTransform, is already switched off for shipyard sections
            // (MixinDefaultChunkRenderer). The Voxy-deferred draw (vs_endChunkLayer) comes through here too.
            // With an Iris shaderpack the old centre stays: packs replace Sodium's shader, take their fog from
            // the eye-space position (already right), and some read the raw pre-model-view position for
            // world-position effects, which a different origin would shift. (The no-Sodium renderer,
            // MixinLevelRendererVanilla, already draws ships relative to the camera in ship space.)
            final Vector3dc origin = shaderPack
                ? ship.getRenderTransform().getPositionInShip()
                : ship.getRenderTransform().getWorldToShip().transformPosition(new Vector3d(camX, camY, camZ));
            final Matrix4f newModelView = new Matrix4f(matrices.modelView());
            VSClientGameUtils.transformRenderWithShip(ship.getRenderTransform(), newModelView, origin.x(), origin.y(),
                origin.z(), camX, camY, camZ);

            final ChunkRenderMatrices newMatrices = new ChunkRenderMatrices(matrices.projection(), newModelView);
            this.chunkRenderer.render(newMatrices, commandList, renderList, pass,
                new CameraTransform(origin.x(), origin.y(), origin.z()));
            commandList.close();
        });
    }

    @Override
    public void vs_beginChunkLayer() {
        this.vs$inChunkLayer = true;
        this.vs$clearDeferred(); // drop anything a previous call left behind (it never reached its TAIL)
    }

    @Override
    public void vs_endChunkLayer() {
        this.vs$inChunkLayer = false;
        if (this.vs$deferredCount == 0) {
            return;
        }
        // Shaders on: Voxy keeps its LOD out of the shader depth buffer, so merge it in before the ships draw
        // (undone before Iris reads that depth). Does nothing without shaders or in the Iris shadow pass.
        VoxyPerPixel.beforeShips(Minecraft.getInstance().levelRenderer);
        final CommandList commandList = RenderDevice.INSTANCE.createCommandList();
        try {
            for (int i = 0; i < this.vs$deferredCount; i++) {
                this.vs$renderShips(this.vs$deferredMatrices, this.vs$deferredPasses[i],
                    this.vs$deferredCamX, this.vs$deferredCamY, this.vs$deferredCamZ, commandList);
            }
        } finally {
            commandList.flush();
            this.vs$clearDeferred();
        }
    }

    @Unique
    private void vs$clearDeferred() {
        this.vs$deferredCount = 0;
        this.vs$deferredPasses[0] = null;
        this.vs$deferredPasses[1] = null;
        this.vs$deferredMatrices = null;
    }

}
