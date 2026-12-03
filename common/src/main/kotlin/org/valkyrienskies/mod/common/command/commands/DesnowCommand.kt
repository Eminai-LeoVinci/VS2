package org.valkyrienskies.mod.common.command.commands

import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.SnowLayerBlock
import net.minecraft.world.phys.BlockHitResult
import net.neoforged.neoforge.common.ModConfigSpec
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.command.arguments.ShipArgument
import org.valkyrienskies.mod.common.command.hasOpPermission
import org.valkyrienskies.mod.common.config.VSConfigUpdater
import org.valkyrienskies.mod.common.config.VSGameConfig
import org.valkyrienskies.mod.common.entity.ShipMountingEntity
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider

/**
 * Snow on ships (companion to [DryCommand]):
 *
 * - `/vs desnow` clears every snow layer off the ship you are on (or looking at). Anyone can use it on their own
 *   ship. `/vs desnow <ships>` takes a ship selector (`@v` for every ship) and needs `desnowShipCommandPerms`.
 * - `/vs snow-accumulation on|off` lets snow settle on ships or keeps it off them entirely (MixinBiome), saved as the
 *   server config's `snowOnShips`. Bare `/vs snow-accumulation` says which. Setting it needs operator rights.
 *
 * Only snow LAYERS are cleared; whole snow blocks are building material and stay. The whole chunk claim is walked,
 * not the ship's box: snow lying on the top deck sits one block above the box, which only grows when the ship is
 * rebuilt from its blocks.
 */
object DesnowCommand {
    private const val OPERATOR = 2

    fun register(vs: LiteralArgumentBuilder<CommandSourceStack>) {
        vs.then(
            literal("desnow")
                .executes { desnowOwnShip(it) }
                .then(
                    argument("ships", ShipArgument.ships())
                        .requires { it.hasOpPermission(VSGameConfig.SERVER.Commands.desnowShipCommandPerms) }
                        .executes { desnowSelected(it) }
                )
        ).then(
            literal("snow-accumulation")
                .executes { ctx ->
                    ctx.source.sendSuccess({ Component.literal(state()).withStyle(ChatFormatting.AQUA) }, false)
                    1
                }
                .then(literal("on").requires { it.hasOpPermission(OPERATOR) }.executes { setSnow(it, true) })
                .then(literal("off").requires { it.hasOpPermission(OPERATOR) }.executes { setSnow(it, false) })
        )
    }

    private fun state(): String =
        if (VSGameConfig.SERVER.snowOnShips) "Snow settles on ships (/vs snow-accumulation off to keep it off them)."
        else "Snow is kept off ships (/vs snow-accumulation on to let it settle)."

    private fun setSnow(ctx: CommandContext<CommandSourceStack>, on: Boolean): Int {
        VSGameConfig.SERVER.snowOnShips = on
        // Write it to the server config file too, so it survives a restart.
        @Suppress("UNCHECKED_CAST")
        (VSConfigUpdater.forgeConfigValuesMap["snowOnShips"] as? ModConfigSpec.ConfigValue<Boolean>)?.let {
            runCatching { it.set(on); it.save() }
        }
        ctx.source.sendSuccess({ Component.literal(state()).withStyle(ChatFormatting.GREEN) }, true)
        return 1
    }

    private fun desnowOwnShip(ctx: CommandContext<CommandSourceStack>): Int {
        val ship = shipOf(ctx.source.entity)
        if (ship == null) {
            ctx.source.sendFailure(Component.literal("No ship here. Stand on a ship or look at one, then /vs desnow."))
            return 0
        }
        return report(ctx, listOf(ship))
    }

    private fun desnowSelected(ctx: CommandContext<CommandSourceStack>): Int =
        report(ctx, ShipArgument.getShips(ctx, "ships").toList())

    private fun report(ctx: CommandContext<CommandSourceStack>, ships: List<Ship>): Int {
        var layers = 0
        for (ship in ships) layers += desnow(ctx.source.level, ship)
        val where = ships.singleOrNull()?.let { it.slug ?: "the ship" } ?: "${ships.size} ships"
        ctx.source.sendSuccess(
            { Component.literal("Cleared $layers snow ${if (layers == 1) "layer" else "layers"} from $where.") }, true
        )
        return 1
    }

    /** Remove every snow layer in [ship]'s chunk claim. Returns how many. */
    private fun desnow(level: ServerLevel, ship: Ship): Int {
        var cleared = 0
        val cursor = BlockPos.MutableBlockPos()
        ship.activeChunksSet.forEach { chunkX, chunkZ ->
            val chunk = level.chunkSource.getChunkNow(chunkX, chunkZ) ?: return@forEach
            for (index in chunk.sections.indices) {
                val section = chunk.sections[index]
                if (section.hasOnlyAir()) continue
                val bottomY = (index shl 4) + level.minY
                for (x in 0..15) for (y in 0..15) for (z in 0..15) {
                    if (section.getBlockState(x, y, z).block !is SnowLayerBlock) continue
                    cursor.set((chunkX shl 4) + x, bottomY + y, (chunkZ shl 4) + z)
                    level.setBlock(cursor, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS)
                    cleared++
                }
            }
        }
        return cleared
    }

    /**
     * The ship [entity] is on: the one it sits in (helm or seat), stands on or is carried by, or failing those the
     * one it is looking at (a pick sees ship blocks).
     */
    private fun shipOf(entity: Entity?): Ship? {
        val level = entity?.level() as? ServerLevel ?: return null
        val ships = level.shipObjectWorld.loadedShips
        val vehicle = entity.vehicle
        if (vehicle is ShipMountingEntity) vehicle.driveShipId?.let { ships.getById(it) }?.let { return it }
        if (vehicle != null) level.getShipManagingPos(vehicle.blockPosition())?.let { return it }
        (entity as? IEntityDraggingInformationProvider)?.draggingInformation?.lastShipStoodOn
            ?.let { ships.getById(it) }?.let { return it }
        val hit = entity.pick(10.0, 1.0f, false)
        return if (hit is BlockHitResult) level.getShipManagingPos(hit.blockPos) else null
    }
}
