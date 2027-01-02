# Outer Rim Alliance (ORA) — v1.1

A Starsector `0.98.5a-RC10` faction mod adding the **Outer Rim Alliance**, a high-tech broadside faction with custom ships, weapons, fighters, ship systems, a multi-branch investigation questline, Colony Crisis event, MagicBounties, and unlockable paintjob families.

## Links
- **Forum Thread:** [Fractal Softworks Forums](https://fractalsoftworks.com/forum/index.php?topic=33573.30)
- **Download (Release v1.1):** [ORA-1.1.zip](https://github.com/starsector-mods/ORA/releases/tag/v1.1)
- **Paintjob Templates:** `ORA-1.1-templates.zip` (attached to the [v1.1 release](https://github.com/starsector-mods/ORA/releases/tag/v1.1))
- **Changelog:** [CHANGELOGS.txt](CHANGELOGS.txt)

## Requirements
- **Starsector** `0.98.5a-RC10`
- **LazyLib**
- **MagicLib**

Optional integrations supported cleanly: **GraphicsLib**, **Nexerelin** (Corvus and random sector modes), **IndEvo** (special admin skills).

## Highlights (v1.1)
- **Campaign & Storyline:**
  - 3 persistent named VIP contacts in Corvus mode: **Director Elaine Kestrel** (Poincaré / Devaney Trade Hub), **Steward Soren Vale** (Marble / Spore-Ship), and **Sera Marlow** (Satiate / Famine Orbital)
  - **"The Harmonic Echo"** multi-branch questline (Corvus mode): clinic bar rumors → Lum'en Factory audit → **`Quiet Interval`** courier intercept/negotiation (outcome scales from your Stage 1 approach) → Three Bodies archive vault & Monitor ambush → 4 endings → direct handoff to High Knight **Cassian Vance**'s priority bounty (*Vigil of Diana Maal*) with post-Vance debrief reactions
  - **Nexerelin Random Sector support:** Corvus-only story contacts, questline, Clinic bar event, and story bounties are cleanly disabled in random sectors; the Colony Crisis, Archivist bar event (mode-aware text), and dynamic fallback unlocks for core bounty/story paintjob families remain active (Scy Aegis and Diable Vanguard require their respective mods)
  - **ORA Colony Crisis:** non-bombardment Peacekeeping Enforcement Expeditions triggered by encroaching on ORA-held systems, exporting Harvested Organs, or running large nearby Free Ports; resolvable via an ORA Commission, the Reconstruction Accord (Corvus mode), or defeating the expedition
  - 2 custom planetary conditions (*Spore-Ship Terraforming*, *Reconstruction Evacuation*), 2 portside bar events, Extended Mode-compatible salvage caches, and rewritten ship/weapon/fighter/hullmod/system lore
- **Combat, Ships & Systems:**
  - 13 pilotable broadside ships + 4 fighter wings and 55 overhauled combat variants (+ 1 Frontier miner variant)
  - **Xeno-warfare Design:** unified broadside hullmod combining mirrored-loadout balance, `+1/+2/+3` beam OP / `-2` PD OP, `+50%` shield turn rate, and dynamic `+60°` broadside omni-shield expansion on dedicated broadsider hulls
  - Reworked **Solid State Capacitors** (`4`: Revelation, Harmony, Mirth, Bliss — 2-charge energy weapon overclock: `+100%` RoF, `-50%` energy flux cost, `+50%` projectile speed), **Coordinated Engagement** (`3`: Discernment, Felicity, Communion — tiered aura with faint tactical hull link tethers and live carrier link counter), **Attitude Thrusters** (`2`: Enlightenment, Beatitude), **Arc Emitter** (`2`: Elevation, Sanctuary — 3-charge chaining kinetic/EMP barrage with **Missile Cook-Off** on exposed enemy armor/hull; flat `600` flux/use), **Bulwark Shield** (`1`: Grace — expanding `360°` shield with `-35%` shield damage taken and weapons enabled at `0.015×` base flux capacity/s hard-flux drain), and **Newtonian Sling** (`1`: Ascension)
  - Infinite-ammo ship-mounted ORA weapons (fighter weapons unchanged) and custom broadside combat AI coaching
- **Bounties & Paintjobs:**
  - 3 tiered MagicBounties (*The Shuffle Station Scavengers*, *The Omale Penal Breakout*, *Ghosts of the Third Assembly*)
  - 9 progression-unlocked paintjob families across 17 hulls and rebuilt weapon turret sprites

## Installation
1. Download `ORA-1.1.zip` from the [v1.1 release page](https://github.com/starsector-mods/ORA/releases/tag/v1.1).
2. Extract the `ORA` folder into your Starsector `mods/` directory (replacing any older `ORA` folder).
3. Enable **LazyLib**, **MagicLib**, and **Outer Rim Alliance** in the Starsector launcher.

## Credits
Original mod authors: **Neodymium**, **Tartiflette**, `0.96/0.97` update **MnHebi**.
