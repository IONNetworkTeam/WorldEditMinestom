package de.ionnetwork.worldedit.minestom.state

import com.sk89q.worldedit.LocalSession
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.command.factory.ReplaceFactory
import com.sk89q.worldedit.command.tool.BlockDataCyler
import com.sk89q.worldedit.command.tool.BlockReplacer
import com.sk89q.worldedit.command.tool.BrushTool
import com.sk89q.worldedit.command.tool.FloodFillTool
import com.sk89q.worldedit.command.tool.LongRangeBuildTool
import com.sk89q.worldedit.command.tool.QueryTool
import com.sk89q.worldedit.command.tool.Tool
import com.sk89q.worldedit.command.tool.TreePlanter
import com.sk89q.worldedit.command.tool.brush.Brush
import com.sk89q.worldedit.command.tool.brush.CylinderBrush
import com.sk89q.worldedit.command.tool.brush.GravityBrush
import com.sk89q.worldedit.command.tool.brush.HollowCylinderBrush
import com.sk89q.worldedit.command.tool.brush.HollowSphereBrush
import com.sk89q.worldedit.command.tool.brush.MorphBrush
import com.sk89q.worldedit.command.tool.brush.OperationFactoryBrush
import com.sk89q.worldedit.command.tool.brush.SmoothBrush
import com.sk89q.worldedit.command.tool.brush.SnowSmoothBrush
import com.sk89q.worldedit.command.tool.brush.SphereBrush
import com.sk89q.worldedit.command.tool.brush.SplatterBrush
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.extension.platform.Actor
import com.sk89q.worldedit.function.factory.ApplyRegion
import com.sk89q.worldedit.function.mask.Mask
import com.sk89q.worldedit.function.pattern.Pattern
import com.sk89q.worldedit.math.transform.AffineTransform
import com.sk89q.worldedit.regions.factory.CuboidRegionFactory
import com.sk89q.worldedit.regions.factory.CylinderRegionFactory
import com.sk89q.worldedit.regions.factory.RegionFactory
import com.sk89q.worldedit.regions.factory.SphereRegionFactory
import com.sk89q.worldedit.world.generation.TreeType
import com.sk89q.worldedit.world.World
import com.sk89q.worldedit.world.item.ItemTypes
import de.ionnetwork.minestomconversion.extension.edit.EditClipboard
import de.ionnetwork.minestomconversion.extension.state.PlayerStateStore
import de.ionnetwork.minestomconversion.extension.state.PlayerStates
import org.enginehub.piston.converter.ArgumentConverter
import org.enginehub.piston.converter.ConversionResult
import org.enginehub.piston.inject.InjectedValueAccess
import org.slf4j.LoggerFactory
import java.lang.reflect.Field
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Keeps a builder's WorldEdit tools across disconnects, node restarts and node moves - read straight
 * out of their WorldEdit session and built straight back into it, never by running commands.
 *
 * What is kept, per bound item: the brush (its type and its own parameters), size, range, fill,
 * mask and trace mask, or the tool (replacer, flood fill, long-range build, tree planter, cycler,
 * info); plus the global mask and the clipboard's `//rotate`/`//flip` transform. A fill or mask is
 * kept as the text it was parsed from, which [Inputs] records as WorldEdit parses it - a parsed
 * `Pattern` cannot be turned back into text, and parsing that text again is how WorldEdit itself
 * makes one. A brush type this does not know (clipboard, heightmap, deform, forest, ...) is left out
 * and logged, never half-restored.
 *
 * Restored into the session the first time a connection uses WorldEdit, before that action runs -
 * that is when the adapter first holds the session, an actor and the map. The transform is only put
 * back onto a clipboard with the same content it was made for ([fingerprint]).
 */
internal object ToolState {
    private val log = LoggerFactory.getLogger(ToolState::class.java)
    private const val KEY = "worldedit"
    private const val VERSION_LINE = "v2"

    // ---------- recording what a fill or mask was parsed from ----------

    /** The text each parsed pattern or mask came from. Weak: it lives exactly as long as the object. */
    object Inputs {
        private val texts: MutableMap<Any, String> = Collections.synchronizedMap(WeakHashMap())

