package de.ionnetwork.worldedit.minestom

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.util.Location
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** 1.8-style numeric ids (`1`, `35:14`) still parse, through WorldEdit's legacy table. */
class LegacyIdTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
    }

    private fun parse(input: String): String {
        val target = FakeEditTarget()
        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        val player = TestPlayer(world, Location(world, Vector3.at(0.5, 70.0, 0.5), 0f, 0f))
        val context = ParserContext().apply {
            actor = player
            this.world = world
            extent = world
            session = WorldEdit.getInstance().sessionManager.get(player)
        }
        return WorldEdit.getInstance().patternFactory.parseFromInput(input, context)
            .applyBlock(BlockVector3.ZERO).toImmutableState().asString
    }

    @Test
    fun `numeric ids parse`() {
        assertEquals("minecraft:stone", parse("1"))
        assertEquals("minecraft:red_wool", parse("35:14"))
        assertEquals("minecraft:polished_andesite", parse("1:6"))
        val stairs = parse("53:2")
        assert("oak_stairs" in stairs && "facing=south" in stairs) { stairs }
        val mixed = parse("50%1,50%35:14")
        assert(mixed == "minecraft:stone" || mixed == "minecraft:red_wool") { mixed }
    }
}
