package org.valkyrienskies.mod.compat.voxy;

import com.mojang.logging.LogUtils;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.SectionPos;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.valkyrienskies.mod.client.ShipCameraZoom;
import org.valkyrienskies.mod.common.render.ShipTerrainMeshCache;
import org.valkyrienskies.mod.compat.SodiumCompat;
import org.valkyrienskies.mod.mixinducks.mod_compat.sodium.RenderSectionManagerDuck;

/**
 * (N44) Voxy draws LOD only while VS2's ship camera is outside the loaded chunks.
 *
 * <p>WHY: zoomed far out, the ship camera can sit outside the chunks the client has loaded. Sodium and Voxy
 * both cull around the camera and expect it to be inside the loaded area. Sodium draws the loaded chunks that
 * lie within render distance of the camera, and Voxy throws away every LOD pixel in front of them. So the
 * loaded chunks show as a block cut open on the camera's side, with the LOD sea standing above it.
 *
 * <p>WHAT: Voxy already has a switch for drawing LOD only, {@code VoxyClient.disableSodiumChunkRender()}, which
 * stock Voxy leaves off. {@code MixinVoxyClientLodOnly} turns it on while {@link #answerVoxy} says so. Voxy then
 * cancels Sodium's terrain draws, still draws its own LOD, and stops cutting the LOD around the loaded chunks.
 * Ships stay, because VS2 draws ship terrain itself and never through Sodium's chunk renderer, and LOD only
 * is used only while Voxy's LOD water stays out of the depth ships are drawn against, so a hull under the water
 * still shows. Two cases do that. Voxy's shaderpack pipeline with a pack whose voxy.json sets
 * excludeLodsFromVanillaDepth (SolasEclipse does) keeps all its LOD out of it. Voxy's plain pipeline with no
 * shaderpack blits its LOD depth into it, but right after that blit {@link VoxyLodOnlyWater} puts the depth from
 * before the water into it wherever there is opaque LOD under the water, so it holds the seabed. Anything else (the
 * shaderpack pipeline with another pack, the plain pipeline under a shaderpack without Voxy support, a pipeline
 * VS2 does not know) blits the water's depth too: LOD only stays off there. Block entities and entities still
 * draw. In the Iris shadow pass Voxy gets the stock no. It puts no LOD in the shadow map, so the loaded terrain
 * keeps casting shadows.
 *
 * <p>WHEN: the answer is decided once per frame by {@link #latchFrame}, at the head of GameRenderer.renderLevel.
 * That is after the ship camera is placed and before LevelRenderer.renderLevel, where every reader runs: Iris
 * builds Voxy's viewport there, then the Iris shadow pass and Sodium's terrain passes run. So the latched
 * answer never changes inside a frame. Only {@link #answerVoxy} sets it aside, with the stock no, while Iris
 * draws its shadow pass.
 *
 * <p>It turns on when the ship view is active, Voxy is drawing its LOD, and the camera's chunk column is not in
 * Sodium's render graph. That is Sodium's own test for a camera outside the graph. It turns off once the
 * camera's column and all 8 columns around it are back in the graph, so zooming along the edge does not
 * flicker. It turns off at once if the ship view closes, Voxy's LOD would reach the depth ships are drawn
 * against (see above), or Voxy's LOD is not on screen, because LOD only without LOD would leave no terrain at
 * all. Voxy's LOD counts as not on screen while Voxy's renderer is off and for the first 2 seconds of a new
 * renderer, and with Voxy's plain pipeline while the fog ends short ({@link Step#FOG_HIDES_LOD}).
 *
 * <p>Voxy's switch also moves Voxy's near plane from 16 (8 at render distance 2 or less) to 0.1.
 * {@code MixinVoxyRenderSystem} keeps the normal near plane with Voxy's shaderpack pipeline, see
 * {@link #projectionLodOnly}, and makes it 4 blocks with the plain one, see {@link #lodOnlyNearPlane}.
 *
 * <p>SAFE WITHOUT VOXY OR SODIUM: Voxy is found by reflection on the level renderer, the way VoxyOcclusion
 * finds it, so no Voxy class loads when Voxy is not installed. Sodium is only reached through
 * {@link SodiumCompat#renderGraph}, which checks for Sodium first. Client only: only client mixins call it.
 */
