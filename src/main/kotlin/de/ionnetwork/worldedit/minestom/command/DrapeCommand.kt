package de.ionnetwork.worldedit.minestom.command

import com.sk89q.worldedit.LocalConfiguration
import com.sk89q.worldedit.LocalSession
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.WorldEditException
import com.sk89q.worldedit.command.tool.DoubleActionBlockTool
import com.sk89q.worldedit.entity.Player as WorldEditPlayer
import com.sk89q.worldedit.extension.input.InputParseException
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.extension.platform.Actor
import com.sk89q.worldedit.extension.platform.Platform
import com.sk89q.worldedit.function.pattern.Pattern
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.util.Direction
import com.sk89q.worldedit.util.HandSide
import com.sk89q.worldedit.util.Location
import de.ionnetwork.worldedit.minestom.actor.MinestomPlayerActor
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import net.minestom.server.MinecraftServer
import net.minestom.server.command.builder.Command
import net.minestom.server.command.builder.arguments.ArgumentType
import net.minestom.server.entity.Player
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * `//drape` and `//drapetool`: a rope, vine or chain hung between two points, sagging under its own
 * weight.
 *
 * WorldEdit's own `//line` is straight, and its `//curve` needs a convex selection, which this server
 * does not offer (the build server's selection is a box). Neither sags.
 *
 * - `//drape <pattern> [sag]` hangs it between the builder's two selection corners.
 * - `//drapetool <pattern> [sag]` binds it to the held item: left click a block for one end, right
 *   click another for the other end, and it is hung. The start stays set, so a row of drapes from one
 *   anchor is one left click and several right clicks.
 *
 * Both go through [WorldEditCommandBridge.submit] and an ordinary WorldEdit edit session, so the
 * guard, the block limit and the build server's `/undo` treat a drape like any other edit.
 */
internal object DrapeCommand {

    fun register() {
        register(listOf("/drape", "drape"), ::drape)
        register(listOf("/drapetool", "drapetool"), ::bindTool)
    }

    private fun register(candidates: List<String>, run: (MinestomPlayerActor, Array<String>) -> Unit) {
        val names = candidates.filter { MinecraftServer.getCommandManager().getCommand(it) == null }
        if (names.isEmpty()) return
        val command = Command(names.first(), *names.drop(1).toTypedArray())
        val arguments = ArgumentType.StringArray("args")
        command.setDefaultExecutor { sender, context ->
            (sender as? Player)?.let { submit(it, context.commandName, emptyArray(), run) }
        }
        command.addSyntax({ sender, context ->
            (sender as? Player)?.let { submit(it, context.commandName, context.get(arguments), run) }
        }, arguments)
        MinecraftServer.getCommandManager().register(command)
    }

    private fun submit(
        player: Player,
        name: String,
        args: Array<String>,
        run: (MinestomPlayerActor, Array<String>) -> Unit
    ) {
        val label = "/" + (listOf(name) + args).joinToString(" ")
        WorldEditCommandBridge.submit(player, label, quietWhenBusy = false) { actor -> run(actor, args) }
    }

    /** `//drape <pattern> [sag]` between the build server's two corners. */
    internal fun drape(actor: Actor, args: Array<String>) {
        val settings = parse(actor, args, "//drape") ?: return
        val target = (actor as? WorldEditPlayer)?.world as? GuardedWorld ?: return
        val pos1 = target.target.pos1()
        val pos2 = target.target.pos2()
        if (pos1 == null || pos2 == null) {
            actor.printError("Set both corners first (wand or //pos1 and //pos2): the drape hangs between them.")
            return
        }
        val session = WorldEdit.getInstance().sessionManager.get(actor)
        val placed = hang(
            actor, session,
            BlockVector3.at(pos1.x(), pos1.y(), pos1.z()),
            BlockVector3.at(pos2.x(), pos2.y(), pos2.z()),
            settings
        ) ?: return
        actor.print("Draped $placed blocks.")
    }

    /** `//drapetool <pattern> [sag]`: binds a [DrapeTool] to the item in hand. */
    internal fun bindTool(actor: Actor, args: Array<String>) {
        val settings = parse(actor, args, "//drapetool") ?: return
        val player = actor as? WorldEditPlayer ?: return
        val item = player.getItemInHand(HandSide.MAIN_HAND).type
        val session = WorldEdit.getInstance().sessionManager.get(actor)
        try {
            session.setTool(item, DrapeTool(settings))
        } catch (e: WorldEditException) {
            actor.printError("Can't bind the drape tool to ${item.id()}: hold an item that isn't a block.")
            return
        }
        actor.print("Drape tool bound to ${item.id()}. Left click a block for the start, right click for the end.")
    }

    internal class Settings(val pattern: Pattern, val sag: Double?)

    private fun parse(actor: Actor, args: Array<String>, usage: String): Settings? {
        if (args.isEmpty() || args.size > 2) {
            actor.printError("Usage: $usage <pattern> [sag]  -  sag is how many blocks the middle hangs down.")
            return null
        }
        val sag = args.getOrNull(1)?.let {
            val value = it.toDoubleOrNull()
            if (value == null || value < 0 || value > MAX_SAG) {
                actor.printError("Sag must be a number from 0 to ${MAX_SAG.toInt()}, got '$it'.")
                return null
            }
            value
        }
        val world = (actor as? WorldEditPlayer)?.world
        val context = ParserContext().apply {
            this.actor = actor
            this.world = world
            this.extent = world
            this.session = WorldEdit.getInstance().sessionManager.get(actor)
        }
        val pattern = try {
            WorldEdit.getInstance().patternFactory.parseFromInput(args[0], context)
        } catch (e: InputParseException) {
            actor.printError(e.richMessage)
            return null
        }
        return Settings(pattern, sag)
    }

    /** Places one drape and returns how many blocks it changed, or `null` if it was refused. */
    internal fun hang(
        actor: Actor,
        session: LocalSession,
        from: BlockVector3,
        to: BlockVector3,
        settings: Settings
    ): Int? {
        val points = DrapeShape.points(from, to, settings.sag ?: DrapeShape.defaultSag(from, to))
        val editSession = session.createEditSession(actor)
        try {
            for (point in points) editSession.setBlock(point, settings.pattern)
        } catch (e: WorldEditException) {
            actor.printError(e.richMessage)
            return null
        } finally {
            editSession.close()
            session.remember(editSession)
        }
        return editSession.blockChangeCount
    }

    private const val MAX_SAG = 256.0
}

/**
 * The click half of the drape: left click sets the start, right click hangs a drape to the clicked
 * block. A [DoubleActionBlockTool] because that is exactly the left/right split WorldEdit already
 * forwards (see [ToolInputBridge]).
 */
internal class DrapeTool(private val settings: DrapeCommand.Settings) : DoubleActionBlockTool {

    @Volatile
    private var start: BlockVector3? = null

    override fun canUse(actor: Actor): Boolean = true

    /** Left click: the start. */
    override fun actSecondary(
        server: Platform,
        config: LocalConfiguration,
        player: WorldEditPlayer,
        session: LocalSession,
        clicked: Location,
        face: Direction?
    ): Boolean {
        val point = clicked.toVector().toBlockPoint()
        start = point
        player.print("Drape start set at ${point.x()}, ${point.y()}, ${point.z()}. Right click the other end.")
        return true
    }

    /** Right click: hang from the start to here. */
    override fun actPrimary(
        server: Platform,
        config: LocalConfiguration,
        player: WorldEditPlayer,
        session: LocalSession,
        clicked: Location,
        face: Direction?
    ): Boolean {
        val from = start
        if (from == null) {
            player.printError("Left click a block first to set where the drape starts.")
            return true
        }
        val to = clicked.toVector().toBlockPoint()
        val placed = DrapeCommand.hang(player, session, from, to, settings) ?: return true
        player.print("Draped $placed blocks.")
        return true
    }
}

/**
 * The shape: a parabola hung between two blocks, as a connected run of block positions.
 *
 * A real rope hangs in a catenary, but for the spans and sags anyone builds by hand the two are within
 * a block of each other, and a parabola lets the sag be stated directly - "the middle hangs 4 blocks
 * below the straight line" - instead of as a cable length that has to be guessed.
 */
internal object DrapeShape {

    /** A gentle hang: an eighth of the span, at least one block. */
    fun defaultSag(from: BlockVector3, to: BlockVector3): Double {
        val dx = (to.x() - from.x()).toDouble()
        val dz = (to.z() - from.z()).toDouble()
        return max(1.0, sqrt(dx * dx + dz * dz) / 8.0)
    }

    /**
     * Every block on the curve from [from] to [to], both included, with each one sharing a face with
     * the next. Face-connected, not just touching at corners, because a vine or chain that only meets
     * diagonally reads as a dotted line rather than one hanging piece.
     */
    fun points(from: BlockVector3, to: BlockVector3, sag: Double): List<BlockVector3> {
        val dx = (to.x() - from.x()).toDouble()
        val dy = (to.y() - from.y()).toDouble()
        val dz = (to.z() - from.z()).toDouble()
        // Enough samples that consecutive ones are never more than a block apart, sag included.
        val length = abs(dx) + abs(dy) + abs(dz) + 4 * sag
        val steps = max(1, (length * 4).roundToInt())

        val result = LinkedHashSet<BlockVector3>()
        var previous: BlockVector3? = null
        for (i in 0..steps) {
            val t = i.toDouble() / steps
            val drop = 4 * sag * t * (1 - t)
            val point = BlockVector3.at(
                (from.x() + dx * t).roundToInt(),
                (from.y() + dy * t - drop).roundToInt(),
                (from.z() + dz * t).roundToInt()
            )
            previous?.let { connect(it, point, result) }
            result += point
            previous = point
        }
        return result.toList()
    }

    /** Fills the gap between two samples one axis at a time, vertical last so it reads as hanging. */
    private fun connect(from: BlockVector3, to: BlockVector3, into: MutableSet<BlockVector3>) {
        var x = from.x()
        var y = from.y()
        var z = from.z()
        while (x != to.x()) { x += if (to.x() > x) 1 else -1; into += BlockVector3.at(x, y, z) }
        while (z != to.z()) { z += if (to.z() > z) 1 else -1; into += BlockVector3.at(x, y, z) }
        while (y != to.y()) { y += if (to.y() > y) 1 else -1; into += BlockVector3.at(x, y, z) }
    }
}
