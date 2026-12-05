package de.ionnetwork.worldedit.minestom.state

import kotlin.test.Test
import kotlin.test.assertEquals

class ToolMemoryTest {

    @Test
    fun `stored tools, global mask and transforms read back as written`() {
        val tools = mapOf(
            "minecraft:arrow" to listOf("/brush sphere stone 5", "/mask !air", "/size 7"),
            "minecraft:blaze_rod" to listOf("/brush smooth 4"),
        )
        val raw = ToolMemory.encodeForTest(tools, listOf("/gmask !bedrock"), listOf("//rotate 90", "//flip"))

        val (readTools, globals, transforms) = ToolMemory.decodeForTest(raw)

        assertEquals(tools, readTools)
        assertEquals(listOf("/gmask !bedrock"), globals)
        assertEquals(listOf("//rotate 90", "//flip"), transforms)
    }

    @Test
    fun `a document from an unknown version is ignored rather than half-read`() {
        val (tools, globals, transforms) = ToolMemory.decodeForTest("v9\nB\tminecraft:arrow\t/brush sphere stone 5")
        assertEquals(emptyMap(), tools)
        assertEquals(emptyList(), globals)
        assertEquals(emptyList(), transforms)
    }
}
