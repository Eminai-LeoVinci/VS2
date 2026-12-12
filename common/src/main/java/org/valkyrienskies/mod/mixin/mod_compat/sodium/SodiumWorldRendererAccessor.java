package org.valkyrienskies.mod.mixin.mod_compat.sodium;

import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * (N44) Sodium's render section manager, for {@code SodiumCompat.renderGraph}. The name is VS2's own so it can
 * never clash with Voxy's accessor on the same field.
 */
@Mixin(value = SodiumWorldRenderer.class, remap = false)
public interface SodiumWorldRendererAccessor {

    @Accessor("renderSectionManager")
    RenderSectionManager valkyrienskies$getRenderSectionManager();
}
