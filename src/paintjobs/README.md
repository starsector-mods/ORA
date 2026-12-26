# ORA Quick Paintjob Pipeline

Procedural ship + weapon paintjob builder and MagicLib installer for **Outer Rim Alliance (ORA)**.

> **Artist-Resources-Only Policy**
> Only use this pipeline when the mod artist/author has explicitly provided paintjob template resources (such as Tartiflette's **ORA Fan Project Resources** in `graphics/ORA/paintjobs/templates/`). Do **not** run or adapt this pipeline to extract, scrape, or re-generate sprites for mods/assets where the artist has not supplied paintjob templates or permission.

## Required Artist-Provided Resources

The script enforces (`verify_artist_templates`) that the following files exist under `graphics/ORA/paintjobs/templates/`:

- **Base color sheets (`1743×747 RGBA`):** `01_base_purple.png` – `08_base_white.png`
- **Lights overlay:** `09_lights.png` (composited with premultiplied emissive sRGB `Screen` + crisp `Normal` lamp cores)
- **Masks:** `10_hull_mask.png`, `11_unpainted_mask.png`, `12_highlight_mask.png`, `13_panel_lines_mask.png` (white-on-black, auto-inverted for Multiply)
- **Official reference paintjobs** (`GreenFractal`, `Gunmetal`, `Imperial`, `Invader`, `Aquamarine`) for exact ship-sprite center alignment and weapon armor invariance masking.

## Compositing Stack

1. **Base hull (`01–08_base_*.png`)** — untouched bare-metal spine, turrets, and engines; carrier flight decks get a surgical, black-point-anchored diffuse lift (`T_p50 = 52`) before lights are added.
2. **Pattern layer (`2×` supersampled)** — clipped strictly to `10_hull_mask × 11_unpainted_mask` minus baked off-tone hull stencils (`extract_hull_decal_mask`, anchored on `06_base_red.png` so achromatic `black`/`white` base templates keep all 137 stencils), with per-armor-plate tonal/temperature variation, fore-to-aft spatial depth, and multi-octave paint mottling.
   - `greenfractal_recolor`: pixel-exact 1:1 mirror of official `GreenFractal/ships/` recoloring only the green splinter armor (preserving all mid/light-grey splinters, shading, lights, and `1.0000` alpha verbatim; `RedFractal`).
   - `ora_fractal_asym`: silhouette-diverse 3-tone architectural splinter camo (`GreenFractal` lineage, also used for fighters).
   - `obsidian_dazzle`: stealth-dominant (~56%) angular dazzle (`CrimsonObsidian`).
   - `vernal_bloom`: smooth sage-to-sakura gradient fade, organic botanical dappled camo & hull-contour cream piping (`VernalBloom`).
   - `solstice_maritime`: `13_panel_lines_mask.png`-locked architectural armor-plate blocking + weathered double-pinstripe squadron collar (`SolsticeAzure`).
   - `equinox_aggressor`: hard-edged JASDF aggressor / autumn woodland camo islands in burnt-maple russet & olive-moss over birch-parchment (`EquinoxEmber`).
   - `boreal_digital`: `10_hull_mask.png` silhouette rim trim + orthogonal multi-scale stepped digital camo (`BorealFrost`).
   - `diable_stripe`: hull-conforming Diable Avionics-inspired livery — uninterrupted oxide terracotta-red + symmetrical stern/cowling iron-umber trim + silhouette-matched horizontal bulkhead bars & swept wing chevrons (`DiableVanguard`).
   - `scy_aerospace`: hull-conforming Scy Nation-inspired architectural livery — unified cool slate-blue + one cohesive light cool-steel carapace/collar zone per hull edged by a razor-thin `2.5–3.5px` ochre-gold seam pinstripe (`ScyAegis`).
   - `solid_weathered`: clean single-tone weathered coat (`Gunmetal` / `Imperial` style).
3. **Panel lines, crisp borders & shadow floor (`13_panel_lines_mask.png`)** — cool metallic ambient bounce in deep shadows (matching `Gunmetal`/`Aquamarine` shadow floors), panel-seam Multiply (`panel_opacity`, default `0.56`; `0.74` for machined borders), blurred crevice grime AO, and optional `line_border_boost` (`0.0` off / `0.65` crisp `1px` hull & spine silhouette edge borders with zero sticker halo around paint transitions).
4. **Bevel highlights (`12_highlight_mask.png`)** — `bevel_preserve_v2` (`highlight_opacity`, default `0.35`; `0.42` for sharper machined ridges): hue-preserving proportional bevel lift + cool metallic rim specular on dark/mid colors (no pink washout), Pegtop Soft Light + `Blend If` taper on light paint (zero flat-white clipping), and subtle exposed-ridge scuffing.
5. **Hull stencils** — all 137 baked hull warning marks/X-stencils preserved and optionally unified via `stencil_rgb`.
6. **Lights (`09_lights.png`)** — premultiplied emissive sRGB `Screen` (eliminating `ora_communion`'s dark backing) with bright opaque lamp cores preserved as `Normal`, plus optional `lights_rgb` hue retinting (e.g. spring-jade on `VernalBloom`, golden-hour on `SolsticeAzure`, hearth-amber on `EquinoxEmber`, glacial frost-blue on `BorealFrost`, cyan-teal on `DiableVanguard`, sky-ice on `ScyAegis`).
7. **25 Weapons (`weapons/`)** — multi-paintjob invariance mask with glowing red/amber core protection (`core_protect`), optional `border_boost` (`0.24` deepened panel grooves + `1px` outer turret border), and soft metallic housings (`dusty_rose_silver`, `smoked_plum_slate`, `vernal_pewter`, `solstice_steel`, `ember_bronze`, `boreal_silver`, `diable_oxide_iron`, `scy_gunmetal`, `titanium_slate`, `carbon_obsidian`, `dark_grey_steel`, `obsidian_steel`, `pure_grey_steel`) so Starsector's additive weapon glows and baked red optics pop cleanly without color clash.

## Quick Usage (from `mods/ORA/`)

**Requirements:** Python 3.10+ with `numpy`, `Pillow`, and `scipy`.

### 1. Rebuild & preview built-in paintjobs (`out/paintjobs/`, gitignored)
```bash
python3 src/paintjobs/build_ora_paintjobs.py --packages DiableVanguard ScyAegis --full-catalog
```
Built-in packages: `RedFractal`, `CrimsonObsidian`, `VernalBloom`, `SolsticeAzure`, `EquinoxEmber`, `BorealFrost`, `DiableVanguard`, `ScyAegis`.

### 2. Install built-in paintjobs into `mods/ORA/` (idempotent — zero duplicate CSV rows)
```bash
python3 src/paintjobs/build_ora_paintjobs.py --packages DiableVanguard ScyAegis --install --compare
```

### 3. Create a brand-new colorway in one command (preview first, then add `--install`)
```bash
python3 src/paintjobs/build_ora_paintjobs.py \
  --custom-id CobaltShard \
  --custom-name "Cobalt Shard" \
  --description "Cobalt steel splinter livery." \
  --base-template blue \
  --pattern scy_aerospace \
  --colors 84,106,122 152,160,166 204,150,56 \
  --weapon-profile scy_gunmetal \
  --stencil-rgb 176,82,62 \
  --lights-rgb 145,200,255 \
  --panel-opacity 0.74 \
  --line-border-boost 0.65 \
  --highlight-opacity 0.42 \
  --weapon-border-boost 0.24 \
  --full-catalog \
  --seed 204
```

### 4. Batch-build from a JSON preset file
Copy [presets.example.json](presets.example.json), edit your palette/pattern/engine colors, and run:
```bash
python3 src/paintjobs/build_ora_paintjobs.py --preset-file src/paintjobs/presets.example.json
```

## Installed Outputs (`--install`)
- `graphics/ORA/paintjobs/<Id>/ships/` — 17 sprites aligned to `GreenFractal/ships/` (`IoU ≈ 0.9988`)
- `graphics/ORA/paintjobs/<Id>/weapons/` — 25 matching weapon sprites
- `data/config/paintjobs/ORA_<Id>_<Ship>.paintjob` — 17 strict JSON engine/shield/vent configs (fallback derived from `palette.accent` when `paintjob_json` is omitted)
- `data/config/paintjobs/magic_paintjobs.csv` & `magic_weapon_paintjobs.csv` — idempotently appended rows with concise (`< 5` words) theme descriptions (existing non-empty descriptions are always preserved; `Imperial` and `CrimsonObsidian` use progression unlocks via `unlockedAutomatically=FALSE`)
