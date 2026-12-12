package org.valkyrienskies.mod.mixin.mod_compat.sodium;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.logging.LogUtils;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.WeakHashMap;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkUpdateType;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.VisibleChunkCollector;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.mod.common.VSGameUtilsKt;
import org.valkyrienskies.mod.mixinducks.mod_compat.sodium.RenderSectionManagerDuck;

/**
 * Hi! Not many people read Valkyrien Skies' code, and even fewer will read this particular file. If you're
 * here because you're contributing to VS, thank you so much! This is complex stuff, and your work is appreciated by
 * all of our users.
 * <p>
 * If you're here because you develop a competitor mod, we can't stop you from using this code - but at least have
 * the decency to give credit to us, the original authors, and abide by the terms of our open source license. Don't
 * pretend that you wrote this code. That's not cool.
 *
 * @author Rubydesic
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class MixinRenderSectionManager implements RenderSectionManagerDuck {

    @Unique
    private final WeakHashMap<ClientShip, SortedRenderLists> shipRenderLists = new WeakHashMap<>();

    @Override
    public WeakHashMap<ClientShip, SortedRenderLists> vs_getShipRenderLists() {
        return shipRenderLists;
    }

    @Shadow
    @Final
    private ClientLevel level;

    @Shadow
    private SortedRenderLists renderLists;

    @Shadow
    protected abstract RenderSection getRenderSection(int x, int y, int z);

    @Shadow
    private Map<ChunkUpdateType, ArrayDeque<RenderSection>> taskLists;

    @Shadow
    public abstract void tickVisibleRenders();

    @Inject(at = @At("TAIL"), method = "createTerrainRenderList")
    private void afterIterateChunks(Camera camera, Viewport viewport, int frame, boolean spectator, CallbackInfo ci) {
        for (final ClientShip ship : VSGameUtilsKt.getShipObjectWorld(Minecraft.getInstance()).getLoadedShips()) {
            final VisibleChunkCollector collector = new VisibleChunkCollector(frame);

            ship.getActiveChunksSet().forEach((x, z) -> {
                final LevelChunk levelChunk = level.getChunk(x, z);
                for (int y = level.getMinSection(); y < level.getMaxSection(); y++) {
                    // If the chunk section is empty then skip it
                    final LevelChunkSection levelChunkSection = levelChunk.getSection(y - level.getMinSection());
                    if (levelChunkSection.hasOnlyAir()) {
                        continue;
                    }
                    // TODO: Add occlusion logic here?

                    final RenderSection section = getRenderSection(x, y, z);

                    if (section == null) {
                        continue;
                    }

                    collector.visit(section);
                }
            });

            shipRenderLists.put(ship, collector.createRenderLists(viewport));

            // merge rebuild lists
            for (final var entry : collector.getRebuildLists().entrySet()) {
                this.taskLists.get(entry.getKey()).addAll(entry.getValue());
            }
        }
        // Sodium 0.6.9 -> 0.6.13: the dedicated `rebuildLists` field was removed
        // (consolidated into `taskLists`). The original block sorted that queue by
        // distance to camera so closer ship+world chunks rebuilt first. Without an
        // equivalent field on 0.6.13 we skip the sort -- rendering still works,
        // just with a slightly less optimal rebuild order during chunk loads.
    }

    @WrapMethod(method = "tickVisibleRenders")
    private void tickVisibleShipRenders(Operation<Void> original) {
        original.call();

        SortedRenderLists trueRenderLists = renderLists;

        for (final SortedRenderLists currentShipRenderLists : shipRenderLists.values()) {
            renderLists = currentShipRenderLists;
            original.call();
        }

        renderLists = trueRenderLists;
    }

    @Inject(at = @At("TAIL"), method = "resetRenderLists")
    private void afterResetLists(final CallbackInfo ci) {
        shipRenderLists.clear();
    }

    @Shadow
    private boolean needsGraphUpdate;

    @Unique
    private static boolean vs$loggedKeptRebuild; // one-shot latest.log marker that a dropped rebuild was kept

    /**
     * Sodium 0.6 ignores a rebuild request for a section whose first build hasn't finished (scheduleRebuild only
     * acts on {@code isBuilt()} sections). That first build copied the section's blocks when it started, so a
     * change that lands while it runs -- the rest of a ship chunk, its light, a block update -- is never drawn,
     * and the section keeps whatever the copy held (often nothing) until some later block change inside it. For
     * ship sections the request is kept: queued as a rebuild, it runs once the first build is done, and it reads
     * fresh blocks because scheduleRebuild has already dropped the cached copy.
     */
    @Inject(at = @At("TAIL"), method = "scheduleRebuild")
    private void vs$keepShipRebuildDuringFirstBuild(final int x, final int y, final int z, final boolean important,
        final CallbackInfo ci) {
        final RenderSection section = this.getRenderSection(x, y, z);
        if (section == null || section.isBuilt() || section.isDisposed() || section.getPendingUpdate() != null) {
            return; // absent, or already handled by Sodium: built, or still queued for its first build
        }
        if (!VSGameUtilsKt.isChunkInShipyard(this.level, x, z)) {
            return;
        }
        section.setPendingUpdate(ChunkUpdateType.REBUILD);
        this.needsGraphUpdate = true;
        if (!vs$loggedKeptRebuild) {
            vs$loggedKeptRebuild = true;
            LogUtils.getLogger().info("[vs sodium] kept a ship-section rebuild that Sodium would have dropped (its "
                + "first build was still running) at section {} {} {}", x, y, z);
        }
    }
}
