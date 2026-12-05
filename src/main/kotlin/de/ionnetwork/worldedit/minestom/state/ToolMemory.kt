package de.ionnetwork.worldedit.minestom.state

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.event.platform.CommandEvent
import de.ionnetwork.minestomconversion.extension.edit.EditTarget
import de.ionnetwork.minestomconversion.extension.state.PlayerStateStore
import de.ionnetwork.minestomconversion.extension.state.PlayerStates
import de.ionnetwork.worldedit.minestom.actor.MinestomPlayerActor
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.event.player.PlayerDisconnectEvent
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps a builder's WorldEdit brushes and clipboard transform across disconnects, node restarts and
 * node moves.
 *
 * WorldEdit has no way to save a bound tool - a `BrushTool` is a live object graph - so what is kept
 * is how it was made: the commands that bind and tune a tool (`/brush`, `/mask`, `/size`, ...) per
 * item they were bound to, the global mask, and the `//rotate`/`//flip` applied since the clipboard
 * last changed. They are replayed, silently and as if holding the right item, before the builder's
 * first WorldEdit action after joining - the first moment the build session, and the clipboard the
 * server restored, are certainly there.
 *
 * Rebinding a tool forgets the commands that tuned its previous binding, and a `//copy` (or anything
 * else that replaces the clipboard) forgets the transforms, so the list never grows past what
 * reproduces the current setup.
 */
internal object ToolMemory {
    private val log = LoggerFactory.getLogger(ToolMemory::class.java)
    private const val KEY = "worldedit"
    private const val VERSION_LINE = "v1"
    private const val MAX_LINES_PER_TOOL = 16
    private const val MAX_TOOLS = 64

    /** Bind a tool to the held item, replacing whatever it had. */
    private val BIND = setOf(
        "brush", "br", "/brush", "/br", "tool", "farwand", "lrbuild", "/lrbuild", "tree", "deltree",
        "repl", "cycler", "floodfill", "flood", "info", "inspect", "stacker", "selwand", "navwand",
    )

    /** Unbind the held item's tool. */
    private val UNBIND = setOf("none", "/none")

    /** Tune the held item's tool. `size` is the brush size; `/size` is the selection's and is not here. */
    private val TUNE = setOf(
        "mask", "/mask", "material", "mat", "/material", "/mat", "range", "/range", "size",
        "tracemask", "tarmask", "tm", "targetmask", "traceMask",
    )

    private val GLOBAL = setOf("gmask", "/gmask")
    private val TRANSFORM = setOf("/rotate", "/flip")

    private class Memory {
        val tools = LinkedHashMap<String, MutableList<String>>()
        val globals = LinkedHashMap<String, String>()
        val transforms = mutableListOf<String>()
        /** The server clipboard [transforms] apply to; null until the first edit after they were made. */
        var transformBase: Any? = null
        /** Loaded from the store and not yet replayed. */
        var pendingReplay = false
        var lastSaved: String? = null
    }

    private val memories = ConcurrentHashMap<UUID, Memory>()

    /** While a replay runs on this thread: the item the actor claims to hold, and no chat output. */
    private val heldOverride = ThreadLocal<String?>()
    private val quiet = ThreadLocal<Boolean>()

    private val listening = AtomicBoolean(false)

    fun heldItemOverride(): String? = heldOverride.get()

    fun isQuiet(): Boolean = quiet.get() == true

    private fun store(): PlayerStateStore? = try {
        PlayerStates.get()
    } catch (e: LinkageError) {
        null
    }

    /**
     * Before every WorldEdit action, on the edit worker, with the session already seeded: loads what
     * was stored on the first action of a connection and replays it, and drops transforms whose
     * clipboard has since been replaced.
     */
    fun beforeEdit(player: Player, target: EditTarget, actor: MinestomPlayerActor) {
        listenForDisconnects()
        val memory = memories.computeIfAbsent(player.uuid) { load(player) }
        synchronized(memory) {
            if (memory.pendingReplay) replay(memory, target, actor)
            val clipboard = target.clipboard()
            if (memory.transforms.isNotEmpty() && memory.transformBase != null && memory.transformBase !== clipboard) {
                memory.transforms.clear()
                memory.transformBase = null
                save(player.uuid, memory)
            }
        }
    }

