package de.ionnetwork.worldedit.minestom.platform

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.extension.input.InputParseException
import com.sk89q.worldedit.extension.input.ParserContext
import com.sk89q.worldedit.extension.platform.Locatable
import com.sk89q.worldedit.function.pattern.Pattern
import com.sk89q.worldedit.internal.registry.InputParser
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldedit.registry.state.DirectionalProperty
import com.sk89q.worldedit.util.Direction
import com.sk89q.worldedit.world.block.BaseBlock
import java.util.stream.Stream
import kotlin.math.abs

/**
 * `#facingme[<pattern>]` and `#facingaway[<pattern>]`: blocks that turn to face the builder.
 *
 * WorldEdit can only give every block in a pattern the same `facing`, so a ring of stairs from
 * `//hcyl oak_stairs 10` all point one way - correct on one side of the ring, backwards on the other
 * and sideways in between. These patterns pick the facing per block instead, from where that block
 * sits relative to the builder when the command is typed:
 *
 * - `#facingme[oak_stairs]` - the steps face the builder, the way seats in an arena face its middle;
 * - `#facingaway[oak_stairs]` - the high back faces the builder instead.
 *
 * The inner pattern is any ordinary WorldEdit pattern (`oak_stairs[half=top]`,
 * `50%oak_stairs,50%spruce_stairs`), and blocks with no horizontal `facing` pass through untouched -
 * so mixing stairs with slabs or planks just works.
 *
 * A stair's `facing` is the side its tall back is on; its steps face the opposite way. So "facing
 * me" means a `facing` pointing *away* from the builder, which is what reads backwards here and is
 * the whole reason for not making builders work out the eight cases themselves.
 *
 * Only the four horizontal directions exist for stairs, so each block takes whichever of them is
 * closest to the line to the builder: a ring comes out as four quarter-arcs, the same thing a
 * builder placing them by hand would get.
 */
internal class FacingPatternParser(worldEdit: WorldEdit) : InputParser<Pattern>(worldEdit) {

    override fun parseFromInput(input: String, context: ParserContext): Pattern? {
        val prefix = PREFIXES.keys.firstOrNull { input.startsWith("$it[", ignoreCase = true) } ?: return null
        val stepsTowardCenter = PREFIXES.getValue(prefix)
        if (!input.endsWith("]")) throw InputParseException("$prefix needs a closing ]: $prefix[oak_stairs]")
        val inner = input.substring(prefix.length + 1, input.length - 1)
        if (inner.isBlank()) throw InputParseException("$prefix needs a block inside: $prefix[oak_stairs]")

        val actor = context.actor as? Locatable
            ?: throw InputParseException("$prefix only works for a player: it faces blocks toward where you stand")
        val center = actor.location.toVector()
        val pattern = worldEdit.patternFactory.parseFromInput(inner, context)
        return FacingPattern(pattern, center.x(), center.z(), stepsTowardCenter)
    }

    override fun getSuggestions(input: String, context: ParserContext): Stream<String> {
        val opened = PREFIXES.keys.firstOrNull { input.startsWith("$it[", ignoreCase = true) }
        if (opened == null) {
            return PREFIXES.keys.stream().filter { it.startsWith(input, ignoreCase = true) }.map { "$it[" }
        }
        // Inside the brackets: whatever WorldEdit would suggest for the inner pattern, kept inside them.
        val inner = input.substring(opened.length + 1).removeSuffix("]")
        return worldEdit.patternFactory.getSuggestions(inner, context).stream().map { "$opened[$it" }
    }

    private companion object {
        /** Prefix to whether the steps face the center (`true`) or the back does. */
        val PREFIXES = linkedMapOf("#facingme" to true, "#facingaway" to false)
    }
}

/**
 * Applies [inner], then turns the result's horizontal `facing` relative to ([centerX], [centerZ]).
 */
internal class FacingPattern(
    private val inner: Pattern,
    private val centerX: Double,
    private val centerZ: Double,
    private val stepsTowardCenter: Boolean
) : Pattern {

    override fun applyBlock(position: BlockVector3): BaseBlock {
        val block = inner.applyBlock(position)
        val facing = block.blockType.getPropertyMap()["facing"] as? DirectionalProperty ?: return block
        val direction = facingAt(position) ?: return block
        if (direction !in facing.values) return block
        return block.with(facing, direction)
    }

    /**
     * The horizontal direction from the center to this block's middle, or its reverse. `null` for the
     * block the builder is standing in, which has no direction to face.
     */
    internal fun facingAt(position: BlockVector3): Direction? {
        val dx = position.x() + 0.5 - centerX
        val dz = position.z() + 0.5 - centerZ
        if (abs(dx) < 1e-9 && abs(dz) < 1e-9) return null
        val outward = if (abs(dx) >= abs(dz)) {
            if (dx > 0) Direction.EAST else Direction.WEST
        } else {
            if (dz > 0) Direction.SOUTH else Direction.NORTH
        }
        // The steps are opposite the facing: steps toward the center means facing outward.
        return if (stepsTowardCenter) outward else outward.opposite()
    }
}

private fun Direction.opposite(): Direction = when (this) {
    Direction.NORTH -> Direction.SOUTH
    Direction.SOUTH -> Direction.NORTH
    Direction.EAST -> Direction.WEST
    Direction.WEST -> Direction.EAST
    else -> this
}