        fun record(parsed: Any, input: String) {
            texts[parsed] = input
        }

        fun of(parsed: Any?): String? = parsed?.let { texts[it] }
    }

    /** Wraps WorldEdit's own converter for [Pattern]/[Mask] arguments so every parse is recorded. */
    class Recording<T : Any>(private val delegate: ArgumentConverter<T>) : ArgumentConverter<T> by delegate {
        override fun convert(argument: String, context: InjectedValueAccess): ConversionResult<T> {
            val result = delegate.convert(argument, context)
            if (result.isSuccessful) result.get().forEach { Inputs.record(it, argument) }
            return result
        }
    }

    // ---------- per connection ----------

    private class Connection(val stored: Stored?) {
        var restored = false
        var lastSaved: String? = stored?.raw
        /** A stored transform still waiting for its clipboard to be seeded. */
        var pendingTransform: StoredTransform? = stored?.transform
    }

    private val connections = ConcurrentHashMap<UUID, Connection>()

    /** The clipboard fingerprint last computed, so a save does not hash an unchanged clipboard again. */
    private val fingerprints = Collections.synchronizedMap(IdentityHashMap<EditClipboard, Long>())

    private fun store(): PlayerStateStore? = try {
        PlayerStates.get()
    } catch (e: LinkageError) {
        null
    }

    fun forget(player: UUID) {
        connections.remove(player)
    }

    /**
     * Before every WorldEdit action, on the edit worker, before the session is seeded. On the first
     * action of a connection, builds the stored tools and global mask into [session] - unless the
     * session still holds tools of its own (WorldEdit kept it across a quick reconnect).
     */
    fun beforeEdit(player: UUID, name: String, session: LocalSession, actor: Actor, world: World) {
        val connection = connections.computeIfAbsent(player) { Connection(load(player, name)) }
        if (connection.restored) return
        connection.restored = true
        val stored = connection.stored ?: return
        if (toolsOf(session).isNotEmpty()) return
        restoreInto(session, stored, actor, world, name)
    }

    /** Builds [stored]'s tools and global mask into [session]. */
    internal fun restoreInto(session: LocalSession, stored: Stored, actor: Actor, world: World, name: String) {
        val context = ParserContext().apply {
            setSession(session)
            setActor(actor)
            setWorld(world)
            setExtent(world)
            setRestricted(false)
            setPreferringWildcard(false)
        }
        stored.tools.forEach { tool ->
            try {
                restoreTool(session, tool, context)
            } catch (e: Exception) {
                log.warn("Could not restore WorldEdit tool on {} for {}: {}", tool.item, name, e.message)
            }
        }
        stored.globalMask?.let { input ->
            runCatching { session.setMask(parseMask(input, context)) }
                .onFailure { log.warn("Could not restore global mask '{}' for {}: {}", input, name, it.message) }
        }
    }

    /**
     * The stored transform for [player] if [ion] is the clipboard it was made for. Consumed by the
     * first seed of a clipboard in the connection, whether it matches or not.
     */
    fun takeTransformFor(player: UUID, ion: EditClipboard): AffineTransform? {
        val connection = connections[player] ?: return null
        val pending = connection.pendingTransform ?: return null
        connection.pendingTransform = null
        if (pending.clipboard != fingerprint(ion)) return null
        return AffineTransform(pending.coefficients)
    }

    /** After every WorldEdit action: saves the session's tools if they changed. */
    fun afterEdit(player: UUID, name: String, session: LocalSession, ion: EditClipboard?) {
        val connection = connections[player] ?: return
        if (!connection.restored) return
        val store = store() ?: return
        val text = try {
            encode(snapshot(session, ion, name))
        } catch (e: Exception) {
            log.warn("Could not read WorldEdit tools of {}: {}", name, e.message)
            return
        }
        if (text == connection.lastSaved) return
        connection.lastSaved = text
        store.save(player, KEY, text.takeUnless { it.lines().size <= 1 })
    }

    private fun load(player: UUID, name: String): Stored? {
        val store = store() ?: return null
        val raw = try {
            store.load(player, KEY).get(3, TimeUnit.SECONDS)
        } catch (e: Exception) {
            log.warn("Could not load WorldEdit tools of {}: {}", name, e.message)
            null
        } ?: return null
        return decode(raw)
    }

