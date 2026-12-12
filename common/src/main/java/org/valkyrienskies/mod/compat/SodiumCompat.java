package org.valkyrienskies.mod.compat;

import net.caffeinemc.mods.sodium.client.render.chunk.map.ChunkStatus;
import net.caffeinemc.mods.sodium.client.render.chunk.map.ChunkTrackerHolder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import org.valkyrienskies.mod.mixin.ValkyrienCommonMixinConfigPlugin;

public class SodiumCompat {

    /**
     * A ship chunk's blocks have just landed (replaceWithPacketData). Before Sodium can mark the column ready, every
     * section of it is marked dirty, which drops Sodium's cached copy of that section (ClonedChunkSectionCache keeps
     * one for up to 5 s after its last use) and queues a rebuild of any section already built.
     *
     * <p>Without this a ship section could be built from air: a neighbouring ship chunk that arrived first copies
     * this one while it is still the empty stand-in VS2 returns for a shipyard chunk the client hasn't received,
     * and that copy is reused if this column is ready the moment its blocks land -- which happens when a light
     * update for it got here first (light packets aren't deferred, ship chunk packets are). The section then draws
     * nothing, although its blocks are there to stand on, until a block change inside it rebuilds it.
     */
    public static void onChunkAdded(final ClientLevel level, final int x, final int z) {
        if (ValkyrienCommonMixinConfigPlugin.getVSRenderer() == VSRenderer.SODIUM) {
            final LevelRenderer renderer = Minecraft.getInstance().levelRenderer;
            for (int y = level.getMinSection(); y < level.getMaxSection(); y++) {
                renderer.setSectionDirty(x, y, z);
            }
            ChunkTrackerHolder.get(level).onChunkStatusAdded(x, z, ChunkStatus.FLAG_HAS_BLOCK_DATA);
        }
    }

    public static void onChunkRemoved(final ClientLevel level, final int x, final int z) {
        if (ValkyrienCommonMixinConfigPlugin.getVSRenderer() == VSRenderer.SODIUM) {
            ChunkTrackerHolder.get(level).onChunkStatusRemoved(x, z, ChunkStatus.FLAG_HAS_BLOCK_DATA);
        }
    }

}
