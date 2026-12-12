package org.valkyrienskies.mod.mixinducks.mod_compat.sodium;

import java.util.WeakHashMap;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import org.valkyrienskies.core.api.ships.ClientShip;

public interface RenderSectionManagerDuck {

    WeakHashMap<ClientShip, SortedRenderLists> vs_getShipRenderLists();

    /**
     * (N44) Sodium's own "in the graph" test for one section: Sodium has a render section there. It is the map
     * RenderSectionManager.isOutOfGraph checks for the camera. Section coordinates.
     */
    boolean vs_hasRenderSection(int x, int y, int z);

}