    // ---------- reading a session ----------

    internal data class StoredTool(val item: String, val values: Map<String, String>)
    internal data class StoredTransform(val coefficients: DoubleArray, val clipboard: Long)
    internal data class Stored(
        val tools: List<StoredTool>,
        val globalMask: String?,
        val transform: StoredTransform?,
        val raw: String? = null,
    )

    private val toolsField: Field = LocalSession::class.java.getDeclaredField("tools").apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun toolsOf(session: LocalSession): Map<com.sk89q.worldedit.world.item.ItemType, Tool?> =
        (toolsField.get(session) as Map<com.sk89q.worldedit.world.item.ItemType, Tool?>).filterValues { it != null }

    internal fun snapshot(session: LocalSession, ion: EditClipboard?, name: String): Stored {
        val tools = toolsOf(session).entries.sortedBy { it.key.id() }.mapNotNull { (item, tool) ->
            val values = describeTool(tool!!)
            if (values == null) {
                log.info("WorldEdit tool {} on {} for {} is not kept across visits", tool.javaClass.simpleName, item.id(), name)
                null
            } else {
                StoredTool(item.id(), values)
            }
        }
        val globalMask = Inputs.of(session.mask)
        val transform = runCatching { session.clipboard }.getOrNull()?.transform
            ?.let { it as? AffineTransform }
            ?.takeUnless { it.isIdentity }
            ?.let { affine -> ion?.let { StoredTransform(affine.coefficients(), fingerprint(it)) } }
        return Stored(tools, globalMask, transform)
    }

    private fun describeTool(tool: Tool): Map<String, String>? = when (tool) {
        is BrushTool -> describeBrush(tool.brush)?.let { brush ->
            buildMap {
                put("tool", "brush")
                putAll(brush)
                put("size", tool.size.toString())
                put("range", tool.range.toString())
                Inputs.of(tool.material)?.let { put("fill", it) }
                Inputs.of(tool.mask)?.let { put("mask", it) }
                Inputs.of(tool.traceMask)?.let { put("traceMask", it) }
                // A fill or mask that is set but was not typed (so its text is unknown) means the
                // tool cannot be rebuilt faithfully: keep nothing rather than a different tool.
                if (tool.material != null && "fill" !in this && brush["brush"] != "smooth") return null
                if (tool.mask != null && "mask" !in this) return null
            }
        }
        is BlockReplacer -> Inputs.of(field(tool, "pattern"))?.let { mapOf("tool" to "repl", "fill" to it) }
        is FloodFillTool -> Inputs.of(field(tool, "pattern"))?.let {
            mapOf("tool" to "floodfill", "fill" to it, "range" to field<Int>(tool, "range").toString())
        }
        is LongRangeBuildTool -> {
            val primary = Inputs.of(field(tool, "primary"))
            val secondary = Inputs.of(field(tool, "secondary"))
            if (primary == null || secondary == null) null
            else mapOf("tool" to "lrbuild", "primary" to primary, "secondary" to secondary)
        }
        is TreePlanter -> mapOf("tool" to "tree", "type" to field<TreeType>(tool, "treeType").id())
        is BlockDataCyler -> mapOf("tool" to "cycler")
        is QueryTool -> mapOf("tool" to "info")
        else -> null
    }

    private fun describeBrush(brush: Brush): Map<String, String>? = when (brush) {
        is HollowSphereBrush -> mapOf("brush" to "hollowsphere")
        is SphereBrush -> mapOf("brush" to "sphere")
        is HollowCylinderBrush -> mapOf("brush" to "hollowcylinder", "height" to field<Int>(brush, "height").toString())
        is CylinderBrush -> mapOf("brush" to "cylinder", "height" to field<Int>(brush, "height").toString())
        is SplatterBrush -> mapOf("brush" to "splatter", "decay" to field<Int>(brush, "decay").toString())
        is SmoothBrush -> maskedBrush("smooth", field(brush, "mask"), "iterations" to field<Int>(brush, "iterations"))
        is SnowSmoothBrush -> maskedBrush(
            "snowsmooth", field(brush, "mask"),
            "iterations" to field<Int>(brush, "iterations"), "layers" to field<Int>(brush, "snowBlockLayer"),
        )
        is GravityBrush -> buildMap {
            put("brush", "gravity")
            if (field<Boolean>(brush, "overrideHeight")) put("height", field<Int>(brush, "heightOffset").toString())
        }
        is MorphBrush -> mapOf(
            "brush" to "morph",
            "erodeFaces" to field<Int>(brush, "minErodeFaces").toString(),
            "erodeIterations" to field<Int>(brush, "numErodeIterations").toString(),
            "dilateFaces" to field<Int>(brush, "minDilateFaces").toString(),
            "dilateIterations" to field<Int>(brush, "minDilateIterations").toString(),
        )
        is OperationFactoryBrush -> describeSetBrush(brush)
        else -> null
    }

