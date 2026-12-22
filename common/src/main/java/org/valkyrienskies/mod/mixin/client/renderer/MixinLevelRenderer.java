package org.valkyrienskies.mod.mixin.client.renderer;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.framegraph.FramePass;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.block.model.BlockStateModel;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.state.CameraRenderState;
import net.minecraft.client.renderer.state.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4dc;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.properties.ShipTransform;
import org.valkyrienskies.mod.client.IVSCamera;
import org.valkyrienskies.mod.client.TransformingVertexConsumer;
import org.valkyrienskies.mod.common.VSClientGameUtils;
import org.valkyrienskies.mod.common.VSGameUtilsKt;
import org.valkyrienskies.mod.common.util.VectorConversionsMCKt;
import org.valkyrienskies.mod.common.assembly.SeamlessChunksManager;
import org.valkyrienskies.mod.common.render.ShipTerrainIrisPipeline;
import org.valkyrienskies.mod.common.render.ShipTerrainMeshCache;
import org.valkyrienskies.mod.compat.voxy.VoxyOcclusion;
import org.valkyrienskies.mod.compat.voxy.VoxyPerPixel;
import org.valkyrienskies.mod.mixinducks.client.render.LevelRendererShipOrderDuck;

@Mixin(LevelRenderer.class)
public abstract class MixinLevelRenderer implements LevelRendererShipOrderDuck {
    @Shadow
    @Final
    private SectionOcclusionGraph sectionOcclusionGraph;

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private RenderBuffers renderBuffers;

    @Shadow
    @Final
    private LevelTargetBundle targets;

    @Shadow
    private ClientLevel level;

    @Shadow
    @Final
    private BlockEntityRenderDispatcher blockEntityRenderDispatcher;

    @Unique
    private ShipTransform valkyrienskies$prevShipMountedToTransform = null;

    @Unique
    private boolean valkyrienskies$loggedShipRenderError = false;

    @Unique
    private float valkyrienskies$partialTick = 1.0f;

    // Per-ship Voxy LOD-occlusion verdict cache: shipId -> (frameStamp << 1 | occluded). Each
    // verdict costs a synchronous GPU depth readback, so it is refreshed every few frames (see
    // VS_LOD_REOCCLUDE_INTERVAL), not every frame.
    @Unique
    private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap vs$lodVerdictCache = vs$newVerdictCache();

    @Unique
    private long vs$lodFrameCounter = 0L;

    @Unique
    private static final long VS_LOD_REOCCLUDE_INTERVAL = 8L;

    // Per-ship set of shipyard chunks that held >=1 block entity at the last scan (packed ChunkPos).
    // A big hull is hundreds of active chunks and nearly all are pure terrain, yet the walk below ran
    // a getChunk + map lookup on every one of them every frame (~5% of the render thread in a ten-ship
    // anchorage). The set only changes on a ship block edit, so it is rebuilt when the mesh cache
    // reports one (blockEditStamp), when a ship is first seen, and on a periodic backstop -- and it
    // self-heals by dropping a chunk the moment it turns up empty.
    @Unique
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<it.unimi.dsi.fastutil.longs.LongOpenHashSet>
        vs$beChunksByShip = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    @Unique
    private long vs$beCacheStamp = Long.MIN_VALUE;
    @Unique
    private int vs$beCacheFrames;
    @Unique
    private boolean vs$beRescanThisFrame;

    @Unique
    private static it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap vs$newVerdictCache() {
        final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap map =
            new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
        map.defaultReturnValue(Long.MIN_VALUE);
        return map;
    }

    // Reused across frames for ship terrain baking (render thread only).
    @Unique
    private final RandomSource vs$shipRenderRandom = RandomSource.create();

    // The main camera-pass frustum, captured during pass setup (addMainPass) so it is available when
    // the pass execute lambda later calls submitBlockEntities, where we frustum-cull ship terrain.
    @Unique
    private Frustum valkyrienskies$mainPassFrustum = null;

    // VS-VOXY-ORDER (0.1.5), see vs$drawShipsBeforeWorldTerrain. The render state of this frame's main pass: set
    // with the frustum in addMainPass, taken (and set back to null) by the first OPAQUE group after it. Null
    // therefore also means "not the main pass": Iris draws its shadow pass, OPAQUE group included, before addMainPass.
    @Unique
    private LevelRenderState vs$mainPassState = null;
    // This frame's ship terrain was built and drawn before the world's: submitBlockEntities must not build it again.
    @Unique
    private boolean vs$shipsDrawnEarly = false;
    @Unique
    private final BlockPos.MutableBlockPos vs$cameraBlock = new BlockPos.MutableBlockPos();
    @Unique
    private boolean vs$loggedUnderwaterOrder = false; // one-shot latest.log marker that the under-water order was used

