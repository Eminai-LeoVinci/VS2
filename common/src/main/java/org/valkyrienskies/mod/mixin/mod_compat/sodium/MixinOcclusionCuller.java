package org.valkyrienskies.mod.mixin.mod_compat.sodium;

import com.mojang.logging.LogUtils;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.GraphDirectionSet;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.OcclusionCuller;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.collections.WriteQueue;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps world terrain rendering when the camera sits in an UNLOADED chunk column.
 *
 * <p>Sodium 0.6's culler starts its visibility search from the camera's own chunk section. It has a
 * fallback for a camera above or below the world (seed the top/bottom section layer), but a camera BESIDE
 * the loaded area -- inside world height, in a column the client never received -- hits
 * {@code initWithinWorld}'s {@code if (section == null) return;}: nothing is enqueued and the frame draws
 * no world terrain at all. VS2's ship view puts the camera there easily: its pull-back is ~1.5x the ship's
 * size times the scroll zoom (up to 2x), i.e. 80+ blocks for a mid-size ship, while render distance 4 only
 * loads ~64-80 blocks around the player. With Voxy this shows as an "x-ray" hole -- Voxy still masks its LOD
 * out where it expects vanilla terrain, nothing fills it, and the deeper LOD (sea floor, caves) shows
 * through. Without Voxy the near terrain simply vanishes.
 *
 * <p>Fix: in that one case, seed the search from every loaded section within the search radius -- the
 * sideways counterpart of Sodium's own {@code initOutsideWorldHeight}. {@code processQueue} still applies
 * Sodium's render-distance and frustum checks to each one, so the result is exactly the loaded terrain in
 * view. Occlusion culling is effectively off for those frames, which only costs a little: a camera outside
 * the loaded area sees most of it anyway, and the graph is only rebuilt when the camera changes section.
 */
@Mixin(value = OcclusionCuller.class, remap = false)
public abstract class MixinOcclusionCuller {

    @Shadow
    @Final
    private Level level;

    @Unique
    private static boolean vs$loggedFallback; // one-shot latest.log marker that the fallback ran

    @Shadow
    private static void visitNode(final WriteQueue<RenderSection> queue, final RenderSection render,
        final int incoming, final int frame) {
        throw new AssertionError();
    }

    @Shadow
    private RenderSection getRenderSection(final int x, final int y, final int z) {
        throw new AssertionError();
    }

    // Selected by NAME ONLY (single overload): under remap=false a descriptor naming a Minecraft type would
    // never match the obfuscated runtime class -- the same trap as Voxy's drawChunkLayer hook.
    @Inject(method = "init", at = @At("HEAD"), cancellable = true)
    private void vs$seedWhenCameraColumnUnloaded(final OcclusionCuller.Visitor visitor,
        final WriteQueue<RenderSection> queue, final Viewport viewport, final float searchDistance,
        final boolean useOcclusionCulling, final int frame, final CallbackInfo ci) {
        final SectionPos origin = viewport.getChunkCoord();
        final int minSection = this.level.getMinSection();
        final int maxSection = this.level.getMaxSection(); // exclusive
        if (origin.getY() < minSection || origin.getY() >= maxSection) {
            return; // above/below the world: Sodium's initOutsideWorldHeight already seeds the edge layer
        }
        if (this.getRenderSection(origin.getX(), origin.getY(), origin.getZ()) != null) {
            return; // normal case: the search starts from the camera's own section
        }
        if (!vs$loggedFallback) {
            vs$loggedFallback = true;
            LogUtils.getLogger().info("[vs culler] camera is in an unloaded chunk column (ship view zoomed out past "
                + "render distance?) -> seeding Sodium's terrain search from the loaded sections around it");
        }
        final int radius = Mth.ceil(searchDistance / 16.0f) + 1;
        for (int x = origin.getX() - radius; x <= origin.getX() + radius; x++) {
            for (int z = origin.getZ() - radius; z <= origin.getZ() + radius; z++) {
                for (int y = minSection; y < maxSection; y++) {
                    final RenderSection section = this.getRenderSection(x, y, z);
                    if (section != null) {
                        visitNode(queue, section, GraphDirectionSet.ALL, frame);
                    }
                }
            }
        }
        ci.cancel();
    }
}
