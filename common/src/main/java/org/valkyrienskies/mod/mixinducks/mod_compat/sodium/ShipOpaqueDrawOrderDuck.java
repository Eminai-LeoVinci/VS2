package org.valkyrienskies.mod.mixinducks.mod_compat.sodium;

/**
 * Brackets one Sodium {@code drawChunkLayer} call so ship opaque terrain (SOLID + CUTOUT) can be drawn at
 * the END of that call -- after Voxy's LOD pass, which runs at the call's TAIL -- instead of in the middle
 * of it. Implemented on RenderSectionManager by the fabric MixinRenderSectionManager; driven by the fabric
 * MixinSodiumWorldRendererShipOrder.
 */
public interface ShipOpaqueDrawOrderDuck {

    void vs_beginChunkLayer();

    void vs_endChunkLayer();
}