    // Throttle for the costly full section-occlusion rebuild we trigger while a mounted ship turns:
    // coalesce it to at most once every few frames instead of (often) every frame during rotation.
    @Unique
    private static final long VS_OCCLUSION_INVALIDATE_MIN_GAP_FRAMES = 5L;
    @Unique
    private long valkyrienskies$frameCounter = 0L;
    @Unique
    private long valkyrienskies$lastOcclusionInvalidateFrame = Long.MIN_VALUE;
    @Unique
    private boolean valkyrienskies$occlusionRebuildPending = false;

    /**
     * @reason This mixin forces the game to always render block damage.
     */
    @ModifyExpressionValue(
        method = "renderLevel",
        at = @At(value = "CONSTANT", args = "doubleValue=1024", ordinal = 0)
    )
    private double disableBlockDamageDistanceCheck(final double originalBlockDamageDistanceConstant) {
        return Double.MAX_VALUE;
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void preRenderLevel(GraphicsResourceAllocator graphicsResourceAllocator, DeltaTracker deltaTracker,
        boolean bl, Camera camera, Matrix4f matrix4f, Matrix4f matrix4f2, Matrix4f matrix4f3,
        GpuBufferSlice gpuBufferSlice, Vector4f vector4f, boolean bl2, CallbackInfo ci) {
        this.valkyrienskies$partialTick = deltaTracker.getGameTimeDeltaPartialTick(false);
        this.valkyrienskies$frameCounter++;
        // Ship visibility is re-established during this frame's ship render, before the Voxy per-pixel
        // merge at renderAllFeatures HEAD consumes it.
        VoxyPerPixel.beginFrame();
        this.vs$mainPassState = null;
        this.vs$shipsDrawnEarly = false;
        final ShipTransform shipMountedRenderTransform = ((IVSCamera) camera).getShipMountedRenderTransform();
        if (valkyrienskies$prevShipMountedToTransform != shipMountedRenderTransform) {
            if (valkyrienskies$prevShipMountedToTransform != null && shipMountedRenderTransform != null) {
                // Compute the angle between rotations
                double rotDot = Math.abs(valkyrienskies$prevShipMountedToTransform.getShipToWorldRotation().dot(shipMountedRenderTransform.getShipToWorldRotation()));
                rotDot = Math.min(rotDot, 1.0);
                double angle = 2.0 * Math.acos(rotDot);
                if (Math.toDegrees(angle) > 1.0) {
                    valkyrienskies$prevShipMountedToTransform = shipMountedRenderTransform;
                    // Don't rebuild the (whole-world) occlusion graph every frame the ship turns; mark
                    // it pending and let the throttle below coalesce the rebuilds.
                    valkyrienskies$occlusionRebuildPending = true;
                }
            } else {
                // Mounting or dismounting a ship changes visibility drastically and is rare -- rebuild now.
                valkyrienskies$prevShipMountedToTransform = shipMountedRenderTransform;
                valkyrienskies$occlusionRebuildPending = false;
                valkyrienskies$lastOcclusionInvalidateFrame = valkyrienskies$frameCounter;
                sectionOcclusionGraph.invalidate();
            }
        }
        // Throttled flush of pending rotation rebuilds: at most one full invalidate every few frames.
        // Each invalidate is a full rebuild reflecting the current camera, so coalescing only makes the
        // occlusion set up to a few frames stale -- imperceptible, but it avoids a per-frame full BFS.
        if (valkyrienskies$occlusionRebuildPending
            && valkyrienskies$frameCounter - valkyrienskies$lastOcclusionInvalidateFrame
                >= VS_OCCLUSION_INVALIDATE_MIN_GAP_FRAMES) {
            valkyrienskies$occlusionRebuildPending = false;
            valkyrienskies$lastOcclusionInvalidateFrame = valkyrienskies$frameCounter;
            sectionOcclusionGraph.invalidate();
        }
    }

    // 1.21.11: ship-coupled camera setup moved from this file to MixinGameRenderer
    // (@Inject after Camera.setup in updateCamera). The renderLevel.prepareCullFrustum
    // site is too late -- GameRenderer.extractCamera has already snapshotted vanilla
    // camera state into CameraRenderState by then, and downstream rendering reads from
    // that snapshot. See MixinGameRenderer.valkyrienskies$mountCameraToShip.

    // Assembly defers client chunk updates while relocating blocks; this drains the resumed
    // queue each frame, otherwise relocated blocks never disappear/appear on the client.
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void valkyrienskies$drainSeamlessChunks(final CallbackInfo ci) {
        final SeamlessChunksManager manager = SeamlessChunksManager.get();
        if (manager != null) {
            manager.drainDeferredBatch();
        }
    }

    // Capture the main-pass frustum so ship terrain can be frustum-culled in submitBlockEntities.
    // addMainPass runs during frame-graph setup, before the pass execute lambda (which calls
    // submitBlockEntities) runs, so the field is populated in time. World space; shared with no one.
    @Inject(method = "addMainPass", at = @At("HEAD"), require = 1)
    private void valkyrienskies$captureMainPassFrustum(final FrameGraphBuilder frameGraphBuilder,
        final Frustum frustum, final Matrix4f matrix4f, final GpuBufferSlice gpuBufferSlice,
        final boolean bl, final LevelRenderState levelRenderState, final DeltaTracker deltaTracker,
        final ProfilerFiller profilerFiller, final CallbackInfo ci) {
        this.valkyrienskies$mainPassFrustum = frustum;
        this.vs$mainPassState = levelRenderState;
    }

    /**
     * VS-VOXY-ORDER (0.1.5): under a shaderpack, while the camera is under water, build this frame's ship terrain and
     * draw its opaque part here, before the world's OPAQUE group and so before Voxy, which draws its LOD at the end
     * of that group. Otherwise do nothing: ships then draw with the features, after Voxy, as before.
     *
     * <p>Why: Voxy fills every pixel the depth buffer still has empty. A hull drawn after it finds distant LOD
     * already there, LOD water's surface included, and overwrites only its own colour targets. Voxy's "this is
     * water" material mark (SolasEclipse colortex7.a) stays under the hull, and the pack then lights those pixels
     * as open water: on 1.21.1 a dived submarine's outer walls showed the far sea horizon and kelp outlines. Drawn
     * first, the hull covers its pixels before Voxy looks, so Voxy (its water included: the translucent LOD uses the
     * same mask) never draws there. The price is that a nearer LOD hill no longer hides a hull. That only concerns
     * ships beyond the loaded chunks, and in open water those are lost in the water fog. It shows where the camera is
     * below the waterline and yet sees out through air: from a boat's dry hold or the lower deck of a surfaced
     * submarine, a far ship behind an LOD island is drawn over the island until the camera is above the waterline. The
     * same holds on 1.21.1.
     *
     * <p>Shaderpack only: plain rendering has no material mark to leave behind, and Armada's kelp pass without a
     * shaderpack counts on ships drawing after the OPAQUE group.
     *
     * <p>The draw reaches the pack here just as it does at renderAllFeatures TAIL. Iris picks the framebuffer from
     * the program at each render pass's first draw, not from where the call sits in the frame, and from the start of
     * renderLevel until the translucents begin it is the same one the world's terrain draws into (read in Iris
     * 1.10.8). All its clears are done by now, and the camera model-view is already on the stack.
     *
     * <p>Block entities and entities on ships keep their place after Voxy, and VoxyPerPixel still merges the LOD
     * depth for them. If the early draw cannot run or fails, vs$shipsDrawnEarly stays false and the ship is built in
     * submitBlockEntities like on any other frame.
     */
    @Override
    public void vs$drawShipsBeforeWorldTerrain() {
        final LevelRenderState state = this.vs$mainPassState;
        this.vs$mainPassState = null;
        final ClientLevel clientLevel = this.level;
        if (state == null || clientLevel == null || ShipTerrainIrisPipeline.isShadowPass()) {
            return;
        }
        final CameraRenderState camera = state.cameraRenderState;
        final ShipTerrainMeshCache cache = ShipTerrainMeshCache.INSTANCE;
        if (!cache.canDrawBeforeVoxy() || !vs$cameraInWorldWater(clientLevel, camera)) {
            return;
        }
        // No LOD-occluded ships to leave out: Voxy has not drawn yet, and that cull stands down this frame.
        cache.renderAll(clientLevel, this.minecraft.getBlockRenderer(), this.vs$shipRenderRandom,
            this.renderBuffers.bufferSource(), this.valkyrienskies$mainPassFrustum,
            it.unimi.dsi.fastutil.longs.LongSets.EMPTY_SET, camera.pos.x, camera.pos.y, camera.pos.z);
        this.vs$shipsDrawnEarly = cache.flushBeforeVoxy();
        if (this.vs$shipsDrawnEarly && !this.vs$loggedUnderwaterOrder) {
            this.vs$loggedUnderwaterOrder = true;
            org.slf4j.LoggerFactory.getLogger("valkyrienskies")
                .info("[vs voxy-order] camera under water, shaderpack on -> ships drawn before Voxy");
        }
    }

    /**
     * VS-VOXY-ORDER (0.1.5): is the camera inside world water? Read from the WORLD block at the camera, not from
     * {@code Camera.getFluidInCamera()}: Armada reports "no fluid" there while the camera is in a submarine's dry
     * air, but ships live in the shipyard, so the world block where the camera is stays sea water. Same height
     * test as vanilla's camera (below the water's surface in that block).
     */
    @Unique
    private boolean vs$cameraInWorldWater(final ClientLevel clientLevel, final CameraRenderState camera) {
        if (!camera.initialized) {
            return false;
        }
        final Vec3 pos = camera.pos;
        final BlockPos.MutableBlockPos block = this.vs$cameraBlock.set(pos.x, pos.y, pos.z);
        final FluidState fluid = clientLevel.getFluidState(block);
        return fluid.is(FluidTags.WATER) && pos.y < block.getY() + fluid.getHeight(clientLevel, block);
    }

    // NOTE (1.21.11): ship terrain is NOT drawn in a dedicated frame-graph pass. A "vs_ships"
    // FramePass was tried and corrupted world terrain under Iris (it perturbs the frame graph
    // Iris rewrites); ship terrain instead draws from submitBlockEntities below, through MC's
    // normal geometry path. valkyrienskies$renderShip is the immediate-mode fallback used there
    // when the mesh cache can't run.

    @Unique
    private void valkyrienskies$renderShip(final ClientShip ship, final ClientLevel clientLevel,
        final BlockRenderDispatcher dispatcher, final MultiBufferSource.BufferSource bufferSource,
        final PoseStack poseStack, final RandomSource random,
        final double camX, final double camY, final double camZ) {

        final ShipTransform renderTransform = ship.getRenderTransform();
        final int minSectionY = clientLevel.getMinSectionY();

        ship.getActiveChunksSet().forEach((chunkX, chunkZ) -> {
            final LevelChunk chunk = clientLevel.getChunk(chunkX, chunkZ);
            final LevelChunkSection[] sections = chunk.getSections();
            final int baseX = chunkX << 4;
            final int baseZ = chunkZ << 4;
            for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
                final LevelChunkSection section = sections[sectionIndex];
                if (section.hasOnlyAir()) {
                    continue;
                }
                final int baseY = (minSectionY + sectionIndex) << 4;
                for (int lx = 0; lx < 16; lx++) {
                    for (int ly = 0; ly < 16; ly++) {
                        for (int lz = 0; lz < 16; lz++) {
                            final BlockState state = section.getBlockState(lx, ly, lz);
                            if (state.isAir()) {
                                continue;
                            }
                            final BlockPos pos = new BlockPos(baseX + lx, baseY + ly, baseZ + lz);
                            final FluidState fluidState = state.getFluidState();
                            if (!fluidState.isEmpty()) {
                                valkyrienskies$renderShipFluid(state, fluidState, pos,
                                    baseX, baseY, baseZ, clientLevel, renderTransform, dispatcher,
                                    bufferSource, camX, camY, camZ);
                            }
                            if (state.getRenderShape() == RenderShape.MODEL) {
                                valkyrienskies$renderShipBlock(state, pos,
                                    clientLevel, renderTransform, dispatcher, bufferSource, poseStack, random,
                                    camX, camY, camZ);
                            }
                        }
                    }
                }
            }
        });
    }

