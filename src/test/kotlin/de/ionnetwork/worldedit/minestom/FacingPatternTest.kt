package de.ionnetwork.worldedit.minestom

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.event.platform.CommandEvent
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.util.Location
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `#facingme[...]`: a ring of stairs whose steps all face the builder in the middle.
 *
 * A stair's `facing` is the side of its tall back, so steps toward the builder means `facing`
 * pointing away from them - north of the builder faces north, east faces east, and so on.
 */
class FacingPatternTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
    }

    private fun playerAtOrigin(target: FakeEditTarget): TestPlayer {
        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        return TestPlayer(world, Location(world, Vector3.at(0.5, 70.0, 0.5), 0f, 0f))
    }

    private fun facingAt(player: TestPlayer, input: String, x: Int, z: Int): String {
        val context = ParserContext().apply {
            actor = player
            world = player.world
            extent = player.world
            session = WorldEdit.getInstance().sessionManager.get(player)
        }
        val pattern = WorldEdit.getInstance().patternFactory.parseFromInput(input, context)
        return pattern.applyBlock(BlockVector3.at(x, 70, z)).toImmutableState().asString
    }

    @Test
    fun `steps face the player on every side`() {
        val player = playerAtOrigin(FakeEditTarget())
        assertTrue(facingAt(player, "#facingme[oak_stairs]", 5, 0).contains("facing=east"))
        assertTrue(facingAt(player, "#facingme[oak_stairs]", -5, 0).contains("facing=west"))
        assertTrue(facingAt(player, "#facingme[oak_stairs]", 0, 5).contains("facing=south"))
        assertTrue(facingAt(player, "#facingme[oak_stairs]", 0, -5).contains("facing=north"))
    }

    @Test
    fun `facingaway turns the backs toward the player`() {
        val player = playerAtOrigin(FakeEditTarget())
        assertTrue(facingAt(player, "#facingaway[oak_stairs]", 5, 0).contains("facing=west"))
        assertTrue(facingAt(player, "#facingaway[oak_stairs]", 0, -5).contains("facing=south"))
    }

    @Test
    fun `other states and mixed patterns survive`() {
        val player = playerAtOrigin(FakeEditTarget())
        val top = facingAt(player, "#facingme[oak_stairs[half=top]]", 5, 0)
        assertTrue("half=top" in top && "facing=east" in top, top)

        val mixed = facingAt(player, "#facingme[oak_stairs,spruce_stairs]", 0, -5)
        assertTrue("facing=north" in mixed, mixed)

        // No facing at all: passed through untouched.
        assertEquals("minecraft:stone", facingAt(player, "#facingme[stone]", 5, 0))
    }

    @Test
    fun `hcyl builds a ring of stairs facing the player`() {
        val target = FakeEditTarget()
        val player = playerAtOrigin(target)
        WorldEdit.getInstance().eventBus.post(CommandEvent(player, "//hcyl #facingme[oak_stairs] 4"))

        val stairs = target.appliedChanges
        assertTrue(stairs.isNotEmpty(), "hcyl wrote nothing")
        for (change in stairs) {
            val dx = change.x() + 0.5 - 0.5
            val dz = change.z() + 0.5 - 0.5
            val expected = if (kotlin.math.abs(dx) >= kotlin.math.abs(dz)) {
                if (dx > 0) "east" else "west"
            } else {
                if (dz > 0) "south" else "north"
            }
            assertEquals(expected, change.block().getProperty("facing"), "at ${change.x()},${change.z()}")
        }
    }
}
