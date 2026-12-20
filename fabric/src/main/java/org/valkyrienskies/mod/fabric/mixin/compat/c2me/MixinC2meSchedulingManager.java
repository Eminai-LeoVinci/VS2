package org.valkyrienskies.mod.fabric.mixin.compat.c2me;

import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.mod.common.VS2ChunkAllocator;

/**
 * VS-SHIPYARD-STALL (0.1.4): run shipyard chunk work BEFORE world terrain under C2ME.
 *
 * <p>With C2ME's chunk-system rewrite, every positioned chunk task (disk read, each worldgen step,
 * the light hand-off, the ticking statuses) is queued through {@code SchedulingManager.enqueue}, and
 * its priority comes from the private {@code getPriority(long)}: the chunk's vanilla ticket level.
 * flowsched's queue serves bucket 0 first and first-in-first-out within a bucket, and never preempts a
 * running task. A new ship's shipyard chunk is level 33 (its 23x23 generation pyramid 34-44), while
 * every view-distance chunk is level 31 -- so the assembler's blocking getChunk waited for the whole
 * terrain backlog (Terralith surface rules on Terra Diffusion, 7 workers) before the ship appeared:
 * the 10-50 s freeze in the 12-19 jstack dumps. C2ME's own "boost the chunk the main thread waits on"
 * never fires in this mod set (Lithium's getChunkBlocking overwrite hides it from C2ME's wrapper), and
 * it would only reach 8 chunks out anyway.
 *
 * <p>Returning 0 for shipyard positions puts every shipyard task first. Both {@code enqueue} and
 * {@code updatePriorityInternal} (a ticket-level change) go through {@code getPriority}, so the task
 * keeps priority 0. VS2's MixinChunkStatus makes each shipyard worldgen step a no-op, so these tasks
 * are tiny and finite and world terrain loses next to nothing. Only queue order changes: ticket levels,
 * statuses and ticking are untouched. Vanilla {@code ChunkMap.save} serialization (autosave,
 * saveAllChunks) also goes through C2ME's {@code positionedExecutor} and so through {@code getPriority}
 * (C2ME's redirectSavingExecutor), which means shipyard saves now run first as well. That is harmless,
 * because shipyard saves are small and finite. Only ReadFromDisk's unload-save uses C2ME's
 * fixed-priority {@code executor(16)}.
 *
 * <p>Soft dependency: string target, {@code @Pseudo}, {@code remap = false}, {@code require = 0}, and
 * ValkyrienSkiesFabricMixinPlugin applies it only when {@code c2me-base} is loaded, so without C2ME it
 * does nothing. {@code private int getPriority(long)} is the same in C2ME 0.4.0-alpha.0.28 (1.21.11)
 * and 0.30 (1.21.1). Vanilla's queue is handled by MixinChunkMapShipyard.
 */
@Pseudo
@Mixin(targets = "com.ishland.c2me.base.common.scheduler.SchedulingManager", remap = false)
public abstract class MixinC2meSchedulingManager {

    @Inject(method = "getPriority(J)I", at = @At("HEAD"), cancellable = true, require = 0)
    private void vs$shipyardFirst(final long chunkPos, final CallbackInfoReturnable<Integer> cir) {
        if (VS2ChunkAllocator.INSTANCE.isChunkInShipyardCompanion(ChunkPos.getX(chunkPos), ChunkPos.getZ(chunkPos))) {
            cir.setReturnValue(0);
        }
    }
}