    @Unique
    private void valkyrienskies$renderShipBlock(final BlockState state, final BlockPos pos,
        final ClientLevel clientLevel, final ShipTransform renderTransform,
        final BlockRenderDispatcher dispatcher, final MultiBufferSource.BufferSource bufferSource,
        final PoseStack poseStack, final RandomSource random,
        final double camX, final double camY, final double camZ) {

        final BlockStateModel model = dispatcher.getBlockModel(state);
        random.setSeed(state.getSeed(pos));
        final List<BlockModelPart> parts = model.collectParts(random);
        if (parts.isEmpty()) {
            return;
        }
        final VertexConsumer consumer = bufferSource.getBuffer(ItemBlockRenderTypes.getMovingBlockRenderType(state));
        poseStack.pushPose();
        VSClientGameUtils.transformRenderWithShip(renderTransform, poseStack,
            pos.getX(), pos.getY(), pos.getZ(), camX, camY, camZ);
        dispatcher.renderBatched(state, pos, clientLevel, poseStack, consumer, true, parts);
        poseStack.popPose();
    }

    // Water/lava blocks (and the fluid in waterlogged blocks) are RenderShape.INVISIBLE, so the
    // block-model path above skips them. Draw them here with the vanilla fluid renderer.
    @Unique
    private void valkyrienskies$renderShipFluid(final BlockState state, final FluidState fluidState,
        final BlockPos pos, final int sectionBaseX, final int sectionBaseY, final int sectionBaseZ,
        final ClientLevel clientLevel, final ShipTransform renderTransform,
        final BlockRenderDispatcher dispatcher, final MultiBufferSource.BufferSource bufferSource,
        final double camX, final double camY, final double camZ) {

        final RenderType renderType = switch (ItemBlockRenderTypes.getRenderLayer(fluidState)) {
            case CUTOUT -> RenderTypes.cutoutMovingBlock();
            case TRANSLUCENT -> RenderTypes.translucentMovingBlock();
            case TRIPWIRE -> RenderTypes.tripwireMovingBlock();
            default -> RenderTypes.solidMovingBlock();
        };

        // LiquidBlockRenderer writes vertices in section-local space [0,16] and never consults a
        // PoseStack, so feed it through a consumer that maps section-local -> ship render space.
        final Matrix4f fluidMatrix = new Matrix4f();
        VSClientGameUtils.transformRenderWithShip(renderTransform, fluidMatrix,
            sectionBaseX, sectionBaseY, sectionBaseZ, camX, camY, camZ);

        final VertexConsumer consumer =
            new TransformingVertexConsumer(bufferSource.getBuffer(renderType), fluidMatrix);
        dispatcher.renderLiquid(pos, clientLevel, consumer, state, fluidState);
    }

