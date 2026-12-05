# WorldEditMinestom

WorldEdit for [Minestom](https://minestom.net). Runs `worldedit-core` on a Minestom server, so you get
`//set`, `//replace`, `//sphere`, brushes, masks, patterns etc.

We use it on the build servers of [IONNetwork](https://ion-network.de). It is not a standalone plugin:
it loads as an extension into our Minestom server and asks the server's edit API (`EditGuard` /
`EditTarget`) which map a player may edit and whether a change is allowed. So if you want to use it
somewhere else you will have to provide that API yourself (see below).

## What's missing

Some commands are turned off on purpose because the server already has its own version of them:

- `//wand`, `//sel`, `//desel` - selection comes from the server's wand
- `//undo`, `//redo` - the server keeps one history for everything
- `//schematic` - the server has its own schematic library
- `//superpickaxe` - it bypasses the edit checks
- `//snapshot`, `//chunkinfo`, `//cs`

Commands WorldEdit names without a slash (`up`, `ascend`, `tool`, `brush`, ...) also answer to the
double-slash spelling, so `//up 5` and `/up 5` both work.

`/tool` and `/brush` bindings fire on click like on Bukkit. WorldEdit's default selection wand and
navigation compass are ignored: the server owns the selection and may use the compass itself.

## Extra patterns

- `#facingme[<pattern>]` turns stairs (and anything else with a horizontal `facing`) so their steps
  face where you stand, e.g. `//hcyl #facingme[oak_stairs] 10` for a ring of seats around you.
- `#facingaway[<pattern>]` does the reverse: the backs face you.

The inner pattern can be anything WorldEdit accepts (`oak_stairs[half=top]`,
`oak_stairs,spruce_stairs`); blocks without a facing are placed as they are.

## Copying islands

- `//islandtool [stop-at]` binds to the held item: right click a floating island, from any distance,
  to copy it.
- `//copyisland [stop-at]` copies the island you are looking at, once.

Every block connected to the clicked one (diagonals included) is copied, and nothing else. The
clipboard holds only those blocks, so a plain `//paste` doesn't stamp air around the island;
`//rotate` and `//flip` work as usual. `stop-at` is a mask of blocks that are neither copied nor
followed, for bridges and chains to other islands: `//islandtool chain,##fences`. Anything over the
block limit (usually because the island touches the ground) is refused.

## Block tags and legacy ids

Vanilla block tags work as masks and patterns: `//replace ##stairs ^spruce_stairs` turns every kind
of stair into spruce stairs, and the `^` keeps each one's facing, half and shape. 1.8 numeric ids
(`1`, `35:14`) also still parse.

## Drapes

Ropes, vines and chains that hang between two points and sag in the middle.

- `//drape <pattern> [sag]` hangs between your two selection corners.
- `//drapetool <pattern> [sag]` binds it to the item in your hand: left click a block to set the
  start, right click another to hang it there. The start stays set, so you can hang several from the
  same anchor.

`sag` is how many blocks the middle hangs below a straight line (default: an eighth of the span).
A plain `vine` has no faces and is invisible, so give it some, e.g. `vine[north=true,south=true]`.

## Building

You need JDK 25.

```bash
./gradlew build    # build/libs/WorldEditMinestom.jar
./gradlew test
```

The build expects `de.ionnetwork:minestom-extension-api` in your local Maven repo. That's the
small extension API from our server and isn't published anywhere yet, so for now this only builds if
you have it (or write your own with the same interfaces).

## License

GPLv3, same as WorldEdit. See `LICENSE`.
