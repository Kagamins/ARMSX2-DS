# Second-screen game HUD

On a dual-screen handheld (AYN Thor, Retroid Pocket Duo, AYANEO Pocket DS and similar) the
second-screen panel can show a HUD built from live game memory: a minimap with a heading
pointer, health and magic bars, the current button prompt, an inventory grid, and buttons that
press pad buttons for you.

The HUD is driven by a *profile*, one JSON file per game. With no profile for the running game
the second screen is the ordinary tile panel.

## Using it

1. Settings, App: turn on **Second-screen panel**, and leave **Game HUD on the second screen** on.
2. Put a profile in the `dualscreen` folder of the app's data folder, or use **Import HUD
   profile** on the same settings page. Map images named by a profile go in the same folder.
3. Start the game. The HUD replaces the tiles; the button in the top corner switches back.

Profiles are re-read whenever a file in the folder changes, so you can edit one while the game
runs. A profile that does not compile shows its error on the second screen.

`smoke-test.json` in this folder works with any game: it shows the first word of the executable
and two buttons. Use it to check that the HUD works on your device before writing a profile.

## Profile format

`example-profile.json` is a complete profile for an invented game. The parts:

| Key | What it holds |
| --- | --- |
| `builds` | One entry per disc CRC (the eight hex digits ARMSX2 shows for the game), each with a `symbols` table of static addresses. `"*"` matches any game. |
| `anchors` | Named object pointers. `path` is in Cheat Engine notation: `[[g_game]+0x18]` reads the pointer at `g_game`, adds 0x18 and reads again. An optional `guard` compares a u32 inside the object, usually its vtable pointer, so a stale pointer is noticed. |
| `channels` | The values the HUD reads. `at` is `symbol`, `symbol+offset`, `anchor+offset` or an address. `type` is `u8 i8 u16 i16 u32 i32 f32 vec3f bytes`. `range` rejects garbage. `event` reports changes. A `bytes` channel with a `layout` is an array of records. |
| `enums` | Names for integer values, used by counters and the minimap's area label. |
| `actions` | `pad` actions press buttons for a number of frames; `write` actions set one value in game memory, within declared bounds. `when` makes either conditional on a channel. |
| `widgets` | What is drawn. `rect` is `[x, y, width, height]` on a unit canvas whose shape is `canvas.design_aspect`. |
| `sample` | `every_vblanks` and `max_hz` set how often memory is read. |

Widget types: `minimap`, `bar`, `counter` (or `text`), `glyph`, `grid`, `button`.

- `minimap`: `position` (a `vec3f` channel), optional `heading` and `area`, `plane` (which two
  axes are the map's, default `["x", "z"]`), and `areas`, keyed by area id, each with `world_min`,
  `world_max` and an optional `image`. Tune the pointer with `heading_unit` (`rad` or `deg`),
  `heading_sign` and `heading_offset_deg`; `flip_v` flips the vertical axis.
- `bar`: `value`, and `max` (a channel) or `max_value` (a number); `label`, `color`.
- `glyph`: `source` (an integer channel) and `map` from value to `{icon, label}`; icons are
  `cross`, `circle`, `square`, `triangle` or any short text. `hide_on` lists values that hide it.
- `grid`: `source` (a `bytes` channel with a layout), `columns`, `rows`, `icon_field`,
  `badge_field`, optional `names` (item id to label), `selected`, `empty_value`.
- `button`: `label`, and `on_tap` (an action) or `hold` (a pad button held while pressed).

`on_tap` and `on_long_press` take an action name, or `{"action": name, "arg": "index"}` to pass
the tapped grid cell to a write action.

Pad button names: `up down left right cross circle square triangle l1 r1 l2 r2 l3 r3 start select`.

## Finding addresses

A profile needs addresses that are true for one disc build. The PCSX2 debugger's memory search
on a PC finds them, and RetroAchievements code notes list many per game. Addresses of things the
game allocates at run time (the player, the inventory) move between loads, which is what
`anchors` are for: start from a static pointer that never moves and follow it.

## Memory writes

Write actions are refused unless **Let HUD profiles write game memory** is on. They are always
refused in RetroAchievements hardcore mode. Each write is checked on the emulation thread: the
action must exist in the profile, its `when` condition must hold on the current frame, its
target must resolve this frame and lie in user RAM outside the game's code, and the value must
be inside the declared bounds. A profile with a wrong address can still corrupt a save, so keep
a backup of your memory card when you try one.

## How it works

`com.armsx2.dualscreen` compiles the profile into a small program and hands it to the core
(`pcsx2/DualScreen`). The core runs it on the CPU thread once per vsync: it follows the pointer
chains with bounds checks, copies the values into a telemetry block and publishes the block with
one atomic exchange. The HUD takes the newest block about 30 times a second and draws it. With
no profile installed the core's cost is one atomic load per vsync, and nothing is added to save
states.

## Limits of this version

- Pad actions are timed from the UI thread, so a step lasts about the frames asked for, not
  exactly that many.
- Reads are taken at vsync on the CPU thread. With the threaded IOP mode a value the IOP is
  writing at that instant can be seen half-updated for one sample.
- Map panning and zooming, item icon atlases and scripted (Lua) channels are not implemented.
- Native ports cannot publish to the HUD yet; the telemetry block is laid out so they can later.