    // Ship block entities (chests, beds, signs, ...) live in shipyard chunks that vanilla never
    // collects for rendering: extractVisibleBlockEntities only walks camera-visible sections, and
    // the shipyard is always far outside the frustum. Extract + submit them here at the tail of
    // submitBlockEntities so they land in the same SubmitNodeStorage that the immediately
    // following renderAllFeatures() call flushes, with the ship's render transform applied.
    @Inject(method = "submitBlockEntities", at = @At("TAIL"), require = 1)
    private void valkyrienskies$submitShipBlockEntities(final PoseStack poseStack,
        final LevelRenderState levelRenderState, final SubmitNodeStorage submitNodeStorage,
        final CallbackInfo ci) {

        final ClientLevel clientLevel = this.level;
        if (clientLevel == null) {
            return;
        }
        try {
            // VS-VOXY-OCCLUSION (2.4.168): read-only whole-ship LOD cull -- now a FALLBACK only. When the
            // per-pixel depth merge (VoxyPerPixel) is live it occludes ships per-pixel, so the cull stands
            // down entirely (skip building the set; ships draw and depth-test against the merged LOD).
            // The cull resumes automatically if per-pixel ever disables itself. Fail-safe: empty set.
            //
            // Each isOccludedByLod call is a synchronous GPU depth readback (a pipeline stall), so the
            // per-ship verdict is cached and refreshed every few frames instead of every frame. Whole-ship
            // pop-in latency of a few frames is imperceptible; the stall every frame was not. Intervals
            // are staggered by ship id so a fleet doesn't re-read on the same frame. The cull only runs
            // without shaders (per-pixel replaces it under Iris), so no shadow pass consumes these.
            //
            // VS-VOXY-ORDER (0.1.5): it also stands down on a frame whose ships were drawn before Voxy. Voxy then
            // holds no LOD under a ship's pixels (its depth there is 1.0, or 0.0 for a pack that skips Voxy's depth
            // fix), so a verdict read from it would mean nothing, or hide a ship that is in plain view.
            final it.unimi.dsi.fastutil.longs.LongSet vsLodOccluded;
            if (VoxyOcclusion.isPresent() && !VoxyPerPixel.isReplacingCull() && !this.vs$shipsDrawnEarly) {
                vs$lodFrameCounter++;
                final it.unimi.dsi.fastutil.longs.LongOpenHashSet occ =
                    new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                final LevelRenderer vsSelf = (LevelRenderer) (Object) this;
                for (final ClientShip ship : VSGameUtilsKt.getShipObjectWorld(clientLevel).getLoadedShips()) {
                    final long shipId = ship.getId();
                    final long packed = vs$lodVerdictCache.get(shipId);
                    final boolean occluded;
                    if (packed != Long.MIN_VALUE
                        && vs$lodFrameCounter - (packed >>> 1) < VS_LOD_REOCCLUDE_INTERVAL + (shipId & 3L)) {
                        occluded = (packed & 1L) != 0L;
                    } else {
                        final net.minecraft.world.phys.AABB vsBox =
                            VectorConversionsMCKt.toMinecraft(ship.getRenderAABB());
                        occluded = VoxyOcclusion.isOccludedByLod(vsSelf, vsBox.minX, vsBox.minY, vsBox.minZ,
                            vsBox.maxX, vsBox.maxY, vsBox.maxZ);
                        vs$lodVerdictCache.put(shipId, (vs$lodFrameCounter << 1) | (occluded ? 1L : 0L));
                    }
                    if (occluded) {
                        occ.add(shipId);
                    }
                }
                vsLodOccluded = occ;
            } else {
                vsLodOccluded = it.unimi.dsi.fastutil.longs.LongSets.EMPTY_SET;
            }

            final CameraRenderState cameraRenderState = levelRenderState.cameraRenderState;
            final Frustum frustum = this.valkyrienskies$mainPassFrustum;

            // Decide once per frame whether the per-ship BE-chunk caches need a rebuild.
            final long vsBeStamp = ShipTerrainMeshCache.blockEditStamp();
            vs$beRescanThisFrame = vsBeStamp != vs$beCacheStamp || ++vs$beCacheFrames >= 100;
            if (vs$beRescanThisFrame) {
                vs$beCacheStamp = vsBeStamp;
                vs$beCacheFrames = 0;
                vs$beChunksByShip.clear(); // also drops ships that unloaded
            }
            for (final ClientShip ship : VSGameUtilsKt.getShipObjectWorld(clientLevel).getLoadedShips()) {
                if (vsLodOccluded.contains(ship.getId())) {
                    continue; // fully behind LOD terrain
                }
                // Skip a whole ship's block entities when the ship can't be on screen. Allocation-free
                // on the render AABB's doubles (this is the camera frustum, which doesn't need the
                // MC-AABB overload Iris shadow frustums do).
                final var shipAabb = ship.getRenderAABB();
                if (!ShipTerrainMeshCache.isWorldBoxVisible(frustum,
                        shipAabb.minX(), shipAabb.minY(), shipAabb.minZ(),
                        shipAabb.maxX(), shipAabb.maxY(), shipAabb.maxZ())) {
                    continue;
                }
                final ShipTransform renderTransform = ship.getRenderTransform();
                final Matrix4dc shipToWorld = renderTransform.getShipToWorld();
                // Walk only the chunks known to hold block entities (see vs$beChunksByShip).
                it.unimi.dsi.fastutil.longs.LongOpenHashSet beChunks = vs$beChunksByShip.get(ship.getId());
                if (vs$beRescanThisFrame || beChunks == null) {
                    final it.unimi.dsi.fastutil.longs.LongOpenHashSet fresh =
                        new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                    ship.getActiveChunksSet().forEach((chunkX, chunkZ) -> {
                        final LevelChunk scanChunk = clientLevel.getChunk(chunkX, chunkZ);
                        if (!scanChunk.getBlockEntities().isEmpty()) {
                            fresh.add(net.minecraft.world.level.ChunkPos.asLong(chunkX, chunkZ));
                        }
                    });
                    vs$beChunksByShip.put(ship.getId(), fresh);
                    beChunks = fresh;
                }
                final var beChunkIter = beChunks.iterator();
                while (beChunkIter.hasNext()) {
                    final long packedChunk = beChunkIter.nextLong();
                    final LevelChunk chunk = clientLevel.getChunk(
                        net.minecraft.world.level.ChunkPos.getX(packedChunk),
                        net.minecraft.world.level.ChunkPos.getZ(packedChunk));
                    final java.util.Map<BlockPos, BlockEntity> chunkBlockEntities = chunk.getBlockEntities();
                    if (chunkBlockEntities.isEmpty()) {
                        beChunkIter.remove(); // last block entity gone; forget the chunk
                        continue;
                    }
                    for (final BlockEntity blockEntity : chunkBlockEntities.values()) {
                        final BlockPos bePos = blockEntity.getBlockPos();
                        // Cull each BE by its section visibility (the same test the cached terrain uses),
                        // so off-screen ship block entities aren't extracted + submitted every frame.
                        if (!ShipTerrainMeshCache.INSTANCE.isShipSectionVisible(frustum, shipToWorld,
                                bePos.getX() >> 4, bePos.getY() >> 4, bePos.getZ() >> 4)) {
                            continue;
                        }
                        valkyrienskies$submitShipBlockEntity(blockEntity, renderTransform, poseStack,
                            submitNodeStorage, cameraRenderState);
                    }
                }
            }

            // Ship TERRAIN blocks. Two paths:
            //  * Cached fast path (vanilla vertex format / no shaders): bake each ship section once
            //    into reusable meshes and redraw them via RenderType.draw() with the ship transform
            //    on the modelview stack. Avoids re-baking every block model (with ambient occlusion +
            //    light sampling) every frame, which dropped large ships to single-digit FPS.
            //  * Immediate fallback (shaders extend the vertex format, or the cache disabled itself):
            //    the original per-frame bake into the main buffer source.
            // Both draw at this execute-time point (gbuffer bound, right after opaque terrain) through
            // MC's normal geometry path that Iris's gbuffers handle -- NOT Sodium's terrain
            // render-lists, so the see-through holes can't return. Do NOT call endBatch(); the
            // immediate path is flushed by vanilla's following renderAllFeatures()/endBatch().
            // VS-VOXY-ORDER (0.1.5): nothing left to do here when vs$drawShipsBeforeWorldTerrain drew them already.
            if (this.vs$shipsDrawnEarly) {
                return;
            }
            final BlockRenderDispatcher dispatcher = this.minecraft.getBlockRenderer();
            final RandomSource random = this.vs$shipRenderRandom;
            final MultiBufferSource.BufferSource bufferSource = this.renderBuffers.bufferSource();
            final boolean useShipMeshCache = ShipTerrainMeshCache.INSTANCE.canUseCache();
            if (useShipMeshCache) {
                ShipTerrainMeshCache.INSTANCE.renderAll(clientLevel, dispatcher, random, bufferSource,
                    this.valkyrienskies$mainPassFrustum, vsLodOccluded,
                    cameraRenderState.pos.x, cameraRenderState.pos.y, cameraRenderState.pos.z);
            } else {
                final PoseStack shipPoseStack = new PoseStack();
                for (final ClientShip ship : VSGameUtilsKt.getShipObjectWorld(clientLevel).getLoadedShips()) {
                    // No per-ship frustum cull on this path, so every loaded ship counts as "may draw".
                    VoxyPerPixel.markShipVisible();
                    if (vsLodOccluded.contains(ship.getId())) {
                        continue; // fully behind LOD terrain
                    }
                    valkyrienskies$renderShip(ship, clientLevel, dispatcher, bufferSource, shipPoseStack, random,
                        cameraRenderState.pos.x, cameraRenderState.pos.y, cameraRenderState.pos.z);
                }
            }
        } catch (final Throwable t) {
            if (!this.valkyrienskies$loggedShipRenderError) {
                this.valkyrienskies$loggedShipRenderError = true;
                org.slf4j.LoggerFactory.getLogger("valkyrienskies")
                    .error("Ship render failed (logged once)", t);
            }
        }
    }

