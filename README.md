# Quick Build

A Minecraft mod for building and breaking big boxes of blocks. Pick two corners, see a preview, then fill it or clear it in one click.

**Minecraft 26.4, Fabric.** Needs [Fabric API](https://modrinth.com/mod/fabric-api). [Mod Menu](https://modrinth.com/mod/modmenu) is optional and gives you the settings page.

> **Made with AI:** the code and this page were written by Claude (an AI), from ideas and feedback by the owner of this repository.

## Download

Get the `.jar` from [Releases](../../releases) and put it in your `mods` folder with Fabric API.

## How to use it

Pick how the keys work in the settings: **hold** them (the default) or **tap** them on and off.

| Key | What it does |
| --- | --- |
| **V** | Build. In tap mode, V goes build, break, off |
| **`** (under Esc) | Break |
| **J** | Switch between solid and hollow |
| **Backspace** | Undo the last box, up to 10 back |
| **Scroll** | Move the point nearer or further when aiming at the air. In tap mode, hold V while you scroll |
| **Middle-click** | Turn the block, once you've picked a corner |
| **Sneak + middle-click** | Flip it upside down |

**To build:** right-click two corners, then right-click again to fill the box with the block you're holding.

**To break:** left-click two corners, then left-click again.

You can change the keys in Controls under "Quick Build".

## Survival and creative

- In survival, building uses blocks from your inventory, and breaking needs the right tool and wears it down.
- Breaking stops just before your tool breaks.
- Undo in survival is a swap: you get back the blocks you placed, and hand back what the broken ones dropped.
- In creative, your inventory isn't touched.

## Colours

- **Green:** everything can be placed.
- **Red:** something can't, because you're short of blocks or something's in the way.
- **Orange:** breaking.

## Settings

- Pick any two corners, or choose the flat part first and then the height
- Leave blocks that are in the way, or replace them
- Turn off after each box, or stay on
- Spinning previews like a mob spawner, faint full-size ones, or none

## Good to know

- One box can be up to 32,768 blocks (32 x 32 x 32).
- It works in singleplayer and in worlds you host. Servers need the mod too, and everyone using it needs the same version.
- Undo is forgotten when the world closes, and tool wear doesn't come back.
- It hasn't been tested with shaders.

## Licence

MIT. See [LICENSE](LICENSE).