    /** A brush's own mask: kept only when it was typed, or when there is none. */
    private fun maskedBrush(name: String, mask: Mask?, vararg ints: Pair<String, Int>): Map<String, String>? {
        val input = Inputs.of(mask)
        if (mask != null && input == null) return null
        return buildMap {
            put("brush", name)
            ints.forEach { (k, v) -> put(k, v.toString()) }
            input?.let { put("brushMask", it) }
        }
    }

    /** `/brush set`: an [OperationFactoryBrush] applying a [ReplaceFactory] over a sphere, cube or cylinder. */
    private fun describeSetBrush(brush: OperationFactoryBrush): Map<String, String>? {
        val operation = field<Any>(brush, "operationFactory") as? ApplyRegion ?: return null
        val replace = field<Any>(operation, "function") as? ReplaceFactory ?: return null
        val fill = Inputs.of(field(replace, "fill")) ?: return null
        val shape = when (val region = field<RegionFactory>(brush, "regionFactory")) {
            is CylinderRegionFactory -> "cylinder:${field<Double>(region, "height")}"
            is SphereRegionFactory -> "sphere"
            is CuboidRegionFactory -> "cuboid"
            else -> return null
        }
        return mapOf("brush" to "set", "shape" to shape, "setFill" to fill)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(owner: Any, name: String): T {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            runCatching { type!!.getDeclaredField(name) }.getOrNull()?.let {
                it.isAccessible = true
                return it.get(owner) as T
            }
            type = type.superclass
        }
        throw NoSuchFieldException("${owner.javaClass.name}.$name")
    }

    // ---------- building a session ----------

    private fun restoreTool(session: LocalSession, stored: StoredTool, context: ParserContext) {
        val item = ItemTypes.get(stored.item) ?: return
        val v = stored.values
        fun int(key: String) = v[key]?.toIntOrNull()
        when (v["tool"]) {
            "brush" -> {
                val brush = brushOf(v, context) ?: return
                val tool = session.forceBrush(item, brush, "worldedit.brush.${v["brush"]}")
                v["size"]?.toDoubleOrNull()?.let(tool::setSize)
                int("range")?.let(tool::setRange)
                v["fill"]?.let { tool.setFill(parsePattern(it, context)) }
                v["mask"]?.let { tool.setMask(parseMask(it, context)) }
                v["traceMask"]?.let { tool.setTraceMask(parseMask(it, context)) }
            }
            "repl" -> session.setTool(item, BlockReplacer(parsePattern(v.getValue("fill"), context)))
            "floodfill" -> session.setTool(item, FloodFillTool(int("range") ?: 5, parsePattern(v.getValue("fill"), context)))
            "lrbuild" -> session.setTool(
                item,
                LongRangeBuildTool(parsePattern(v.getValue("primary"), context), parsePattern(v.getValue("secondary"), context)),
            )
            "tree" -> v["type"]?.let { TreeType.REGISTRY.get(it) }
                ?.let { session.setTool(item, TreePlanter(it)) }
            "cycler" -> session.setTool(item, BlockDataCyler())
            "info" -> session.setTool(item, QueryTool())
        }
    }