public final class VoxyLodOnly {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** At most one ON or OFF line in this many nanoseconds (2 seconds). */
    private static final long REPORT_GAP_NANOS = 2_000_000_000L;

    /** A new Voxy renderer starts with no LOD. Give it this long (2 seconds) before LOD only may use it. */
    static final long VOXY_SETTLE_NANOS = 2_000_000_000L;

    /** A renderer first seen with this many frames behind it has been drawing for a while already. */
    static final int VOXY_OLD_FRAMES = 600;

    /** Voxy's pipeline without a shaderpack. It leaves its LOD out while the fog ends short. */
    static final String PLAIN_PIPELINE = "me.cortex.voxy.client.core.NormalRenderPipeline";

    /** Voxy's pipeline for a shaderpack with Voxy support. The shaderpack reads Voxy's depth. */
    static final String SHADER_PIPELINE = "me.cortex.voxy.client.core.IrisVoxyRenderPipeline";

    /** Voxy's near plane while it draws LOD only with its plain pipeline, in blocks. See lodOnlyNearPlane. */
    static final float PLAIN_LOD_ONLY_NEAR = 4.0f;

    /**
     * This frame's latched answer. Only latchFrame writes it, once per frame, on the render thread. answerVoxy
     * gives it to Voxy, except in the Iris shadow pass.
     */
    private static boolean engaged = false;

    /** While engaged: keep Voxy's normal near plane. Only latchFrame writes it, next to engaged. */
    private static boolean nearPlaneKept = false;

    /** While engaged: Voxy's plain pipeline, so VoxyLodOnlyWater keeps its LOD water out of the ships' depth. */
    private static boolean lodWaterKeptOut = false;

    // Voxy, found by reflection. voxyAbsent is set once Voxy's method is missing from the level renderer.
    private static boolean voxyAbsent = false;
    private static Method mGetRenderSystem; // LevelRenderer.voxy$getRenderSystem()
    private static Method mGetViewport;     // VoxyRenderSystem.getViewport()
    private static Field fPipeline;         // VoxyRenderSystem.pipeline (private)
    private static Field fViewportWidth;    // Viewport.width, 0 until Voxy has set the viewport up
    private static Field fViewportHeight;   // Viewport.height
    private static Field fViewportFrameId;  // Viewport.frameId, frames this renderer has drawn
    private static Field fViewportFog;      // Viewport.fogParameters, the fog of Voxy's last frame
    private static Method mFogEnd;          // FogParameters.environmentalEnd()
    private static Field fIrisData;              // IrisVoxyRenderPipeline.data (private)
    private static Field fRenderToVanillaDepth;  // IrisVoxyRenderPipelineData.renderToVanillaDepth

    // Iris, found by reflection: its public API's shadow pass test. Null without Iris.
    private static boolean irisLooked = false;
    private static Object irisApi;          // IrisApi.getInstance()
    private static Method mIrisShadowPass;  // IrisApi.isRenderingShadowPass()

    // The Voxy renderer seen last, and what it is.
    private static WeakReference<Object> seenRenderer = null;
    private static long seenSinceNanos = 0L;
    private static boolean seenAlreadyOld = false;
    private static boolean seenPlain = false;
    private static boolean seenPlainFogRule = true;
    private static boolean seenKeepsNearPlane = true;
    private static boolean seenLodInShipDepth = true;

    // What readVoxy found this frame.
    private static boolean voxySettled = false;
    private static float voxyFogEnd = Float.NaN;

    // One-shot proof lines, and the ON and OFF line rate limit.
    private static boolean loggedWatching = false;
    private static boolean loggedAnswer = false;
    private static boolean loggedNearKept = false;
    private static boolean loggedNearPlain = false;
    private static boolean loggedVoxyTrouble = false;
    private static String loggedLodInShipDepth = null;
    private static boolean loggedIrisDepthTrouble = false;
    private static boolean everReported = false;
    private static long lastReportNanos = 0L;
    private static String heldLine = null;
    private static int heldSwitches = 0;

    private VoxyLodOnly() {
    }