    // Invalidate a ship section's cached mesh when its blocks change. We hook the PRIVATE
    // setSectionDirty(IIIZ) funnel, not the public setSectionDirty(III): a block edit goes
    // blockChanged -> setBlockDirty -> setSectionDirty(IIIZ) and never touches the public overload
    // (that one is mainly called by light updates). Hooking the public overload meant a broken ship
    // block only re-baked when a neighbour edit happened to trigger a relight -- the "doesn't
    // disappear until I update a block around it" bug. The private overload catches every dirty path
    // (public overload, setBlockDirty, neighbours) and fires after the new state is committed, so the
    // re-bake reads fresh blocks. No-op for normal (non-ship) terrain -- the lookup misses cheaply.
    //
    // LIGHT-vs-BLOCK discrimination: the public (III) overload is the LIGHT path (light-engine /
    // section-light-packet dirties call it; block edits go setBlockDirty -> (IIIZ) directly, per the
    // note above) and it delegates into the (IIIZ) funnel. So while a public (III) call is on the
    // stack, the nested (IIIZ) dirty is LIGHT-ONLY: the section's blocks are unchanged and its cached
    // geometry stays valid -- only the baked lighting is stale. Those invalidations no longer EVICT
    // the mesh (which blinked sections during post-assembly light storms and block-break relights);
    // they just flag it for a budgeted in-place lighting re-bake (see ShipTerrainMeshCache). If a
    // modded path ever routes a real block edit through the public overload, the worst case is that
    // edit's visual applying up to ~20 frames late -- and the LevelChunk setBlockState hook
    // (MixinLevelChunkClientRender) already invalidates hard on every real ship block change anyway.
    @Unique
    private boolean valkyrienskies$inPublicSectionDirty;

