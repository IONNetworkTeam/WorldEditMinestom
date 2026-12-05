package de.ionnetwork.worldedit.minestom

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.world.block.BlockType
import de.ionnetwork.worldedit.minestom.platform.BlockAdapter
import net.minestom.server.instance.block.Block
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A block named without states - `//set oak_stairs` - must be the block's real default, the one a
 * player gets by placing it: dry, right way up.
 *
 * WorldEdit takes a type's default to be the first state in its state list, i.e. the first value of
 * every property. Minestom lists `waterlogged` as true-then-false and `half` as top-then-bottom, so
 * left alone every stair, slab and fence WorldEdit placed came out waterlogged, and stairs upside down.
 */
class DefaultStateTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
    }

    private fun parsed(input: String): Block {
        val context = ParserContext().apply { isRestricted = false }
        val block = WorldEdit.getInstance().blockFactory.parseFromInput(input, context)
        return BlockAdapter.toMinestom(block)!!
    }

    @Test
    fun `every block type defaults to Minestom's default state`() {
        val wrong = Block.values().mapNotNull { block ->
            val type = BlockType.REGISTRY.get(block.key().asString()) ?: return@mapNotNull null
            val converted = BlockAdapter.toMinestom(type.defaultState)
            if (converted?.stateId() == block.stateId()) null else "${block.name()}: ${converted?.state()}"
        }
        assertEquals(emptyList(), wrong.take(10), "${wrong.size} types default to the wrong state")
    }

    @Test
    fun `plain stairs are dry and right way up`() {
        val stairs = parsed("oak_stairs")
        assertEquals("false", stairs.getProperty("waterlogged"))
        assertEquals("bottom", stairs.getProperty("half"))
    }

    @Test
    fun `asked-for states still win`() {
        val stairs = parsed("oak_stairs[waterlogged=true,half=top]")
        assertEquals("true", stairs.getProperty("waterlogged"))
        assertEquals("top", stairs.getProperty("half"))
    }
}