    /** What the frame check found, and whether that means LOD only. */
    enum Step {
        NO_SHIP_VIEW(false, "The ship view closed."),
        NO_VOXY(false, "Voxy is not drawing."),
        VOXY_STARTING(false, "Voxy has only just started drawing, so its LOD may not be ready."),
        LOD_IN_SHIP_DEPTH(false,
            "Voxy writes its LOD into the depth ships are drawn against, so a hull under the water would vanish."),
        FOG_HIDES_LOD(false, "Without a shaderpack, Voxy does not draw its LOD in this fog."),
        NO_GRAPH(false, "Sodium has no chunk graph."),
        OUTSIDE(true, "The ship camera is outside the loaded chunks."),
        AT_EDGE(true, "The ship camera is just inside the edge of the loaded chunks."),
        INSIDE(false, "The ship camera is back inside the loaded chunks.");

        final boolean lodOnly;
        final String reason;

        Step(final boolean lodOnly, final String reason) {
            this.lodOnly = lodOnly;
            this.reason = reason;
        }
    }

    /**
     * The on and off rule by itself, with no game objects, so it can be checked on its own.
     *
     * @param engaged     the answer in force last frame
     * @param shipView    the ship camera view is active
     * @param voxyDrawing Voxy has a renderer that is drawing
     * @param voxySettled that renderer is not brand new
     * @param lodHidesShips Voxy's LOD water would reach the depth VS2 draws ships against
     * @param fogHidesLod Voxy leaves its LOD out of the picture in this frame's fog
     * @param haveGraph   Sodium has a render graph for this level
     * @param cameraIn    the camera's chunk column is in that graph
     * @param ringIn      the 8 columns around it are in the graph too (only read when engaged and cameraIn)
     */
    static Step decide(final boolean engaged, final boolean shipView, final boolean voxyDrawing,
        final boolean voxySettled, final boolean lodHidesShips, final boolean fogHidesLod, final boolean haveGraph,
        final boolean cameraIn, final boolean ringIn) {
        if (!shipView) {
            return Step.NO_SHIP_VIEW;
        }
        if (!voxyDrawing) {
            return Step.NO_VOXY;
        }
        if (!voxySettled) {
            return Step.VOXY_STARTING;
        }
        if (lodHidesShips) {
            return Step.LOD_IN_SHIP_DEPTH;
        }
        if (fogHidesLod) {
            return Step.FOG_HIDES_LOD;
        }
        if (!haveGraph) {
            return Step.NO_GRAPH;
        }
        if (!cameraIn) {
            return Step.OUTSIDE;
        }
        if (engaged && !ringIn) {
            return Step.AT_EDGE;
        }
        return Step.INSIDE;
    }

    /**
     * Voxy's rule for leaving its LOD out, as far as it can be known before the frame is drawn. Voxy's plain
     * pipeline skips its LOD while the fog ends short of the render distance. The camera's fluid and the
     * player's Blindness or Darkness give that fog for this frame. Anything else that shortens the fog (a boss
     * fog, Armada's submarine fog) shows in the fog Voxy used last frame. An unknown fog counts as short.
     *
     * @param plainFogRule   Voxy draws with a pipeline that has this rule (not its shaderpack pipeline)
     * @param thickFogNow    the camera is in water, lava or powder snow, or the player has Blindness or Darkness
     * @param voxyFogEnd     where the fog ended in Voxy's last frame, NaN if unknown
     * @param renderDistance GameRenderer's render distance in blocks, the number Voxy compares with
     */
    static boolean fogHidesLod(final boolean plainFogRule, final boolean thickFogNow, final float voxyFogEnd,
        final float renderDistance) {
        return plainFogRule && (thickFogNow || !(voxyFogEnd >= renderDistance));
    }

    /** A Voxy renderer may be used once it was already old when first seen, or 2 seconds after that. */
    static boolean rendererSettled(final boolean alreadyOld, final long seenSince, final long now) {
        return alreadyOld || now - seenSince >= VOXY_SETTLE_NANOS;
    }

    /** Only Voxy's shaderpack pipeline draws its LOD in any fog. Any other pipeline gets the fog rule. */
    static boolean pipelineHasFogRule(final String pipelineClass) {
        return !SHADER_PIPELINE.equals(pipelineClass);
    }

    /** Only Voxy's plain pipeline gets Voxy's own 0.1 near plane. Any other pipeline keeps the normal one. */
    static boolean pipelineKeepsNearPlane(final String pipelineClass) {
        return !PLAIN_PIPELINE.equals(pipelineClass);
    }

