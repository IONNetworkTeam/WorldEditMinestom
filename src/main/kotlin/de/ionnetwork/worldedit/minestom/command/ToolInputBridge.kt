package de.ionnetwork.worldedit.minestom.command

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.command.tool.BlockTool
import com.sk89q.worldedit.command.tool.DoubleActionBlockTool
import com.sk89q.worldedit.command.tool.DoubleActionTraceTool
import com.sk89q.worldedit.command.tool.NavigationWand
import com.sk89q.worldedit.command.tool.SelectionWand
import com.sk89q.worldedit.command.tool.Tool
import com.sk89q.worldedit.command.tool.TraceTool
import com.sk89q.worldedit.event.platform.BlockInteractEvent
import com.sk89q.worldedit.event.platform.InputType
import com.sk89q.worldedit.event.platform.Interaction
import com.sk89q.worldedit.event.platform.PlayerInputEvent
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.session.SessionKey
import com.sk89q.worldedit.session.SessionOwner
import com.sk89q.worldedit.util.Direction
import com.sk89q.worldedit.util.Location
import com.sk89q.worldedit.world.item.ItemType
import de.ionnetwork.worldedit.minestom.actor.MinestomSessionKey
import net.minestom.server.coordinate.Point
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.GlobalEventHandler
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerHandAnimationEvent
import net.minestom.server.event.player.PlayerStartDiggingEvent
import net.minestom.server.event.player.PlayerUseItemEvent
import net.minestom.server.instance.block.BlockFace
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Makes clicking with a bound tool do something.
 *
 * `/tool` and `/brush` only *bind* a tool to the held item; WorldEdit's commands never use it. Using
 * it is the platform's job: on every click the platform posts a [PlayerInputEvent] or a
 * [BlockInteractEvent] and WorldEdit's own handler finds the tool and runs it. Without this listener
 * the binding succeeded, the builder was told so, and then every click did nothing.
 *
 * The mapping follows WorldEdit's Bukkit listener, which every tool was written against:
 *
 * | click                    | WorldEdit event                | tools it reaches                     |
 * |--------------------------|--------------------------------|--------------------------------------|
 * | right click, air or block| [InputType.SECONDARY]          | [TraceTool] - every brush            |
 * | right click on a block   | [Interaction.OPEN]             | [BlockTool] - `repl`, `info`, `tree` |
 * | left click on a block    | [Interaction.HIT]              | [DoubleActionBlockTool]'s other half |
 * | left click (swing)       | [InputType.PRIMARY]            | [DoubleActionTraceTool]'s other half |
 *
 * Each click is only forwarded when the held item carries a tool of the kind that click reaches,
 * and that is decided here on the map thread, before anything is queued. It has to be: one physical
 * right click on a block arrives as two Minestom events, and so does a creative left click, and
 * queuing both would refuse the second as "already running". Deciding up front also means an
 * ordinary click - no tool bound - costs one map lookup and never leaves the map thread.
 *
 * The tool itself then runs exactly like a typed command (see [WorldEditCommandBridge.submit]):
 * on an edit worker, behind the guard, in the builder's own build session.
 *
 * Two of WorldEdit's tools are deliberately left alone. WorldEdit binds its selection wand and its
 * navigation compass to every new session on its own. The selection belongs to the build server's
 * wand (which is why `//wand` is not exposed either), and the compass is an item the build server
 * may well use for something of its own - so a click with either is ignored unless the builder
 * bound the navigation wand to a different item themselves.
 */
internal object ToolInputBridge {

    /**
     * When a left click on a block last reached WorldEdit, per player.
     *
     * Minestom can report one creative left click as both the start of digging and the break that
     * follows; only the first should act.
     */
    private val lastHit = ConcurrentHashMap<UUID, Long>()

    private const val SAME_CLICK_NANOS = 150_000_000L

