# World Trim Guide

A complete reference and step-by-step guide to trimming unused Minecraft chunks safely with **Worlds** — from small local test servers to multi-hundred-gigabyte production worlds.

> [!NOTE]
> The trim feature is designed for **zero-data-loss production use** on Paper/Purpur/Folia 26.x worlds (including unified `world/dimensions/<namespace>/<name>` and `world/players/data` layouts), while staying compatible with pre-26.1 chunk and ticket formats.

---

## Table of Contents

1. [What World Trim Does (and Why It Is Safe)](#1-what-world-trim-does-and-why-it-is-safe)
2. [How Trim Decisions Work](#2-how-trim-decisions-work)
3. [What Is Protected Automatically](#3-what-is-protected-automatically)
4. [What Is *Not* Protected Automatically](#4-what-is-not-protected-automatically)
5. [Choosing Your Options: `--inhabited`, `--margin`, `--all`](#5-choosing-your-options---inhabited---margin---all)
6. [Two Ways to Run It (CLI vs. In-Game)](#6-two-ways-to-run-it-cli-vs-in-game)
7. [Complete Command & Flag Reference](#7-complete-command--flag-reference)
8. [Step-by-Step Production Runbook](#8-step-by-step-production-runbook)
9. [Understanding the Output Files](#9-understanding-the-output-files)
10. [FAQ & Troubleshooting](#10-faq--troubleshooting)
11. [Real-World Performance Reference](#11-real-world-performance-reference)

---

## 1. What World Trim Does (and Why It Is Safe)

Minecraft worlds grow massive mostly because players fly, boat, or RTP across empty terrain they never revisit. **World Trim** removes those unused chunks from Anvil region files (`region/`, `entities/`, `poi/`) so that:

- Disk usage drops drastically (often **60–80%+** on survival servers).
- If a player ever visits a trimmed area again, Minecraft regenerates it fresh with the **current version's** biomes, caves, and structures.
- Player builds, bases, farms, storage, portals, pets, plugin data, and spawn areas stay **byte-for-byte untouched**.

### Core Safety Guarantees

- **Read-only scanning**: `scan` (and `/world trim` without `--apply`/`--schedule`) never opens region files for writing. You always get a preview, a `.plan` file, an optional `-debug.txt` report, and a `.png` map before changing a single byte.
- **Lossless chunk copying**: When `apply` compacts a `.mca` file, kept chunks are copied as raw compressed payload bytes — **zero NBT re-serialization**.
- **Exact 4 KiB sector alignment & `fsync`**: Rewritten `.mca` files are padded to exact `4096`-byte Anvil sector multiples, flushed to disk (`fsync`), and swapped in with atomic moves (`ATOMIC_MOVE`).
- **Crash-resumable triad commits**: For each region coordinate `(rx, rz)`, files are prepared and committed in the strict order `entities` → `poi` → `region` **last**. That makes `region/r.x.z.mca`'s modification timestamp an atomic commit marker, so an interrupted run can safely be re-run with the same `.plan`.
- **Timestamp verification**: `apply` skips any region file whose `lastModified` changed after the `.plan` was scanned (for example, if a player loaded and autosaved it).
- **Corrupt-chunk fault isolation**: Unreadable chunks are marked `UNREADABLE` and **kept, never deleted**. Corrupt region headers are isolated per `(rx, rz)` triad (`regionsSkippedCorrupt`) without aborting the entire job or leaving half-written files behind.
- **Legacy format support**: Handles Spigot legacy `>1 MB` (`255`-sector) inline oversized chunks, pre-1.17 embedded chunk entities (`Level.Entities`), and auto-discovers Paper's `lz4-java` library (`libraries/at/yawk/lz4/lz4-java/...`) in standalone CLI mode if a world uses LZ4 region compression.
- **Session lock guard**: Offline CLI `apply` refuses to run if `session.lock` is held by a live server process.

---

## 2. How Trim Decisions Work

Every chunk in the dimension is evaluated in **strict priority order**. The **first matching category wins**:

| Priority | Category | Map Color | Meaning |
| :--- | :--- | :--- | :--- |
| 1 | `UNREADABLE` | Amber (`#E0A030`) | Corrupt/truncated stream or newer `DataVersion` than the server. **Always kept.** |
| 2 | `CURRENT` | Blue (`#4A6FA5`) | Already generated/saved with the target `DataVersion` (and no `blending_data`). Skipped when `--all` is **off**. |
| 3 | `INHABITED` | Green (`#2E9E4B`) | `InhabitedTime >= --inhabited` threshold. |
| 4 | `FORCED` | Purple (`#9B59B6`) | Chunk has a `/forceload` ticket. |
| 5 | `SPAWN` | White (`#FFFFFF`) | The dimension's world spawn chunk. |
| 6 | `PLAYER` | Teal (`#1ABC9C`) | A player's logout position, respawn/bed/anchor position, or loaded `ender_pearl` stasis chamber. |
| 7 | `BUILT` | Yellow (`#F1C40F`) | Contains blocks, block entities, or player-filled containers that vanilla worldgen never produces. |
| 8 | `PLUGIN` | Pink (`#E84393`) | Contains plugin/mod PDC data, non-vanilla IDs, or non-blanket unknown direct NBT keys. |
| 9 | `ENTITY` | Orange (`#E67E22`) | Contains named, tamed, bred, player-spawned, traded, ridden, or player-placed entities (including nested `Passengers`). |
| 10 | `POI` | Sky Blue (`#3498DB`) | Contains protected POIs (nether portals, lodestones, occupied villager beds). |
| 11 | `MARGIN` | Pale Green (`#8FBF8F`) | Within `--margin` chunks of any kept chunk above, **or** a referenced spawn-override structure `starts` chunk. |
| 12 | `TRIM` | Red (`#C0392B`) | None of the above matched. **Queued for removal.** |

### Two Subtle Rules Worth Knowing

1. **`blending_data` counts as "old"**: If a chunk already has the current `DataVersion` because a player stood near the edge of older terrain, Minecraft attaches `blending_data` to it. `World Trim` intentionally treats chunks with `blending_data` as old border terrain so they can still be trimmed if unused.
2. **Blanket plugin key eviction (`> 30%`)**: If a plugin stamps the exact same marker or custom NBT key onto **more than 30%** of all chunks in the world, that single key is treated as a blanket marker and excluded (with a `PLUGIN_DATA_EVERYWHERE` warning in the report) so it cannot disable trimming across the entire world. Per-region bitsets keep memory bounded even on 100M+ chunk worlds.

---

## 3. What Is Protected Automatically

### Player & World State
- **World spawn**: Reads `level.dat` and Paper's `data/paper/level_overrides.dat` when present.
- **Forced chunks**: Checks all three ticket storage formats:
  - `data/minecraft/chunk_tickets.dat` (26.1+)
  - `data/chunk_tickets.dat` (1.21.5+)
  - `data/chunks.dat` (`Forced` long array, ≤ 1.21.4)
- **Player data** (`players/data/*.dat` or `playerdata/*.dat`, parsed in parallel):
  - Logout location (`Dimension` + `Pos`)
  - Respawn point (1.21+/26.x `respawn` compound and legacy `SpawnX`/`SpawnZ`/`SpawnDimension`)
  - Saved `ender_pearls` stasis chamber coordinates

### Blocks & Block Entities (`BUILT`)
- **Player-only blocks**: `nether_portal`, `end_portal`, `end_gateway`, `beacon`, `conduit`, `command_block` variants, `structure_block`, `barrier`, `light`, `dragon_egg`, `ender_chest`, `enchanting_table`, anvils, `respawn_anchor`, `lodestone`, `beehive`, ore storage blocks (`netherite`, `diamond`, `emerald`, `iron`, `lapis`, `redstone`, `coal`), `slime_block`, `honey_block`, `hopper`, `observer`, `daylight_detector`, `target`, `jukebox`, `note_block`, `smithing_table`, `powered_rail`, `detector_rail`, `activator_rail`, `calibrated_sculk_sensor`.
- **Suffix matches**: `*_concrete`, `*_concrete_powder`, `*_shulker_box`, `*_stained_glass`, `*_stained_glass_pane`, `*_shelf`.
- **Player-only block entities**: `end_portal`, `end_gateway`, `beacon`, `conduit`, `command_block`, `structure_block`, `*_sign`, `shulker_box`, `enchanting_table`, `shelf`, `calibrated_sculk_sensor`, plus any block entity with a custom name or `Lock`.
- **Containers with player items**: `chest`, `trapped_chest`, `barrel`, `hopper`, `dropper`, `dispenser`, `furnace`, `blast_furnace`, `smoker`, `brewing_stand`, `crafter`, `chiseled_bookshelf`, `campfire`, `soul_campfire`, `decorated_pot`, `shelf` — kept whenever they contain items **and** have no `LootTable` (unopened loot chests still keep their `LootTable` and do **not** falsely protect untouched dungeons/mineshafts).
- **Filled utility blocks**: `jukebox` with a disc, `lectern` with a book.

### Entities (`ENTITY`)
- Scans `entities/*.mca`, **plus** embedded pre-1.17 `Level.Entities` and proto-chunk `entities`.
- Recurses into entity `Passengers` so mounted pets, named mobs, or holograms riding vehicles are seen.
- Protects:
  - Named entities, leashed entities, tamed/chested equines (`Tame`/`Tamed`/`ChestedHorse`), traded villagers (`Xp > 0`).
  - Paper player-involved `SpawnReason` values (`EGG`, `SPAWNER_EGG`, `DISPENSE_EGG`, `BREEDING`, `BUILD_SNOWMAN`, `BUILD_IRONGOLEM`, `BUILD_COPPERGOLEM`, `BUILD_WITHER`, `CUSTOM`, `COMMAND`, `SHEARED`, `DUPLICATION`, `ENDER_PEARL`, `CURED`, `BUCKET`, `SHOULDER_ENTITY`, `OCELOT_BABY`, `SPELL`).
  - Player-placed entities: `armor_stand`, `painting`, `glow_item_frame`, boats & chest boats, minecarts (`minecart`, `furnace_minecart`, `hopper_minecart`, `tnt_minecart`, `command_block_minecart`, `spawner_minecart`), `chest_minecart` with non-empty `Items` and no `LootTable`, `end_crystal`, `leash_knot`, `block_display`, `item_display`, `text_display`, `interaction`.

### Multi-Chunk Structure Farms
If a player-kept chunk holds a `structures.References` entry pointing to a spawn-override structure (`pillager_outpost`, `swamp_hut`, `monument`, `fortress`, `ancient_city`, `trial_chambers`, or non-vanilla structure IDs), the referenced `starts` chunk (up to ±8 chunks away) is automatically promoted to `MARGIN` so structure-specific mob spawning keeps working.

### Plugin & Mod Data (`PLUGIN`)
- Any `PublicBukkitValues` (PDC) on chunks, block entities, or entities.
- `StructureBukkitValues` inside `structures.starts.<id>`.
- Non-vanilla block/block-entity/entity/POI/structure IDs.
- Unknown direct NBT keys not listed in `VanillaNbtKeys` (subject to the 30% blanket-marker safeguard).

### POIs (`POI`)
- `minecraft:nether_portal`
- `minecraft:lodestone`
- Occupied villager beds (`home` POI with free tickets = 0)

---

## 4. What Is *Not* Protected Automatically

No `.mca` scanner can read data that lives outside chunk files. Keep these three caveats in mind:

1. **Quick builds made purely of natural-palette blocks**:
   Blocks that also generate naturally (`stone_bricks`, `oak_planks`, `cobblestone`, `glass`, `wool`, `terracotta`, stairs, slabs, dirt/stone terraforming, bridges, roads) cannot be flagged `BUILT` without keeping every vanilla village, mineshaft, and stronghold. If a player built something quickly (`InhabitedTime < --inhabited`) with **no** chests, signs, rails, redstone, stained glass, concrete, or shelves nearby, protection relies on `--inhabited` + `--margin`.
2. **External-database / YAML-only plugins**:
   Land-claim, home, warp, NPC, or hologram plugins that store coordinates only in YAML/SQLite/MySQL/external `.nbt` files (e.g., WorldGuard `regions.yml`, GriefPrevention, Lands, Towny, PlotSquared, Essentials warps, `uHomes`) are invisible unless players also built there, spent `>= --inhabited` time there, or the chunk carries PDC / a `/forceload` ticket.
   - *Example:* On a real server using `uHomes`, players who set `/sethome` inside a dug-out Nether mining tunnel (`< 2m` inhabited, zero placed blocks) will have fresh netherrack regenerate over that coordinate if the chunk is trimmed.
3. **`fixed-chunk-inhabited-time` misconfiguration**:
   In Paper's `config/paper-world-defaults.yml` (and per-world `paper-world.yml`), `fixed-chunk-inhabited-time` **must be `-1`** (default vanilla behavior). If it was ever set to `0` or a small fixed number, `InhabitedTime` will not protect lived-in chunks.

---

## 5. Choosing Your Options: `--inhabited`, `--margin`, `--all`

### Defaults vs. Recommended Production Settings

| Option | In-Game Default | CLI Default | Recommended (Large Survival World) |
| :--- | :--- | :--- | :--- |
| `--inhabited` | `5m` (`300s`) | `5m` (`300s`) | **`2m`** (`120s`) |
| `--margin` | `1` chunk | `2` chunks | **`4`–`5` chunks** (match `simulation-distance`) |
| `--all` | `false` | `false` | `false` on first pass; `true` only if you want to prune current-version chunks too |

### Why These Values Matter

- **Why `--inhabited 2m` instead of `5m`**:
  - Elytra/boat/horse exploration chunks usually have `0s–30s` of inhabited time, so `2m` still deletes the vast majority of exploration bloat.
  - Meanwhile, it saves lived-in edge chunks that barely miss `5m` (for example, chunks at `4m 58s` right next to a player base or `/home`).
- **Why `--margin 4` or `5` instead of `1` or `2`**:
  - `InhabitedTime` only ticks inside your server's **`simulation-distance`**, not your full `view-distance`. If `simulation-distance` is `4`–`5`, a player AFK inside a large base may not tick outer walls, farms, or gardens.
  - `margin 4–5` adds a `64–80` block buffer around every kept base, road, portal, and farm, preventing jarring chunk cliffs right next to builds.
- **When to use `--all`**:
  - **`--all` off (default)**: Any chunk already generated with the current `--data-version` (and without `blending_data`) is kept as `CURRENT`. Best right after a Minecraft version upgrade.
  - **`--all` on**: Evaluates current-version chunks using the same `INHABITED`/`BUILT`/`PLAYER`/etc. rules. Useful if most of your bloat was generated *after* updating to the current version. Check the `Chunk DataVersion Histogram` in `-debug.txt` first to decide.

---

## 6. Two Ways to Run It (CLI vs. In-Game)

### Option A: Headless Offline CLI *(Recommended for Production & Large Worlds)*

The plugin JAR itself is executable (`Main-Class: net.thenextlvl.worlds.trim.TrimCli`). It has **zero Bukkit/Paper runtime dependency**, uses more CPU/IO threads, enforces `session.lock`, avoids live server lag and watchdog timeouts, and never risks startup freezes.

```bash
java -Xmx8G -jar plugins/worlds-4.6.0-all.jar scan  --world <dimension-dir> --data-version <n> [options]
java -Xmx4G -jar plugins/worlds-4.6.0-all.jar apply --world <dimension-dir> --plan <file.plan> [options]
```

> **Note:** On Paper 26.1+ unified worlds, pass the **dimension directory** (e.g. `world/dimensions/minecraft/overworld`), not `world/`. The CLI auto-detects `world/players/data` and `world/level.dat` when the path contains `/dimensions/`.

### Option B: In-Game Command *(Best for Quick Previews & Small Non-Overworld Dimensions)*

- **Preview (read-only, safe live):**
  ```text
  /world trim minecraft:the_nether --debug
  ```
- **Apply live on a non-overworld dimension** (requires `--confirm` and **both** permissions):
  ```text
  /world trim minecraft:the_nether --inhabited 2m --margin 4 --apply --confirm
  ```
- **Schedule Overworld trim for next restart** (saves a `.plan` during preview and applies it before worlds load on boot; add `--no-backup` if you took an external backup):
  ```text
  /world trim minecraft:overworld --schedule --plan minecraft_overworld.plan --no-backup
  ```
  Running the same `/world trim <world> --schedule` again **cancels** the scheduled trim.

> [!WARNING]
> **Never rely on the in-plugin zip backup for a huge world (e.g. 500–900 GB).** `SimpleBackupProvider` zips synchronously during startup and requires ~90% free disk space on top of the world size. Always take an **out-of-band filesystem snapshot or external backup** while the server is stopped and use the offline CLI (or `--no-backup`).

### Permissions

| Permission | Allows |
| :--- | :--- |
| `worlds.command.trim` | Read-only trim preview, debug report, and map generation |
| `worlds.command.trim.apply` | Applying or scheduling trims (`--apply`, `--schedule`) |

---

## 7. Complete Command & Flag Reference

### Standalone CLI — `scan`

| Flag | Default | Description |
| :--- | :--- | :--- |
| `--world <dir>` | *(required)* | Dimension folder containing `region/` (e.g. `world/dimensions/minecraft/overworld`) |
| `--data-version <n>` | *(required)* | Server/target Minecraft `DataVersion` integer (e.g. `5141` for 26.4.1) |
| `--key <ns:name>` | `minecraft:overworld` | Dimension key used to match player data (`Dimension`, `respawn`, `ender_pearls`) and spawn overrides |
| `--players <dir>` | auto-detected | Override path to player `.dat` folder (`world/players/data` or `world/playerdata`) |
| `--inhabited <dur>` | `5m` | Minimum `InhabitedTime` to keep (`s`, `m`, or `h`, e.g. `120s`, `2m`, `1h`) |
| `--margin <n>` | `2` | Extra chunks to keep around every kept chunk |
| `--all` | off | Also evaluate & trim current-version (`CURRENT`) chunks |
| `--threads <n>` | `0` (auto) | Worker threads (`auto`: up to `min(cores - 1, 16)`) |
| `--region-radius <r>` | `0` (all) | Only scan regions within `[-r..r]` (useful for quick local tests) |
| `--resume` | off | Resume an interrupted scan from `<out>.plan.part` checkpoint |
| `--debug` | off | Write detailed `<out>-debug.txt` report |
| `--full-map` | off | Disable outlier auto-zoom on `<out>.png` |
| `--out <prefix>` | `<key>` | Output path prefix for `.plan`, `.png`, and `-debug.txt` |

### Standalone CLI — `apply`

| Flag | Default | Description |
| :--- | :--- | :--- |
| `--world <dir>` | *(required)* | Dimension folder containing `region/` |
| `--plan <file.plan>` | *(required)* | Plan file produced by `scan` |
| `--threads <n>` | `0` (auto) | Writer threads (`auto`: up to `min(max(1, cores / 2), 8)`) |
| `--dry-run` | off | Verify `lastModified` timestamps against the plan without modifying any file |

### In-Game — `/world trim <world> [options]`

Supports `--inhabited <duration>`, `--margin <0-16>`, `--threads <1-64>`, `--region-radius <1-10000>`, `--plan <filename>`, `--all`, `--full-map`, `--debug`, `--resume`, `--apply`, `--confirm`, `--schedule`, `--no-backup`.

---

## 8. Step-by-Step Production Runbook

Follow this exact sequence on a production server (example paths for Linux/Ubuntu with Paper/Purpur 26.4.1).

### Step 1: Stop the Server & Take an External Backup
Stop Minecraft cleanly (`/stop`), confirm the process has exited, and take a **ZFS/Btrfs/LVM snapshot** or **external backup copy** of your entire world folder before doing anything else.

### Step 2: Pre-Flight Checks (Read-Only)
Start a `tmux` session so an SSH disconnect can't interrupt you:

```bash
tmux new -s worldtrim
cd /path/to/server
mkdir -p trim-audit

# 1. Confirm server is stopped and check disk usage / free space
pgrep -af "paper|purpur|folia" || echo "OK: Server is stopped"
du -sh world/dimensions/minecraft/the_nether world/dimensions/minecraft/overworld
df -h .

# 2. Read the exact DataVersion integer from world/level.dat
python3 -c 'import gzip,struct; d=gzip.open("world/level.dat","rb").read(); i=d.find(b"\x03\x00\x0bDataVersion"); print("level.dat DataVersion:", struct.unpack(">i", d[i+14:i+18])[0])'

# 3. Verify fixed-chunk-inhabited-time is -1 (disabled) and check sim-distance / compression
grep -rn "fixed-chunk-inhabited-time" config/ world/ 2>/dev/null
grep -E "region-file-compression|simulation-distance" server.properties
```

### Step 3: Start With a Smaller Dimension (e.g. Nether)
Validating on the Nether first proves your paths, `DataVersion`, backup, and workflow in seconds.

```bash
java -Xmx8G -jar plugins/worlds-4.6.0-all.jar scan \
  --world world/dimensions/minecraft/the_nether \
  --key minecraft:the_nether \
  --data-version 5141 \
  --inhabited 2m \
  --margin 4 \
  --full-map \
  --debug \
  --out trim-audit/nether
```

Review `trim-audit/nether-debug.txt` and `trim-audit/nether.png`, then dry-run and apply:

```bash
java -Xmx4G -jar plugins/worlds-4.6.0-all.jar apply \
  --world world/dimensions/minecraft/the_nether \
  --plan trim-audit/nether.plan \
  --dry-run

java -Xmx4G -jar plugins/worlds-4.6.0-all.jar apply \
  --world world/dimensions/minecraft/the_nether \
  --plan trim-audit/nether.plan
```

Check `du -sh world/dimensions/minecraft/the_nether` and optionally boot the server once to spot-check portals and bases, then `/stop` cleanly.

### Step 4: Scan the Main Overworld (Read-Only)
```bash
java -Xmx8G -jar plugins/worlds-4.6.0-all.jar scan \
  --world world/dimensions/minecraft/overworld \
  --key minecraft:overworld \
  --data-version 5141 \
  --inhabited 2m \
  --margin 5 \
  --full-map \
  --debug \
  --out trim-audit/overworld
```

*(If interrupted, re-run the exact same command with `--resume` to continue from `trim-audit/overworld.plan.part`.)*

### Step 5: Audit Before Applying
Open `trim-audit/overworld-debug.txt` and `trim-audit/overworld.png` and verify:
1. **`Spawn chunk`** is valid (not `(none)` unless spawn intentionally lives in another dimension).
2. **`Player logout/respawn chunks`** and **`Forced ticket chunks`** look realistic for your server size.
3. **`Warnings`** has no unexpected `FIXED_INHABITED_TIME`, `NO_INHABITED_CHUNKS`, or `PLUGIN_DATA_EVERYWHERE` entries (if a legitimate claim plugin key was ignored as blanket, stop and investigate!).
4. **`Built Triggers`** and **`Plugin / PDC / Non-Vanilla IDs`** show your expected plugins and player builds (chests, signs, shelves, death chests, claim PDCs, spawners, etc.).
5. **`Unreadable Chunks`**: Remember unreadable chunks are **kept**, not deleted — note any coordinates to inspect later.
6. **PNG Map**: Central player areas are green/blue/yellow; outer exploration scatter is red.

### Step 6: Dry-Run, Then Apply Overworld
```bash
# Dry-run: confirms 0 regions modified since scan (no files changed)
java -Xmx4G -jar plugins/worlds-4.6.0-all.jar apply \
  --world world/dimensions/minecraft/overworld \
  --plan trim-audit/overworld.plan \
  --dry-run

# Apply
java -Xmx4G -jar plugins/worlds-4.6.0-all.jar apply \
  --world world/dimensions/minecraft/overworld \
  --plan trim-audit/overworld.plan
```

### Step 7: Post-Trim Verification
1. Check reclaimed disk space:
   ```bash
   du -sh world/dimensions/minecraft/overworld
   df -h .
   ```
2. Start the server and watch console for any unexpected `RegionFile` warnings (pre-existing unreadable chunks logged during scan will remain as they were).
3. Spot-check spawn, major player bases, multi-chunk structure farms, railways, death chests, and Nether portals.
4. Purge or re-render external web-map / LOD caches (BlueMap, Dynmap, Squaremap, Distant Horizons) so deleted chunks don't remain as ghost tiles.

---

## 9. Understanding the Output Files

| File | Purpose |
| :--- | :--- |
| `<out>.plan` | Compact gzipped binary plan (`WTRM` v1) containing every region coordinate with trimmed chunks, its `lastModified` timestamp, and a 1024-bit trim mask per region. Typically only a few kilobytes to a few megabytes even for 100M+ chunks. |
| `<out>.plan.part` | Periodic v2 scan checkpoint (`WCKP`) written during long scans so `--resume` preserves custom key counts, structure start references, histograms, and warnings. Automatically removed when the scan completes. |
| `<out>-debug.txt` | Full text audit report (timings, category breakdown, region impact, `DataVersion` histogram, plugin/PDC tags, custom direct NBT keys, built/entity/POI triggers, unreadable chunks, sample `TRIM` coordinates). |
| `<out>.png` | Color-coded top-down map of kept vs. trimmed chunks with legend and scale (e.g. `1 cell = 59x59 chunks`). Auto-zooms around the core cluster unless `--full-map` is set. |

---

## 10. FAQ & Troubleshooting

### Why did `/locate biome minecraft:ice_caves` (or another new biome) send me to an old/normal cave even after trimming?
`/locate biome` computes positions purely from the **new version's world-seed math** — it does **not** check whether the chunk on disk was generated before the update. If you run `/locate` near spawn or inside the kept core, the *nearest* match is often inside a **kept chunk** (`CURRENT`, `INHABITED`, or `MARGIN`).

- Flowing lava appearing when you arrive can happen on **untrimmed chunks too** (queued `fluid_ticks` resume on load, or a neighboring trimmed chunk regenerates and triggers a block update across the seam).
- **Check in-game**: Look at the `Biome:` line in `F3` at the exact `/locate` coordinate.
- **Check directly against your `.plan` file** (replace `<X>` and `<Z>` with block coordinates):
  ```bash
  python3 -c '
  import gzip, struct
  x, z = <X>, <Z>
  with gzip.open("trim-audit/overworld.plan", "rb") as f:
      _, _, lk = struct.unpack(">iiH", f.read(10)); f.read(lk)
      _, _, _, _, _, ig = struct.unpack(">iqibqi", f.read(29))
      for _ in range(ig): f.read(struct.unpack(">H", f.read(2))[0])
      rc = struct.unpack(">i", f.read(4))[0]
      cx, cz = x >> 4, z >> 4
      target, idx, trimmed = (cx >> 5, cz >> 5), (cz & 31) * 32 + (cx & 31), False
      for _ in range(rc):
          rx, rz, _ = struct.unpack(">iiq", f.read(16))
          bits = struct.unpack(">16Q", f.read(128))
          if (rx, rz) == target:
              trimmed = bool(bits[idx >> 6] & (1 << (idx & 63))); break
  print(f"chunk ({cx},{cz}) r.{cx>>5}.{cz>>5}.mca -> was_trimmed={trimmed}")
  '
  ```
- To test a **guaranteed freshly generated** new biome, teleport well outside the kept green core (e.g. into a red outer region on your `.png`) and run `/locate biome` from there.

### Why is `Removed X chunks` slightly higher than `Chunks queued` in `apply`?
`Chunks queued` counts terrain chunks in `region/*.mca`. During `apply`, `Removed` sums removed entries across **all three** folders (`region/*.mca` + matching `entities/*.mca` + matching `poi/*.mca`), and `regions` / `deleted` counts files across all three folders as well.

### What do `Custom Direct NBT Keys` like `blockState`, `extending`, `LoveCause`, or `cooldown_ends_at` mean?
Those are harmless vanilla block-entity or entity NBT keys (e.g. `moving_piston`, `trial_spawner`, `vault`, breeding/combat tags) that aren't in `VanillaNbtKeys`. Having them appear only causes a few extra chunks to be **kept safely** — never falsely deleted.

### Why did `apply` print `skipped modified`?
A region file's `lastModified` timestamp changed after `scan` wrote the `.plan` (usually because the server was still running or started up and autosaved that region). Skipping it prevents trimming a chunk against a stale plan. If you want those skipped regions trimmed too, stop the server, re-run `scan`, and run `apply` again.

### Why did `apply` fail with `session.lock is held by a running server`?
The server is still running (or a hung Java process owns `session.lock`). Stop the server cleanly before running offline `apply`.

### What if `apply` logs `skipped corrupt` or `scan` logs `Unreadable Chunks`?
- During `scan`, corrupt chunks are marked `UNREADABLE` and set to **keep** (`shouldTrim = false`), with their exact coordinates and region file listed in `-debug.txt`.
- During `apply`, if a region header itself is corrupt, all three files (`region`, `entities`, `poi`) for that `(rx, rz)` coordinate are left untouched and counted under `skipped corrupt`. Your other regions still finish cleanly.

### What if my world uses LZ4 chunk compression (`region-file-compression=lz4`)?
Standalone CLI mode automatically looks for Paper's `libraries/at/yawk/lz4/lz4-java/...` (or `org/lz4/lz4-java/...`) relative to the server/working directory. Run `java -jar plugins/worlds-4.6.0-all.jar ...` from the server root directory so auto-discovery finds it automatically.

---

## 11. Real-World Performance Reference

Measured on Ubuntu 26 with NVMe storage (Purpur 26.4.1, `DataVersion 5141`):

| Dimension | Size Scanned | Chunks / Regions | Scan Time & Speed | Peak Heap (`-Xmx8G`) | Space Freed |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`minecraft:the_nether`** (`5m`, `margin=2`) | `12.44 GB` | `2.43M` / `8,268` | **`8.7 s`** (`1,470 MB/s`) | `7%` (`~560 MB`) | **`7.61 GB`** (`12.4G → 4.9G`, applied in `~2.5 s`, `0` skipped) |
| **`minecraft:overworld`** (`2m`, `margin=5`) | `669.61 GB` | `111.2M` / `350,737` | **`10m 15s`** (`1,113 MB/s`) | `22%` (`~1.8 GB`) | **`~451.09 GB` est.** (`291,247` regions deleted, `55,414` compacted, `2` pre-existing corrupt chunks preserved) |

---

*If you find a bug, false-keep key, or edge case on another server version or plugin setup, keep the `-debug.txt` report — it contains the exact triggers and coordinates needed to diagnose it.*
