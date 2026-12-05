package de.ionnetwork.worldedit.minestom.command

import com.sk89q.worldedit.LocalConfiguration
import com.sk89q.worldedit.LocalSession
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.WorldEditException
import com.sk89q.worldedit.command.tool.TraceTool
import com.sk89q.worldedit.entity.Player as WorldEditPlayer
import com.sk89q.worldedit.extension.input.InputParseException
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.extension.platform.Actor
import com.sk89q.worldedit.extension.platform.Platform
import com.sk89q.worldedit.extent.Extent
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard
import com.sk89q.worldedit.function.mask.Mask
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.regions.AbstractRegion
import com.sk89q.worldedit.regions.RegionOperationException
import com.sk89q.worldedit.session.ClipboardHolder
import com.sk89q.worldedit.util.HandSide
import com.sk89q.worldedit.util.formatting.text.TextComponent
import com.sk89q.worldedit.world.World
import de.ionnetwork.worldedit.minestom.world.GuardedWorld

/**
 * `//copyisland` and `//islandtool`: copy one floating island - every block connected to the one
 * clicked, and nothing else - into the clipboard.
 *
 * `//copy` only takes a box, and a box around an island also takes whatever else is inside it: a
 * neighbouring island's edge, a bridge, the air that `//paste` then stamps over the destination.
 *
 * - `//islandtool [stop-at]` binds it to the held item: right click an island, from any distance.
 * - `//copyisland [stop-at]` copies the island you are looking at, once.
 *
 * "Connected" includes diagonals, so loose leaves and overhangs that only touch at an edge or a
 * corner come along. `stop-at` is an optional mask (`chain`, `##fences`, `chain,oak_fence`) of blocks
 * that are neither copied nor followed: the bridge or chain linking this island to the next one.
 *
 * The clipboard holds only the island's blocks, not the box around them, so a plain `//paste`
 * places the island and leaves everything around it alone. Its origin is where the builder stood,
 * exactly like `//copy`.
 */
internal object IslandCommand {

    /** How far `//islandtool` and `//copyisland` reach for the clicked block. */
    private const val REACH = 300

    fun register() {
        registerExtraCommand(listOf("/copyisland", "copyisland")) { actor, args -> copyLookedAt(actor, args) }
        registerExtraCommand(listOf("/islandtool", "islandtool")) { actor, args -> bindTool(actor, args) }
    }

    internal fun copyLookedAt(actor: Actor, args: Array<String>) {
        val player = actor as? WorldEditPlayer ?: return
        val stopAt = parse(actor, args, "//copyisland") ?: return
        val session = WorldEdit.getInstance().sessionManager.get(actor)
        copyAtCrosshair(player, session, stopAt.mask)
    }

    internal fun bindTool(actor: Actor, args: Array<String>) {
        val player = actor as? WorldEditPlayer ?: return
        val stopAt = parse(actor, args, "//islandtool") ?: return
        val item = player.getItemInHand(HandSide.MAIN_HAND).type
        val session = WorldEdit.getInstance().sessionManager.get(actor)
        try {
            session.setTool(item, IslandTool(stopAt.mask))
        } catch (e: WorldEditException) {
            actor.printError("Can't bind the island tool to ${item.id()}: hold an item that isn't a block.")
            return
        }
        actor.print("Island tool bound to ${item.id()}. Right click an island to copy it.")
    }

    /** The optional stop-at mask; a wrapper so "no mask" and "refused" are told apart. */
    internal class StopAt(val mask: Mask?)

    private fun parse(actor: Actor, args: Array<String>, usage: String): StopAt? {
        if (args.size > 1) {
            actor.printError("Usage: $usage [stop-at]  -  e.g. $usage chain,##fences to leave bridges behind.")
            return null
        }
        val input = args.firstOrNull() ?: return StopAt(null)
        val world = (actor as? WorldEditPlayer)?.world
        val context = ParserContext().apply {
            this.actor = actor
            this.world = world
            this.extent = world
            this.session = WorldEdit.getInstance().sessionManager.get(actor)
        }
        return try {
            StopAt(WorldEdit.getInstance().maskFactory.parseFromInput(input, context))
        } catch (e: InputParseException) {
            actor.printError(e.richMessage)
            null
        }
    }

    internal fun copyAtCrosshair(player: WorldEditPlayer, session: LocalSession, stopAt: Mask?) {
        val hit = player.getBlockTrace(REACH, false)
        if (hit == null) {
            player.printError("No block in sight: look at the island you want to copy.")
            return
        }
        copy(player, session, hit.toVector().toBlockPoint(), stopAt)
    }

