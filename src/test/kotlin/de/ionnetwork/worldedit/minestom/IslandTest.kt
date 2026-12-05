package de.ionnetwork.worldedit.minestom

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.event.platform.CommandEvent
import com.sk89q.worldedit.event.platform.InputType
import com.sk89q.worldedit.event.platform.PlayerInputEvent
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.util.Location
import com.sk89q.worldedit.world.item.ItemType
import de.ionnetwork.worldedit.minestom.command.IslandCommand
import de.ionnetwork.worldedit.minestom.command.IslandShape
import de.ionnetwork.worldedit.minestom.command.IslandTool
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import net.minestom.server.instance.block.Block
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `//islandtool` / `//copyisland`: the island under the crosshair, and only it, into the clipboard.
 *
 * The test world: island A is a 3x3 stone pad at y=64 around the origin with a leaf touching it only
 * at a corner; island B is a separate pad a gap away; island C hangs off A by a chain.
 */
class IslandTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
    }

    private val islandA = buildSet {
        for (x in -1..1) for (z in -1..1) add(BlockVector3.at(x, 64, z))
        add(BlockVector3.at(2, 65, 2)) // corner-only leaf
    }
    private val chain = BlockVector3.at(-2, 64, 0)
    private val islandC = buildSet { for (x in -4..-3) for (z in -1..1) add(BlockVector3.at(x, 64, z)) }
    private val islandB = buildSet { for (x in 5..6) for (z in -1..1) add(BlockVector3.at(x, 64, z)) }

    private fun world(): FakeEditTarget = FakeEditTarget().apply {
        for (p in islandA) world[Triple(p.x(), p.y(), p.z())] = Block.STONE
        world[Triple(2, 65, 2)] = Block.OAK_LEAVES
        world[Triple(chain.x(), chain.y(), chain.z())] = Block.OAK_FENCE
        for (p in islandC) world[Triple(p.x(), p.y(), p.z())] = Block.DIRT
        for (p in islandB) world[Triple(p.x(), p.y(), p.z())] = Block.GLASS
    }

    private fun playerIn(target: FakeEditTarget, x: Double = 0.5, y: Double = 70.0, z: Double = 0.5): TestPlayer {
        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        return TestPlayer(world, Location(world, Vector3.at(x, y, z), 0f, 90f))
    }

    private fun clipboardBlocks(player: TestPlayer): Set<BlockVector3> =
        WorldEdit.getInstance().sessionManager.get(player).clipboard.clipboard.region.toSet()

    @Test
    fun `copies the island with diagonal neighbours and nothing beside it`() {
        val player = playerIn(world())
        val session = WorldEdit.getInstance().sessionManager.get(player)
        IslandCommand.copy(player, session, BlockVector3.at(0, 64, 0), stopAt = null)

        val copied = clipboardBlocks(player)
        assertTrue(copied.containsAll(islandA), "missing part of island A: ${islandA - copied}")
        assertTrue(copied.containsAll(islandC) && chain in copied, "a connected block is a connected block")
        assertTrue(copied.none { it in islandB }, "island B is not connected and must stay out")
        assertEquals(islandA.size + 1 + islandC.size, copied.size)
        assertEquals(BlockVector3.at(0, 70, 0), session.clipboard.clipboard.origin)
    }

    @Test
    fun `stop-at leaves the bridge and what is behind it`() {
        val player = playerIn(world())
        val session = WorldEdit.getInstance().sessionManager.get(player)
        val context = ParserContext().apply {
            actor = player; world = player.world; extent = player.world; this.session = session
        }
        val fences = WorldEdit.getInstance().maskFactory.parseFromInput("oak_fence", context)
        IslandCommand.copy(player, session, BlockVector3.at(0, 64, 0), fences)

        assertEquals(islandA, clipboardBlocks(player))
    }

    @Test
    fun `the ground is refused instead of copying the map`() {
        val target = world()
        val player = playerIn(target)
        val result = IslandShape.find(player.world, BlockVector3.at(0, 64, 0), stopAt = null, limit = 5)
        assertIs<IslandShape.Result.TooBig>(result)
        assertIs<IslandShape.Result.Empty>(IslandShape.find(player.world, BlockVector3.at(0, 80, 0), null, 100))
    }

    @Test
    fun `paste places the island and leaves the box around it alone`() {
        val target = world()
        val player = playerIn(target)
        val session = WorldEdit.getInstance().sessionManager.get(player)
        IslandCommand.copy(player, session, BlockVector3.at(0, 64, 0), stopAt = null)

        // Something already standing at the destination, inside the island's bounding box but not
        // part of the island: a //copy of the box would overwrite it with air.
        target.world[Triple(101, 65, 1)] = Block.GOLD_BLOCK
        player.setLocation(Location(player.world, Vector3.at(100.5, 70.0, 0.5), 0f, 90f))
        WorldEdit.getInstance().eventBus.post(CommandEvent(player, "//paste"))

        val placed = target.appliedChanges.associate { Triple(it.x(), it.y(), it.z()) to it.block() }
        assertEquals(Block.STONE, placed[Triple(100, 64, 0)], "island not pasted: ${player.messages}")
        assertEquals(Block.OAK_LEAVES, placed[Triple(102, 65, 2)])
        assertTrue(Triple(101, 65, 1) !in placed, "the paste wrote into the box around the island")
        assertTrue(placed.values.none { it.name().endsWith("air") }, "the paste wrote air")
    }

    @Test
    fun `a rotated island pastes whole`() {
        val target = world()
        val player = playerIn(target)
        val session = WorldEdit.getInstance().sessionManager.get(player)
        IslandCommand.copy(player, session, BlockVector3.at(0, 64, 0), stopAt = null)
        val size = clipboardBlocks(player).size

        player.setLocation(Location(player.world, Vector3.at(100.5, 70.0, 0.5), 0f, 90f))
        WorldEdit.getInstance().eventBus.post(CommandEvent(player, "//rotate 90"))
        WorldEdit.getInstance().eventBus.post(CommandEvent(player, "//paste"))

        val placed = target.appliedChanges.filter { it.x() >= 90 }
        assertEquals(size, placed.size, player.messages.toString())
        // Rotated 90 degrees about the origin: the leaf at (+2, +2) from it lands at (-2, +2).
        assertTrue(placed.any { it.block() == Block.OAK_LEAVES && it.x() == 98 && it.z() == 2 }, placed.toString())
    }

    @Test
    fun `a right click with the bound tool copies the island below`() {
        val player = playerIn(world())
        val session = WorldEdit.getInstance().sessionManager.get(player)
        session.setTool(ItemType.REGISTRY.get("minecraft:stick")!!, IslandTool(null))

        val event = PlayerInputEvent(player, InputType.SECONDARY)
        WorldEdit.getInstance().eventBus.post(event)

        assertTrue(event.isCancelled, "WorldEdit did not take the click")
        assertTrue(clipboardBlocks(player).containsAll(islandA), player.messages.toString())
    }
}
