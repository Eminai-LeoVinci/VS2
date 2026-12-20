package org.valkyrienskies.mod.mixin.world.level.lighting;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.valkyrienskies.mod.common.VS2ChunkAllocator;

import java.util.function.IntSupplier;

/**
 * Forces the light engine to process light updates for shipyard chunks at high priority.
 *
 * ThreadedLevelLightEngine.checkBlock() (and other methods) submit tasks through a
 * ChunkTaskPriorityQueueSorter that uses chunkMap.getChunkQueueLevel() to prioritize.
 * For shipyard chunks without a proper ChunkHolder, this returns MAX_LEVEL+1 priority,
 * causing light tasks to sit at the bottom of the queue and never get processed.
 *
 * This mixin intercepts the getChunkQueueLevel call in addTask and returns the top priority
 * (level 0) for shipyard positions, ensuring light updates are processed.
 *
 * VS-SHIPYARD-STALL (0.1.4): this used to return FULL chunk priority (level 33). The light queue,
 * like the worldgen queue, pops the lowest level first, and freshly generated view-distance terrain
 * queues its light at level 31 -- so a new ship's LIGHT step (initializeLight / lightChunk, both
 * through addTask) could wait behind world light while the server thread sat blocked in getChunk
 * during assembly. Shipyard light work is small and finite, so it now goes first. Only the queue
 * order changes; lightChunk still runs for shipyard chunks exactly as before.
 */
@Mixin(ThreadedLevelLightEngine.class)
public abstract class MixinThreadedLevelLightEngine {

    /** VS-SHIPYARD-STALL (0.1.4): top bucket of ChunkTaskPriorityQueue (was ChunkLevel.byStatus(FULL) = 33). */
    private static final int VS$SHIPYARD_LIGHT_PRIORITY = 0;

    /**
     * Redirect the chunkMap.getChunkQueueLevel() call inside addTask(int,int,TaskType,Runnable)
     * so that shipyard chunks get high priority instead of whatever the ChunkMap returns.
     */
    @Redirect(
        method = "addTask(IILnet/minecraft/server/level/ThreadedLevelLightEngine$TaskType;Ljava/lang/Runnable;)V",
        at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;getChunkQueueLevel(J)Ljava/util/function/IntSupplier;")
    )
    private IntSupplier vs$forceShipyardPriority(ChunkMap instance, long chunkPosLong) {
        int x = ChunkPos.getX(chunkPosLong);
        int z = ChunkPos.getZ(chunkPosLong);
        if (VS2ChunkAllocator.INSTANCE.isChunkInShipyardCompanion(x, z)) {
            return () -> VS$SHIPYARD_LIGHT_PRIORITY;
        }
        return ((org.valkyrienskies.mod.mixin.accessors.server.level.ChunkMapAccessor) instance)
            .callGetChunkQueueLevel(chunkPosLong);
    }
}