    @Inject(method = "setSectionDirty(III)V", at = @At("HEAD"), require = 1)
    private void valkyrienskies$enterLightDirtyContext(final int x, final int y, final int z,
        final CallbackInfo ci) {
        this.valkyrienskies$inPublicSectionDirty = true;
    }

    @Inject(method = "setSectionDirty(III)V", at = @At("RETURN"), require = 1)
    private void valkyrienskies$exitLightDirtyContext(final int x, final int y, final int z,
        final CallbackInfo ci) {
        this.valkyrienskies$inPublicSectionDirty = false;
    }

    @Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"), require = 1)
    private void valkyrienskies$invalidateShipSectionMesh(final int x, final int y, final int z,
        final boolean reRenderOnMainThread, final CallbackInfo ci) {
        ShipTerrainMeshCache.INSTANCE.invalidateSection(x, y, z, this.valkyrienskies$inPublicSectionDirty);
    }

    @Unique
    private void valkyrienskies$submitShipBlockEntity(final BlockEntity blockEntity,
        final ShipTransform renderTransform, final PoseStack poseStack,
        final SubmitNodeStorage submitNodeStorage, final CameraRenderState cameraRenderState) {

        if (blockEntity.isRemoved() || !blockEntity.hasLevel()
            || !blockEntity.getType().isValid(blockEntity.getBlockState())) {
            return;
        }
        final BlockEntityRenderer<BlockEntity, BlockEntityRenderState> renderer =
            this.blockEntityRenderDispatcher.getRenderer(blockEntity);
        if (renderer == null) {
            return;
        }

        final BlockPos pos = blockEntity.getBlockPos();
        // View-distance cull, the same one vanilla applies to world block entities via
        // BlockEntityRenderer.shouldRender (default 64 blocks; beacons and the like raise it). The
        // ship path bypassed it entirely, so a decorated hull re-extracted every chest, sign and
        // lantern into a fresh render state every frame no matter how far away it was. The BE's
        // rendered world position is the ship transform applied to its shipyard block centre;
        // multiply it out here rather than allocating a Vec3 per block entity per frame.
        final Matrix4dc shipToWorld = renderTransform.getShipToWorld();
        final double lx = pos.getX() + 0.5;
        final double ly = pos.getY() + 0.5;
        final double lz = pos.getZ() + 0.5;
        final double dx = shipToWorld.m00() * lx + shipToWorld.m10() * ly + shipToWorld.m20() * lz
            + shipToWorld.m30() - cameraRenderState.pos.x;
        final double dy = shipToWorld.m01() * lx + shipToWorld.m11() * ly + shipToWorld.m21() * lz
            + shipToWorld.m31() - cameraRenderState.pos.y;
        final double dz = shipToWorld.m02() * lx + shipToWorld.m12() * ly + shipToWorld.m22() * lz
            + shipToWorld.m32() - cameraRenderState.pos.z;
        final double viewDistance = renderer.getViewDistance();
        if (dx * dx + dy * dy + dz * dz >= viewDistance * viewDistance) {
            return;
        }

        final BlockEntityRenderState renderState = renderer.createRenderState();
        renderer.extractRenderState(blockEntity, renderState, this.valkyrienskies$partialTick,
            cameraRenderState.pos, null);

        poseStack.pushPose();
        VSClientGameUtils.transformRenderWithShip(renderTransform, poseStack,
            pos.getX(), pos.getY(), pos.getZ(),
            cameraRenderState.pos.x, cameraRenderState.pos.y, cameraRenderState.pos.z);
        this.blockEntityRenderDispatcher.submit(renderState, poseStack, submitNodeStorage, cameraRenderState);
        poseStack.popPose();
    }