    /** After a typed command ran: remembers it if it shapes a tool, the global mask or the clipboard. */
    fun afterCommand(player: Player, commandName: String, line: String, target: EditTarget) {
        val memory = memories[player.uuid] ?: return
        val held = player.itemInMainHand.material().key().asString()
        synchronized(memory) {
            when {
                commandName in UNBIND -> memory.tools.remove(held)
                commandName in BIND -> {
                    memory.tools.remove(held)
                    if (memory.tools.size < MAX_TOOLS) memory.tools[held] = mutableListOf(line)
                }
                commandName in TUNE -> memory.tools[held]?.let { lines ->
                    // A newer value of the same setting replaces the older one.
                    val name = line.substringBefore(' ')
                    lines.removeAll { it != lines.first() && it.substringBefore(' ') == name }
                    if (lines.size < MAX_LINES_PER_TOOL) lines += line
                }
                commandName in GLOBAL -> memory.globals["gmask"] = line
                commandName in TRANSFORM -> {
                    val clipboard = target.clipboard() ?: return
                    if (memory.transformBase !== clipboard) memory.transforms.clear()
                    memory.transformBase = clipboard
                    if (memory.transforms.size < MAX_LINES_PER_TOOL) memory.transforms += line
                }
                else -> return
            }
            save(player.uuid, memory)
        }
    }

    private fun load(player: Player): Memory {
        val memory = Memory()
        val store = store() ?: return memory
        val raw = try {
            store.load(player.uuid, KEY).get(3, TimeUnit.SECONDS)
        } catch (e: Exception) {
            log.warn("Could not load WorldEdit tools of {}: {}", player.username, e.message)
            null
        } ?: return memory
        decode(raw, memory)
        memory.lastSaved = raw
        memory.pendingReplay = memory.tools.isNotEmpty() || memory.globals.isNotEmpty() || memory.transforms.isNotEmpty()
        return memory
    }

    private fun replay(memory: Memory, target: EditTarget, actor: MinestomPlayerActor) {
        val events = WorldEdit.getInstance().eventBus
        quiet.set(true)
        try {
            for ((item, lines) in memory.tools) {
                heldOverride.set(item)
                lines.forEach { line -> runCatching { events.post(CommandEvent(actor, line)) } }
            }
            heldOverride.remove()
            memory.globals.values.forEach { line -> runCatching { events.post(CommandEvent(actor, line)) } }
            // Transforms need the clipboard the server restored; without one yet they wait.
            val clipboard = target.clipboard()
            if (memory.transforms.isNotEmpty() && clipboard != null) {
                memory.transforms.forEach { line -> runCatching { events.post(CommandEvent(actor, line)) } }
                memory.transformBase = clipboard
            }
        } finally {
            heldOverride.remove()
            quiet.remove()
        }
        memory.pendingReplay = memory.transforms.isNotEmpty() && memory.transformBase == null
    }

    private fun save(player: UUID, memory: Memory) {
        val store = store() ?: return
        val text = encode(memory)
        if (text == memory.lastSaved) return
        memory.lastSaved = text
        store.save(player, KEY, text.takeUnless { memory.tools.isEmpty() && memory.globals.isEmpty() && memory.transforms.isEmpty() })
    }

    /** One line per remembered command: `B<tab>item<tab>line`, `G<tab>line`, `T<tab>line`. */
    private fun encode(memory: Memory): String = buildString {
        appendLine(VERSION_LINE)
        memory.tools.forEach { (item, lines) -> lines.forEach { appendLine("B\t$item\t${it.oneLine()}") } }
        memory.globals.values.forEach { appendLine("G\t${it.oneLine()}") }
        memory.transforms.forEach { appendLine("T\t${it.oneLine()}") }
    }

    private fun decode(raw: String, memory: Memory) {
        val lines = raw.lines()
        if (lines.firstOrNull() != VERSION_LINE) return
        for (row in lines.drop(1)) {
            val parts = row.split('\t', limit = 3)
            when (parts[0]) {
                "B" -> if (parts.size == 3) memory.tools.getOrPut(parts[1]) { mutableListOf() } += parts[2]
                "G" -> if (parts.size >= 2) memory.globals["gmask"] = parts[1]
                "T" -> if (parts.size >= 2) memory.transforms += parts[1]
            }
        }
    }

    private fun String.oneLine() = replace('\n', ' ').replace('\t', ' ')

    private fun listenForDisconnects() {
        if (!listening.compareAndSet(false, true)) return
        MinecraftServer.getGlobalEventHandler().addListener(PlayerDisconnectEvent::class.java) { event ->
            memories.remove(event.player.uuid)
        }
    }

    /** Test seam: what [encode] makes of a memory built by [afterCommand]-style calls. */
    internal fun encodeForTest(tools: Map<String, List<String>>, globals: List<String>, transforms: List<String>): String {
        val memory = Memory()
        tools.forEach { (k, v) -> memory.tools[k] = v.toMutableList() }
        globals.forEach { memory.globals["gmask"] = it }
        memory.transforms += transforms
        return encode(memory)
    }

    internal fun decodeForTest(raw: String): Triple<Map<String, List<String>>, List<String>, List<String>> {
        val memory = Memory()
        decode(raw, memory)
        return Triple(memory.tools, memory.globals.values.toList(), memory.transforms)
    }
}
