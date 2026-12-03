package org.valkyrienskies.mod.mixin.feature.teleport_reconnected_player_to_ship;

import com.mojang.authlib.GameProfile;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.mod.common.VSGameUtilsKt;
import org.valkyrienskies.mod.common.config.VSGameConfig;
import org.valkyrienskies.mod.common.entity.ShipMountingEntity;
import org.valkyrienskies.mod.common.util.EntityDraggingInformation;
import org.valkyrienskies.mod.common.util.EntityShipCollisionUtils;
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider;

@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayer extends Player {

    @Shadow
    public abstract ServerLevel serverLevel();

    // RECONNECT AUTO-SEAT. A player who logs out standing on a ship is, on rejoin, mounted onto an invisible
    // passenger seat (ShipMountingEntity) at their exact ship-relative logout spot, shown a "Press SHIFT to stand"
    // prompt, and only stands when they choose -- instead of free-falling while the client streams in the
    // (possibly far-stern) deck chunks. A mounted passenger has no gravity and is carried by the ship, so it
    // CANNOT fall through a not-yet-collidable client deck. The seat is spawned in WORLD space so it actually
    // ticks, and it self-drives + handles standing in its own tick (ShipMountingEntity); this mixin only triggers
    // the seating (while the player is still un-mounted and ticking) and persists the ship anchor for relogs.

    // Pending reconnect (queued at save-read; consumed once the ship loads).
    @Unique private Long vs$reconnectShipId = null;
    @Unique private Vector3d vs$reconnectPosInShip = null;
    @Unique private int vs$reconnectTicksWaited = 0;

    // Written for a player who logs out still auto-seated (a rider is never on the ground).
    @Unique private static final String VS_SEATED = "vs:LoggedOutSeated";

    public MixinServerPlayer(final Level level, final BlockPos blockPos, final float f,
        final GameProfile gameProfile) {
        super(level, blockPos, f, gameProfile);
        throw new IllegalStateException("Unreachable");
    }

    @Inject(method = "readAdditionalSaveData", at = @At("RETURN"))
    void vs$queueReconnectToShip(final CompoundTag compoundTag, final CallbackInfo ci) {
        if (!VSGameConfig.SERVER.getTeleportReconnectedPlayers())
            return;
        if (!compoundTag.contains("LastShipId"))
            return; // Player did not disconnect off of any ship
        if (!compoundTag.getBoolean(VS_SEATED) && !vs$loggedOutStanding())
            return; // Falling, gliding or flying: come back doing exactly that, not sat down in mid-air
        vs$reconnectShipId = compoundTag.getLong("LastShipId");
        vs$reconnectPosInShip = new Vector3d(
            compoundTag.getDouble("RelativeShipX"),
            compoundTag.getDouble("RelativeShipY"),
            compoundTag.getDouble("RelativeShipZ")
        );
        vs$reconnectTicksWaited = 0;
    }

    @Inject(method = "tick", at = @At("TAIL"))
    void vs$reconnectSeatTick(final CallbackInfo ci) {
        if (vs$reconnectShipId == null)
            return;
        final Ship ship = VSGameUtilsKt.getShipObjectWorld(serverLevel())
            .getAllShips().getById(vs$reconnectShipId);
        if (ship != null) {
            vs$spawnAndMountSeat(ship);
            vs$reconnectShipId = null;
            vs$reconnectPosInShip = null;
        } else if (++vs$reconnectTicksWaited > 100) {
            // Ship never loaded within ~5s (deleted / too far): give up; the player stays at their login spot.
            vs$reconnectShipId = null;
            vs$reconnectPosInShip = null;
        }
    }

    @Unique
    private void vs$spawnAndMountSeat(final Ship ship) {
        final ServerLevel slevel = serverLevel();
        // The saved RelativeShipX/Y/Z is a SHIP-SPACE position; convert it to where the ship is NOW for the seat's
        // initial world spot, and hand the seat the ship anchor so it self-drives there every tick.
        final Vector3d worldPos = ship.getShipToWorld().transformPosition(new Vector3d(vs$reconnectPosInShip));
        final ShipMountingEntity seat = ShipMountingEntity.spawnPassengerSeat(
            slevel, worldPos.x, worldPos.y, worldPos.z, getYRot(), getXRot(),
            ship.getId(), vs$reconnectPosInShip.x, vs$reconnectPosInShip.y, vs$reconnectPosInShip.z);
        if (seat == null)
            return;
        // 1.21.1 has no 3-arg startRiding; the 2-arg (force) variant is the right one for a forced seat-mount.
        if (startRiding(seat, true)) {
            // Insurance: the unloaded-ship movement guard must not snap the seat/rider during the load grace.
            // DST stamps grace with the level's gameTime tick (NOT nanoTime). LONG window (~10s): ship chunks
            // can take several seconds to stream in after a relog, and an expired grace means
            // isCollidingWithUnloadedShips resumes cancelling ALL entity movement over the still-loading ship.
            EntityShipCollisionUtils.markShipAsRecentlySpawned(ship.getId(), slevel.getGameTime(), 200L);
        } else {
            seat.kill();
        }
    }

    /**
     * Only a player who logged out standing on the deck (or seated) comes back seated. The save has already been
     * read into this player by now: on-ground, elytra and creative-flight state are the logout state.
     */
    @Unique
    private boolean vs$loggedOutStanding() {
        return onGround() && !isFallFlying() && !getAbilities().flying;
    }

    @Inject(method = "addAdditionalSaveData", at = @At("RETURN"))
    void vs$rememberLastShip(final CompoundTag compoundTag, final CallbackInfo ci) {
        // Case 1: logging out while still auto-seated (never stood). A mounted passenger is NOT "being dragged",
        // so the normal path below would skip it -- read the seat's ship anchor and save it so the next login
        // re-seats them. (The seat entity itself does not persist; see ShipMountingEntity.shouldBeSaved.)
        if (getVehicle() instanceof ShipMountingEntity seat
            && seat.vs$isPassengerSeat()
            && seat.getDriveShipId() != null
            && seat.getDriveRelPos() != null) {
            compoundTag.putLong("LastShipId", seat.getDriveShipId());
            compoundTag.putDouble("RelativeShipX", seat.getDriveRelPos().x);
            compoundTag.putDouble("RelativeShipY", seat.getDriveRelPos().y);
            compoundTag.putDouble("RelativeShipZ", seat.getDriveRelPos().z);
            compoundTag.putBoolean(VS_SEATED, true);
            return;
        }

        // Case 2: normal -- logging out while standing on / carried by a ship.
        final EntityDraggingInformation draggingInformation =
            ((IEntityDraggingInformationProvider) this).getDraggingInformation();
        if (!draggingInformation.isEntityBeingDraggedByAShip())
            return;
        @Nullable final Long lastShipId = draggingInformation.getLastShipStoodOn();
        if (lastShipId == null)
            return;
        final Ship ship = VSGameUtilsKt.getShipObjectWorld(serverLevel()).getAllShips().getById(lastShipId);
        if (ship == null)
            return;
        compoundTag.putLong("LastShipId", lastShipId);
        // Prefer the carry's authoritative ship-space position; fall back to a worldToShip recompute.
        final Vector3dc best = draggingInformation.bestRelativeEntityPosition();
        final Vector3d playerShipPosition = (best != null)
            ? new Vector3d(best)
            : ship.getWorldToShip().transformPosition(new Vector3d(getX(), getY(), getZ()));
        compoundTag.putDouble("RelativeShipX", playerShipPosition.x);
        compoundTag.putDouble("RelativeShipY", playerShipPosition.y);
        compoundTag.putDouble("RelativeShipZ", playerShipPosition.z);
    }
}