    /**
     * Decide this frame's answer. Called from the head of GameRenderer.renderLevel, after updateCamera placed
     * the ship camera and before LevelRenderer.renderLevel, inside which every reader of the answer runs.
     */
    public static void latchFrame(final Minecraft mc, final Camera camera) {
        flushHeldLine();
        final boolean shipView = ShipCameraZoom.isShipCameraActive();
        if (!shipView && !engaged) {
            return; // the usual frame: no ship view, and nothing to switch off
        }
        if (shipView && !loggedWatching) {
            loggedWatching = true;
            LOGGER.info("[vs voxy-lodonly] Watching the ship camera. Voxy will draw LOD only while the camera "
                + "is outside the loaded chunks.");
        }
        final boolean voxyDrawing = shipView && readVoxy(mc.levelRenderer);
        final boolean settled = voxyDrawing && voxySettled;
        // LOD only needs Voxy's LOD water kept out of the depth VS2's hulls are drawn against, or a hull under the
        // water would vanish. The class javadoc says when it is. Each new reason it is not is logged once.
        final String lodInShipDepth = settled ? whyLodInShipDepth() : null;
        final boolean lodHidesShips = lodInShipDepth != null;
        if (lodHidesShips && !lodInShipDepth.equals(loggedLodInShipDepth)) {
            loggedLodInShipDepth = lodInShipDepth;
            LOGGER.info("[vs voxy-lodonly] LOD only stays off: {} Its LOD water would hide a ship's hull under the "
                + "water.", lodInShipDepth);
        }
        final boolean fogHides = settled && !lodHidesShips && fogHidesLod(seenPlainFogRule, thickFogNow(camera),
            voxyFogEnd, mc.gameRenderer.getRenderDistance());
        final ClientLevel level = mc.level;
        final RenderSectionManagerDuck graph =
            (settled && !lodHidesShips && !fogHides && level != null) ? SodiumCompat.renderGraph() : null;
        boolean cameraIn = false;
        boolean ringIn = false;
        if (graph != null) {
            final Vec3 pos = camera.position();
            final int sx = SectionPos.blockToSectionCoord(pos.x);
            final int sz = SectionPos.blockToSectionCoord(pos.z);
            // Sodium's own test only answers inside the world's height. Above or below it the cut-open block
            // looks the same whenever the camera is outside the loaded area sideways, so test the camera's
            // column at the nearest section height inside the world. Sodium adds every section of a loaded
            // column at once, so one height stands for the whole column.
            final int sy = Math.max(level.getMinSectionY(),
                Math.min(level.getMaxSectionY(), SectionPos.blockToSectionCoord(pos.y)));
            cameraIn = graph.vs_hasRenderSection(sx, sy, sz);
            ringIn = engaged && cameraIn && ringInGraph(graph, sx, sy, sz);
        }
        final Step step = decide(engaged, shipView, voxyDrawing, settled, lodHidesShips, fogHides, graph != null,
            cameraIn, ringIn);
        final boolean switched = step.lodOnly != engaged;
        engaged = step.lodOnly;
        nearPlaneKept = engaged && seenKeepsNearPlane;
        lodWaterKeptOut = engaged && seenPlain;
        if (switched) {
            report(mc, camera, step);
        }
    }

    /**
     * Voxy's question "draw LOD only?", asked through MixinVoxyClientLodOnly. True only while this frame's check
     * turned LOD only on, and never in the Iris shadow pass. The first yes is logged once, as proof the hook is
     * live.
     */
    public static boolean answerVoxy() {
        // Not in the Iris shadow pass: Voxy puts no LOD in the shadow map, so Sodium's terrain keeps casting shadows.
        if (!engaged || irisShadowPass()) {
            return false;
        }
        if (!loggedAnswer) {
            loggedAnswer = true;
            LOGGER.info("[vs voxy-lodonly] Voxy asked whether to draw LOD only and VS2 answered yes. The hook works.");
        }
        return true;
    }