    // 1.21.5+ split entity rendering into extractVisibleEntities (build the render state) and
    // submitEntities (draw it). extractVisibleEntities drops any entity whose chunk section is
    // not compiled-and-visible -- and a shipyard entity (item frame, painting, ...) physically
    // lives millions of blocks from the camera, so its section never qualifies and its render
    // state is never built. Force shipyard entities past that gate so they reach submitEntities
    // -> EntityRenderDispatcher.submit, where MixinEntityRenderDispatcher re-applies the ship's
    // render transform and draws them on the ship.
    @WrapOperation(
        method = "extractVisibleEntities",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;isSectionCompiledAndVisible(Lnet/minecraft/core/BlockPos;)Z"
        ),
        require = 1
    )
    private boolean valkyrienskies$keepShipyardEntities(final LevelRenderer self, final BlockPos blockPos,
        final Operation<Boolean> original) {

        if (original.call(self, blockPos)) {
            return true;
        }
        final ClientLevel clientLevel = this.level;
        if (clientLevel == null) {
            return false;
        }
        return VSGameUtilsKt.getLoadedShipManagingPos(clientLevel, blockPos) != null;
    }

    // When the ship-mount camera pulls the camera ~50 blocks back from the player, vanilla's
    // EntityRenderDispatcher.shouldRender returns false for the mounted LocalPlayer because
    // Entity.shouldRender(d,e,f) does a distance cull: dist < bb.getSize() * 64 * viewScale.
    // With default settings that threshold is ~60 blocks; with entityDistanceScaling < 1.0
    // it drops below the 50-block pullback and the standing-mounted player gets culled.
    // Bypass the distance cull while still consulting the frustum directly, so off-screen
    // is still off-screen.
    @WrapOperation(
        method = "extractVisibleEntities",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z"
        ),
        require = 1
    )
    private boolean valkyrienskies$forceShouldRenderForMountedPlayer(
        final net.minecraft.client.renderer.entity.EntityRenderDispatcher dispatcher,
        final Entity entity, final net.minecraft.client.renderer.culling.Frustum frustum,
        final double d, final double e, final double f,
        final Operation<Boolean> original) {
        if (!(entity instanceof net.minecraft.client.player.LocalPlayer)) {
            return original.call(dispatcher, entity, frustum, d, e, f);
        }
        final Entity vehicle = entity.getVehicle();
        // Every ShipMountingEntity rider renders standing. The old isAir(blockPosition()) probe
        // mis-classified a half-slab-floored helm as seated (Eureka drops the seat onto the slab
        // block) and skipped this bypass, so the pulled-back standing player got distance-culled
        // and rendered invisible.
        if (vehicle == null
            || !(vehicle instanceof org.valkyrienskies.mod.common.entity.ShipMountingEntity)) {
            return original.call(dispatcher, entity, frustum, d, e, f);
        }
        return frustum.isVisible(entity.getBoundingBox().inflate(0.5));
    }

    // Force camera.isDetached() to true for the standing-mounted LocalPlayer so they survive
    // the 1st-person skip in extractVisibleEntities. This is a backstop in case another mod
    // (Iris shadow pass, etc.) resets the live camera between updateCamera and the cull loop.
    //
    // 2.4.81: bail out when the user is actually in 1st person at a standing helm. Before
    // 2.4.80 the helm always forced 3rd person, so the backstop's lie was harmless. Now that
    // FIRST_PERSON is a legit slot in the F5 cycle, lying here makes vanilla skip the
    // "don't render own entity in 1st person" branch -- and the player's body renders at
    // the camera's eye position, so we look INSIDE our own head model. Respecting the
    // user's cameraType here lets vanilla's own-entity-skip work in 1st person while still
    // backstopping the 3rd-person slots.
    @WrapOperation(
        method = "extractVisibleEntities",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/Camera;isDetached()Z"
        ),
        require = 1
    )
    private boolean valkyrienskies$forceDetachedForShipMount(final Camera camera,
        final Operation<Boolean> original, @Local final Entity entity) {

        if (original.call(camera)) {
            return true;
        }
        // 2.4.81 1st-person fix: don't override when the user is actually in 1st person.
        if (this.minecraft.options.getCameraType().isFirstPerson()) {
            return false;
        }
        if (entity != camera.entity()) {
            return false;
        }
        final Entity vehicle = entity.getVehicle();
        if (vehicle == null) {
            return false;
        }
        if (!(vehicle instanceof org.valkyrienskies.mod.common.entity.ShipMountingEntity)) {
            return false;
        }
        // Every ShipMountingEntity rider renders standing; the old isAir(blockPosition()) probe
        // mis-classified a half-slab-floored helm as seated and skipped this detached backstop.
        return true;
    }

}
