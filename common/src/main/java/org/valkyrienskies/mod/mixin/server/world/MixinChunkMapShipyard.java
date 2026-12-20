package org.valkyrienskies.mod.mixin.server.world;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.mod.common.VS2ChunkAllocator;

/**
 * Bypasses chunk pipeline neighbor requirements for shipyard chunks.
 *
 * When a shipyard chunk is being promoted through chunk statuses (EMPTY → ... → FULL),
 * each status normally requires neighbors at certain levels (e.g., FEATURES needs 8-radius
 * neighbors). With radius-0 tickets (level 33), no neighbor ChunkHolders exist, so the
 * pipeline would stall forever.
 *
 * This mixin intercepts getChunkRangeFuture to return only the center chunk when the
 * target is a shipyard chunk. The generation work at each status is already skipped by
 * MixinChunkStatus, so no actual neighbor data is needed.
 */
@Mixin(ChunkMap.class)
public class MixinChunkMapShipyard {

    @Inject(
        method = "getChunkRangeFuture",
        at = @At("HEAD"),
        cancellable = true
    )
    private void vs$skipNeighborsForShipyard(
        ChunkHolder centerHolder, int range, IntFunction<ChunkStatus> statusByRange,
        CallbackInfoReturnable<CompletableFuture<ChunkResult<List<ChunkAccess>>>> cir
    ) {
        if (range <= 0) return; // No neighbors needed anyway

        ChunkPos center = centerHolder.getPos();
        if (!VS2ChunkAllocator.INSTANCE.isChunkInShipyardCompanion(center.x, center.z)) return;

        // For shipyard chunks, skip neighbor gathering entirely.
        // Request only the center chunk at the status required for distance 0.
        ChunkStatus requiredStatus = statusByRange.apply(0);
        CompletableFuture<ChunkResult<ChunkAccess>> centerFuture =
            centerHolder.scheduleChunkGenerationTask(requiredStatus, (ChunkMap) (Object) this);

        cir.setReturnValue(
            centerFuture.thenApply(result -> result.map(List::of))
        );
    }

    // 1.21's ChunkGenerationTask eagerly acquires a StaticCache2D of generation holders around the target chunk.
    // Suppressing propagated neighbor holders now causes acquireGeneration() to receive nulls and crash.
    // Keep the worldgen-stage skipping, but defer the propagated-holder optimization until it is ported to the
    // new generation pipeline.

    /**
     * VS-SHIPYARD-STALL (0.1.4): run shipyard chunk generation BEFORE world terrain (vanilla chunk system, no C2ME).
     *
     * <p>runGenerationTask queues a chunk's ChunkGenerationTask on the "worldgen" ChunkTaskDispatcher at the
     * holder's queue level, and that queue always pops the LOWEST level first. A new ship's shipyard chunk sits at
     * level 33 (its ticket) while every view-distance chunk has a level-31 player ticket, so its generation
     * waited behind the whole terrain backlog while the server thread sat blocked in getChunk -- the 10-50 s
     * assembly freeze. MixinChunkStatus already makes every shipyard worldgen step a no-op, so these tasks are
     * tiny and finite and putting them first costs world terrain next to nothing.
     *
     * <p>Level 0 is the top bucket of ChunkTaskPriorityQueue (the light engine already uses it). The supplier is
     * read once, at submit, and the task re-submits through this same call after every wait (disk read, light),
     * so it stays at 0. ChunkTaskDispatcher.onLevelChange only re-sorts tasks it finds in the holder's OLD queue
     * level bucket, so a later ticket-level change never pulls these back down. Only the task's queue priority
     * changes: the real ticket level, load radius, FULL/BLOCK_TICKING status, ticking and saving are untouched.
     * C2ME never calls runGenerationTask; its queue is handled by fabric MixinC2meSchedulingManager.
     */
    @WrapOperation(
        method = "runGenerationTask",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkTaskDispatcher;submit(Ljava/lang/Runnable;JLjava/util/function/IntSupplier;)V"
        ),
        require = 1
    )
    private void vs$generateShipyardFirst(
        final ChunkTaskDispatcher dispatcher, final Runnable task, final long chunkPos, final IntSupplier queueLevel,
        final Operation<Void> original
    ) {
        if (VS2ChunkAllocator.INSTANCE.isChunkInShipyardCompanion(ChunkPos.getX(chunkPos), ChunkPos.getZ(chunkPos))) {
            original.call(dispatcher, task, chunkPos, (IntSupplier) () -> 0);
            return;
        }
        original.call(dispatcher, task, chunkPos, queueLevel);
    }
}