    /**
     * Voxy's projection asks the same question to pick its near plane: 0.1 for LOD only, otherwise 16 (8 at
     * render distance 2 or less). MixinVoxyRenderSystem passes that answer through here.
     *
     * <p>With Voxy's shaderpack pipeline VS2 keeps the normal near plane while it holds LOD only on. Two
     * reasons. The shaderpack turns Voxy depth back into distance with a fixed near plane of 16, so a 0.1 near
     * plane would make every LOD pixel read far too distant. And Voxy's depth buffer is 24 bit, so a 0.1 near
     * plane makes far depth about 160 times coarser. The cost: LOD nearer than 16 blocks to the camera is
     * clipped. Far outside the loaded chunks it was clipped before this switch existed too. But just outside the
     * loaded edge, and in the one-chunk band on the way back in, vanilla terrain used to fill those 16 blocks.
     * A camera low over the sea can show a gap at the bottom of the screen there.
     *
     * <p>With Voxy's plain pipeline nothing reads Voxy's depth with a fixed near plane, so Voxy takes its LOD only
     * branch. {@link #lodOnlyNearPlane} then sets that branch's near plane.
     */
    public static boolean projectionLodOnly(final boolean lodOnly) {
        if (!lodOnly || !engaged) {
            return lodOnly;
        }
        if (nearPlaneKept) {
            if (!loggedNearKept) {
                loggedNearKept = true;
                LOGGER.info("[vs voxy-lodonly] Kept Voxy's normal near plane while it draws LOD only. The shaderpack "
                    + "reads Voxy's depth with that near plane.");
            }
            return false;
        }
        return true;
    }

    /**
     * The near plane on Voxy's LOD only branch, asked through MixinVoxyRenderSystem. Only Voxy's plain pipeline
     * takes that branch ({@link #projectionLodOnly}). Voxy's own 0.1 makes its 24 bit depth about 160 times coarser
     * than at its normal 16: about 2 blocks of depth per step 2000 blocks out, enough for far LOD to flicker and its
     * shading (SSAO) to band. 4 blocks is 40 times finer than 0.1, and it only clips LOD within 4 blocks of the
     * camera, which only a camera skimming the water comes near. The first change is logged once, as proof the hook
     * works.
     */
    public static float lodOnlyNearPlane(final float voxyNear) {
        if (!engaged) {
            return voxyNear;
        }
        if (!loggedNearPlain) {
            loggedNearPlain = true;
            LOGGER.info("[vs voxy-lodonly] Voxy draws LOD only with a near plane of 4 blocks instead of its own "
                + "0.1, so its far depth stays fine. No shaderpack reads Voxy's depth.");
        }
        return PLAIN_LOD_ONLY_NEAR;
    }

    /**
     * Asked by VoxyLodOnlyWater on every run of Voxy's plain pipeline: keep its LOD water out of the ships' depth
     * this frame. True only while LOD only is on with that pipeline, which needs no shaderpack and
     * VoxyLodOnlyWater's hooks seen running.
     */
    public static boolean lodWaterKeptOut() {
        return lodWaterKeptOut;
    }

    /** Why Voxy's LOD water would reach the depth VS2's hulls are drawn against this frame, or null if it won't. */
    private static String whyLodInShipDepth() {
        if (seenPlain) {
            if (ShipTerrainMeshCache.shadersActive()) {
                return "Voxy draws with its plain pipeline under a shaderpack without Voxy support, and VS2 merges "
                    + "Voxy's own depth, LOD water included, into the shaderpack's.";
            }
            return VoxyLodOnlyWater.whyNotLive();
        }
        if (!seenLodInShipDepth) {
            return null;
        }
        return seenPlainFogRule
            ? "Voxy draws with a pipeline VS2 does not know, so its LOD depth may reach the ships' depth."
            : "Voxy's shaderpack pipeline writes its LOD into the shaderpack's depth (the pack's voxy.json does not "
                + "set excludeLodsFromVanillaDepth, or VS2 could not read it).";
    }

    /**
     * Iris is drawing its shadow pass. The same flag Voxy reads (ShadowRenderer.ACTIVE), through Iris's public
     * API, so VS2 needs no Iris classes. False without Iris, or if the API cannot be read.
     */
    private static boolean irisShadowPass() {
        if (!irisLooked) {
            irisLooked = true;
            try {
                final Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                irisApi = api.getMethod("getInstance").invoke(null);
                mIrisShadowPass = api.getMethod("isRenderingShadowPass");
            } catch (final Throwable notInstalled) {
                mIrisShadowPass = null;
            }
        }
        if (mIrisShadowPass == null) {
            return false;
        }
        try {
            return (Boolean) mIrisShadowPass.invoke(irisApi);
        } catch (final Throwable t) {
            return false;
        }
    }

