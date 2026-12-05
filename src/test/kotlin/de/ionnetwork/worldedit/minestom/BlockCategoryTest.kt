package de.ionnetwork.worldedit.minestom

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.event.platform.CommandEvent
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.regions.CuboidRegion
import com.sk89q.worldedit.regions.selector.CuboidRegionSelector
import com.sk89q.worldedit.util.Location
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import net.minestom.server.instance.block.Block
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Block tags (`##stairs`) come from Minestom's vanilla tag data, and `//replace ##stairs ^<type>`
 * swaps every kind of stair while each keeps its facing, half and shape.
 */
class BlockCategoryTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
    }

    @Test
    fun `replace every kind of stair and keep its orientation`() {
        val target = FakeEditTarget()
        val oak = Block.OAK_STAIRS.withProperties(mapOf("facing" to "west", "half" to "top"))
        val brick = Block.STONE_BRICK_STAIRS.withProperties(mapOf("facing" to "north", "shape" to "outer_left"))
        target.world[Triple(0, 64, 0)] = oak
        target.world[Triple(1, 64, 0)] = brick
        target.world[Triple(2, 64, 0)] = Block.STONE

        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        val player = TestPlayer(world, Location(world, Vector3.at(0.5, 70.0, 0.5), 0f, 0f))
        val session = WorldEdit.getInstance().sessionManager.get(player)
        val context = ParserContext().apply {
            actor = player; this.world = world; extent = world; this.session = session
        }
        val mask = WorldEdit.getInstance().maskFactory.parseFromInput("##stairs", context)
        val pattern = WorldEdit.getInstance().patternFactory.parseFromInput("^spruce_stairs", context)

        session.createEditSession(player).use { edit ->
            edit.replaceBlocks(CuboidRegion(BlockVector3.at(0, 64, 0), BlockVector3.at(2, 64, 0)), mask, pattern)
        }

        val placed = target.appliedChanges.associate { it.x() to it.block() }
        assertEquals(2, placed.size, "only the two stairs change: $placed")
        assertEquals(Block.SPRUCE_STAIRS.withProperties(oak.properties()), placed[0])
        assertEquals(Block.SPRUCE_STAIRS.withProperties(brick.properties()), placed[1])
    }

    /** Typed as a builder would, through WorldEdit's own `//replace`; returns what it placed at x=3. */
    private fun replaceCommand(to: String): Pair<Map<String, String>, List<String>> {
        val target = FakeEditTarget()
        target.world[Triple(3, 64, 0)] = Block.OAK_STAIRS.withProperties(mapOf("facing" to "west", "half" to "top"))
        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        val player = TestPlayer(world, Location(world, Vector3.at(0.5, 64.0, 0.5), 0f, 0f))
        val session = WorldEdit.getInstance().sessionManager.get(player)
        session.setRegionSelector(world, CuboidRegionSelector(world, BlockVector3.at(3, 64, 0), BlockVector3.at(3, 64, 0)))
        WorldEdit.getInstance().eventBus.post(CommandEvent(player, "//replace ##stairs $to"))
        val placed = target.appliedChanges.singleOrNull()?.block()
        assertEquals(Block.SPRUCE_STAIRS.id(), placed?.id(), "nothing replaced: ${player.messages}")
        return placed!!.properties() to player.messages
    }

    @Test
    fun `the replace command keeps orientation with a caret`() {
        val (kept, _) = replaceCommand("^spruce_stairs")
        assertEquals("west", kept["facing"])
        assertEquals("top", kept["half"])

        // The other way round from ^#facingme: the type changes, then the steps turn toward the
        // builder at x=0.5 - so this stair, east of them, ends up facing east - and half survives.
        val (turned, _) = replaceCommand("#facingme[^spruce_stairs]")
        assertEquals("east", turned["facing"])
        assertEquals("top", turned["half"])
    }

    @Test
    fun `tags include every kind of stair`() {
        val stairs = com.sk89q.worldedit.world.block.BlockCategory.REGISTRY.get("minecraft:stairs")!!.all
        assertTrue(stairs.size > 30, "only ${stairs.size} stairs")
        assertTrue(stairs.none { !it.id().endsWith("_stairs") }, stairs.toString())
    }
}
