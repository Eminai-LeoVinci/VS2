package org.valkyrienskies.mod.mixin.mod_compat.voxy;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.lang.reflect.Field;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Voxy's distant terrain is not cut around the loaded chunks while the camera is outside them (1.21.1, Voxy 0.2.14).
 *
 * <p>WHY: zoomed far out, VS2's ship camera can sit outside the chunks the client has loaded. Voxy keeps its
 * distant terrain off the loaded chunks with a depth bound: it clears the bound to 0 and then draws the back
 * faces of a box around every loaded section, and throws away every distant terrain pixel in front of that
 * bound. That assumes the camera is inside the boxes. From outside, a ray that hits the distant sea between the
 * camera and the loaded chunks still passes under the sea into the boxes, so the sea there is thrown away
 * while no loaded chunk draws it either. The hole shows the dark sky below the horizon, with the stepped edge
 * of the loaded chunks along its top.
 *
 * <p>WHAT: while the camera's chunk column has no section in Voxy's box set, the boxes are skipped right after
 * Voxy's own clear, so the bound stays 0 and nothing is thrown away. That is what Voxy itself does when it
 * draws distant terrain only. The loaded chunks still draw, and Voxy still draws only where they left the depth
 * empty, so nothing distant covers loaded terrain or a ship in front of loaded water. It switches back once the
 * camera's column and the 8 around it are in the box set again, so zooming along the edge does not flicker.
 * The 1.21.11 port does the same job with LOD only ({@code VoxyLodOnly}).
 *
 * <p>SAFE: {@code @Pseudo}, nothing required, Voxy's fields found by reflection. If anything is missing it stays
 * off for the session and Voxy runs as stock.
 */
@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.rendering.ChunkBoundRenderer", remap = false)
public abstract class MixinVoxyChunkBoundOutside {
    private static final Logger valkyrienskies$LOGGER = LogUtils.getLogger();
    private static final long valkyrienskies$REPORT_GAP_NANOS = 2_000_000_000L;

    private static boolean valkyrienskies$broken = false;
    private static Field valkyrienskies$fChunk2idx;
    private static Field valkyrienskies$fAddQueue;
    /** Render thread only. */
    private static boolean valkyrienskies$engaged = false;
    private static long valkyrienskies$lastReportNanos = 0L;
    private static boolean valkyrienskies$reportHeld = false;

    @Inject(
        method = "render",
        at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/client/core/rendering/util/DepthFramebuffer;clear(F)V",
            shift = At.Shift.AFTER, remap = false),
        cancellable = true, require = 0, remap = false)
    private void valkyrienskies$skipBoundsOutside(final CallbackInfo ci) {
        if (valkyrienskies$broken) {
            return;
        }
        try {
            final Minecraft mc = Minecraft.getInstance();
            final ClientLevel level = mc.level;
            if (level == null || mc.gameRenderer == null) {
                valkyrienskies$set(false);
                return;
            }
            if (valkyrienskies$fChunk2idx == null) {
                final Class<?> c = ((Object) this).getClass();
                valkyrienskies$fChunk2idx = c.getDeclaredField("chunk2idx");
                valkyrienskies$fChunk2idx.setAccessible(true);
                valkyrienskies$fAddQueue = c.getDeclaredField("addQueue");
                valkyrienskies$fAddQueue.setAccessible(true);
            }
            final Long2IntMap boxes = (Long2IntMap) valkyrienskies$fChunk2idx.get(this);
            final LongSet pending = (LongSet) valkyrienskies$fAddQueue.get(this);
            final Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
            final int cx = Mth.floor(cam.x) >> 4;
            final int cz = Mth.floor(cam.z) >> 4;
            final int minY = level.getMinSection();
            final int maxY = level.getMaxSection();
            if (!valkyrienskies$engaged) {
                if (!valkyrienskies$columnBoxed(boxes, pending, cx, cz, minY, maxY)) {
                    valkyrienskies$set(true);
                }
            } else {
                boolean allIn = true;
                for (int dx = -1; dx <= 1 && allIn; dx++) {
                    for (int dz = -1; dz <= 1 && allIn; dz++) {
                        allIn = valkyrienskies$columnBoxed(boxes, pending, cx + dx, cz + dz, minY, maxY);
                    }
                }
                if (allIn) {
                    valkyrienskies$set(false);
                }
            }
            if (valkyrienskies$engaged) {
                ci.cancel();
            }
        } catch (final Throwable t) {
            valkyrienskies$broken = true;
            valkyrienskies$engaged = false;
            valkyrienskies$LOGGER.warn("[voxy-bound] could not read Voxy's chunk bounds, leaving Voxy as stock: {}",
                t.toString());
        }
    }

    private static boolean valkyrienskies$columnBoxed(final Long2IntMap boxes, final LongSet pending,
        final int cx, final int cz, final int minY, final int maxY) {
        for (int y = minY; y < maxY; y++) {
            final long key = SectionPos.asLong(cx, y, cz);
            if (boxes.containsKey(key) || pending.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private static void valkyrienskies$set(final boolean on) {
        if (on == valkyrienskies$engaged) {
            return;
        }
        valkyrienskies$engaged = on;
        final long now = System.nanoTime();
        if (now - valkyrienskies$lastReportNanos < valkyrienskies$REPORT_GAP_NANOS) {
            valkyrienskies$reportHeld = true;
            return;
        }
        valkyrienskies$lastReportNanos = now;
        valkyrienskies$LOGGER.info(on
            ? "[voxy-bound] camera is outside the loaded chunks: Voxy's distant terrain is no longer cut around them{}"
            : "[voxy-bound] camera is back inside the loaded chunks: Voxy cuts its distant terrain as normal{}",
            valkyrienskies$reportHeld ? " (switched more than once in the last 2 s)" : "");
        valkyrienskies$reportHeld = false;
    }
}
