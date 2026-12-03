package org.valkyrienskies.mod.client

import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.LevelChunk

/**
 * Relights a ship chunk on the client once vanilla has applied and switched on its light (called at the end of
 * ClientPacketListener.enableChunkLight, see MixinClientPacketListener).
 *
 * This used to run inside replaceWithPacketData, before the chunk's queued light data had landed, followed by a
 * flush of the light engine. Propagating block-light sources switches light on for the chunk it is given, so the
 * whole 3x3 neighbourhood had light forced on with no light storage behind it, and the flush crashed the client in
 * the light engine (NullPointerException on a missing DataLayer), mostly near docked ships with shaders on. Now only
 * chunks whose light is already on are propagated, and the queued checks settle with vanilla's own light updates.
 *
 * The neighbours' block light no longer goes through propagateLightSources either. Its block-light half queues every
 * light source with no check that the source's section has light storage, and a neighbour can have light on while a
 * fresh copy of its blocks still waits behind its own queued light update (ship chunks are resent around assembly).
 * A lantern in a section that was empty before then crashed the next light update the same way (re-assembling a
 * pirate hull on 1.21.1, 2026-12-01). Sources are queued through checkBlock instead, which checks for storage when it
 * runs; the sky half only ever writes into sections that have storage, so it is kept.
 */
object ShipChunkRelight {

    @JvmStatic
    fun relight(level: ClientLevel, chunk: LevelChunk) {
        try {
            val lightEngine = level.lightEngine
            val cp = chunk.pos
            val sections = chunk.sections
            for (index in sections.indices) {
                if (!sections[index].hasOnlyAir()) {
                    lightEngine.updateSectionStatus(SectionPos.of(cp.x, chunk.getSectionYFromSectionIndex(index), cp.z), false)
                }
            }

            val skyLight = lightEngine.getLayerListener(LightLayer.SKY)
            val blockLight = lightEngine.getLayerListener(LightLayer.BLOCK)
            for (dx in -1..1) for (dz in -1..1) {
                val x = cp.x + dx
                val z = cp.z + dz
                if (!lightEngine.lightOnInColumn(SectionPos.asLong(x, 0, z))) continue
                skyLight.propagateLightSources(ChunkPos(x, z))
                level.chunkSource.getChunkForLighting(x, z)?.findBlockLightSources { pos, _ -> blockLight.checkBlock(pos) }
            }

            for (index in sections.indices) {
                val section = sections[index]
                if (section.hasOnlyAir()) continue
                val baseY = chunk.getSectionYFromSectionIndex(index) shl 4
                for (lx in 0..15) for (ly in 0..15) for (lz in 0..15) {
                    if (!section.getBlockState(lx, ly, lz).`is`(Blocks.AIR)) {
                        lightEngine.checkBlock(BlockPos(cp.minBlockX + lx, baseY + ly, cp.minBlockZ + lz))
                    }
                }
            }
        } catch (_: Exception) {
            // Never fail a chunk's light over the relight.
        }
    }
}