    /** Copies the island containing [start] into [session]'s clipboard. */
    internal fun copy(player: WorldEditPlayer, session: LocalSession, start: BlockVector3, stopAt: Mask?) {
        val world = player.world
        val limit = (world as? GuardedWorld)?.target?.maxBlocks() ?: DEFAULT_LIMIT
        val island = when (val found = IslandShape.find(world, start, stopAt, limit)) {
            is IslandShape.Result.Found -> found.blocks
            IslandShape.Result.Empty -> {
                player.printError("That's air: look at a block of the island.")
                return
            }
            IslandShape.Result.TooBig -> {
                player.printError(
                    "That island is bigger than $limit blocks, or it is connected to the ground. " +
                        "Copy part of it with //copy, or leave its connections out: //islandtool chain,##fences"
                )
                return
            }
        }

        val region = BlockSetRegion(world, island)
        val clipboard = BlockArrayClipboard(region)
        clipboard.origin = player.location.toVector().toBlockPoint()
        for (position in island) clipboard.setBlock(position, world.getFullBlock(position))
        session.clipboard = ClipboardHolder(clipboard)
        player.print(TextComponent.of("Copied the island: ${island.size} blocks. //paste to place it."))
    }

    private const val DEFAULT_LIMIT = 500_000
}

/** Right click: copy the island under the crosshair. */
internal class IslandTool(private val stopAt: Mask?) : TraceTool {

    override fun canUse(actor: Actor): Boolean = true

    override fun actPrimary(
        server: Platform,
        config: LocalConfiguration,
        player: WorldEditPlayer,
        session: LocalSession
    ): Boolean {
        IslandCommand.copyAtCrosshair(player, session, stopAt)
        return true
    }
}

/**
 * The flood fill behind the island tools: every non-air block reachable from the start through
 * faces, edges or corners, without stepping onto a stop-at block.
 */
internal object IslandShape {

    sealed interface Result {
        class Found(val blocks: Set<BlockVector3>) : Result
        data object Empty : Result
        /** More than the limit: almost always the island touching the ground, which is the whole map. */
        data object TooBig : Result
    }

    fun find(extent: Extent, start: BlockVector3, stopAt: Mask?, limit: Int): Result {
        if (!isPart(extent, start, stopAt)) return Result.Empty
        val found = LinkedHashSet<BlockVector3>()
        val queue = ArrayDeque<BlockVector3>()
        found += start
        queue += start
        val minY = extent.minimumPoint.y()
        val maxY = extent.maximumPoint.y()
        while (queue.isNotEmpty()) {
            val here = queue.removeFirst()
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                if (dx == 0 && dy == 0 && dz == 0) continue
                val y = here.y() + dy
                if (y < minY || y > maxY) continue
                val next = BlockVector3.at(here.x() + dx, y, here.z() + dz)
                if (next in found || !isPart(extent, next, stopAt)) continue
                if (found.size >= limit) return Result.TooBig
                found += next
                queue += next
            }
        }
        return Result.Found(found)
    }

    private fun isPart(extent: Extent, position: BlockVector3, stopAt: Mask?): Boolean {
        if (extent.getBlock(position).blockType.material.isAir) return false
        return stopAt == null || !stopAt.test(position)
    }
}

/**
 * A region that is exactly a set of blocks.
 *
 * WorldEdit pastes a clipboard by walking its region, so a clipboard over this region pastes the
 * island's blocks and nothing in the box around them - no air stamped over whatever is already at
 * the destination. Rotating and flipping work on the clipboard holder, not the region, so they come
 * for free; growing or shrinking a set of blocks has no sensible meaning and is refused.
 */
internal class BlockSetRegion(world: World?, blocks: Set<BlockVector3>) : AbstractRegion(world) {

    private var blocks: LinkedHashSet<BlockVector3> = LinkedHashSet(blocks)
    private var min: BlockVector3 = blocks.reduce { a, b -> a.getMinimum(b) }
    private var max: BlockVector3 = blocks.reduce { a, b -> a.getMaximum(b) }

    override fun getMinimumPoint(): BlockVector3 = min
    override fun getMaximumPoint(): BlockVector3 = max
    override fun getCenter(): Vector3 = min.add(max).toVector3().divide(2.0)
    override fun getVolume(): Long = blocks.size.toLong()
    override fun contains(position: BlockVector3): Boolean = position in blocks
    override fun iterator(): MutableIterator<BlockVector3> = blocks.iterator()

    override fun shift(change: BlockVector3) {
        blocks = blocks.mapTo(LinkedHashSet()) { it.add(change) }
        min = min.add(change)
        max = max.add(change)
    }

    override fun expand(vararg changes: BlockVector3) =
        throw RegionOperationException(TextComponent.of("An island copy can't be expanded."))

    override fun contract(vararg changes: BlockVector3) =
        throw RegionOperationException(TextComponent.of("An island copy can't be contracted."))

    override fun clone(): AbstractRegion = BlockSetRegion(world, blocks)
}