    fun register(events: GlobalEventHandler) {
        events.addListener(PlayerUseItemEvent::class.java) { event ->
            if (event.hand != PlayerHand.MAIN) return@addListener
            if (input(event.player, InputType.SECONDARY)) event.isCancelled = true
        }
        events.addListener(PlayerHandAnimationEvent::class.java) { event ->
            if (event.hand != PlayerHand.MAIN) return@addListener
            input(event.player, InputType.PRIMARY)
        }
        events.addListener(PlayerBlockInteractEvent::class.java) { event ->
            if (event.hand != PlayerHand.MAIN) return@addListener
            if (blockInteract(event.player, event.blockPosition, event.blockFace, Interaction.OPEN)) {
                event.isCancelled = true
                event.isBlockingItemUse = true
            }
        }
        events.addListener(PlayerStartDiggingEvent::class.java) { event ->
            if (hit(event.player, event.blockPosition, event.blockFace)) event.isCancelled = true
        }
        events.addListener(PlayerBlockBreakEvent::class.java) { event ->
            if (hit(event.player, event.blockPosition, event.blockFace)) event.isCancelled = true
        }
    }

    fun forget(player: UUID) {
        lastHit.remove(player)
    }

    /** Forwards a click that is not aimed at a particular block. */
    private fun input(player: Player, type: InputType): Boolean {
        val tool = boundTool(player) ?: return false
        val reaches = when (type) {
            InputType.PRIMARY -> tool is DoubleActionTraceTool
            InputType.SECONDARY -> tool is TraceTool
        }
        if (!reaches) return false
        WorldEditCommandBridge.submit(player, "tool ${type.name.lowercase()}", quietWhenBusy = true) { actor ->
            WorldEdit.getInstance().eventBus.post(PlayerInputEvent(actor, type))
        }
        return true
    }

    /**
     * A left click on a block. Returns whether the tool took it, in which case the block must not
     * also be broken - that is what a left click with `/tool repl` would otherwise do in creative.
     */
    private fun hit(player: Player, position: Point, face: BlockFace): Boolean {
        val tool = boundTool(player) ?: return false
        if (tool !is DoubleActionBlockTool) return false
        val now = System.nanoTime()
        val previous = lastHit.put(player.uuid, now)
        if (previous != null && now - previous < SAME_CLICK_NANOS) return true
        forward(player, position, face, Interaction.HIT)
        return true
    }

    private fun blockInteract(player: Player, position: Point, face: BlockFace, interaction: Interaction): Boolean {
        val tool = boundTool(player) ?: return false
        if (tool !is BlockTool) return false
        forward(player, position, face, interaction)
        return true
    }

    private fun forward(player: Player, position: Point, face: BlockFace, interaction: Interaction) {
        val x = position.blockX()
        val y = position.blockY()
        val z = position.blockZ()
        WorldEditCommandBridge.submit(player, "tool ${interaction.name.lowercase()}", quietWhenBusy = true) { actor ->
            val location = Location(actor.world, Vector3.at(x.toDouble(), y.toDouble(), z.toDouble()))
            WorldEdit.getInstance().eventBus.post(BlockInteractEvent(actor, location, face.toWorldEdit(), interaction))
        }
    }

    /**
     * The tool bound to whatever [player] holds in their main hand, if a click with it should reach
     * WorldEdit at all.
     *
     * Only an existing session is consulted. A builder who has never run a WorldEdit command has no
     * session and therefore no tools, and creating one here - on every click anyone makes anywhere -
     * would be the expensive way to find that out.
     */
    private fun boundTool(player: Player): Tool? {
        val material = player.itemInMainHand.material()
        val type = ItemType.REGISTRY.get(material.key().asString()) ?: return null
        val session = WorldEdit.getInstance().sessionManager.getIfPresent(SessionLookup(player)) ?: return null
        val tool = session.getTool(type) ?: return null
        return when {
            tool is SelectionWand -> null
            tool is NavigationWand && type.id() == WorldEdit.getInstance().configuration.navigationWand -> null
            else -> tool
        }
    }

    private fun BlockFace.toWorldEdit(): Direction = when (this) {
        BlockFace.TOP -> Direction.UP
        BlockFace.BOTTOM -> Direction.DOWN
        BlockFace.NORTH -> Direction.NORTH
        BlockFace.SOUTH -> Direction.SOUTH
        BlockFace.WEST -> Direction.WEST
        BlockFace.EAST -> Direction.EAST
    }

    /**
     * Just enough of a session owner to look a session up by. The real actor needs the player's
     * build session to construct, and a click with no tool bound should not have to resolve one.
     */
    private class SessionLookup(private val player: Player) : SessionOwner {
        override fun getSessionKey(): SessionKey = MinestomSessionKey(player.uuid, player.username)
        override fun getGroups(): Array<String> = emptyArray()
        override fun checkPermission(permission: String) = Unit
        override fun hasPermission(permission: String): Boolean = true
    }
}