    /** True when all 8 columns around the camera's column are in the graph too, at the same height. */
    private static boolean ringInGraph(final RenderSectionManagerDuck graph, final int sx, final int sy,
        final int sz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if ((dx != 0 || dz != 0) && !graph.vs_hasRenderSection(sx + dx, sy, sz + dz)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** The camera is in water, lava or powder snow, or the player has Blindness or Darkness. */
    private static boolean thickFogNow(final Camera camera) {
        // The same calls FogRenderer.setupFog makes later this frame, on the same camera.
        final FogType fluid = camera.getFluidInCamera();
        if (fluid == FogType.WATER || fluid == FogType.LAVA || fluid == FogType.POWDER_SNOW) {
            return true;
        }
        return camera.entity() instanceof LivingEntity living
            && (living.hasEffect(MobEffects.BLINDNESS) || living.hasEffect(MobEffects.DARKNESS));
    }

    /**
     * True when Voxy is installed, has a renderer, and that renderer has set its viewport up with a size, so
     * it is drawing LOD. This matters: LOD only cancels Sodium's terrain, so with Voxy not drawing there would
     * be no terrain at all. Also notes whether the renderer is new, which pipeline it uses, and the fog of its
     * last frame. Anything unexpected answers false.
     */
    private static boolean readVoxy(final Object levelRenderer) {
        if (voxyAbsent) {
            return false;
        }
        try {
            if (mGetRenderSystem == null) {
                try {
                    mGetRenderSystem = levelRenderer.getClass().getMethod("voxy$getRenderSystem");
                } catch (final NoSuchMethodException notInstalled) {
                    voxyAbsent = true;
                    LOGGER.info("[vs voxy-lodonly] Voxy is not installed, so LOD only never turns on.");
                    return false;
                }
            }
            final Object renderSystem = mGetRenderSystem.invoke(levelRenderer);
            if (renderSystem == null) {
                return false; // Voxy's renderer is off or not built yet
            }
            if (mGetViewport == null) {
                final Class<?> systemClass = renderSystem.getClass();
                final Field pipeline = systemClass.getDeclaredField("pipeline");
                pipeline.setAccessible(true);
                fPipeline = pipeline;
                mGetViewport = systemClass.getMethod("getViewport");
            }
            final Object viewport = mGetViewport.invoke(renderSystem);
            if (viewport == null) {
                return false;
            }
            if (fViewportWidth == null) {
                final Class<?> viewportClass = viewport.getClass();
                fViewportHeight = viewportClass.getField("height");
                fViewportFrameId = viewportClass.getField("frameId");
                fViewportFog = viewportClass.getField("fogParameters");
                fViewportWidth = viewportClass.getField("width");
            }
            if (fViewportWidth.getInt(viewport) <= 0 || fViewportHeight.getInt(viewport) <= 0) {
                return false;
            }
            final long now = System.nanoTime();
            if (seenRenderer == null || seenRenderer.get() != renderSystem) {
                // A renderer not seen before: a new one starts with no LOD, an old one has been drawing a while.
                final Object pipeline = fPipeline.get(renderSystem);
                final String pipelineClass = pipeline == null ? "" : pipeline.getClass().getName();
                seenRenderer = new WeakReference<>(renderSystem);
                seenSinceNanos = now;
                seenAlreadyOld = fViewportFrameId.getInt(viewport) >= VOXY_OLD_FRAMES;
                seenPlain = PLAIN_PIPELINE.equals(pipelineClass);
                seenPlainFogRule = pipelineHasFogRule(pipelineClass);
                seenKeepsNearPlane = pipelineKeepsNearPlane(pipelineClass);
                // Voxy's plain pipeline is decided every frame instead, see whyLodInShipDepth.
                seenLodInShipDepth = !seenPlain && (seenPlainFogRule || irisWritesVanillaDepth(pipeline));
            }
            voxySettled = rendererSettled(seenAlreadyOld, seenSinceNanos, now);
            voxyFogEnd = seenPlainFogRule ? lastFogEnd(viewport) : Float.NaN;
            return true;
        } catch (final Throwable t) {
            if (!loggedVoxyTrouble) {
                loggedVoxyTrouble = true;
                LOGGER.warn("[vs voxy-lodonly] Could not read Voxy's renderer, so LOD only stays off.", t);
            }
            return false;
        }
    }

    /**
     * Voxy's shaderpack pipeline blits its LOD depth, LOD water included, into the shaderpack's depth too, unless
     * the pack's voxy.json sets excludeLodsFromVanillaDepth (IrisVoxyRenderPipelineData.renderToVanillaDepth).
     * Unknown counts as yes, so LOD only stays off. Only called for that pipeline. Its data is final, and a new
     * shaderpack means a new renderer, so the answer is read once per renderer.
     */
    private static boolean irisWritesVanillaDepth(final Object pipeline) {
        if (pipeline == null) {
            return true;
        }
        try {
            if (fIrisData == null) {
                final Field data = pipeline.getClass().getDeclaredField("data");
                data.setAccessible(true);
                fIrisData = data;
            }
            final Object data = fIrisData.get(pipeline);
            if (data == null) {
                return true;
            }
            if (fRenderToVanillaDepth == null) {
                fRenderToVanillaDepth = data.getClass().getField("renderToVanillaDepth");
            }
            return fRenderToVanillaDepth.getBoolean(data);
        } catch (final Throwable t) {
            if (!loggedIrisDepthTrouble) {
                loggedIrisDepthTrouble = true;
                LOGGER.warn("[vs voxy-lodonly] Could not read whether Voxy's shaderpack pipeline writes its LOD into "
                    + "the shaderpack's depth, so LOD only stays off whatever the pack's voxy.json says.", t);
            }
            return true;
        }
    }

    /** Where the fog ended in Voxy's last frame, or NaN before Voxy has had any fog. */
    private static float lastFogEnd(final Object viewport) throws ReflectiveOperationException {
        final Object fog = fViewportFog.get(viewport);
        if (fog == null) {
            return Float.NaN;
        }
        if (mFogEnd == null) {
            mFogEnd = fog.getClass().getMethod("environmentalEnd");
        }
        return (Float) mFogEnd.invoke(fog);
    }

    /** One ON or OFF line with the distance and render distance, at most one per 2 seconds. */
    private static void report(final Minecraft mc, final Camera camera, final Step step) {
        final String line = String.format(Locale.ROOT,
            "[vs voxy-lodonly] LOD only %s. %s Camera %d blocks from the player, render distance %d.",
            step.lodOnly ? "ON" : "OFF", step.reason, flatDistance(mc, camera),
            mc.options.getEffectiveRenderDistance());
        final long now = System.nanoTime();
        if (!everReported || now - lastReportNanos >= REPORT_GAP_NANOS) {
            LOGGER.info(line);
            everReported = true;
            lastReportNanos = now;
            heldLine = null;
            heldSwitches = 0;
            return;
        }
        // Too soon after the last line. Hold the newest one and print it once the gap has passed, so the log
        // never ends on a state that is no longer true.
        heldLine = line;
        heldSwitches++;
    }

    private static void flushHeldLine() {
        if (heldLine == null) {
            return;
        }
        final long now = System.nanoTime();
        if (now - lastReportNanos < REPORT_GAP_NANOS) {
            return;
        }
        if (heldSwitches == 1) {
            LOGGER.info("{} (Logged late, to keep to one line every 2 seconds.)", heldLine);
        } else {
            LOGGER.info("{} (The last of {} quick changes, logged late to keep to one line every 2 seconds.)",
                heldLine, heldSwitches);
        }
        lastReportNanos = now;
        heldLine = null;
        heldSwitches = 0;
    }

    /** Horizontal distance from the camera to the player, in whole blocks. */
    private static int flatDistance(final Minecraft mc, final Camera camera) {
        final LocalPlayer player = mc.player;
        if (player == null) {
            return 0;
        }
        final Vec3 pos = camera.position();
        final double dx = pos.x - player.getX();
        final double dz = pos.z - player.getZ();
        return (int) Math.round(Math.sqrt(dx * dx + dz * dz));
    }
}
