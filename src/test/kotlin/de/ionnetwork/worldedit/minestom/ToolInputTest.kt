package de.ionnetwork.worldedit.minestom

import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.blocks.BaseItemStack
import com.sk89q.worldedit.command.tool.BrushTool
import com.sk89q.worldedit.command.tool.brush.SphereBrush
import com.sk89q.worldedit.entity.BaseEntity
import com.sk89q.worldedit.event.platform.InputType
import com.sk89q.worldedit.event.platform.PlayerInputEvent
import com.sk89q.worldedit.extension.platform.AbstractPlayerActor
import com.sk89q.worldedit.extent.inventory.BlockBag
import com.sk89q.worldedit.function.pattern.BlockPattern
import com.sk89q.worldedit.internal.cui.CUIEvent
import com.sk89q.worldedit.math.Vector3
import com.sk89q.worldedit.session.SessionKey
import com.sk89q.worldedit.util.HandSide
import com.sk89q.worldedit.util.Location
import com.sk89q.worldedit.util.formatting.text.Component
import com.sk89q.worldedit.world.World
import com.sk89q.worldedit.world.item.ItemType
import de.ionnetwork.worldedit.minestom.command.WorldEditCommandBridge
import de.ionnetwork.worldedit.minestom.platform.BlockAdapter
import de.ionnetwork.worldedit.minestom.world.GuardedWorld
import net.minestom.server.instance.block.Block
import java.util.Locale
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `/brush` and `/tool` only bind; a click is what uses the binding, and WorldEdit only sees a click
 * the platform posts. These check that a posted click runs a bound brush all the way through the
 * guarded world - trace, edit session and the single batch at the end - and that the double-slash
 * spellings builders type reach WorldEdit's slash-less commands.
 */
class ToolInputTest {

    @BeforeTest
    fun boot() {
        WorldEditTestPlatform.ensureStarted()
    }

    @Test
    fun `a right click with a bound brush paints through the guard`() {
        val target = FakeEditTarget()
        // A floor to aim at, straight below the player.
        for (x in -5..5) for (z in -5..5) target.world[Triple(x, 64, z)] = Block.STONE

        val world = GuardedWorld(target, "buildmap:${target.mapId()}", offMapThread = true)
        val player = TestPlayer(world, Location(world, Vector3.at(0.5, 70.0, 0.5), 0f, 90f))
        val session = WorldEdit.getInstance().sessionManager.get(player)
        val brush = BrushTool("worldedit.brush.sphere").apply {
            setBrush(SphereBrush(), "worldedit.brush.sphere")
            setFill(BlockPattern(BlockAdapter.toWorldEdit(Block.GLASS)))
            setSize(1.0)
        }
        session.setTool(ItemType.REGISTRY.get("minecraft:stick")!!, brush)

        val event = PlayerInputEvent(player, InputType.SECONDARY)
        WorldEdit.getInstance().eventBus.post(event)

        assertTrue(event.isCancelled, "WorldEdit did not take the click")
        assertTrue(
            target.appliedChanges.any { it.block() == Block.GLASS && it.y() in 63..65 },
            "the brush wrote nothing at the floor: ${target.appliedChanges.take(5)}"
        )
    }

    @Test
    fun `slash-less commands also answer to a double slash`() {
        val all = setOf("up", "brush", "br", "tool", "/set", "size", "/size")
        assertEquals(listOf("up", "/up"), WorldEditCommandBridge.withSlashAliases(listOf("up"), all))
        assertEquals(
            listOf("brush", "br", "/brush", "/br"),
            WorldEditCommandBridge.withSlashAliases(listOf("brush", "br"), all)
        )
        // Already slashed: nothing to add.
        assertEquals(listOf("/set"), WorldEditCommandBridge.withSlashAliases(listOf("/set"), all))
        // `//size` is WorldEdit's own selection command; the brush `/size` must not take its name.
        assertEquals(listOf("size"), WorldEditCommandBridge.withSlashAliases(listOf("size"), all))
    }
}

/** A player holding a stick, with no server behind them. */
@Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
internal class TestPlayer(private val world: World, private var location: Location) : AbstractPlayerActor() {
    private val uuid = UUID.randomUUID()
    override fun getUniqueId(): UUID = uuid
    override fun getName(): String = "TestPlayer"
    override fun getWorld(): World = world
    override fun getLocation(): Location = location
    override fun setLocation(location: Location): Boolean {
        this.location = location
        return true
    }
    override fun getItemInHand(handSide: HandSide): BaseItemStack =
        BaseItemStack(ItemType.REGISTRY.get("minecraft:stick"), 1)
    override fun giveItem(itemStack: BaseItemStack) = Unit
    override fun getInventoryBlockBag(): BlockBag? = null
    override fun getState(): BaseEntity? = null
    override fun dispatchCUIEvent(event: CUIEvent) = Unit
    override fun getLocale(): Locale = Locale.ENGLISH
    override fun printRaw(message: String) = Unit
    override fun printDebug(message: String) = Unit
    override fun print(message: String) = Unit
    override fun printError(message: String) { messages += message }
    override fun print(component: Component) {
        messages += com.sk89q.worldedit.util.formatting.text.serializer.plain.PlainComponentSerializer.INSTANCE.serialize(
            com.sk89q.worldedit.util.formatting.WorldEditText.format(component, Locale.ENGLISH)
        )
    }

    /** Everything WorldEdit told this player, errors included. */
    val messages = mutableListOf<String>()
    override fun getSessionKey(): SessionKey = object : SessionKey {
        override fun getUniqueId(): UUID = uuid
        override fun getName(): String = "TestPlayer"
        override fun isActive(): Boolean = true
        override fun isPersistent(): Boolean = false
    }
    override fun getGroups(): Array<String> = emptyArray()
    override fun hasPermission(permission: String): Boolean = true
    override fun remove(): Boolean = false
    override fun <T : Any?> getFacet(cls: Class<out T>): T? = null
}
