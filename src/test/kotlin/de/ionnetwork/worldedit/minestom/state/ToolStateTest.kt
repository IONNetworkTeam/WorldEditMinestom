package de.ionnetwork.worldedit.minestom.state

import com.sk89q.worldedit.LocalSession
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.command.tool.BlockReplacer
import com.sk89q.worldedit.command.tool.BrushTool
import com.sk89q.worldedit.event.platform.CommandEvent
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.math.transform.AffineTransform
import com.sk89q.worldedit.util.Location
import com.sk89q.worldedit.world.item.ItemTypes
import de.ionnetwork.minestomconversion.extension.edit.EditClipboard
import de.ionnetwork.worldedit.minestom.FakeEditTarget
import de.ionnetwork.worldedit.minestom.TestPlayer
import de.ionnetwork.worldedit.minestom.WorldEditTestPlatform
import de.ionnetwork.worldedit.minestom.command.WorldEditCommandBridge
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import net.minestom.server.instance.block.Block
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tools bound by real WorldEdit commands are read out of the session, written to text, and built
 * into a fresh session - which must then read out exactly the same. No command runs on the way back.
 */
class ToolStateTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
        WorldEditCommandBridge.recordParsedInputs(
            WorldEdit.getInstance().platformManager.platformCommandManager.commandManager
        )
    }

    private fun player(): TestPlayer {
        val target = FakeEditTarget()
        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        return TestPlayer(world, Location(world, Vector3.at(0.5, 70.0, 0.5), 0f, 0f))
    }

    private fun run(player: TestPlayer, line: String) =
        WorldEdit.getInstance().eventBus.post(CommandEvent(player, line))

    @Test
    fun `a brush with its fill, size and mask is rebuilt into a fresh session`() {
        val player = player()
        run(player, "/brush sphere stone,dirt 5")
        run(player, "/mask !air")
        run(player, "/size 7")
        run(player, "/gmask !bedrock")
        val session = WorldEdit.getInstance().sessionManager.get(player)
        assertTrue(session.getTool(ItemTypes.get("minecraft:stick")!!) is BrushTool, "the command bound no brush")

        val text = ToolState.encode(ToolState.snapshot(session, null, "test"))
        assertTrue("fill=stone%2Cdirt" in text && "mask=%21air" in text && "size=7.0" in text, text)

        val fresh = LocalSession()
        ToolState.restoreInto(fresh, ToolState.decode(text)!!, player, player.world, "test")

        val tool = fresh.getTool(ItemTypes.get("minecraft:stick")!!) as BrushTool
        assertEquals(7.0, tool.size)
        assertNotNull(tool.material)
        assertNotNull(tool.mask)
        assertNotNull(fresh.mask)
        assertEquals(text, ToolState.encode(ToolState.snapshot(fresh, null, "test")))
    }

    @Test
    fun `cylinder, smooth and set brushes keep their own parameters`() {
        for (line in listOf("/brush cylinder glass 3 4 -h", "/brush smooth 3 6 grass_block", "/brush set cyl 4 stone")) {
            val player = player()
            run(player, line)
            val session = WorldEdit.getInstance().sessionManager.get(player)
            val text = ToolState.encode(ToolState.snapshot(session, null, "test"))
            assertTrue(text.lines().any { it.startsWith("T\t") }, "nothing kept for '$line': $text")

            val fresh = LocalSession()
            ToolState.restoreInto(fresh, ToolState.decode(text)!!, player, player.world, "test")
            assertEquals(text, ToolState.encode(ToolState.snapshot(fresh, null, "test")), line)
        }
    }

    @Test
    fun `a replace tool is rebuilt`() {
        val player = player()
        run(player, "/tool repl oak_planks")
        val session = WorldEdit.getInstance().sessionManager.get(player)
        val text = ToolState.encode(ToolState.snapshot(session, null, "test"))

        val fresh = LocalSession()
        ToolState.restoreInto(fresh, ToolState.decode(text)!!, player, player.world, "test")
        assertTrue(fresh.getTool(ItemTypes.get("minecraft:stick")!!) is BlockReplacer, text)
    }

    @Test
    fun `a transform goes back only onto the clipboard it was made for`() {
        val blocks = Array(2) { Block.STONE }
        val clipboard = EditClipboard(2, 1, 1, 0, 0, 0, blocks)
        val other = EditClipboard(2, 1, 1, 0, 0, 0, arrayOf(Block.STONE, Block.GLASS))
        val rotated = AffineTransform().rotateY(90.0)
        val stored = ToolState.Stored(emptyList(), null, ToolState.StoredTransform(rotated.coefficients(), ToolState.fingerprint(clipboard)))

        val text = ToolState.encode(stored)
        val back = ToolState.decode(text)!!.transform!!
        assertEquals(ToolState.fingerprint(clipboard), back.clipboard)
        assertTrue(back.clipboard != ToolState.fingerprint(other))
        assertEquals(rotated.coefficients().toList(), back.coefficients.toList())
    }

    @Test
    fun `text from an unknown version is ignored`() {
        assertNull(ToolState.decode("v1\nB\tminecraft:arrow\t/brush sphere stone 5"))
    }
}
