package org.valkyrienskies.mod.mixinducks.client.render;

/**
 * VS-VOXY-ORDER (0.1.5): implemented by LevelRenderer via mixin. Called from MixinChunkSectionsToRender right before
 * the world's OPAQUE terrain group draws, so ship terrain can be drawn first (and with it before Voxy's LOD).
 */
public interface LevelRendererShipOrderDuck {

    /** Draw ship opaque terrain now if this frame wants it before the world's; otherwise do nothing. */
    void vs$drawShipsBeforeWorldTerrain();

}
