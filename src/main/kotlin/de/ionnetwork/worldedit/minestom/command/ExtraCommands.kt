package de.ionnetwork.worldedit.minestom.command

import de.ionnetwork.worldedit.minestom.actor.MinestomPlayerActor
import net.minestom.server.MinecraftServer
import net.minestom.server.command.builder.Command
import net.minestom.server.command.builder.arguments.ArgumentType
import net.minestom.server.entity.Player

/**
 * Registers one of this extension's own commands (`//drape`, `//islandtool`, ...) under every one of
 * [candidates] not already taken, running it through [WorldEditCommandBridge.submit] like any
 * WorldEdit command: on an edit worker, behind the guard, in the builder's build session.
 */
internal fun registerExtraCommand(candidates: List<String>, run: (MinestomPlayerActor, Array<String>) -> Unit) {
    val names = candidates.filter { MinecraftServer.getCommandManager().getCommand(it) == null }
    if (names.isEmpty()) return
    val command = Command(names.first(), *names.drop(1).toTypedArray())
    val arguments = ArgumentType.StringArray("args")
    command.setDefaultExecutor { sender, context ->
        (sender as? Player)?.let { submitExtra(it, context.commandName, emptyArray(), run) }
    }
    command.addSyntax({ sender, context ->
        (sender as? Player)?.let { submitExtra(it, context.commandName, context.get(arguments), run) }
    }, arguments)
    MinecraftServer.getCommandManager().register(command)
}

private fun submitExtra(
    player: Player,
    name: String,
    args: Array<String>,
    run: (MinestomPlayerActor, Array<String>) -> Unit
) {
    val label = "/" + (listOf(name) + args).joinToString(" ")
    WorldEditCommandBridge.submit(player, label, quietWhenBusy = false) { actor -> run(actor, args) }
}