    private fun brushOf(v: Map<String, String>, context: ParserContext): Brush? {
        fun int(key: String) = v[key]?.toIntOrNull()
        val brushMask = v["brushMask"]?.let { parseMask(it, context) }
        return when (v["brush"]) {
            "sphere" -> SphereBrush()
            "hollowsphere" -> HollowSphereBrush()
            "cylinder" -> CylinderBrush(int("height") ?: 1)
            "hollowcylinder" -> HollowCylinderBrush(int("height") ?: 1)
            "splatter" -> SplatterBrush(int("decay") ?: 1)
            "smooth" -> SmoothBrush(int("iterations") ?: 4, brushMask)
            "snowsmooth" -> SnowSmoothBrush(int("iterations") ?: 4, int("layers") ?: 1, brushMask)
            "gravity" -> GravityBrush(int("height"))
            "morph" -> MorphBrush(
                int("erodeFaces") ?: 3, int("erodeIterations") ?: 1, int("dilateFaces") ?: 3, int("dilateIterations") ?: 1,
            )
            "set" -> {
                val fill = parsePattern(v["setFill"] ?: return null, context)
                val shape = v["shape"] ?: return null
                val region = when {
                    shape == "sphere" -> SphereRegionFactory()
                    shape == "cuboid" -> CuboidRegionFactory()
                    shape.startsWith("cylinder:") -> CylinderRegionFactory(shape.substringAfter(':').toDouble())
                    else -> return null
                }
                OperationFactoryBrush(ApplyRegion(ReplaceFactory(fill)), region)
            }
            else -> null
        }
    }

    private fun parsePattern(input: String, context: ParserContext): Pattern =
        WorldEdit.getInstance().patternFactory.parseFromInput(input, context).also { Inputs.record(it, input) }

    private fun parseMask(input: String, context: ParserContext): Mask =
        WorldEdit.getInstance().maskFactory.parseFromInput(input, context).also { Inputs.record(it, input) }

    // ---------- clipboard fingerprint ----------

    /** Size, anchor and every block's state: what makes a transform belong to this clipboard. */
    internal fun fingerprint(ion: EditClipboard): Long = fingerprints[ion] ?: run {
        var hash = 1125899906842597L
        fun mix(value: Long) {
            hash = 31 * hash + value
        }
        mix(ion.width().toLong()); mix(ion.height().toLong()); mix(ion.length().toLong())
        mix(ion.originX().toLong()); mix(ion.originY().toLong()); mix(ion.originZ().toLong())
        for (y in 0 until ion.height()) for (z in 0 until ion.length()) for (x in 0 until ion.width()) {
            mix(ion.blockAt(x, y, z).stateId().toLong())
        }
        hash.also { fingerprints[ion] = it }
    }

    // ---------- text form ----------

    /** `v2`, then one line per tool (`T item k=v ...`), `M mask`, `X fingerprint c0,...,c11`; values URL-encoded. */
    internal fun encode(stored: Stored): String = buildString {
        appendLine(VERSION_LINE)
        stored.tools.forEach { tool ->
            append("T\t").append(enc(tool.item))
            tool.values.toSortedMap().forEach { (k, value) -> append('\t').append(enc(k)).append('=').append(enc(value)) }
            appendLine()
        }
        stored.globalMask?.let { appendLine("M\t${enc(it)}") }
        stored.transform?.let { t -> appendLine("X\t${t.clipboard}\t${t.coefficients.joinToString(",")}") }
    }

    internal fun decode(raw: String): Stored? {
        val lines = raw.lines().filter { it.isNotEmpty() }
        if (lines.firstOrNull() != VERSION_LINE) return null
        val tools = mutableListOf<StoredTool>()
        var mask: String? = null
        var transform: StoredTransform? = null
        for (line in lines.drop(1)) {
            val parts = line.split('\t')
            when (parts[0]) {
                "T" -> if (parts.size >= 2) tools += StoredTool(
                    dec(parts[1]),
                    parts.drop(2).associate { kv -> dec(kv.substringBefore('=')) to dec(kv.substringAfter('=')) },
                )
                "M" -> mask = parts.getOrNull(1)?.let(::dec)
                "X" -> transform = runCatching {
                    StoredTransform(parts[2].split(',').map(String::toDouble).toDoubleArray(), parts[1].toLong())
                }.getOrNull()
            }
        }
        return Stored(tools, mask, transform, raw)
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
    private fun dec(s: String) = URLDecoder.decode(s, Charsets.UTF_8)
}
