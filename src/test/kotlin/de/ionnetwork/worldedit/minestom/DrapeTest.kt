package de.ionnetwork.worldedit.minestom

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.event.platform.BlockInteractEvent
import com.sk89q.worldedit.event.platform.Interaction
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.util.Location
import com.sk89q.worldedit.world.item.ItemType
import de.ionnetwork.minestomconversion.extension.edit.EditPosition
import de.ionnetwork.worldedit.minestom.command.DrapeCommand
import de.ionnetwork.worldedit.minestom.command.DrapeShape
import de.ionnetwork.worldedit.minestom.command.DrapeTool
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import net.minestom.server.instance.block.Block
import kotlin.math.abs
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A rope hung between two points: ends where they were asked for, sags in the middle, no gaps. */
class DrapeTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
    }

    private fun assertFaceConnected(points: List<BlockVector3>) {
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val distance = abs(a.x() - b.x()) + abs(a.y() - b.y()) + abs(a.z() - b.z())
            assertEquals(1, distance, "gap between $a and $b")
        }
    }

    @Test
    fun `the curve starts and ends on the two points and sags between them`() {
        val from = BlockVector3.at(0, 80, 0)
        val to = BlockVector3.at(20, 80, 0)
        val points = DrapeShape.points(from, to, 5.0)

        assertEquals(from, points.first())
        assertEquals(to, points.last())
        assertEquals(75, points.minOf { it.y() }, "the middle should hang 5 blocks down")
        // The bottom is a flat run; it should be centred on the middle of the span.
        val bottom = points.filter { it.y() == 75 }.map { it.x() }
        assertEquals(10.0, (bottom.min() + bottom.max()) / 2.0, "lowest run should be in the middle: $bottom")
        assertFaceConnected(points)
    }

    @Test
    fun `uneven and diagonal spans stay connected`() {
        val points = DrapeShape.points(BlockVector3.at(-3, 90, 4), BlockVector3.at(14, 72, -9), 10.0)
        assertFaceConnected(points)
        assertTrue(points.minOf { it.y() } < 72, "a sag of 10 should dip below the lower end")
    }

    @Test
    fun `drape hangs between the build server's two corners`() {
        val target = FakeEditTarget()
        target.setPositions(EditPosition(0, 80, 0), EditPosition(16, 80, 0))
        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        val player = TestPlayer(world, Location(world, Vector3.at(0.5, 80.0, 0.5), 0f, 0f))

        DrapeCommand.drape(player, arrayOf("oak_leaves", "4"))

        val placed = target.appliedChanges
        assertTrue(placed.all { it.block().name() == "minecraft:oak_leaves" })
        assertTrue(placed.any { it.x() == 0 && it.y() == 80 } && placed.any { it.x() == 16 && it.y() == 80 })
        assertEquals(76, placed.minOf { it.y() })
    }

    @Test
    fun `the drape tool hangs from a left click to a right click`() {
        val target = FakeEditTarget()
        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        val player = TestPlayer(world, Location(world, Vector3.at(0.5, 80.0, 0.5), 0f, 0f))

        DrapeCommand.bindTool(player, arrayOf("oak_fence", "3"))
        val session = WorldEdit.getInstance().sessionManager.get(player)
        assertTrue(session.getTool(ItemType.REGISTRY.get("minecraft:stick")!!) is DrapeTool)

        fun click(x: Int, interaction: Interaction) = WorldEdit.getInstance().eventBus.post(
            BlockInteractEvent(player, Location(world, Vector3.at(x.toDouble(), 80.0, 0.0)), interaction)
        )
        click(0, Interaction.HIT)
        assertTrue(target.appliedChanges.isEmpty(), "the left click only sets the start")
        click(12, Interaction.OPEN)

        val placed = target.appliedChanges
        assertTrue(placed.isNotEmpty(), "the right click placed nothing")
        assertTrue(placed.all { it.block().compare(Block.OAK_FENCE) })
        assertEquals(77, placed.minOf { it.y() })
    }
}
