#!/usr/bin/env python3
"""ORA Quick Paintjob Pipeline (mods/ORA/src/paintjobs/build_ora_paintjobs.py).

IMPORTANT: Only use this pipeline with artist-provided paintjob template resources
(e.g., Tartiflette's ORA Fan Project Resources in graphics/ORA/paintjobs/templates/).

Builds complete, game-ready MagicPaintjobs packages from ORA's 6 template layers:
  - 17 pixel-aligned ship sprites (IoU ~0.9988 vs GreenFractal/ships/)
  - 25 recolored weapon sprites (invariance mask + glowing red/amber core protection)
  - 17 .paintjob JSON configs (engines / shield / vent / overload colors)
  - Idempotent magic_paintjobs.csv & magic_weapon_paintjobs.csv registration (--install)

Quick custom paintjob examples (from mods/ORA/):
  python3 src/paintjobs/build_ora_paintjobs.py --packages RedFractal CrimsonObsidian --install
  python3 src/paintjobs/build_ora_paintjobs.py --preset-file src/paintjobs/presets.example.json
  python3 src/paintjobs/build_ora_paintjobs.py --custom-id CobaltShard --custom-name "Cobalt Shard" \\
      --base-template blue --pattern ora_fractal_asym \\
      --colors 38,68,112 126,132,140 28,32,42 --weapon-profile grey_steel --stencil-rgb 210,192,118
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import shutil
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont
from scipy import ndimage
from scipy.spatial import Delaunay

MOD_ROOT = Path(__file__).resolve().parents[2]
PJ_GRAPHICS = MOD_ROOT / "graphics" / "ORA" / "paintjobs"
TEMPLATES_DIR = PJ_GRAPHICS / "templates"
PJ_CONFIG_DIR = MOD_ROOT / "data" / "config" / "paintjobs"
DEFAULT_OUT = MOD_ROOT / "out" / "paintjobs"

SS = 2  # 2x supersampling for crisp anti-aliased hard-edged geometry

REQUIRED_TEMPLATE_MASKS = (
    "09_lights.png",
    "10_hull_mask.png",
    "11_unpainted_mask.png",
    "12_highlight_mask.png",
    "13_panel_lines_mask.png",
)

HULL_NAMES_BY_POS: list[tuple[int, int, str]] = [
    (198, 417, "ora_enlightenment"),
    (466, 404, "ora_discernment"),
    (721, 175, "ora_harmony"),
    (721, 522, "ora_beatitude"),
    (875, 180, "ora_communion"),
    (875, 539, "ora_felicity"),
    (1040, 177, "ora_grace"),
    (1040, 553, "ora_revelation"),
    (1207, 179, "ora_sanctuary"),
    (1207, 562, "ora_elevation"),
    (1423, 200, "ora_ascension"),
    (1423, 353, "ora_mirth"),
    (1423, 531, "ora_bliss"),
    (1590, 262, "ora_wisdom"),
    (1590, 325, "ora_fervor"),
    (1590, 398, "ora_awareness"),
    (1590, 472, "ora_allure"),
]

BASE_TEMPLATE_FILES: dict[str, str] = {
    "purple": "01_base_purple.png",
    "blue": "02_base_blue.png",
    "cyan": "03_base_cyan.png",
    "green": "04_base_green.png",
    "yellow": "05_base_yellow.png",
    "red": "06_base_red.png",
    "black": "07_base_black.png",
    "white": "08_base_white.png",
}

# Named weapon finish profiles (soft ORA pastel-metallic finishes so additive weapon glows & baked optics pop)
WEAPON_PROFILES: dict[str, dict[str, tuple[int, int, int] | float | str | None]] = {
    "dusty_rose_silver": {
        "main": (144, 136, 138),      # Soft warm dove-pewter with whisper of rose-ash (RedFractal)
        "accent": None,
        "crown": None,
        "base": (88, 84, 88),         # Forged muted pewter for sempiternalHB/TB under-rings
        "rim_strength": 30.0,
    },
    "smoked_plum_slate": {
        "main": (84, 78, 92),         # Smoked dusty plum-slate (Gunmetal readability + violet glow harmony)
        "accent": None,
        "crown": None,
        "base": (58, 56, 66),
        "rim_strength": 38.0,
    },
    "vernal_pewter": {
        "main": (94, 108, 98),        # Deeper muted vernal sage-pewter housing (rich calm backdrop for red optics & glows)
        "accent": (148, 114, 122),    # Soft dusty sakura-pewter outer cheeks (ties turrets into hull blossom accent)
        "crown": None,
        "base": (64, 74, 68),         # Forged deep moss-iron for sempiternalHB/TB under-rings
        "rim_strength": 36.0,
        "border_boost": 0.26,
    },
    "solstice_steel": {
        "main": (88, 106, 120),       # Deeper Aegean navy-steel core (harmonizes with hull & makes red/amber optics pop)
        "accent": (166, 142, 106),    # Muted weathered maritime brass/sandstone outer cheek plates
        "crown": None,
        "base": (56, 68, 80),         # Forged deep-sea navy under-rings
        "rim_strength": 36.0,
        "border_boost": 0.24,
    },
    "ember_bronze": {
        "main": (104, 94, 82),        # Weathered autumn birch-bronze metallic (EquinoxEmber; grounded contrast for red optics)
        "accent": (126, 74, 58),      # Muted burnt-maple russet outer cheek plates
        "crown": None,
        "base": (66, 60, 54),         # Forged autumn bronze under-rings
        "rim_strength": 34.0,
        "border_boost": 0.24,
    },
    "boreal_silver": {
        "main": (108, 120, 138),      # Cool polar frost-steel metallic (BorealFrost; pairs cleanly with snow & midnight blue)
        "accent": (56, 74, 104),      # Deep polar blue outer cheek plates
        "crown": None,
        "base": (56, 68, 86),         # Forged polar slate under-rings
        "rim_strength": 34.0,
        "border_boost": 0.24,
    },
    "diable_oxide_iron": {
        "main": (136, 58, 52),        # Authentic Diable oxide terracotta-red primary turret shroud (da_glaux/da_burchel DNA)
        "accent": (46, 37, 34),       # Deep forged charcoal-bronze recessed rear/collar framing
        "accent_mode": "recessed_rear",
        "crown": None,
        "stripe": (214, 188, 190),    # Narrow crisp rose-chalk transverse squadron stripe (~8-14% area, zero giant blob)
        "unpainted_gunmetal": 0.52,   # Oiled dark charcoal-iron toning on bare-metal barrels & cradles
        "unpainted_style": "warm",
        "base": (44, 37, 35),
        "rim_strength": 28.0,
        "border_boost": 0.22,
    },
    "scy_gunmetal": {
        "main": (68, 86, 100),        # Authentic deep SCY steel slate-blue housing (SCY_kacc/hemor/orion DNA)
        "accent": (140, 146, 152),    # Matte SCY battleship-grey outer cheek plates (no icy whiteout)
        "crown": (46, 51, 57),        # Dark forged charcoal mechanical breech/recoil spine
        "stripe": (176, 122, 62),     # Signature SCY burnt ochre-amber 2px transverse breech identification band
        "unpainted_gunmetal": 0.30,   # Cool oiled graphite-slate on bare-metal barrels
        "unpainted_style": "cool",
        "base": (44, 49, 55),
        "rim_strength": 28.0,
        "border_boost": 0.38,
    },
    "titanium_slate": {
        "main": (120, 123, 130),      # Restrained machined titanium-slate
        "accent": None,
        "crown": None,
        "base": (78, 81, 88),
        "rim_strength": 34.0,
    },
    "carbon_obsidian": {
        "main": (62, 66, 76),         # Sleek dark carbon-obsidian
        "accent": None,
        "crown": None,
        "base": (46, 50, 58),
        "rim_strength": 42.0,
    },
    "grey_steel": {
        "main": (132, 134, 138),      # Neutral machined grey steel with subtle dark slate cheeks
        "accent": (92, 94, 100),
        "crown": None,
        "base": (76, 78, 82),
        "rim_strength": 36.0,
    },
    "dark_grey_steel": {
        "main": (92, 95, 102),        # Forged darker grey steel
        "accent": None,
        "crown": None,
        "base": (66, 68, 74),
        "rim_strength": 38.0,
    },
    "obsidian_steel": {
        "main": (64, 68, 78),         # Sleek dark cool obsidian-gunmetal
        "accent": None,
        "crown": None,
        "base": (48, 52, 60),
        "rim_strength": 42.0,
    },
    "pure_grey_steel": {
        "main": (128, 130, 134),      # Monotone machined grey steel (universal neutral)
        "accent": None,
        "crown": None,
        "base": (76, 78, 82),
        "rim_strength": 36.0,
    },
}

# Built-in finalized ORA packages (calibrated to official Gunmetal/Aquamarine/GreenFractal muted pastel-metallic saturation)
PACKAGES: dict[str, dict] = {
    "RedFractal": {
        "display_name": "Red Fractal",
        "description": "Crimson splinter camouflage.",
        "base_template": "red",
        "pattern": "greenfractal_recolor",
        "seed_offset": 6,
        "palette": {
            "base": (124, 36, 44),     # Prominent military crimson replacing GreenFractal's forest green 1:1
            "dark": (113, 111, 115),   # Exact GreenFractal mid neutral grey (used on 4 fighters)
            "accent": (204, 205, 209), # Exact GreenFractal crisp light grey/white (used on 4 fighters)
        },
        "stencil_rgb": (200, 180, 126),  # Warm muted champagne-brass hull stencils
        "weapon_profile": "dusty_rose_silver",
        "paintjob_json": {
            "engines": {
                "color": [240, 150, 160, 255],
                "campaignColor": [240, 150, 160, 255],
                "glowAlternateColor": [195, 110, 135, 255],
                "contrailColor": [240, 150, 160, 45],
                "contrailCampaignColor": [240, 150, 160, 75],
            },
            "shield": {
                "innerColor": [225, 140, 155, 75],
                "ringColor": [255, 228, 232, 255],
            },
            "misc": {
                "ventCoreColor": [255, 242, 245, 255],
                "ventFringeColor": [190, 105, 125, 255],
                "overloadColor": [245, 155, 170, 255],
                "explosionFlashColor": [235, 145, 158, 255],
            },
        },
    },
    "CrimsonObsidian": {
        "display_name": "Crimson Obsidian",
        "description": "Dark slate crimson dazzle.",
        "unlocked_automatically": False,
        "unlock_conditions": "Complete Third Assembly bounty.",
        "base_template": "red",
        "pattern": "obsidian_dazzle",
        "seed_offset": 73,
        "palette": {
            "base": (44, 48, 60),      # ~58% sleek cool smoked slate-obsidian
            "dark": (132, 34, 46),     # ~32% prominent rich imperial crimson plates & worn ace slash
            "accent": (162, 156, 168), # ~10% crisp brushed silver-lilac prow contour & tracer
        },
        "stencil_rgb": (192, 186, 198),  # Crisp silver-lavender stencils over smoked obsidian
        "weapon_profile": "smoked_plum_slate",
        "paintjob_json": {
            "engines": {
                "color": [210, 145, 215, 255],
                "campaignColor": [210, 145, 215, 255],
                "glowAlternateColor": [160, 105, 185, 255],
                "contrailColor": [210, 145, 215, 45],
                "contrailCampaignColor": [210, 145, 215, 75],
            },
            "shield": {
                "innerColor": [195, 135, 205, 75],
                "ringColor": [242, 224, 255, 255],
            },
            "misc": {
                "ventCoreColor": [248, 238, 255, 255],
                "ventFringeColor": [155, 100, 180, 255],
                "overloadColor": [218, 155, 225, 255],
                "explosionFlashColor": [205, 140, 210, 255],
            },
        },
    },
    "VernalBloom": {
        "display_name": "Vernal Bloom",
        "description": "Sage and sakura camo.",
        "base_template": "green",
        "pattern": "vernal_bloom",
        "seed_offset": 301,
        "palette": {
            "base": (56, 84, 68),      # Deeper botanical spring sage (0.68x -> pine shadow (38,57,46))
            "dark": (172, 106, 124),   # Clearer velvety sakura blossom rose (ΔL=+44.4 over sage)
            "accent": (212, 206, 190), # Crisp sunlit petal cream boundary piping (zero grey-taupe mush)
        },
        "stencil_rgb": (214, 192, 128),  # Richer pollen-gold hull stencils
        "lights_rgb": (158, 244, 206),   # Crisper dewy spring-jade deck & running lights
        "panel_opacity": 0.72,
        "line_border_boost": 0.58,
        "highlight_opacity": 0.28,
        "plate_val_amp": 0.10,
        "plate_warm_amp": 0.045,
        "weapon_profile": "vernal_pewter",
        "paintjob_json": {
            "engines": {
                "color": [245, 175, 195, 255],
                "campaignColor": [245, 175, 195, 255],
                "glowAlternateColor": [150, 235, 185, 255],
                "contrailColor": [245, 175, 195, 45],
                "contrailCampaignColor": [245, 175, 195, 75],
            },
            "shield": {
                "innerColor": [235, 168, 192, 75],
                "ringColor": [255, 235, 242, 255],
            },
            "misc": {
                "ventCoreColor": [255, 248, 250, 255],
                "ventFringeColor": [195, 130, 155, 255],
                "overloadColor": [245, 178, 202, 255],
                "explosionFlashColor": [235, 165, 188, 255],
            },
        },
    },
    "SolsticeAzure": {
        "display_name": "Solstice Azure",
        "description": "Maritime azure armor coat.",
        "base_template": "blue",
        "pattern": "solstice_maritime",
        "seed_offset": 621,
        "palette": {
            "base": (56, 88, 108),     # Rich sunlit Aegean cerulean (S=48%; stays vivid yet inside <4% S>60% budget)
            "dark": (176, 142, 98),    # Weathered Mediterranean sandstone-gold (no butter-yellow inner blowout)
            "accent": (208, 200, 184), # Crisp sunlit sailcloth ivory waterline separator
        },
        "stencil_rgb": (218, 210, 190),  # Crisp sailcloth-parchment stencils (legible on both azure & sandstone)
        "lights_rgb": (250, 214, 130),   # Warm golden-hour solstice deck & running lights
        "panel_opacity": 0.74,
        "line_border_boost": 0.58,
        "highlight_opacity": 0.32,
        "plate_val_amp": 0.085,
        "plate_warm_amp": 0.030,
        "detail_style": "solstice",
        "weapon_profile": "solstice_steel",
        "paintjob_json": {
            "engines": {
                "color": [252, 212, 120, 255],
                "campaignColor": [252, 212, 120, 255],
                "glowAlternateColor": [125, 208, 245, 255],
                "contrailColor": [252, 212, 120, 45],
                "contrailCampaignColor": [252, 212, 120, 75],
            },
            "shield": {
                "innerColor": [245, 205, 115, 75],
                "ringColor": [255, 244, 212, 255],
            },
            "misc": {
                "ventCoreColor": [255, 250, 230, 255],
                "ventFringeColor": [228, 182, 95, 255],
                "overloadColor": [252, 214, 126, 255],
                "explosionFlashColor": [245, 198, 110, 255],
            },
        },
    },
    "EquinoxEmber": {
        "display_name": "Equinox Ember",
        "description": "Autumn russet woodland camo.",
        "base_template": "yellow",
        "pattern": "equinox_aggressor",
        "seed_offset": 922,
        "palette": {
            "base": (124, 108, 90),    # Grounded weathered autumn birch-parchment (~58%; no chalky inner-deck washout)
            "dark": (122, 62, 50),     # Richer burnt-maple russet terracotta (S=59%, ~27%; zero S>60% blowout)
            "accent": (52, 60, 44),    # Deeper harvest olive-moss anchor (~15%; stronger value depth)
        },
        "stencil_rgb": (204, 178, 118),  # Warm muted harvest-gold stencils
        "lights_rgb": (244, 192, 114),   # Soft autumn lantern amber deck & running lights
        "panel_opacity": 0.74,
        "line_border_boost": 0.56,
        "highlight_opacity": 0.28,
        "plate_val_amp": 0.085,
        "plate_warm_amp": 0.032,
        "detail_style": "equinox",
        "weapon_profile": "ember_bronze",
        "paintjob_json": {
            "engines": {
                "color": [242, 176, 112, 255],
                "campaignColor": [242, 176, 112, 255],
                "glowAlternateColor": [208, 122, 88, 255],
                "contrailColor": [242, 176, 112, 45],
                "contrailCampaignColor": [242, 176, 112, 75],
            },
            "shield": {
                "innerColor": [232, 168, 106, 75],
                "ringColor": [255, 236, 208, 255],
            },
            "misc": {
                "ventCoreColor": [255, 246, 228, 255],
                "ventFringeColor": [198, 132, 78, 255],
                "overloadColor": [242, 172, 108, 255],
                "explosionFlashColor": [228, 148, 92, 255],
            },
        },
    },
    "BorealFrost": {
        "display_name": "Boreal Frost",
        "description": "Glacial digital winter camo.",
        "base_template": "white",
        "pattern": "boreal_digital",
        "seed_offset": 1221,
        "palette": {
            "base": (174, 182, 192),   # Crisp matte arctic snow-frost (~38%; zero whiteout glare)
            "dark": (38, 54, 86),      # Deep polar midnight-blue (same H=220° royal blue at S=55.8%, zero S>60% blowout; ~44%)
            "accent": (92, 110, 136),  # Cool frost-steel digital transition blocks (~18%)
        },
        "stencil_rgb": (176, 216, 238),  # Crisp ice-crystal pale cyan stencils
        "lights_rgb": (176, 232, 255),   # Crisp polar ice-white deck & running lights
        "panel_opacity": 0.76,
        "line_border_boost": 0.58,
        "highlight_opacity": 0.26,
        "plate_val_amp": 0.085,
        "plate_warm_amp": 0.020,
        "detail_style": "boreal",
        "weapon_profile": "boreal_silver",
        "paintjob_json": {
            "engines": {
                "color": [195, 236, 255, 255],
                "campaignColor": [195, 236, 255, 255],
                "glowAlternateColor": [145, 235, 220, 255],
                "contrailColor": [195, 236, 255, 45],
                "contrailCampaignColor": [195, 236, 255, 75],
            },
            "shield": {
                "innerColor": [188, 230, 252, 75],
                "ringColor": [244, 252, 255, 255],
            },
            "misc": {
                "ventCoreColor": [248, 253, 255, 255],
                "ventFringeColor": [155, 212, 242, 255],
                "overloadColor": [202, 238, 255, 255],
                "explosionFlashColor": [188, 232, 252, 255],
            },
        },
    },
    "DiableVanguard": {
        "display_name": "Diable Vanguard",
        "description": "Diable tribute oxide livery.",
        "base_template": "red",
        "pattern": "diable_stripe",
        "seed_offset": 1501,
        "palette": {
            "base": (138, 65, 60),     # Authentic Diable rust-terracotta (S=56.5% matching Pandemonium/Storm; <4% S>60%)
            "dark": (50, 42, 38),      # Warm forged charcoal-bronze structural bolsters (no pure-black crushing)
            "accent": (218, 190, 193), # Authentic DA rose-chalk white (R-G=+28; outer bevels drop to dove-mauve)
        },
        "stencil_rgb": (212, 188, 184),  # Warm chalk hull stencils
        "lights_rgb": (82, 192, 236),    # Electric sapphire-cyan trench LEDs (B>G matching pandemonium/ashfall/haze)
        "panel_opacity": 0.72,
        "line_border_boost": 0.55,
        "highlight_opacity": 0.34,
        "plate_val_amp": 0.13,
        "plate_warm_amp": 0.028,
        "spine_gunmetal": 0.48,          # Dark oiled charcoal-bronze mechanical spine + preserved ivory command bridge!
        "detail_style": "diable",
        "weapon_profile": "diable_oxide_iron",
        "paintjob_json": {
            "engines": {
                "color": [107, 195, 210, 255],
                "campaignColor": [107, 195, 210, 255],
                "glowAlternateColor": [55, 138, 158, 255],
                "contrailColor": [55, 148, 168, 55],
                "contrailCampaignColor": [55, 148, 168, 82],
            },
            "shield": {
                "innerColor": [92, 182, 202, 75],
                "ringColor": [208, 245, 252, 255],
            },
            "misc": {
                "ventCoreColor": [235, 252, 255, 255],
                "ventFringeColor": [82, 178, 198, 255],
                "overloadColor": [118, 214, 230, 255],
                "explosionFlashColor": [107, 195, 210, 255],
            },
        },
    },
    "ScyAegis": {
        "display_name": "Scy Aegis",
        "description": "Scy tribute slate livery.",
        "base_template": "blue",
        "pattern": "scy_aerospace",
        "seed_offset": 1802,
        "palette": {
            "base": (62, 80, 94),       # Deep steel SCY slate-blue (~48-54%; no baby-blue inner blowout)
            "dark": (134, 140, 146),    # Matte cool battleship-titanium grey (~22-26%; zero paper whiteout)
            "accent": (174, 118, 52),   # Authentic warm burnt SCY ochre-amber H=32° (~2.5-4.5%; never lemon yellow)
            "charcoal": (40, 45, 51),   # Forged dark charcoal mechanical/intake bays & bolsters (~16-20%)
            "warning": (138, 54, 44),   # Matte industrial SCY terracotta-rust warning bars/brackets (~0.8-1.6%)
        },
        "stencil_rgb": (158, 62, 48),    # Crisp industrial terracotta-rust hull stencils
        "lights_rgb": (158, 204, 232),   # Restrained crisp SCY sky-ice blue optics & deck lights
        "panel_opacity": 0.82,
        "line_border_boost": 0.84,
        "highlight_opacity": 0.30,
        "plate_val_amp": 0.105,
        "plate_warm_amp": 0.024,
        "spine_gunmetal": 0.24,          # Cool oiled graphite-slate mechanical spine + crisp white command bridge!
        "detail_style": "scy",
        "weapon_profile": "scy_gunmetal",
        "paintjob_json": {
            "engines": {
                "color": [238, 142, 74, 255],
                "campaignColor": [238, 142, 74, 255],
                "glowAlternateColor": [185, 104, 66, 255],
                "contrailColor": [165, 112, 82, 55],
                "contrailCampaignColor": [165, 112, 82, 82],
            },
            "shield": {
                "innerColor": [95, 162, 245, 75],
                "ringColor": [208, 234, 255, 255],
            },
            "misc": {
                "ventCoreColor": [255, 244, 228, 255],
                "ventFringeColor": [195, 128, 80, 255],
                "overloadColor": [120, 185, 255, 255],
                "explosionFlashColor": [238, 142, 74, 255],
            },
        },
    },
}


def verify_artist_templates(base_template: str) -> None:
    """Guardrail: ensure artist-supplied ORA template resources exist before running."""
    req = (*REQUIRED_TEMPLATE_MASKS, BASE_TEMPLATE_FILES["red"], BASE_TEMPLATE_FILES[base_template])
    missing = [f for f in dict.fromkeys(req) if not (TEMPLATES_DIR / f).exists()]
    if missing:
        raise FileNotFoundError(
            f"Missing artist-provided template resources in {TEMPLATES_DIR}: {', '.join(missing)}. "
            "This pipeline is strictly for use with artist-supplied paintjob templates."
        )


def smoothstep(edge0: float, edge1: float, x: np.ndarray) -> np.ndarray:
    t = np.clip((x - edge0) / max(edge1 - edge0, 1e-6), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def identify_hulls(hull_mask: np.ndarray) -> list[dict]:
    labeled, _ = ndimage.label(hull_mask > 127)
    hulls = []
    for idx, sl in enumerate(ndimage.find_objects(labeled), 1):
        if sl is None:
            continue
        y0, y1, x0, x1 = sl[0].start, sl[0].stop, sl[1].start, sl[1].stop
        area = int((labeled[sl] == idx).sum())
        if area <= 50:
            continue
        cx, cy = 0.5 * (x0 + x1), 0.5 * (y0 + y1)
        name = min(HULL_NAMES_BY_POS, key=lambda it: (it[0] - cx) ** 2 + (it[1] - cy) ** 2)[2]
        hulls.append({"name": name, "bbox": (x0, y0, x1, y1), "w": x1 - x0, "h": y1 - y0, "area": area})
    hulls.sort(key=lambda h: (h["bbox"][0] // 100, h["bbox"][1]))
    return hulls


# Verified normalized (x0, y0, x1, y1) command-bridge bounding boxes per ORA hull
# (measured directly from ORA base templates so dark oiled-gunmetal spines preserve bright white bridges)
ORA_BRIDGE_BOXES: dict[str, tuple[float, float, float, float]] = {
    "ora_enlightenment": (0.57, 0.305, 0.80, 0.395),
    "ora_discernment":   (0.36, 0.395, 0.64, 0.485),
    "ora_elevation":     (0.36, 0.385, 0.64, 0.475),
    "ora_revelation":    (0.55, 0.185, 0.82, 0.295),
    "ora_beatitude":     (0.28, 0.305, 0.72, 0.415),
    "ora_felicity":      (0.31, 0.370, 0.69, 0.480),
    "ora_grace":         (0.37, 0.395, 0.63, 0.565),
    "ora_harmony":       (0.28, 0.405, 0.72, 0.505),
    "ora_communion":     (0.08, 0.320, 0.33, 0.650),
    "ora_sanctuary":     (0.30, 0.415, 0.70, 0.545),
    "ora_ascension":     (0.60, 0.280, 0.76, 0.520),
    "ora_bliss":         (0.33, 0.435, 0.67, 0.600),
    "ora_mirth":         (0.61, 0.220, 0.78, 0.560),
    "ora_wisdom":        (0.38, 0.280, 0.62, 0.520),
    "ora_fervor":        (0.38, 0.280, 0.62, 0.520),
    "ora_awareness":     (0.38, 0.280, 0.62, 0.520),
    "ora_allure":        (0.38, 0.280, 0.62, 0.520),
}


def labels_to_one_hot_ss(label_img: Image.Image, target_w: int, target_h: int, n_classes: int = 3) -> np.ndarray:
    arr = np.array(label_img, dtype=np.uint8)
    weights = np.zeros((n_classes, target_h, target_w), dtype=np.float32)
    for k in range(n_classes):
        weights[k] = (arr == k).astype(np.float32).reshape(target_h, SS, target_w, SS).mean(axis=(1, 3))
    return weights


def over_dark_bg(rgba: np.ndarray, bg_rgb: tuple[int, int, int] = (20, 24, 32)) -> np.ndarray:
    a = rgba[..., 3:4].astype(np.float32) / 255.0
    bg = np.array(bg_rgb, dtype=np.float32).reshape(1, 1, 3)
    rgb = rgba[..., :3].astype(np.float32) * a + bg * (1.0 - a)
    out = np.empty((rgba.shape[0], rgba.shape[1], 4), dtype=np.uint8)
    out[..., :3] = np.clip(np.rint(rgb), 0, 255).astype(np.uint8)
    out[..., 3] = 255
    return out


def _value_noise_2d(h: int, w: int, cell: int, rng: np.random.Generator) -> np.ndarray:
    gh, gw = max(2, h // cell + 2), max(2, w // cell + 2)
    grid = rng.uniform(-1.0, 1.0, size=(gh, gw)).astype(np.float32)
    im = Image.fromarray(((grid + 1.0) * 127.5).astype(np.uint8), mode="L")
    return np.array(im.resize((w, h), Image.BICUBIC), dtype=np.float32) / 127.5 - 1.0


def _make_wedge(cx: float, cy: float, length: float, thick: float, angle_rad: float, skew: float = 0.0) -> list[tuple[float, float]]:
    ca, sa = math.cos(angle_rad), math.sin(angle_rad)
    px, py = -sa, ca
    return [
        (cx + ca * length * 0.62, cy + sa * length * 0.62),
        (cx - ca * length * 0.38 + px * thick * (0.5 + skew), cy - sa * length * 0.38 + py * thick * (0.5 + skew)),
        (cx - ca * length * 0.38 - px * thick * (0.5 - skew), cy - sa * length * 0.38 - py * thick * (0.5 - skew)),
    ]


def _make_slash_band(cx: float, cy: float, length: float, w_start: float, w_end: float, angle_rad: float) -> list[tuple[float, float]]:
    ca, sa = math.cos(angle_rad), math.sin(angle_rad)
    px, py = -sa, ca
    x0, y0 = cx - ca * length * 0.5, cy - sa * length * 0.5
    x1, y1 = cx + ca * length * 0.5, cy + sa * length * 0.5
    return [
        (x0 + px * w_start * 0.5, y0 + py * w_start * 0.5),
        (x1 + px * w_end * 0.5, y1 + py * w_end * 0.5),
        (x1 - px * w_end * 0.5, y1 - py * w_end * 0.5),
        (x0 - px * w_start * 0.5, y0 - py * w_start * 0.5),
    ]


def _make_kinked_band(
    pts: list[tuple[float, float]],
    thick: float,
) -> list[tuple[float, float]]:
    """Build a hard-edged bent/kinked ribbon polygon along a 3-point polyline."""
    left, right = [], []
    half = thick * 0.5
    for i, (x, y) in enumerate(pts):
        if i == 0:
            dx, dy = pts[1][0] - x, pts[1][1] - y
        elif i == len(pts) - 1:
            dx, dy = x - pts[i - 1][0], y - pts[i - 1][1]
        else:
            dx1, dy1 = x - pts[i - 1][0], y - pts[i - 1][1]
            dx2, dy2 = pts[i + 1][0] - x, pts[i + 1][1] - y
            l1, l2 = max(math.hypot(dx1, dy1), 1e-6), max(math.hypot(dx2, dy2), 1e-6)
            dx, dy = dx1 / l1 + dx2 / l2, dy1 / l1 + dy2 / l2
        ln = max(math.hypot(dx, dy), 1e-6)
        px, py = -dy / ln, dx / ln
        left.append((x + px * half, y + py * half))
        right.append((x - px * half, y - py * half))
    return left + list(reversed(right))


def _make_poly_shard(
    cx: float, cy: float, rx: float, ry: float, angle_rad: float, rng: np.random.Generator, sides: int = 4
) -> list[tuple[float, float]]:
    """Irregular angular polygonal armor facet (4- or 5-sided naval splinter plate)."""
    ca, sa = math.cos(angle_rad), math.sin(angle_rad)
    base_angles = np.linspace(0.0, 2.0 * math.pi, sides, endpoint=False)
    pts = []
    for a in base_angles:
        ja = float(a + rng.uniform(-0.32, 0.32))
        jr = float(rng.uniform(0.72, 1.18))
        lx, ly = math.cos(ja) * rx * jr, math.sin(ja) * ry * jr
        pts.append((cx + lx * ca - ly * sa, cy + lx * sa + ly * ca))
    return pts


# Per-hull archetype assignment so every ship class & sibling hull has a distinct silhouette-tailored geometry
_FRACTAL_ARCHETYPE_BY_HULL: dict[str, str] = {
    "ora_enlightenment": "viggen_swept",
    "ora_discernment":   "stepped_blocks",
    "ora_beatitude":     "kinked_chevron",
    "ora_felicity":      "stepped_blocks",
    "ora_revelation":    "split_counter",
    "ora_elevation":     "radial_shatter",
    "ora_harmony":       "viggen_swept",
    "ora_sanctuary":     "steep_slabs",
    "ora_communion":     "split_counter",
    "ora_grace":         "radial_shatter",
    "ora_bliss":         "kinked_chevron",
    "ora_ascension":     "split_counter",
    "ora_mirth":         "steep_slabs",
    "ora_wisdom":        "fighter_a",
    "ora_fervor":        "fighter_b",
    "ora_awareness":     "fighter_c",
    "ora_allure":        "fighter_d",
}

_OBSIDIAN_ARCHETYPE_BY_HULL: dict[str, str] = {
    "ora_enlightenment": "shoulder_flare",
    "ora_discernment":   "flank_runway",
    "ora_beatitude":     "spear_chevron",
    "ora_felicity":      "stepped_naval",
    "ora_revelation":    "sabre_sweep",
    "ora_elevation":     "cheek_frame",
    "ora_harmony":       "spear_chevron",
    "ora_sanctuary":     "stepped_naval",
    "ora_communion":     "flank_runway",
    "ora_grace":         "cheek_frame",
    "ora_bliss":         "sabre_sweep",
    "ora_ascension":     "cheek_frame",
    "ora_mirth":         "sabre_sweep",
    "ora_wisdom":        "fighter_a",
    "ora_fervor":        "fighter_b",
    "ora_awareness":     "fighter_c",
    "ora_allure":        "fighter_d",
}


def gen_ora_fractal_asym(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Anatomy-aware architectural splinter camo (GreenFractal / Viggen lineage) with panel-snapped balance across all 17 hulls."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    diag = math.hypot(W, H)
    max_dim = max(w, h)
    flip = 1.0 if rng.random() < 0.5 else -1.0
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    def xp(frac: float) -> float:
        return W * (frac if flip > 0 else (1.0 - frac))

    def ang(deg: float, jitter: float = 4.0) -> float:
        return math.radians((deg * flip) + float(rng.uniform(-jitter, jitter)))

    # Step 1: Draw bold silhouette-tailored splinter geometry at 2x supersampling
    img = Image.new("L", (W, H), 0)  # 0 = Dusty Rose-Crimson primary (~50%)
    draw = ImageDraw.Draw(img)
    arch = _FRACTAL_ARCHETYPE_BY_HULL.get(hull["name"], "viggen_swept")

    if max_dim <= 60:
        # 4 distinct crisp fighter splinters (clean 50 / 30 / 20 balance)
        if arch == "fighter_a":
            draw.polygon([(xp(0.0), 0), (xp(0.56), 0), (xp(0.28), H * 0.68), (xp(0.0), H * 0.52)], fill=1)
            draw.polygon([(xp(0.56), H * 0.36), (xp(1.0), H * 0.18), (xp(1.0), H * 0.72), (xp(0.42), H * 0.86)], fill=2)
        elif arch == "fighter_b":
            draw.polygon([(W * 0.5, H * 0.12), (W + 4, H * 0.52), (W + 4, H * 0.84), (W * 0.5, H * 0.46), (-4, H * 0.72), (-4, H * 0.38)], fill=1)
            draw.polygon([(xp(0.0), H * 0.68), (xp(0.52), H * 0.48), (xp(0.38), H + 4), (xp(0.0), H + 4)], fill=2)
        elif arch == "fighter_c":
            draw.polygon([(xp(0.0), 0), (xp(0.46), 0), (xp(0.42), H), (xp(0.0), H)], fill=1)
            draw.polygon(_make_slash_band(W * 0.54, H * 0.42, diag * 1.05, H * 0.22, H * 0.12, ang(-34.0, 3.0)), fill=2)
        else:
            draw.polygon(_make_kinked_band([(xp(-0.05), H * 0.30), (xp(0.50), H * 0.48), (xp(1.05), H * 0.26)], H * 0.24), fill=2)
            draw.polygon([(xp(0.36), H * 0.54), (xp(1.0), H * 0.46), (xp(1.0), H), (xp(0.20), H)], fill=1)
        return labels_to_one_hot_ss(img, w, h)

    if arch == "viggen_swept":
        draw.polygon([(xp(0.0), H * 0.08), (xp(0.62), H * 0.17), (xp(0.52), H * 0.36), (xp(0.0), H * 0.28)], fill=1)
        draw.polygon([(xp(0.44), H * 0.22), (xp(1.0), H * 0.12), (xp(1.0), H * 0.30), (xp(0.56), H * 0.38)], fill=2)
        draw.polygon([(xp(0.36), H * 0.52), (xp(1.0), H * 0.48), (xp(1.0), H * 0.74), (xp(0.26), H * 0.70)], fill=1)
        draw.polygon([(xp(0.0), H * 0.46), (xp(0.68), H * 0.42), (xp(0.54), H * 0.58), (xp(0.0), H * 0.62)], fill=2)
        draw.polygon(_make_wedge(xp(0.70), H * 0.26, diag * 0.24, W * 0.24, ang(22.0, 3.0), 0.14), fill=0)
        draw.polygon(_make_wedge(xp(0.28), H * 0.64, diag * 0.22, W * 0.22, ang(-26.0, 3.0), -0.14), fill=0)
    elif arch == "stepped_blocks":
        draw.polygon([(xp(0.0), 0), (xp(0.56), 0), (xp(0.42), H * 0.24), (xp(0.0), H * 0.20)], fill=1)
        draw.polygon([(xp(0.50), H * 0.08), (xp(1.0), H * 0.04), (xp(1.0), H * 0.24), (xp(0.62), H * 0.30)], fill=2)
        draw.polygon([(xp(0.42), H * 0.42), (xp(1.0), H * 0.36), (xp(1.0), H * 0.62), (xp(0.36), H * 0.58)], fill=1)
        draw.polygon([(xp(0.0), H * 0.58), (xp(0.52), H * 0.60), (xp(0.42), H * 0.76), (xp(0.0), H * 0.72)], fill=2)
        draw.polygon([(xp(0.0), H * 0.82), (xp(0.46), H * 0.86), (xp(0.36), H), (xp(0.0), H)], fill=1)
    elif arch == "kinked_chevron":
        draw.polygon(_make_kinked_band([(xp(-0.08), H * 0.18), (xp(0.56), H * 0.26), (xp(1.08), H * 0.14)], H * 0.12), fill=1)
        draw.polygon(_make_kinked_band([(xp(-0.08), H * 0.42), (xp(0.38), H * 0.35), (xp(1.08), H * 0.47)], H * 0.10), fill=2)
        draw.polygon([(xp(0.44), H * 0.48), (xp(1.0), H * 0.55), (xp(1.0), H * 0.72), (xp(0.28), H * 0.64)], fill=1)
        draw.polygon(_make_kinked_band([(xp(-0.08), H * 0.74), (xp(0.58), H * 0.66), (xp(1.08), H * 0.80)], H * 0.09), fill=2)
        draw.polygon([(xp(0.0), H * 0.80), (xp(0.54), H * 0.86), (xp(0.42), H), (xp(0.0), H)], fill=1)
    elif arch == "radial_shatter":
        draw.polygon([(xp(0.0), H * 0.08), (xp(0.64), H * 0.22), (xp(0.48), H * 0.46), (xp(0.0), H * 0.38)], fill=1)
        draw.polygon([(xp(0.54), H * 0.12), (xp(1.0), H * 0.04), (xp(1.0), H * 0.38), (xp(0.62), H * 0.32)], fill=2)
        draw.polygon([(xp(0.46), H * 0.54), (xp(1.0), H * 0.48), (xp(1.0), H * 0.82), (xp(0.38), H * 0.74)], fill=1)
        draw.polygon(_make_slash_band(xp(0.34), H * 0.72, diag * 0.65, H * 0.14, H * 0.08, ang(-34.0, 4.0)), fill=2)
    elif arch == "split_counter":
        split_top, split_bot = xp(0.44), xp(0.54)
        draw.polygon([(xp(0.0), 0), (split_top, 0), (split_bot, H), (xp(0.0), H)], fill=1)
        draw.polygon([(xp(0.0), H * 0.18), (xp(0.58), H * 0.10), (xp(0.50), H * 0.26), (xp(0.0), H * 0.34)], fill=2)
        draw.polygon([(xp(0.42), H * 0.58), (xp(1.0), H * 0.48), (xp(1.0), H * 0.64), (xp(0.48), H * 0.74)], fill=2)
        draw.polygon(_make_wedge(xp(0.24), H * 0.66, diag * 0.42, W * 0.28, ang(-38.0, 4.0), 0.14), fill=0)
    else:  # "steep_slabs"
        draw.polygon(_make_slash_band(xp(0.28), H * 0.22, diag * 0.85, W * 0.32, W * 0.20, ang(64.0, 3.0)), fill=1)
        draw.polygon(_make_slash_band(xp(0.74), H * 0.34, diag * 0.85, W * 0.24, W * 0.14, ang(64.0, 3.0)), fill=2)
        draw.polygon(_make_slash_band(xp(0.34), H * 0.72, diag * 0.85, W * 0.24, W * 0.14, ang(-62.0, 3.0)), fill=2)
        draw.polygon(_make_slash_band(xp(0.78), H * 0.78, diag * 0.85, W * 0.32, W * 0.20, ang(-62.0, 3.0)), fill=1)
        draw.polygon([(xp(0.0), H * 0.38), (xp(0.56), H * 0.44), (xp(0.44), H * 0.56), (xp(0.0), H * 0.50)], fill=0)

    raw_w = labels_to_one_hot_ss(img, w, h)

    # Step 2: Snap small edge-clipped armor plates cleanly to their majority splinter tone so seams look hand-masked!
    if n_plates > 0:
        w0, w1, w2 = raw_w[0].copy(), raw_w[1].copy(), raw_w[2].copy()
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            # Small plates (< 3.5% of hull) snap cleanly to one unified tone instead of awkward 2px sliver cuts
            if 4 <= area <= total_px * 0.035:
                m0, m1, m2 = float(w0[sl][pm].mean()), float(w1[sl][pm].mean()), float(w2[sl][pm].mean())
                dom = int(np.argmax([m0, m1, m2]))
                w0[sl] = np.where(pm, 1.0 if dom == 0 else 0.0, w0[sl])
                w1[sl] = np.where(pm, 1.0 if dom == 1 else 0.0, w1[sl])
                w2[sl] = np.where(pm, 1.0 if dom == 2 else 0.0, w2[sl])
        raw_w = np.stack([w0, w1, w2], axis=0)

    # Step 3: Subtle weathered paint chipping along splinter boundaries (gives crisp hand-painted military wear)
    chip = _value_noise_2d(h, w, 4, rng)
    edge_zone = (raw_w[2] > 0.05) & (raw_w[2] < 0.95)
    if edge_zone.any():
        raw_w[2] = np.where(edge_zone, np.clip(raw_w[2] + 0.18 * chip, 0.0, 1.0), raw_w[2])
        rem = np.clip(1.0 - raw_w[2], 0.0, 1.0)
        s01 = np.maximum(raw_w[0] + raw_w[1], 1e-6)
        raw_w[0] = raw_w[0] / s01 * rem
        raw_w[1] = raw_w[1] / s01 * rem

    return raw_w.astype(np.float32)


def gen_obsidian_dazzle(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Anatomy-aware Ace-Squadron Stealth Livery (Razgriz + Diable Battle Hardened + Wipeout):
    ~64% smoked slate-obsidian, ~24% panel-locked & swept crimson, ~12% silver-lilac contour/tracer trim."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    max_dim = max(h, w)
    flip = 1.0 if rng.random() < 0.5 else -1.0
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    med_edge = float(np.median(edge_dist[p_bool])) if p_bool.any() else 6.0
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    def xp(frac: float) -> float:
        return W * (frac if flip > 0 else (1.0 - frac))

    w0 = np.ones((h, w), dtype=np.float32)  # Dominant Smoked Slate-Obsidian
    w1 = np.zeros((h, w), dtype=np.float32) # Mulberry-Crimson structural plates + swept squadron slash
    w2 = np.zeros((h, w), dtype=np.float32) # Silver-Lilac Mist bevel contour & parallel tracer

    arch = _OBSIDIAN_ARCHETYPE_BY_HULL.get(hull["name"], "sabre_sweep")

    if max_dim <= 60:
        # 4 crisp stealth fighter liveries
        img = Image.new("L", (W, H), 0)
        draw = ImageDraw.Draw(img)
        cx = W * 0.5
        if arch == "fighter_a":
            draw.polygon([(cx, -4), (W * 0.84, H * 0.42), (cx, H * 0.28), (W * 0.16, H * 0.42)], fill=1)
            draw.polygon([(cx, H * 0.34), (W + 4, H * 0.62), (W + 4, H * 0.72), (cx, H * 0.44), (-4, H * 0.72), (-4, H * 0.62)], fill=2)
        elif arch == "fighter_b":
            draw.polygon([(xp(0.0), H * 0.16), (xp(0.44), H * 0.08), (xp(0.36), H * 0.84), (xp(0.0), H * 0.74)], fill=1)
            draw.polygon([(xp(0.46), H * 0.08), (xp(0.54), H * 0.08), (xp(0.46), H * 0.86), (xp(0.38), H * 0.86)], fill=2)
        elif arch == "fighter_c":
            draw.polygon([(0, H * 0.24), (W * 0.42, H * 0.44), (0, H * 0.64)], fill=1)
            draw.polygon([(W, H * 0.24), (W * 0.58, H * 0.44), (W, H * 0.64)], fill=1)
            draw.polygon([(0, H * 0.72), (W, H * 0.72), (W, H * 0.82), (0, H * 0.82)], fill=2)
        else:
            draw.polygon([(xp(0.0), H * 0.20), (xp(1.0), H * 0.42), (xp(1.0), H * 0.64), (xp(0.0), H * 0.42)], fill=1)
            draw.polygon([(xp(0.0), H * 0.08), (xp(1.0), H * 0.30), (xp(1.0), H * 0.37), (xp(0.0), H * 0.15)], fill=2)
        return labels_to_one_hot_ss(img, w, h)

    # Step 1: Panel-locked Mulberry-Crimson accent plates (budgets strictly ~12% to anatomical prow/wing/stern plates)
    plate_info = []
    if n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if area < 5:
                continue
            py = float(ny[sl][pm].mean())
            px = float(nx_sym[sl][pm].mean())
            if arch in ("shoulder_flare", "cheek_frame"):
                score = (1.0 - abs(py - 0.44) / 0.22) * (0.4 + 0.6 * px)
            elif arch == "flank_runway":
                score = max(1.0 - py / 0.26, (py - 0.72) / 0.28) * px
            elif arch == "spear_chevron":
                score = 1.0 - py / 0.26
            else:
                score = max(1.0 - py / 0.22, (py - 0.74) / 0.26)
            plate_info.append((pid, sl, pm, area, score))

    target_plate_c = total_px * 0.16
    used_c = 0
    for _, sl, pm, area, score in sorted(plate_info, key=lambda t: t[4], reverse=True):
        if score <= 0.14:
            break
        if used_c + area <= target_plate_c * 1.25:
            w1[sl] = np.where(pm, 1.0, w1[sl])
            used_c += area
        if used_c >= target_plate_c:
            break

    # Step 2: ONE bold swept Mulberry-Crimson squadron slash + razor Silver-Lilac parallel tracer (Diable Battle Hardened style!)
    slash_img = Image.new("L", (W, H), 0)
    sd = ImageDraw.Draw(slash_img)
    trim = max(3.0, min(6.5, min(W, H) * 0.022)) * SS
    gap = trim * 1.05

    if arch == "flank_runway":
        # Sleek continuous asymmetric silver-lilac runway trim along one outer deck rail + crimson dock slash
        sd.polygon([(xp(0.16), 0), (xp(0.24), 0), (xp(0.24), H), (xp(0.16), H)], fill=2)
        sd.polygon([(xp(0.0), H * 0.22), (xp(0.44), H * 0.32), (xp(0.44), H * 0.58), (xp(0.0), H * 0.48)], fill=1)
        sd.polygon([(xp(0.58), H * 0.54), (xp(1.0), H * 0.44), (xp(1.0), H * 0.70), (xp(0.58), H * 0.80)], fill=1)
    elif arch == "spear_chevron":
        cx = W * 0.5
        sd.polygon([(cx, H * 0.15), (W + 8, H * 0.29), (W + 8, H * 0.42), (cx, H * 0.28), (-8, H * 0.42), (-8, H * 0.29)], fill=1)
        sd.polygon([(cx, H * 0.15 - gap - trim), (W + 8, H * 0.29 - gap - trim), (W + 8, H * 0.29 - gap), (cx, H * 0.15 - gap), (-8, H * 0.29 - gap), (-8, H * 0.29 - gap - trim)], fill=2)
        sd.polygon([(xp(0.0), H * 0.66), (xp(1.0), H * 0.76), (xp(1.0), H * 0.88), (xp(0.0), H * 0.78)], fill=1)
    else:
        # Sweeping diagonal ace-squadron slash + parallel silver tracer line
        y0, y1 = H * 0.19, H * 0.35
        bh = H * 0.145
        sd.polygon([(xp(0.0), y0), (xp(1.0), y1), (xp(1.0), y1 + bh), (xp(0.0), y0 + bh)], fill=1)
        sd.polygon([(xp(0.0), y0 - gap - trim), (xp(1.0), y1 - gap - trim), (xp(1.0), y1 - gap), (xp(0.0), y0 - gap)], fill=2)
        # Secondary aft counter-slash on elongated hulls
        if h >= 180:
            ya0, ya1 = H * 0.65, H * 0.77
            sd.polygon([(xp(1.0), ya0), (xp(0.0), ya1), (xp(0.0), ya1 + bh * 0.88), (xp(1.0), ya0 + bh * 0.88)], fill=1)
            sd.polygon([(xp(1.0), ya0 + bh * 0.88 + gap), (xp(0.0), ya1 + bh * 0.88 + gap), (xp(0.0), ya1 + bh * 0.88 + gap + trim * 0.9), (xp(1.0), ya0 + bh * 0.88 + gap + trim * 0.9)], fill=2)

    sw = labels_to_one_hot_ss(slash_img, w, h)
    # Subtle weathered edge chipping on the squadron slash & tracer (authentic painted-on-metal wear)
    chip = _value_noise_2d(h, w, 4, rng)
    wear = smoothstep(-0.42, 0.08, chip + 0.38)
    s_crim = np.clip(sw[1] * (0.85 + 0.15 * wear), 0.0, 1.0)
    s_silv = np.clip(sw[2] * wear, 0.0, 1.0)

    # Step 3: Crisp hull-hugging Silver-Lilac prow & leading-edge bevel contour (Wipeout / Ace Combat stealth trim!)
    rim_w = max(1.6, min(3.4, med_edge * 0.38))
    prow_rim = (1.0 - smoothstep(rim_w * 0.70, rim_w * 1.15, edge_dist)) * smoothstep(0.32, 0.04, ny)

    w2 = np.clip(np.maximum(s_silv, prow_rim * 0.92), 0.0, 1.0)
    w1 = np.clip(np.maximum(w1, s_crim), 0.0, 1.0) * (1.0 - w2)
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)
    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_solid_weathered(hull: dict, rng: np.random.Generator) -> np.ndarray:
    """Clean single-tone weathered base (for fast Gunmetal/Imperial/Aquamarine-style coats)."""
    w, h = hull["w"], hull["h"]
    weights = np.zeros((3, h, w), dtype=np.float32)
    weights[0] = 1.0
    return weights


def _hull_anatomy_fields(
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """Compute per-pixel hull-anatomy coordinates: (ny, nx_sym, edge_dist, hull_bool)."""
    h, w = hull_crop.shape
    in_hull = hull_crop > 127
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    ny = yy / max(float(h - 1), 1.0)
    nx_sym = np.abs(xx - 0.5 * (w - 1)) / max(0.5 * (w - 1), 1.0)
    # Distance inward from outer hull silhouette (0 outside hull)
    edge_dist = ndimage.distance_transform_edt(in_hull).astype(np.float32)
    return ny, nx_sym, edge_dist, in_hull


def _segment_armor_plates(paintable_crop: np.ndarray, panel_crop: np.ndarray) -> tuple[np.ndarray, int]:
    """Segment individual armor plates bounded by 13_panel_lines_mask.png; splits giant open-seam rails cleanly."""
    p_bool = paintable_crop > 127
    # Use stricter seam threshold (205) so faint anti-aliased panel seams still separate adjacent armor plates
    interior = p_bool & (panel_crop > 205)
    lbl, n = ndimage.label(interior)
    if n == 0:
        interior = p_bool & (panel_crop > 172)
        lbl, n = ndimage.label(interior)
    if n == 0:
        return np.zeros(p_bool.shape, dtype=np.int32), 0

    total_px = max(int(p_bool.sum()), 1)
    # Subdivide any giant merged rail component (> 16% of hull armor) along crisp structural bulkhead Y-bands
    next_id = n + 1
    objs = ndimage.find_objects(lbl)
    for pid, sl in enumerate(objs, 1):
        if sl is None:
            continue
        comp = lbl[sl] == pid
        area = int(comp.sum())
        if area > total_px * 0.16 and (sl[0].stop - sl[0].start) >= 24:
            n_cuts = min(6, max(2, int(round(area / (total_px * 0.10)))))
            ys_local = np.linspace(0, sl[0].stop - sl[0].start, n_cuts + 1).astype(int)
            for ci in range(1, n_cuts):
                sub_lbl = lbl[sl]
                band = comp.copy()
                band[:ys_local[ci], :] = False
                band[ys_local[ci + 1]:, :] = False
                if band.any():
                    sub_lbl[band] = next_id
                    next_id += 1

    # Nearest-plate Voronoi fill onto seam pixels inside paintable armor so seams never form color halos
    _, inds = ndimage.distance_transform_edt(lbl == 0, return_indices=True)
    filled = np.where(p_bool, lbl[inds[0], inds[1]], 0).astype(np.int32)
    return filled, next_id - 1


def gen_vernal_bloom(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Spring Multi-Scale Delaunay Crystalline-Shard Fractal (4-tier graph-colored triangular shatter):
    ~36% spring sage (w0=1.0), ~16% deep pine shadow facets (w0=0.68),
    ~28% velvety sakura blossom facets (w1=1.0), ~20% luminous petal-cream crystal shards (w2=1.0).
    Uses a multi-density Delaunay triangulation + recursive edge-splits for genuine multi-scale fractal energy."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    max_dim = max(h, w)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    # 1) Build multi-scale point cloud (macro anchor grid + 2-3 high-energy shatter clusters -> big + med + micro shards)
    pts_list: list[tuple[float, float]] = []
    if max_dim <= 60:
        nx_g, ny_g = 4, 4
        n_clusters, pts_per_cl = 1, 5
    elif max_dim <= 165:
        nx_g, ny_g = 5, 6
        n_clusters, pts_per_cl = 2, 7
    elif max_dim <= 320:
        nx_g, ny_g = 6, 8
        n_clusters, pts_per_cl = 2, 10
    else:
        nx_g, ny_g = 7, 10
        n_clusters, pts_per_cl = 3, 12

    xs_g = np.linspace(-0.22 * W, 1.22 * W, nx_g)
    ys_g = np.linspace(-0.14 * H, 1.14 * H, ny_g)
    step_x = (xs_g[1] - xs_g[0]) if nx_g > 1 else W * 0.4
    step_y = (ys_g[1] - ys_g[0]) if ny_g > 1 else H * 0.4
    for gy in ys_g:
        for gx in xs_g:
            jx = float(rng.uniform(-0.38, 0.38) * step_x)
            jy = float(rng.uniform(-0.38, 0.38) * step_y)
            pts_list.append((float(gx) + jx, float(gy) + jy))

    # Add asymmetric shatter-line clusters so facets fracture dynamically into medium & crisp small crystal splinters
    flip = 1.0 if rng.random() < 0.5 else -1.0
    cluster_ys = np.linspace(0.18, 0.80, n_clusters)
    for ci, cy_f in enumerate(cluster_ys):
        cx_f = 0.5 + flip * (0.22 if (ci % 2 == 0) else -0.22)
        cx_c, cy_c = cx_f * W, float(cy_f) * H
        rad_x, rad_y = 0.28 * W, 0.16 * H
        for _ in range(pts_per_cl):
            ang = float(rng.uniform(0.0, 2.0 * math.pi))
            rr = float(rng.uniform(0.15, 1.0)) ** 0.7
            pts_list.append((cx_c + math.cos(ang) * rad_x * rr, cy_c + math.sin(ang) * rad_y * rr))

    pts = np.array(pts_list, dtype=np.float64)
    tri = Delaunay(pts)
    simplices = tri.simplices
    neighbors = tri.neighbors
    n_tri = len(simplices)

    # Compute area & centroid of each triangle for balanced target-quota + adjacency contrast graph-coloring
    v0 = pts[simplices[:, 0]]
    v1 = pts[simplices[:, 1]]
    v2 = pts[simplices[:, 2]]
    areas = 0.5 * np.abs((v1[:, 0] - v0[:, 0]) * (v2[:, 1] - v0[:, 1]) - (v2[:, 0] - v0[:, 0]) * (v1[:, 1] - v0[:, 1]))
    centroids = (v0 + v1 + v2) / 3.0
    in_view = (
        (centroids[:, 0] >= -0.05 * W) & (centroids[:, 0] <= 1.05 * W)
        & (centroids[:, 1] >= -0.05 * H) & (centroids[:, 1] <= 1.05 * H)
    )
    view_area = max(float(areas[in_view].sum()), 1.0)

    # Target weights across the 4 crisp botanical tiers: 0=sage (35%), 1=sakura (27%), 2=petal cream (21%), 3=pine (17%)
    target_frac = np.array([0.35, 0.27, 0.21, 0.17], dtype=np.float64)
    used_area = np.zeros(4, dtype=np.float64)
    colors = np.full(n_tri, -1, dtype=np.int32)

    # Color largest triangles first with strict neighbor-contrast preference so adjacent shards always pop cleanly
    order = np.argsort(-areas)
    for ti in order:
        nb_cols = [colors[nb] for nb in neighbors[ti] if nb >= 0 and colors[nb] >= 0]
        best_c, best_score = 0, -1e9
        for c in range(4):
            # Deficit toward target proportion
            deficit = target_frac[c] - (used_area[c] / view_area)
            # Strong contrast penalty against matching any adjacent triangle (extra strong on cream so cream sparkles!)
            same_nb = nb_cols.count(c)
            nb_pen = same_nb * (0.72 if c == 2 else 0.44)
            # Small value-contrast bonus when pairing light (sakura/cream) directly against dark (pine/sage)
            contrast_bonus = 0.0
            for nc in nb_cols:
                if (c in (1, 2)) != (nc in (1, 2)):
                    contrast_bonus += 0.06
            jitter = float(rng.uniform(-0.04, 0.04))
            sc = deficit * 2.2 - nb_pen + contrast_bonus + jitter
            if sc > best_score:
                best_score, best_c = sc, c
        colors[ti] = best_c
        if in_view[ti]:
            used_area[best_c] += areas[ti]

    # 2) Render Delaunay triangles at 2x SS + recursive nested micro-splinter splits inside ~28% of large/mid facets
    z_img = Image.new("L", (W, H), 0)
    zd = ImageDraw.Draw(z_img)
    med_area = float(np.median(areas[in_view])) if in_view.any() else 100.0
    for ti in range(n_tri):
        p_tri = [tuple(pts[simplices[ti, k]]) for k in range(3)]
        c_main = int(colors[ti])
        zd.polygon(p_tri, fill=c_main)
        # True fractal recursion: split select larger triangles along an interior diagonal to embed razor contrasting slivers
        if max_dim > 60 and in_view[ti] and areas[ti] >= med_area * 0.85 and rng.random() < 0.34:
            a, b, c_pt = pts[simplices[ti, 0]], pts[simplices[ti, 1]], pts[simplices[ti, 2]]
            t1 = float(rng.uniform(0.22, 0.52))
            t2 = float(rng.uniform(0.54, 0.86))
            q1 = a + (b - a) * t1
            q2 = a + (c_pt - a) * t2
            # Pick a high-contrast contrasting sub-shard tone (e.g. cream or pine piercing sakura/sage)
            sub_choices = [2, 3] if c_main in (0, 1) else [1, 0]
            sub_c = int(sub_choices[int(rng.integers(0, len(sub_choices)))])
            zd.polygon([(float(a[0]), float(a[1])), (float(q1[0]), float(q1[1])), (float(q2[0]), float(q2[1]))], fill=sub_c)

    raw_w = labels_to_one_hot_ss(z_img, w, h, n_classes=4)
    w_sage, w_sak, w_cream, w_pine = raw_w[0].copy(), raw_w[1].copy(), raw_w[2].copy(), raw_w[3].copy()

    # Snap only tiny isolated armor slivers (<= 1.0% of hull) so razor crystal triangles stay crisp and never blur into blobs
    if max_dim > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if 4 <= area <= total_px * 0.010:
                dom = int(np.argmax([
                    float(w_sage[sl][pm].mean()),
                    float(w_sak[sl][pm].mean()),
                    float(w_cream[sl][pm].mean()),
                    float(w_pine[sl][pm].mean()),
                ]))
                w_sage[sl] = np.where(pm, 1.0 if dom == 0 else 0.0, w_sage[sl])
                w_sak[sl] = np.where(pm, 1.0 if dom == 1 else 0.0, w_sak[sl])
                w_cream[sl] = np.where(pm, 1.0 if dom == 2 else 0.0, w_cream[sl])
                w_pine[sl] = np.where(pm, 1.0 if dom == 3 else 0.0, w_pine[sl])

    # Crisp 4-tier assembly (w0 = 1.0 sage or 0.68 pine shadow, w1 = sakura, w2 = luminous petal cream)
    w2 = np.clip(w_cream, 0.0, 1.0)
    w1 = np.clip(w_sak, 0.0, 1.0) * (1.0 - w2)
    rem = np.clip(1.0 - w1 - w2, 0.0, 1.0)
    pine_frac = np.clip(w_pine / np.maximum(w_sage + w_pine, 1e-6), 0.0, 1.0)
    w0 = rem * (1.0 - 0.32 * pine_frac)
    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_solstice_maritime(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Summer Solar Astrolabe Ray-Burst & Recursive Counter-Wedge Fractal:
    ~42% Aegean cerulean + deep-sea navy outer recesses (w0),
    ~34% weathered Mediterranean sandstone-gold solar rays & sharp wedges (w1),
    ~24% gleaming sailcloth ivory starburst beams & nested counter-splinters (w2).
    Distinct radiating sunburst + counter-fracture geometry (zero lazy left-right alternating blocks!)."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    diag = math.hypot(W, H)
    name = hull["name"]
    max_dim = max(h, w)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    z_img = Image.new("L", (W, H), 0)  # 0=Aegean cerulean, 1=sandstone-gold, 2=sailcloth ivory
    zd = ImageDraw.Draw(z_img)
    flip = 1.0 if rng.random() < 0.5 else -1.0

    def xp(frac: float) -> float:
        return W * (frac if flip > 0 else (1.0 - frac))

    # 1) Radiating Starburst / Astrolabe Ray-Fan from hull-tailored focal epicenter(s)
    if name == "ora_enlightenment":
        centers = [(0.52, 0.42)]
        n_rays = 20
    elif name == "ora_discernment":
        centers = [(0.34, 0.28), (0.68, 0.72)]
        n_rays = 16
    elif name in ("ora_beatitude", "ora_felicity"):
        centers = [(0.30, 0.30), (0.72, 0.72)]
        n_rays = 15
    elif name == "ora_revelation":
        centers = [(0.42, 0.46)]
        n_rays = 18
    elif name == "ora_elevation":
        centers = [(0.56, 0.24), (0.38, 0.74)]
        n_rays = 15
    elif name == "ora_grace":
        centers = [(0.48, 0.48)]
        n_rays = 16
    elif name == "ora_communion":
        centers = [(0.24, 0.42), (0.76, 0.58)]
        n_rays = 14
    elif max_dim <= 60:
        centers = [(0.45 + 0.14 * flip, 0.44)]
        n_rays = 11
    else:
        centers = [(0.38, 0.38), (0.64, 0.70)]
        n_rays = 14

    # Draw primary radiating fan of varied-width angular solar rays (sharp narrow beams beside bold wide beams)
    cx0, cy0 = xp(centers[0][0]), centers[0][1] * H
    raw_widths = rng.uniform(0.35, 1.85, size=n_rays)
    angles = np.cumsum(raw_widths / raw_widths.sum() * (2.0 * math.pi)) + float(rng.uniform(0.0, 2.0 * math.pi))
    angles = np.concatenate(([angles[-1] - 2.0 * math.pi], angles))
    # Cycle sharply across 0 (cerulean), 1 (sandstone), 2 (ivory) with 42/34/24 rhythm
    ray_cycle = [0, 1, 2, 0, 1, 0, 2, 1, 0, 2, 1, 0]
    R_far = diag * 1.35
    for ri in range(n_rays):
        a0, a1 = float(angles[ri]), float(angles[ri + 1])
        c_ray = ray_cycle[ri % len(ray_cycle)]
        # Make ivory rays crisply concentrated (slightly narrower razor sunbeams vs broader azure/gold fans)
        if c_ray == 2 and (a1 - a0) > 0.42:
            mid = 0.5 * (a0 + a1)
            span = (a1 - a0) * 0.62
            a0, a1 = mid - 0.5 * span, mid + 0.5 * span
        zd.polygon(
            [
                (cx0, cy0),
                (cx0 + math.cos(a0) * R_far, cy0 + math.sin(a0) * R_far),
                (cx0 + math.cos(a1) * R_far, cy0 + math.sin(a1) * R_far),
            ],
            fill=c_ray,
        )

    # Optional secondary counter-starburst on long multi-zone hulls (creates dramatic intersecting ray interference!)
    if len(centers) > 1:
        cx1, cy1 = xp(centers[1][0]), centers[1][1] * H
        n_sub = max(6, n_rays // 2)
        sub_w = rng.uniform(0.45, 1.5, size=n_sub)
        sub_a = np.cumsum(sub_w / sub_w.sum() * (2.0 * math.pi)) + float(rng.uniform(0.0, 2.0 * math.pi))
        sub_a = np.concatenate(([sub_a[-1] - 2.0 * math.pi], sub_a))
        R_sub = diag * 0.46
        for ri in range(n_sub):
            if ri % 2 == 1:
                continue
            a0, a1 = float(sub_a[ri]), float(sub_a[ri + 1])
            c_sub = [1, 2, 0, 1, 2, 0][ri % 6]
            zd.polygon(
                [
                    (cx1, cy1),
                    (cx1 + math.cos(a0) * R_sub, cy1 + math.sin(a0) * R_sub),
                    (cx1 + math.cos(a1) * R_sub, cy1 + math.sin(a1) * R_sub),
                ],
                fill=c_sub,
            )

    # 2) Recursive Counter-Shatter Fracture Pass (sharp intersecting diagonal wedges & nested micro-splinters!)
    n_counter = 3 if max_dim <= 60 else (6 if max_dim <= 165 else 9)
    for ki in range(n_counter):
        cx_k = float(rng.uniform(0.10, 0.90)) * W
        cy_k = float(rng.uniform(0.08, 0.92)) * H
        length_k = diag * float(rng.uniform(0.22, 0.52))
        thick_k = min(W, H) * float(rng.uniform(0.11, 0.28))
        ang_k = math.radians(float(rng.uniform(-75.0, 75.0)))
        c_k = [0, 1, 2, 0, 1, 2][ki % 6]
        zd.polygon(_make_wedge(cx_k, cy_k, length_k, thick_k, ang_k, skew=float(rng.uniform(-0.22, 0.22))), fill=c_k)

    # Tertiary razor micro-splinters (crisp 5-12px shards piercing larger wedges -> true multi-scale fractal depth!)
    n_micro = 2 if max_dim <= 60 else (7 if max_dim <= 165 else 13)
    for mi in range(n_micro):
        cx_m = float(rng.uniform(0.08, 0.92)) * W
        cy_m = float(rng.uniform(0.06, 0.94)) * H
        len_m = diag * float(rng.uniform(0.10, 0.24))
        w_s = max(3.5, min(W, H) * float(rng.uniform(0.045, 0.11)))
        ang_m = math.radians(float(rng.uniform(-82.0, 82.0)))
        c_m = [2, 0, 1, 2, 0][mi % 5]
        zd.polygon(_make_slash_band(cx_m, cy_m, len_m, w_s, w_s * 0.28, ang_m), fill=c_m)

    raw_w = labels_to_one_hot_ss(z_img, w, h, n_classes=3)
    w0, w1, w2 = raw_w[0].copy(), raw_w[1].copy(), raw_w[2].copy()

    # Snap only tiny isolated armor slivers (<= 1.0% of hull) so razor solar rays stay sharp & dynamic
    if max_dim > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if 4 <= area <= total_px * 0.010:
                dom = int(np.argmax([float(w0[sl][pm].mean()), float(w1[sl][pm].mean()), float(w2[sl][pm].mean())]))
                w0[sl] = np.where(pm, 1.0 if dom == 0 else 0.0, w0[sl])
                w1[sl] = np.where(pm, 1.0 if dom == 1 else 0.0, w1[sl])
                w2[sl] = np.where(pm, 1.0 if dom == 2 else 0.0, w2[sl])

    # Subtle weathered edge chipping strictly along ivory shard borders
    chip = _value_noise_2d(h, w, 4, rng)
    edge_zone = (w2 > 0.05) & (w2 < 0.95)
    if edge_zone.any():
        w2 = np.where(edge_zone, np.clip(w2 + 0.16 * chip, 0.0, 1.0), w2)
        rem = np.clip(1.0 - w2, 0.0, 1.0)
        s01 = np.maximum(w0 + w1, 1e-6)
        w0 = w0 / s01 * rem
        w1 = w1 / s01 * rem

    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_equinox_aggressor(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
    highlight_crop: np.ndarray | None = None,
) -> np.ndarray:
    """Autumn (JASDF F-15DJ Aggressor / Woodland Camo): bold hard-edged organic russet & olive-moss camo islands
    over weathered birch-parchment, with small border-sliver plates snapped cleanly to ORA's panel seams."""
    h, w = hull_crop.shape
    max_dim = max(h, w)
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    c_big = max(16, min(46, max_dim // 5))
    c_mid = max(8, min(22, max_dim // 10))

    f_russet = 0.75 * _value_noise_2d(h, w, c_big, rng) + 0.25 * _value_noise_2d(h, w, c_mid, rng)
    f_olive = 0.75 * _value_noise_2d(h, w, c_big, rng) + 0.25 * _value_noise_2d(h, w, c_mid, rng)

    flip = 1.0 if rng.random() < 0.5 else -1.0
    xx = np.linspace(-1.0, 1.0, w, dtype=np.float32)[None, :] * flip
    bias_r = 0.22 * np.sin((ny * 2.2 - xx * 0.65) * math.pi)
    bias_o = 0.22 * np.cos((ny * 2.0 + xx * 0.75) * math.pi)

    # Crisp anti-aliased hard edges (hand-masked spray-booth aircraft camo)
    w_russet = smoothstep(0.18, 0.24, f_russet + bias_r)
    w_olive = smoothstep(0.35, 0.41, f_olive + bias_o)

    if max_dim <= 60:
        w_russet = smoothstep(0.08, 0.15, f_russet + 0.30 * (0.5 - ny))
        w_olive = smoothstep(0.24, 0.31, f_olive + 0.30 * (ny - 0.5))

    w2 = w_olive
    w1 = w_russet * (1.0 - w2)
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)

    # Snap tiny isolated armor plates cleanly to their majority camo color so panel seams read sharp & deliberate
    if max_dim > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if 4 <= area <= total_px * 0.018:
                dom = int(np.argmax([float(w0[sl][pm].mean()), float(w1[sl][pm].mean()), float(w2[sl][pm].mean())]))
                w0[sl] = np.where(pm, 1.0 if dom == 0 else 0.0, w0[sl])
                w1[sl] = np.where(pm, 1.0 if dom == 1 else 0.0, w1[sl])
                w2[sl] = np.where(pm, 1.0 if dom == 2 else 0.0, w2[sl])

    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_boreal_digital(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
    highlight_crop: np.ndarray | None = None,
) -> np.ndarray:
    """Winter (Nes's SAW Agent + Su-57 Digital): prominent deep polar midnight-blue hull rim & cleaner, bolder
    stepped digital winter camo balanced against matte arctic snow-frost and cool frost-steel."""
    h, w = hull_crop.shape
    max_dim = max(h, w)
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    # Bold hull-hugging Deep Polar Midnight-Blue outer armor frame
    rim_w = 2.6 if max_dim <= 60 else (4.8 if max_dim <= 165 else 7.0)
    w_rim = 1.0 - smoothstep(rim_w * 0.78, rim_w * 1.12, edge_dist)

    def stepped_grid(cell: int) -> np.ndarray:
        gh, gw = max(2, (h + cell - 1) // cell), max(2, (w + cell - 1) // cell)
        g = rng.uniform(0.0, 1.0, size=(gh, gw)).astype(np.float32)
        return np.repeat(np.repeat(g, cell, axis=0), cell, axis=1)[:h, :w]

    # Slightly cleaner, bolder macro/mid/micro step sizes to cut 1:1 pixel static while keeping authentic digital geometry
    if max_dim <= 60:
        c_mac, c_mid, c_mic = 8, 4, 3
    elif max_dim <= 165:
        c_mac, c_mid, c_mic = 16, 8, 4
    else:
        c_mac, c_mid, c_mic = 24, 12, 6

    g_mac = stepped_grid(c_mac)
    g_mid = stepped_grid(c_mid)
    g_mic = stepped_grid(c_mic)

    # Two broad asymmetric polar-night digital masses balanced cleanly against matte arctic snow-frost & frost-steel
    flip = 1.0 if rng.random() < 0.5 else -1.0
    xx = np.linspace(-1.0, 1.0, w, dtype=np.float32)[None, :] * flip
    yy = ny[:, :]
    z1 = np.exp(-(((xx + 0.36) ** 2) / 0.85 + ((yy - 0.25) ** 2) / 0.095))
    z2 = np.exp(-(((xx - 0.36) ** 2) / 0.85 + ((yy - 0.73) ** 2) / 0.105))
    zone = np.clip(np.maximum(z1, z2), 0.0, 1.0)

    dig_field = 0.56 * g_mac + 0.33 * g_mid + 0.11 * g_mic + 0.44 * zone
    dig_frost = (dig_field > 0.58).astype(np.float32)
    dig_midnight = (dig_field > 0.72).astype(np.float32)

    w1 = np.clip(np.maximum(w_rim, dig_midnight), 0.0, 1.0)  # Deep polar midnight-blue
    w2 = dig_frost * (1.0 - w1)                              # Cool frost-steel stepped transition
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)                    # Matte arctic snow-frost white

    # Snap tiny isolated armor sub-plates cleanly to their majority tone to keep seams crisp
    if max_dim > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if 4 <= area <= total_px * 0.015:
                dom = int(np.argmax([float(w0[sl][pm].mean()), float(w1[sl][pm].mean()), float(w2[sl][pm].mean())]))
                w0[sl] = np.where(pm, 1.0 if dom == 0 else 0.0, w0[sl])
                w1[sl] = np.where(pm, 1.0 if dom == 1 else 0.0, w1[sl])
                w2[sl] = np.where(pm, 1.0 if dom == 2 else 0.0, w2[sl])

    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_diable_stripe(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Authentic Diable Avionics (da) livery (Pandemonium / Maelstrom / Storm / Gust / Hayle DNA):
    ~72-76% stepped oxide terracotta-red paintable armor (yielding 40-48% of total hull),
    ~10-14% strictly panel-snapped dark charcoal-bronze structural flank/waist bolsters (zero flat bow/stern brown slabs),
    ~12-16% bold 2-band rose-chalk squadron stripes with raised bolted red plate interruptions."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    name = hull["name"]
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)
    max_dim = max(h, w)

    w0 = np.ones((h, w), dtype=np.float32)   # Multi-step oxide terracotta-red
    w1 = np.zeros((h, w), dtype=np.float32)  # Panel-snapped dark charcoal-bronze flank/waist hardware
    w2 = np.zeros((h, w), dtype=np.float32)  # Bold rose-chalk squadron markings

    # ------------------------------------------------------------------
    # Pass 1: Panel-Snapped Dark Charcoal-Bronze Flank & Waist Hardware (~10-14%; NO flat bow/stern rectangles!)
    # ------------------------------------------------------------------
    zone_dark = np.zeros((h, w), dtype=np.float32)
    if name == "ora_enlightenment":
        zone_dark[((ny >= 0.25) & (ny <= 0.295) & (nx_sym >= 0.52))] = 1.0
        zone_dark[((ny >= 0.475) & (ny <= 0.525) & (nx_sym >= 0.54))] = 1.0
    elif name == "ora_discernment":
        zone_dark[((ny >= 0.515) & (ny <= 0.585) & (nx_sym >= 0.48))] = 1.0
    elif name in ("ora_beatitude", "ora_felicity"):
        zone_dark[((ny >= 0.470) & (ny <= 0.545) & (nx_sym >= 0.34))] = 1.0
    elif name == "ora_revelation":
        zone_dark[((ny >= 0.455) & (ny <= 0.540) & (nx_sym >= 0.54))] = 1.0
    elif name == "ora_elevation":
        zone_dark[((ny >= 0.380) & (ny <= 0.460) & (nx_sym >= 0.34))] = 1.0
    elif name == "ora_grace":
        zone_dark[((ny >= 0.415) & (ny <= 0.540) & (nx_sym >= 0.70))] = 1.0
    elif name in ("ora_harmony", "ora_sanctuary", "ora_bliss"):
        zone_dark[((ny >= 0.480) & (ny <= 0.560) & (nx_sym >= 0.52))] = 1.0
    elif name == "ora_communion":
        zone_dark[((ny >= 0.455) & (ny <= 0.550) & (nx_sym >= 0.66))] = 1.0
    elif name in ("ora_ascension", "ora_mirth"):
        zone_dark[((ny >= 0.300) & (ny <= 0.560) & (nx_sym >= 0.72))] = 1.0
    else:
        # Fighters: tiny aft engine-collar dark housing only (clean red prow!)
        zone_dark[(ny >= 0.79)] = 1.0

    if max_dim > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if area < 6:
                continue
            cov = float(zone_dark[sl][pm].mean())
            mean_ed = float(edge_dist[sl][pm].mean())
            mean_nx = float(nx_sym[sl][pm].mean())
            # Strictly snap to real plate boundaries so zero straight cuts slice mid-plate
            if area <= total_px * 0.045 and cov >= 0.36:
                w1[sl] = np.where(pm, 1.0, w1[sl])
            elif 8 <= area <= total_px * 0.022 and mean_ed <= 4.5 and mean_nx >= 0.62:
                w1[sl] = np.where(pm, 1.0, w1[sl])
        w1 = np.maximum(w1, w1[:, ::-1]) * p_bool.astype(np.float32)
    else:
        w1 = np.maximum(zone_dark, zone_dark[:, ::-1]) * p_bool.astype(np.float32)

    # ------------------------------------------------------------------
    # Pass 2: Clean, Bold Rose-Chalk Squadron Stripes (2-band DA geometry; zero harsh cutout slashes)
    # ------------------------------------------------------------------
    s_img = Image.new("L", (W, H), 0)
    sd = ImageDraw.Draw(s_img)
    cx = W * 0.5

    def h_band(y_frac: float, h_px: float, x_min_frac: float = 0.0, x_max_frac: float = 1.0) -> None:
        y0 = y_frac * H
        sd.rectangle([x_min_frac * W, y0, x_max_frac * W, y0 + h_px * SS], fill=255)

    def sym_chevron(y_center_frac: float, slope_dy_frac: float, thick_px: float, x_start_sym: float = 0.0) -> None:
        yc = y_center_frac * H
        dy = slope_dy_frac * W
        tw = thick_px * SS
        dx0 = x_start_sym * cx
        sd.polygon([
            (cx + dx0, yc + dy * x_start_sym), (W + 6, yc + dy),
            (W + 6, yc + dy + tw), (cx + dx0, yc + dy * x_start_sym + tw),
        ], fill=255)
        sd.polygon([
            (cx - dx0, yc + dy * x_start_sym), (-6, yc + dy),
            (-6, yc + dy + tw), (cx - dx0, yc + dy * x_start_sym + tw),
        ], fill=255)

    if name == "ora_enlightenment":
        # Pandemonium flagship DNA: bow twin swept + bold flared wing slash + aft lower-flank twin
        sym_chevron(0.125, 0.22, 13.0, x_start_sym=0.05)
        sym_chevron(0.168, 0.22, 5.0, x_start_sym=0.05)
        sym_chevron(0.325, 0.34, 15.0, x_start_sym=0.22)
        sym_chevron(0.645, 0.22, 12.0, x_start_sym=0.12)
        sym_chevron(0.685, 0.22, 5.0, x_start_sym=0.14)
    elif name == "ora_discernment":
        # Storm + Pandemonium supercarrier: fore bay cheek twin + iconic Storm horizontal 2-bar mid-deck + aft twin
        sym_chevron(0.125, 0.20, 11.0, x_start_sym=0.10)
        sym_chevron(0.162, 0.20, 4.5, x_start_sym=0.12)
        h_band(0.345, 14.0)
        h_band(0.395, 12.0)
        sym_chevron(0.705, 0.18, 11.0, x_start_sym=0.10)
        sym_chevron(0.742, 0.18, 4.5, x_start_sym=0.12)
    elif name in ("ora_beatitude", "ora_felicity"):
        # Maelstrom/Gust rail cruisers: clean 2-band fore chevron + 2-band aft chevron
        sym_chevron(0.145, 0.32, 11.0, x_start_sym=0.04)
        sym_chevron(0.195, 0.32, 4.5, x_start_sym=0.06)
        sym_chevron(0.685, 0.28, 10.0, x_start_sym=0.04)
        sym_chevron(0.732, 0.28, 4.5, x_start_sym=0.06)
    elif name == "ora_revelation":
        sym_chevron(0.195, 0.26, 12.0, x_start_sym=0.08)
        sym_chevron(0.250, 0.26, 4.5, x_start_sym=0.10)
        sym_chevron(0.680, 0.22, 10.0, x_start_sym=0.08)
        sym_chevron(0.728, 0.22, 4.0, x_start_sym=0.10)
    elif name == "ora_elevation":
        # Clean 2-band hammerhead sweep + 2-band tail sweep
        sym_chevron(0.160, 0.14, 12.0, x_start_sym=0.06)
        sym_chevron(0.218, 0.14, 4.5, x_start_sym=0.06)
        sym_chevron(0.655, 0.22, 9.5, x_start_sym=0.10)
        sym_chevron(0.705, 0.22, 4.0, x_start_sym=0.12)
    elif name in ("ora_harmony", "ora_sanctuary", "ora_bliss"):
        sym_chevron(0.175, 0.26, 9.5, x_start_sym=0.06)
        sym_chevron(0.240, 0.26, 4.0, x_start_sym=0.08)
        sym_chevron(0.680, 0.22, 6.5, x_start_sym=0.08)
    elif name == "ora_communion":
        sym_chevron(0.24, 0.22, 10.0, x_start_sym=0.12)
        sym_chevron(0.36, 0.22, 4.0, x_start_sym=0.14)
        h_band(0.68, 7.0, 0.0, 0.34)
        h_band(0.68, 7.0, 0.66, 1.0)
    elif name == "ora_grace":
        # Clean Hayle/Ashfall 45-deg leading-edge twin chevron
        sym_chevron(0.12, 0.48, 10.5, x_start_sym=0.0)
        sym_chevron(0.22, 0.48, 4.5, x_start_sym=0.0)
    elif name in ("ora_ascension", "ora_mirth"):
        sym_chevron(0.24, 0.24, 8.0, x_start_sym=0.22)
        sym_chevron(0.38, 0.24, 3.5, x_start_sym=0.22)
    else:
        # 4 Fighters: single bold rose-chalk chevron or nose band
        if name in ("ora_awareness", "ora_allure"):
            sym_chevron(0.24, 0.34, 4.5, x_start_sym=0.08)
        else:
            h_band(0.28, 4.5)

    stripe = np.array(s_img, dtype=np.float32).reshape(h, SS, w, SS).mean(axis=(1, 3)) / 255.0

    # ------------------------------------------------------------------
    # Pass 3: Storm/Gust Bolted Raised Armor Plate Interruption (compact interior plates only)
    # ------------------------------------------------------------------
    if max_dim > 110 and n_plates > 0:
        keep_red_mask = np.zeros((h, w), dtype=np.float32)
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if 14 <= area <= total_px * 0.012:
                s_cov = float(stripe[sl][pm].mean())
                mean_ed = float(edge_dist[sl][pm].mean())
                mean_y = float(ny[sl][pm].mean())
                if s_cov > 0.35 and mean_ed > 5.0:
                    key_hash = int(round(mean_y * 1000.0)) * 31 + int(round(float(nx_sym[sl][pm].mean()) * 100.0)) * 17
                    if (key_hash % 3) == 0:
                        keep_red_mask[sl] = np.where(pm, 1.0, keep_red_mask[sl])
        keep_red_mask = np.maximum(keep_red_mask, keep_red_mask[:, ::-1])
        stripe = stripe * (1.0 - keep_red_mask)

    # ------------------------------------------------------------------
    # Pass 4: Clean rose-chalk assembly (zero sticker outline, gentle seam modulation)
    # ------------------------------------------------------------------
    seam_break = smoothstep(105.0, 175.0, panel_crop.astype(np.float32))
    w2 = np.clip(stripe * (0.72 + 0.28 * seam_break), 0.0, 1.0) * (1.0 - w1 * 0.90)
    w1 = w1 * (1.0 - w2)
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)
    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_scy_aerospace(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Scy Nation (SCY) 5-channel architectural livery (SCY_nemeanLion / SCY_corocotta / SCY_dracanae / SCY_lamia / SCY_keto / SCY_alecto):
    ch0: deep steel SCY slate-blue (~48-54%),
    ch1: matte cool battleship-grey carapace + iconic 45-deg asymmetric diagonal wide sash (~22-26%),
    ch2: burnt ochre-amber trailing/double pinstripes & intake cowlings (~2.5-4.5%),
    ch3: bilaterally symmetric dark charcoal mechanical/intake exo-framing (~16-20%),
    ch4: tight symmetric industrial terracotta-rust tactical warning tabs (~0.8-1.6%)."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    name = hull["name"]
    max_dim = max(h, w)
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    # ------------------------------------------------------------------
    # Pass 1: Bilaterally Symmetric Dark Charcoal Mechanical Exo-Framing (ch3)
    # ------------------------------------------------------------------
    c_img = Image.new("L", (W, H), 0)
    cd = ImageDraw.Draw(c_img)

    def c_rect(y0_f: float, y1_f: float) -> None:
        cd.rectangle([0, y0_f * H, W, y1_f * H], fill=255)

    def c_sym_outer(y0_f: float, y1_f: float, inner_frac: float) -> None:
        # inner_frac = fraction from hull edge inward (e.g. 0.22 covers nx_sym >= 0.56)
        cd.rectangle([0, y0_f * H, inner_frac * W, y1_f * H], fill=255)
        cd.rectangle([(1.0 - inner_frac) * W, y0_f * H, W, y1_f * H], fill=255)

    if name == "ora_enlightenment":
        c_rect(0.0, 0.065)
        c_sym_outer(0.22, 0.28, 0.30)
        c_sym_outer(0.45, 0.51, 0.18)
        c_rect(0.89, 1.0)
    elif name == "ora_discernment":
        c_rect(0.0, 0.065)
        c_sym_outer(0.14, 0.26, 0.13)
        c_sym_outer(0.48, 0.55, 0.21)
        c_rect(0.90, 1.0)
    elif name in ("ora_beatitude", "ora_felicity"):
        c_rect(0.0, 0.060)
        c_sym_outer(0.46, 0.54, 0.30)
        c_rect(0.88, 1.0)
    elif name == "ora_revelation":
        c_rect(0.0, 0.065)
        c_sym_outer(0.42, 0.54, 0.11)
        c_rect(0.88, 1.0)
    elif name == "ora_elevation":
        c_rect(0.0, 0.060)
        c_sym_outer(0.07, 0.28, 0.09)
        c_sym_outer(0.36, 0.44, 0.30)
        c_rect(0.87, 1.0)
    elif name in ("ora_harmony", "ora_sanctuary"):
        c_rect(0.0, 0.075)
        c_sym_outer(0.45, 0.56, 0.26)
        c_rect(0.86, 1.0)
    elif name == "ora_communion":
        c_sym_outer(0.0, 0.14, 0.14)
        c_sym_outer(0.44, 0.56, 0.10)
        c_rect(0.82, 1.0)
    elif name == "ora_grace":
        c_rect(0.0, 0.080)
        c_sym_outer(0.38, 0.55, 0.08)
        c_rect(0.82, 1.0)
    elif name in ("ora_ascension", "ora_mirth"):
        c_rect(0.0, 0.12)
        c_sym_outer(0.24, 0.62, 0.08)
        c_rect(0.80, 1.0)
    elif name == "ora_bliss":
        c_rect(0.0, 0.090)
        c_sym_outer(0.48, 0.58, 0.26)
        c_rect(0.84, 1.0)
    else:
        c_rect(0.0, 0.14)
        c_rect(0.78, 1.0)

    w3_geo = np.array(c_img, dtype=np.float32).reshape(h, SS, w, SS).mean(axis=(1, 3)) / 255.0
    w3 = w3_geo.copy()
    if max_dim > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if area < 6:
                continue
            cov = float(w3_geo[sl][pm].mean())
            if area <= total_px * 0.045:
                if cov >= 0.42:
                    w3[sl] = np.where(pm, 1.0, w3[sl])
                elif cov < 0.20:
                    w3[sl] = np.where(pm, 0.0, w3[sl])
            if 8 <= area <= total_px * 0.016:
                mean_ed = float(edge_dist[sl][pm].mean())
                mean_nx = float(nx_sym[sl][pm].mean())
                if mean_ed <= 4.0 and mean_nx >= 0.58:
                    w3[sl] = np.where(pm, 1.0, w3[sl])
        w3 = np.maximum(w3, w3[:, ::-1]) * p_bool.astype(np.float32)
    else:
        w3 = np.maximum(w3, w3[:, ::-1]) * p_bool.astype(np.float32)

    # ------------------------------------------------------------------
    # Pass 2 & 3: Matte Light Battleship-Grey Carapace + 45-deg Diagonal Sash (1) & Burnt Ochre Stripes (2)
    # ------------------------------------------------------------------
    z_arr = np.zeros((H, W), dtype=np.uint8)
    z_img = Image.fromarray(z_arr, mode="L")
    zd = ImageDraw.Draw(z_img)
    cx = W * 0.5
    yy_ss, xx_ss = np.mgrid[0:H, 0:W].astype(np.float32)
    inv_sqrt2 = 0.70710678

    def add_diag_sash(
        y_center_f: float,
        width_px: float,
        trail_ochre_px: float = 4.0,
        tracer_px: float = 0.0,
        lead_ochre_px: float = 0.0,
        gap_px: float = 2.2,
        x_only_starboard: bool = False,
    ) -> None:
        # 45-deg asymmetric sash running port-aft to starboard-bow (SCY_nemeanLion / SCY_corocotta / SCY_lamia!)
        yc = y_center_f * H
        d = ((yy_ss - yc) + (xx_ss - cx)) * inv_sqrt2
        half_w = 0.5 * width_px * SS
        x_ok = (xx_ss >= cx - 0.12 * W) if x_only_starboard else np.ones((H, W), dtype=bool)
        sash_m = (np.abs(d) <= half_w) & x_ok
        z_arr[sash_m] = 1
        if trail_ochre_px > 0.0:
            t_m = (d > half_w) & (d <= half_w + trail_ochre_px * SS) & x_ok
            z_arr[t_m] = 2
            if tracer_px > 0.0:
                g0 = half_w + (trail_ochre_px + gap_px) * SS
                tr_m = (d > g0) & (d <= g0 + tracer_px * SS) & x_ok
                z_arr[tr_m] = 2
        if lead_ochre_px > 0.0:
            l_m = (d < -half_w) & (d >= -half_w - lead_ochre_px * SS) & x_ok
            z_arr[l_m] = 2

    def add_chevron_carapace(
        y_top_f: float,
        y_bot_f: float,
        slope_dy_f: float,
        trail_ochre_px: float = 3.5,
        tracer_px: float = 0.0,
    ) -> None:
        nonlocal z_img, zd
        z_img = Image.fromarray(z_arr, mode="L")
        zd = ImageDraw.Draw(z_img)
        yt, yb = y_top_f * H, y_bot_f * H
        dy = slope_dy_f * W
        tw = trail_ochre_px * SS
        zd.polygon([(cx, yt), (W + 6, yt + dy), (W + 6, yb + dy), (cx, yb), (-6, yb + dy), (-6, yt + dy)], fill=1)
        if trail_ochre_px > 0.0:
            zd.polygon(
                [(cx, yb), (W + 6, yb + dy), (W + 6, yb + dy + tw), (cx, yb + tw), (-6, yb + dy + tw), (-6, yb + dy)],
                fill=2,
            )
            if tracer_px > 0.0:
                off = tw + 2.0 * SS
                ptw = tracer_px * SS
                zd.polygon(
                    [
                        (cx, yb + off), (W + 6, yb + dy + off), (W + 6, yb + dy + off + ptw),
                        (cx, yb + off + ptw), (-6, yb + dy + off + ptw), (-6, yb + dy + off),
                    ],
                    fill=2,
                )
        z_arr[:] = np.array(z_img, dtype=np.uint8)

    def add_sym_bar(y0_f: float, h_px: float, x_start_sym: float = 0.0, x_end_sym: float = 1.0, label: int = 1) -> None:
        y0 = int(round(y0_f * H))
        y1 = min(H, max(y0 + 1, int(round(y0 + h_px * SS))))
        for sign in (1, -1):
            xa = int(round(cx + sign * x_start_sym * cx))
            xb = int(round(cx + sign * x_end_sym * cx))
            x_lo, x_hi = max(0, min(xa, xb)), min(W, max(xa, xb))
            z_arr[max(0, y0):y1, x_lo:x_hi] = label

    is_diag_hull = False
    if name == "ora_enlightenment":
        is_diag_hull = True
        add_diag_sash(0.32, 24.0, trail_ochre_px=5.5, tracer_px=2.2)
        add_diag_sash(0.68, 18.0, trail_ochre_px=5.0, tracer_px=2.0)
        add_sym_bar(0.81, 4.0, x_start_sym=0.52, x_end_sym=1.0, label=1)
    elif name == "ora_discernment":
        is_diag_hull = True
        # Light-grey forward launch-bay carapace + 3.5px ochre bulkhead bar + 45-deg mid-deck sash + aft ticks
        z_arr[int(0.065 * H):int(0.26 * H), :] = 1
        add_sym_bar(0.26, 3.6, x_start_sym=0.0, x_end_sym=1.0, label=2)
        add_diag_sash(0.47, 22.0, trail_ochre_px=5.2, tracer_px=1.8)
        add_sym_bar(0.74, 4.5, x_start_sym=0.40, x_end_sym=1.0, label=1)
        add_sym_bar(0.77, 2.4, x_start_sym=0.45, x_end_sym=1.0, label=2)
    elif name in ("ora_beatitude", "ora_felicity"):
        is_diag_hull = True
        add_diag_sash(0.25, 18.0, trail_ochre_px=4.6)
        add_diag_sash(0.66, 14.0, trail_ochre_px=3.6)
        add_sym_bar(0.81, 4.0, x_start_sym=0.25, x_end_sym=1.0, label=1)
    elif name == "ora_revelation":
        is_diag_hull = True
        add_diag_sash(0.33, 20.0, trail_ochre_px=5.2, lead_ochre_px=2.2)
        add_sym_bar(0.78, 4.0, x_start_sym=0.35, x_end_sym=1.0, label=1)
    elif name == "ora_elevation":
        is_diag_hull = True
        add_chevron_carapace(0.06, 0.305, 0.16, trail_ochre_px=4.6)
        add_diag_sash(0.64, 14.0, trail_ochre_px=3.6)
    elif name in ("ora_harmony", "ora_sanctuary"):
        is_diag_hull = True
        add_diag_sash(0.29, 16.0, trail_ochre_px=4.0)
        add_sym_bar(0.76, 4.5, x_start_sym=0.20, x_end_sym=1.0, label=1)
    elif name == "ora_communion":
        # Twin-hull carrier: matte light-grey inner hangar deck lips + crisp 3px vertical ochre hangar lip pinstripe
        z_arr[int(0.12 * H):int(0.82 * H), int(0.18 * W):int(0.34 * W)] = 1
        z_arr[int(0.12 * H):int(0.82 * H), int(0.66 * W):int(0.82 * W)] = 1
        tw_px = int(round(3.2 * SS))
        z_arr[int(0.12 * H):int(0.82 * H), max(0, int(0.18 * W) - tw_px):int(0.18 * W)] = 2
        z_arr[int(0.12 * H):int(0.82 * H), int(0.82 * W):min(W, int(0.82 * W) + tw_px)] = 2
        add_sym_bar(0.24, 2.8, x_start_sym=0.58, x_end_sym=1.0, label=2)
    elif name == "ora_grace":
        is_diag_hull = True
        add_chevron_carapace(-0.06, 0.18, 0.48, trail_ochre_px=3.8, tracer_px=1.6)
        add_diag_sash(0.64, 12.0, trail_ochre_px=0.0, x_only_starboard=True)
    elif name == "ora_ascension":
        add_chevron_carapace(0.08, 0.31, 0.24, trail_ochre_px=0.0)
        add_sym_bar(0.58, 3.5, x_start_sym=0.55, x_end_sym=1.0, label=1)
        # Signature SCY_alecto symmetrical ochre aft mechanical intake cowlings
        add_sym_bar(0.68, 4.0, x_start_sym=0.56, x_end_sym=0.92, label=2)
    elif name == "ora_mirth":
        add_chevron_carapace(0.08, 0.31, 0.24, trail_ochre_px=0.0)
        add_sym_bar(0.54, 3.5, x_start_sym=0.45, x_end_sym=1.0, label=1)
        add_sym_bar(0.62, 4.2, x_start_sym=0.44, x_end_sym=0.92, label=2)
    elif name == "ora_bliss":
        is_diag_hull = True
        add_diag_sash(0.31, 12.0, trail_ochre_px=3.0)
        add_sym_bar(0.76, 3.5, x_start_sym=0.20, x_end_sym=1.0, label=1)
    else:
        # 4 Fighters
        if name in ("ora_wisdom", "ora_fervor"):
            is_diag_hull = True
            add_diag_sash(0.38, 7.0, trail_ochre_px=2.0)
        else:
            add_chevron_carapace(0.12, 0.34, 0.30, trail_ochre_px=2.0)

    # ------------------------------------------------------------------
    # Pass 4: Tight Bilaterally Symmetric Terracotta-Rust Warning Tabs (ch4, ~0.8-1.6%)
    # ------------------------------------------------------------------
    w4_img = Image.new("L", (W, H), 0)
    w4d = ImageDraw.Draw(w4_img)

    def warn_sym(y0_f: float, y1_f: float, x_start_sym: float, x_end_sym: float) -> None:
        for sign in (1.0, -1.0):
            xa = cx + sign * x_start_sym * cx
            xb = cx + sign * x_end_sym * cx
            w4d.rectangle([min(xa, xb), y0_f * H, max(xa, xb), y1_f * H], fill=255)

    if name == "ora_enlightenment":
        warn_sym(0.215, 0.238, 0.34, 0.56)
        warn_sym(0.760, 0.785, 0.32, 0.54)
    elif name == "ora_discernment":
        warn_sym(0.274, 0.292, 0.44, 0.64)
        warn_sym(0.858, 0.878, 0.54, 0.74)
    elif name in ("ora_beatitude", "ora_felicity"):
        warn_sym(0.490, 0.512, 0.54, 0.82)
    elif name == "ora_revelation":
        warn_sym(0.230, 0.252, 0.64, 0.84)
        warn_sym(0.540, 0.562, 0.64, 0.84)
    elif name == "ora_elevation":
        warn_sym(0.370, 0.392, 0.52, 0.76)
        warn_sym(0.140, 0.160, 0.72, 0.82)
    elif name in ("ora_harmony", "ora_sanctuary"):
        warn_sym(0.505, 0.528, 0.58, 0.82)
    elif name == "ora_communion":
        warn_sym(0.150, 0.185, 0.36, 0.54)
    elif name == "ora_grace":
        warn_sym(0.460, 0.490, 0.58, 0.78)
    elif name in ("ora_ascension", "ora_mirth"):
        warn_sym(0.450, 0.485, 0.64, 0.80)
    elif name == "ora_bliss":
        warn_sym(0.515, 0.545, 0.58, 0.78)
    elif name in ("ora_awareness", "ora_allure"):
        warn_sym(0.480, 0.540, 0.52, 0.68)

    w4 = np.array(w4_img, dtype=np.float32).reshape(h, SS, w, SS).mean(axis=(1, 3)) / 255.0
    w4 = np.maximum(w4, w4[:, ::-1]) * p_bool.astype(np.float32)

    raw_w = labels_to_one_hot_ss(Image.fromarray(z_arr, mode="L"), w, h, n_classes=3)
    w1 = raw_w[1]
    w2 = raw_w[2]

    # Snap small plate slivers on non-diagonal carapace hulls; on capitals/cruisers add subtle bolted-plate depth
    if max_dim > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        if not is_diag_hull:
            for pid, sl in enumerate(objs, 1):
                if sl is None:
                    continue
                pm = plates[sl] == pid
                area = int(pm.sum())
                if 4 <= area <= total_px * 0.035 and float(w2[sl][pm].mean()) < 0.08:
                    dom_light = float(w1[sl][pm].mean()) >= 0.50
                    w1[sl] = np.where(pm, 1.0 if dom_light else 0.0, w1[sl])
        elif max_dim >= 180:
            # SCY layered armor: select compact bolted interior plates stand proud in slate over the diagonal sash
            keep_slate = np.zeros((h, w), dtype=np.float32)
            for pid, sl in enumerate(objs, 1):
                if sl is None:
                    continue
                pm = plates[sl] == pid
                area = int(pm.sum())
                if 14 <= area <= total_px * 0.011:
                    if float(w1[sl][pm].mean()) > 0.45 and float(w2[sl][pm].mean()) < 0.12 and float(edge_dist[sl][pm].mean()) > 5.0:
                        kh = int(round(float(ny[sl][pm].mean()) * 1000.0)) * 29 + int(round(float(nx_sym[sl][pm].mean()) * 100.0)) * 13
                        if (kh % 4) == 0:
                            keep_slate[sl] = np.where(pm, 1.0, keep_slate[sl])
            w1 = w1 * (1.0 - keep_slate)

    # Crisp panel-seam break on burnt ochre & terracotta warning markings; dark charcoal mechanical bays stay clean
    seam_break = smoothstep(105.0, 175.0, panel_crop.astype(np.float32))
    w4 = np.clip(w4 * (0.65 + 0.35 * seam_break), 0.0, 1.0)
    w3 = w3 * (1.0 - w4)
    w2 = np.clip(w2 * (0.58 + 0.42 * seam_break), 0.0, 1.0) * (1.0 - w3 * 0.90) * (1.0 - w4)
    w1 = np.clip(w1, 0.0, 1.0) * (1.0 - w2) * (1.0 - w3 * 0.90) * (1.0 - w4)
    w0 = np.clip(1.0 - w1 - w2 - w3 - w4, 0.0, 1.0)
    return np.stack([w0, w1, w2, w3, w4], axis=0).astype(np.float32)


ANATOMY_PATTERN_GENERATORS = {
    "ora_fractal_asym": gen_ora_fractal_asym,
    "obsidian_dazzle": gen_obsidian_dazzle,
    "vernal_bloom": gen_vernal_bloom,
    "solstice_maritime": gen_solstice_maritime,
    "equinox_aggressor": gen_equinox_aggressor,
    "boreal_digital": gen_boreal_digital,
    "diable_stripe": gen_diable_stripe,
    "scy_aerospace": gen_scy_aerospace,
}

PATTERN_GENERATORS = {
    "ora_fractal_asym": gen_ora_fractal_asym,
    "obsidian_dazzle": gen_obsidian_dazzle,
    "vernal_bloom": gen_vernal_bloom,
    "solstice_maritime": gen_solstice_maritime,
    "equinox_aggressor": gen_equinox_aggressor,
    "boreal_digital": gen_boreal_digital,
    "diable_stripe": gen_diable_stripe,
    "scy_aerospace": gen_scy_aerospace,
    "solid_weathered": gen_solid_weathered,
}


def build_pattern_weights(
    pattern_name: str,
    sheet_shape: tuple[int, int],
    hulls: list[dict],
    seed: int,
    hull_mask: np.ndarray | None = None,
    unpainted_mask: np.ndarray | None = None,
    panel_l: np.ndarray | None = None,
    highlight_l: np.ndarray | None = None,
) -> np.ndarray:
    H, W = sheet_shape
    n_ch = 5 if pattern_name == "scy_aerospace" else 3
    weights = np.zeros((n_ch, H, W), dtype=np.float32)
    weights[0] = 1.0
    gen_fn = PATTERN_GENERATORS[pattern_name]
    is_anat = pattern_name in ANATOMY_PATTERN_GENERATORS
    wants_hi = pattern_name in ("equinox_aggressor", "boreal_digital")
    for i, hull in enumerate(hulls):
        x0, y0, x1, y1 = hull["bbox"]
        rng = np.random.default_rng(seed * 3137 + i * 9103)
        if is_anat:
            assert hull_mask is not None and unpainted_mask is not None and panel_l is not None
            hc = hull_mask[y0:y1, x0:x1]
            pc = ((hull_mask[y0:y1, x0:x1] > 127) & (unpainted_mask[y0:y1, x0:x1] > 127)).astype(np.uint8) * 255
            pl = panel_l[y0:y1, x0:x1]
            if wants_hi:
                hi_c = highlight_l[y0:y1, x0:x1] if highlight_l is not None else None
                weights[:, y0:y1, x0:x1] = gen_fn(hull, rng, hc, pc, pl, hi_c)
            else:
                weights[:, y0:y1, x0:x1] = gen_fn(hull, rng, hc, pc, pl)
        else:
            weights[:, y0:y1, x0:x1] = gen_fn(hull, rng)
    return weights


def build_flight_deck_mask(
    base_rgba: np.ndarray,
    hull_mask: np.ndarray,
    unpainted_mask: np.ndarray,
    lights_rgba: np.ndarray,
) -> np.ndarray:
    """Surgically isolate the 11 carrier flight-deck bays with zero armor/spine overlap."""
    in_hull = hull_mask > 127
    unp = in_hull & (unpainted_mask < 127)
    rgb = base_rgba[..., :3].astype(np.float32)
    r, g, b = rgb[..., 0], rgb[..., 1], rgb[..., 2]
    b_lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
    b_chr = rgb.max(axis=2) - rgb.min(axis=2)

    is_marking = (b_lum < 95.0) & (r > b + 6.0) & (g > b + 6.0) & (np.abs(r - g) < 16.0)
    deck_mat = unp & (((b_lum < 76.0) & (b_chr < 24.0)) | is_marking)

    lbl_l, _ = ndimage.label(in_hull & (lights_rgba[..., 3] > 0))
    counts_l = np.bincount(lbl_l.ravel())
    big_ids = np.where(counts_l >= 200)[0]
    big_ids = big_ids[big_ids > 0]
    big_l = np.isin(lbl_l, big_ids)

    deck_core = ndimage.binary_erosion(deck_mat, structure=np.ones((3, 3), dtype=bool))
    lbl_c, n_c = ndimage.label(deck_core)
    kept_core = np.zeros_like(deck_core)
    if n_c > 0:
        for cid, sl in enumerate(ndimage.find_objects(lbl_c), 1):
            if sl is None:
                continue
            comp = lbl_c[sl] == cid
            ov = int((comp & big_l[sl]).sum())
            if ov >= 25 and (ov / max(int(comp.sum()), 1)) >= 0.35:
                kept_core[sl] |= comp

    cross = np.array([[0, 1, 0], [1, 1, 1], [0, 1, 0]], dtype=bool)
    deck_mask = ndimage.binary_dilation(kept_core, structure=np.ones((3, 3), dtype=bool)) & deck_mat
    deck_mask |= ndimage.binary_dilation(deck_mask, structure=cross) & big_l & deck_mat
    return ndimage.binary_fill_holes(deck_mask) & unp & (b_lum < 110.0)


def lift_flight_decks_diffuse(
    base_rgb: np.ndarray,
    deck_mask: np.ndarray,
    hull_mask: np.ndarray,
    target_p50: float = 52.0,
    max_gain: float = 1.45,
) -> tuple[np.ndarray, np.ndarray]:
    """Per-carrier black-anchored proportional diffuse lift inside flight decks."""
    out_rgb = base_rgb.copy()
    glow_boost = np.ones(deck_mask.shape, dtype=np.float32)
    if target_p50 <= 0.0 or not deck_mask.any():
        return out_rgb, glow_boost

    b_lum = 0.2126 * base_rgb[..., 0] + 0.7152 * base_rgb[..., 1] + 0.0722 * base_rgb[..., 2]
    w_black = smoothstep(10.0, 26.0, b_lum)
    w_hi = 1.0 - 0.50 * smoothstep(65.0, 105.0, b_lum)

    lbl_h, _ = ndimage.label(hull_mask > 127)
    for hid, sl in enumerate(ndimage.find_objects(lbl_h), 1):
        if sl is None:
            continue
        dm = deck_mask[sl] & (lbl_h[sl] == hid)
        if dm.sum() < 20:
            continue
        med_i = float(np.median(b_lum[sl][dm]))
        if med_i <= 1.0:
            continue
        g_i = float(np.clip(target_p50 / med_i, 1.0, max_gain))
        scale = np.where(dm, 1.0 + (g_i - 1.0) * w_black[sl] * w_hi[sl], 1.0)
        out_rgb[sl] = np.clip(out_rgb[sl] * scale[..., None], 0.0, 255.0)
        glow_boost[sl] = np.where(dm, 1.0 + 0.20 * (g_i - 1.0), glow_boost[sl])

    return out_rgb, glow_boost


def extract_hull_decal_mask(raw_base_rgb: np.ndarray, paintable_bool: np.ndarray) -> np.ndarray:
    """Detect off-tone hull markings/stencils/LEDs baked inside paintable armor."""
    r, g, b = raw_base_rgb[..., 0], raw_base_rgb[..., 1], raw_base_rgb[..., 2]
    mx, mn = raw_base_rgb.max(axis=2), raw_base_rgb.min(axis=2)
    chroma = mx - mn
    sat = np.where(mx > 1e-4, chroma / np.maximum(mx, 1e-4), 0.0)

    hue = np.zeros_like(mx)
    m_r = (chroma > 1e-4) & (mx == r)
    m_g = (chroma > 1e-4) & (mx == g) & (~m_r)
    m_b = (chroma > 1e-4) & (mx == b) & (~m_r) & (~m_g)
    hue[m_r] = (60.0 * ((g[m_r] - b[m_r]) / chroma[m_r])) % 360.0
    hue[m_g] = (60.0 * ((b[m_g] - r[m_g]) / chroma[m_g]) + 120.0) % 360.0
    hue[m_b] = (60.0 * ((r[m_b] - g[m_b]) / chroma[m_b]) + 240.0) % 360.0

    core = paintable_bool & (sat > 0.35) & (chroma > 25.0)
    if not core.any():
        return np.zeros(mx.shape, dtype=np.float32)
    ang_rad = np.radians(hue[core])
    main_h = float(np.degrees(math.atan2(float(np.sin(ang_rad).mean()), float(np.cos(ang_rad).mean())))) % 360.0
    hue_diff = np.abs(((hue - main_h + 180.0) % 360.0) - 180.0)
    return smoothstep(18.0, 32.0, hue_diff) * smoothstep(12.0, 24.0, chroma) * paintable_bool.astype(np.float32)


def build_plate_variation(
    hull_mask: np.ndarray,
    unpainted_mask: np.ndarray,
    panel_l: np.ndarray,
    seed: int = 42,
    val_amp: float = 0.065,
    warm_amp: float = 0.035,
) -> tuple[np.ndarray, np.ndarray]:
    """Per-armor-plate subtle value & temperature variation bounded by panel seams."""
    H, W = hull_mask.shape
    paintable = (hull_mask > 127) & (unpainted_mask > 127)
    interior = paintable & (panel_l > 175)
    lbl, n = ndimage.label(interior)
    rng = np.random.default_rng(seed)
    val_map = np.zeros((H, W), dtype=np.float32)
    warm_map = np.zeros((H, W), dtype=np.float32)
    if n > 0:
        vals = rng.uniform(-val_amp, val_amp, size=n + 1).astype(np.float32)
        warms = rng.uniform(-warm_amp, warm_amp, size=n + 1).astype(np.float32)
        vals[0] = 0.0
        warms[0] = 0.0
        val_map = vals[lbl]
        warm_map = warms[lbl]
    val_map = ndimage.gaussian_filter(val_map, sigma=0.7)
    warm_map = ndimage.gaussian_filter(warm_map, sigma=0.7)
    return val_map, warm_map


def _build_bridge_mask(shape: tuple[int, int], hulls: list[dict] | None) -> np.ndarray:
    """Soft-feathered mask isolating ORA's white command bridge islands so dark oiled spines keep bright bridges."""
    mask = np.zeros(shape, dtype=np.float32)
    for hull in hulls or []:
        box = ORA_BRIDGE_BOXES.get(hull["name"])
        if box is None:
            continue
        x0, y0, x1, y1 = hull["bbox"]
        hw, hh = max(x1 - x0, 1), max(y1 - y0, 1)
        bx0 = x0 + int(round(box[0] * hw))
        by0 = y0 + int(round(box[1] * hh))
        bx1 = x0 + int(round(box[2] * hw))
        by1 = y0 + int(round(box[3] * hh))
        mask[max(0, by0):min(shape[0], by1), max(0, bx0):min(shape[1], bx1)] = 1.0
    if mask.any():
        mask = np.clip(ndimage.gaussian_filter(mask, sigma=1.2), 0.0, 1.0)
    return mask


def _find_clean_patch_center(
    valid_mask: np.ndarray,
    radius_y: int,
    radius_x: int,
    target_ny: float,
    target_nx: float,
    ny: np.ndarray,
    nx_sym: np.ndarray,
) -> tuple[int, int] | None:
    """Find the cleanest flat-interior pixel whose full (2*ry+1)x(2*rx+1) box sits inside valid_mask."""
    if not valid_mask.any():
        return None
    clean = ndimage.minimum_filter(valid_mask.astype(np.uint8), size=(2 * radius_y + 1, 2 * radius_x + 1)) > 0
    ys, xs = np.where(clean)
    if len(ys) == 0:
        return None
    score = (ny[ys, xs] - target_ny) ** 2 + 0.55 * (nx_sym[ys, xs] - target_nx) ** 2
    idx = int(np.argmin(score))
    return int(ys[idx]), int(xs[idx])


def _apply_diable_pat_details(
    pat_rgb: np.ndarray,
    pattern_weights: np.ndarray,
    hull_mask: np.ndarray,
    unpainted_mask: np.ndarray,
    panel_l: np.ndarray,
    hulls: list[dict] | None,
    weather_seed: int,
) -> np.ndarray:
    """Authentic Diable Avionics surface detailing: 4-step edge->center elevation darkening, discrete brick-maroon
    vs terracotta plate stepping, stern exhaust-soot patina, and symmetric DA micro-decals & flank radiator slits."""
    H, W = hull_mask.shape
    out = pat_rgb.copy()

    for hull in hulls or []:
        x0, y0, x1, y1 = hull["bbox"]
        hc = hull_mask[y0:y1, x0:x1]
        pc = ((hc > 127) & (unpainted_mask[y0:y1, x0:x1] > 127)).astype(np.uint8) * 255
        pl = panel_l[y0:y1, x0:x1]
        hh, hw = hc.shape
        max_dim = max(hh, hw)
        p_bool = pc > 127
        if not p_bool.any():
            continue

        ny, nx_sym, edge_dist, _ = _hull_anatomy_fields(hc, pc)
        w0_c = pattern_weights[0, y0:y1, x0:x1]
        w1_c = pattern_weights[1, y0:y1, x0:x1]
        w2_c = pattern_weights[2, y0:y1, x0:x1]
        pat_c = out[y0:y1, x0:x1].copy()

        # 1) 4-step edge-to-center sculptural elevation darkening + dove-mauve outer bevel on white stripes
        ed_r = 0.64 + 0.36 * smoothstep(1.5, 11.5, edge_dist)
        ed_w = 0.74 + 0.26 * smoothstep(2.0, 10.0, edge_dist)
        ed_d = 0.86 + 0.14 * smoothstep(1.5, 8.0, edge_dist)
        pat_c = pat_c * (w0_c * ed_r + w1_c * ed_d + w2_c * ed_w)[..., None]
        mauve_w = (1.0 - smoothstep(2.0, 7.5, edge_dist)) * w2_c
        pat_c = pat_c + mauve_w[..., None] * np.array([-4.0, -2.0, 2.0], dtype=np.float32).reshape(1, 1, 3)

        # 2) 2-tier bilaterally symmetric brick-maroon (0.78x) vs warm terracotta (1.10x) discrete plate stepping
        plates, n_plates = _segment_armor_plates(pc, pl)
        total_px = max(int(p_bool.sum()), 1)
        if max_dim > 70 and n_plates > 0:
            step_map = np.ones((hh, hw), dtype=np.float32)
            objs = ndimage.find_objects(plates)
            for pid, sl in enumerate(objs, 1):
                if sl is None:
                    continue
                pm = plates[sl] == pid
                area = int(pm.sum())
                if 10 <= area <= total_px * 0.048 and float(w0_c[sl][pm].mean()) > 0.72:
                    mean_ny = float(ny[sl][pm].mean())
                    mean_nx = float(nx_sym[sl][pm].mean())
                    mean_ed = float(edge_dist[sl][pm].mean())
                    kh = int(round(mean_ny * 100.0)) * 31 + int(round(mean_nx * 100.0)) * 17
                    if (mean_ed < 8.5 and (kh % 3) == 0) or (kh % 10) in (0, 1):
                        step_map[sl] = np.where(pm, 0.78, step_map[sl])
                    elif mean_ed >= 8.0 and (kh % 9) in (3, 4):
                        step_map[sl] = np.where(pm, 1.10, step_map[sl])
            step_sym = np.where(step_map != 1.0, step_map, step_map[:, ::-1])
            pat_c = pat_c * (1.0 + (step_sym - 1.0) * w0_c)[..., None]

        # 3) Smooth stern exhaust-soot patina (ny = 0.78 -> 1.00, -18%)
        soot = smoothstep(0.78, 0.98, ny) * (0.65 + 0.35 * (1.0 - nx_sym))
        pat_c = pat_c * (1.0 - 0.18 * soot[..., None]) + soot[..., None] * np.array([-6.0, -4.0, -3.0], dtype=np.float32).reshape(1, 1, 3)

        # 4) Programmatic DA Micro-Decals & Flank Radiator Slit Ladders (strictly inside flat panel interiors)
        if max_dim >= 120:
            half_x = hw // 2
            port_mask = np.zeros((hh, hw), dtype=bool)
            port_mask[:, :max(half_x - 2, 1)] = True

            def _put_sym(cy: int, cx_p: int, dy: int, dx: int, col: np.ndarray | float, mode: str = "set") -> None:
                for px_c, sx in ((cx_p, 1), (hw - 1 - cx_p, -1)):
                    yy_i, xx_i = cy + dy, px_c + sx * dx
                    if 0 <= yy_i < hh and 0 <= xx_i < hw and p_bool[yy_i, xx_i] and pl[yy_i, xx_i] > 168:
                        if mode == "mul":
                            pat_c[yy_i, xx_i] = pat_c[yy_i, xx_i] * col
                        elif mode == "add":
                            pat_c[yy_i, xx_i] = np.clip(pat_c[yy_i, xx_i] + col, 0.0, 255.0)
                        else:
                            pat_c[yy_i, xx_i] = col

            # Stamp 1: Opposing-triangle hourglass (><, 7x7, dark oxblood 0.50x) on bow red shoulder plate
            bow_red = port_mask & p_bool & (pl > 182) & (edge_dist >= 5.0) & (w0_c > 0.85) & (ny >= 0.05) & (ny <= 0.20)
            c1 = _find_clean_patch_center(bow_red, 3, 3, 0.11, 0.48, ny, nx_sym)
            if c1 is not None:
                cy1, cx1 = c1
                for dy in range(-3, 4):
                    span = abs(dy)
                    for dx in range(-3, -span):
                        _put_sym(cy1, cx1, dy, dx, 0.50, mode="mul")
                    for dx in range(span + 1, 4):
                        _put_sym(cy1, cx1, dy, dx, 0.50, mode="mul")
                # Center pinch dots
                _put_sym(cy1, cx1, 0, -1, 0.55, mode="mul")
                _put_sym(cy1, cx1, 0, 1, 0.55, mode="mul")

            # Stamp 2: Opposing-triangle split-square (Z-box, 6x6, hull red) inside primary white stripe
            white_flat = port_mask & p_bool & (pl > 190) & (edge_dist >= 5.0) & (w2_c > 0.86)
            c2 = _find_clean_patch_center(white_flat, 3, 3, 0.34, 0.52, ny, nx_sym)
            if c2 is not None:
                cy2, cx2 = c2
                z_red = np.array([154.0, 68.0, 64.0], dtype=np.float32)
                for dy in range(-2, 4):
                    for dx in range(-2, 4):
                        # Two opposing right-triangles separated by crisp 1px diagonal white gap (dx + dy == 1)
                        if (dx + dy) != 1:
                            _put_sym(cy2, cx2, dy, dx, z_red, mode="set")

            # Stamp 3: 3-slash diagonal micro-louvers (///, 1x4 at 45 deg, rose-taupe 0.73x) inside broad white stripe
            louver_valid = white_flat.copy()
            if c2 is not None:
                yy_g, xx_g = np.mgrid[0:hh, 0:hw]
                louver_valid &= ((yy_g - c2[0]) ** 2 + (xx_g - c2[1]) ** 2) >= 169
            c3 = _find_clean_patch_center(louver_valid, 3, 4, 0.65, 0.52, ny, nx_sym)
            if c3 is None:
                c3 = _find_clean_patch_center(louver_valid, 3, 4, 0.16, 0.52, ny, nx_sym)
            if c3 is not None:
                cy3, cx3 = c3
                for k in (-2, 0, 2):
                    for t in range(-1, 3):
                        _put_sym(cy3, cx3, t, t + k, 0.73, mode="mul")

            # Capitals & cruisers only: Stamp 4 (3-dot inspection triangles) & Stamp 5 (flank radiator slit ladders)
            if max_dim >= 260:
                for y_lo, y_hi, ty in ((0.42, 0.56, 0.49), (0.60, 0.75, 0.67)):
                    mid_red = port_mask & p_bool & (pl > 186) & (edge_dist >= 6.0) & (w0_c > 0.85) & (ny >= y_lo) & (ny <= y_hi)
                    c4 = _find_clean_patch_center(mid_red, 2, 2, ty, 0.46, ny, nx_sym)
                    if c4 is not None:
                        cy4, cx4 = c4
                        for dy, dx in ((-2, 0), (-2, 1), (1, -2), (1, -1), (1, 1), (1, 2)):
                            _put_sym(cy4, cx4, dy, dx, 0.52, mode="mul")

                slit_dark = np.array([32.0, 22.0, 20.0], dtype=np.float32)
                for y_lo, y_hi, ty in ((0.22, 0.34, 0.27), (0.58, 0.71, 0.64)):
                    flank_ok = (
                        port_mask & p_bool & (pl > 170)
                        & (edge_dist >= 3.0) & (edge_dist <= 8.0)
                        & (w2_c < 0.20) & (ny >= y_lo) & (ny <= y_hi)
                    )
                    c5 = _find_clean_patch_center(flank_ok, 4, 2, ty, 0.78, ny, nx_sym)
                    if c5 is not None:
                        cy5, cx5 = c5
                        for dy in (-3, -1, 1, 3):
                            for dx in (-1, 0, 1, 2):
                                _put_sym(cy5, cx5, dy, dx, slit_dark, mode="set")
                                _put_sym(cy5, cx5, dy + 1, dx, 14.0, mode="add")

        out[y0:y1, x0:x1] = np.clip(pat_c, 0.0, 255.0)

    # Subtle gritty forged-metal micro-speckle
    drng = np.random.default_rng(weather_seed + 709)
    grit = _value_noise_2d(H, W, 2, drng)
    return np.clip(out * (1.0 + 0.038 * grit[..., None]), 0.0, 255.0)


def _apply_scy_pat_details(
    pat_rgb: np.ndarray,
    pattern_weights: np.ndarray,
    hull_mask: np.ndarray,
    unpainted_mask: np.ndarray,
    panel_l: np.ndarray,
    hulls: list[dict] | None,
    weather_seed: int,
) -> np.ndarray:
    """SCY Nation aerospace detailing: 1px machined hairline borders on ochre/grey markings, matte aerospace grain,
    symmetric flank cooling louver slit banks, and terracotta micro warning ticks."""
    H, W = hull_mask.shape
    out = pat_rgb.copy()

    w1_2d = pattern_weights[1]
    w2_2d = pattern_weights[2]
    w3_2d = pattern_weights[3] if pattern_weights.shape[0] >= 4 else np.zeros((H, W), dtype=np.float32)

    # 1) Crisp 1px machined hairline seams along ochre stripes (0.74x) and light-grey sash/carapace edges (0.86x)
    w2_edge = np.clip(ndimage.maximum_filter(w2_2d, size=3) - ndimage.minimum_filter(w2_2d, size=3), 0.0, 1.0)
    w1_edge = np.clip(ndimage.maximum_filter(w1_2d, size=3) - ndimage.minimum_filter(w1_2d, size=3), 0.0, 1.0)
    out = out * (1.0 - 0.26 * (w2_edge * (1.0 - w2_2d))[..., None])
    out = out * (1.0 - 0.14 * (w1_edge * (1.0 - w1_2d) * (1.0 - w2_2d))[..., None])

    # 2) Sleek matte aerospace micro-grain (slightly grittier on dark charcoal composite bays)
    srng = np.random.default_rng(weather_seed + 811)
    grain = _value_noise_2d(H, W, 2, srng)
    grain_amp = 0.030 + 0.015 * w3_2d
    out = np.clip(out * (1.0 + (grain * grain_amp)[..., None]), 0.0, 255.0)

    # 3) Symmetric flank cooling louver slit banks + crisp terracotta micro warning ticks
    slit_col = np.array([24.0, 28.0, 33.0], dtype=np.float32)
    tick_col = np.array([146.0, 56.0, 46.0], dtype=np.float32)
    for hull in hulls or []:
        x0, y0, x1, y1 = hull["bbox"]
        hc = hull_mask[y0:y1, x0:x1]
        pc = ((hc > 127) & (unpainted_mask[y0:y1, x0:x1] > 127)).astype(np.uint8) * 255
        pl = panel_l[y0:y1, x0:x1]
        hh, hw = hc.shape
        max_dim = max(hh, hw)
        p_bool = pc > 127
        if max_dim < 110 or not p_bool.any():
            continue

        ny, nx_sym, edge_dist, _ = _hull_anatomy_fields(hc, pc)
        w2_c = pattern_weights[2, y0:y1, x0:x1]
        w4_c = pattern_weights[4, y0:y1, x0:x1] if pattern_weights.shape[0] >= 5 else np.zeros((hh, hw), dtype=np.float32)
        pat_c = out[y0:y1, x0:x1].copy()

        port_mask = np.zeros((hh, hw), dtype=bool)
        port_mask[:, :max(hw // 2 - 2, 1)] = True

        def _put_sym_scy(cy: int, cx_p: int, dy: int, dx: int, col: np.ndarray | float, mode: str = "set") -> None:
            for px_c, sx in ((cx_p, 1), (hw - 1 - cx_p, -1)):
                yy_i, xx_i = cy + dy, px_c + sx * dx
                if 0 <= yy_i < hh and 0 <= xx_i < hw and p_bool[yy_i, xx_i] and pl[yy_i, xx_i] > 168:
                    if mode == "add":
                        pat_c[yy_i, xx_i] = np.clip(pat_c[yy_i, xx_i] + col, 0.0, 255.0)
                    else:
                        pat_c[yy_i, xx_i] = col

        # Cooling louver banks (3-4 parallel 1x4px recessed dark slits + 1px bottom catch-lip)
        louver_bands = [(0.36, 0.50, 0.43), (0.71, 0.84, 0.77)]
        if max_dim >= 380:
            louver_bands.insert(0, (0.15, 0.25, 0.20))
        n_slits = 4 if max_dim >= 240 else 3
        slit_ys = (-3, -1, 1, 3) if n_slits == 4 else (-2, 0, 2)
        for y_lo, y_hi, ty in louver_bands:
            ok = (
                port_mask & p_bool & (pl > 170)
                & (edge_dist >= 3.0) & (edge_dist <= 9.5)
                & (w2_c < 0.20) & (w4_c < 0.20) & (ny >= y_lo) & (ny <= y_hi)
            )
            c = _find_clean_patch_center(ok, 4, 2, ty, 0.76, ny, nx_sym)
            if c is not None:
                cy_s, cx_s = c
                for dy in slit_ys:
                    for dx in (-1, 0, 1, 2):
                        _put_sym_scy(cy_s, cx_s, dy, dx, slit_col, mode="set")
                        _put_sym_scy(cy_s, cx_s, dy + 1, dx, 18.0, mode="add")

        # Crisp bilaterally symmetric 2x1 / 2x2 terracotta micro warning dots along corners & waist steps
        dot_bands = [(0.13, 0.23, 0.18, 0.52), (0.52, 0.62, 0.57, 0.45)]
        if max_dim >= 260:
            dot_bands.append((0.76, 0.85, 0.80, 0.54))
        for y_lo, y_hi, ty, tx in dot_bands:
            ok_d = (
                port_mask & p_bool & (pl > 185)
                & (edge_dist >= 4.0) & (w2_c < 0.25) & (w4_c < 0.20)
                & (ny >= y_lo) & (ny <= y_hi)
            )
            cd = _find_clean_patch_center(ok_d, 2, 2, ty, tx, ny, nx_sym)
            if cd is not None:
                cy_d, cx_d = cd
                for dx in (0, 1):
                    _put_sym_scy(cy_d, cx_d, 0, dx, tick_col, mode="set")
                    if max_dim >= 260:
                        _put_sym_scy(cy_d, cx_d, 1, dx, tick_col, mode="set")

        out[y0:y1, x0:x1] = np.clip(pat_c, 0.0, 255.0)
    return out


def composite_ora_weathered(
    base_rgba: np.ndarray,
    hull_mask: np.ndarray,
    unpainted_mask: np.ndarray,
    panel_l: np.ndarray,
    highlight_l: np.ndarray,
    lights_rgba: np.ndarray,
    pattern_weights: np.ndarray,
    palette: dict[str, tuple[int, int, int]],
    hulls: list[dict] | None = None,
    decal_ref_rgb: np.ndarray | None = None,
    stencil_rgb: tuple[int, int, int] | None = None,
    lights_rgb: tuple[int, int, int] | None = None,
    weather_seed: int = 101,
    panel_opacity: float = 0.56,
    line_border_boost: float = 0.0,
    highlight_opacity: float = 0.35,
    deck_target_lum: float = 52.0,
    plate_val_amp: float = 0.065,
    plate_warm_amp: float = 0.035,
    spine_gunmetal: float = 0.0,
    detail_style: str | None = None,
) -> np.ndarray:
    """6-layer ORA template composite with per-plate depth, cool shadow floor, bevel-preserve v2, and Screen lights."""
    H, W = hull_mask.shape
    raw_base_rgb = base_rgba[..., :3].astype(np.float32)
    base_a = base_rgba[..., 3:4].astype(np.float32) / 255.0
    d_ref = raw_base_rgb if decal_ref_rgb is None else decal_ref_rgb

    deck_mask = build_flight_deck_mask(base_rgba, hull_mask, unpainted_mask, lights_rgba)
    base_rgb, deck_glow_boost = lift_flight_decks_diffuse(
        raw_base_rgb, deck_mask, hull_mask, target_p50=deck_target_lum, max_gain=1.45
    )

    # Optional oiled-gunmetal toning on unpainted mechanical decking (preserves white command bridges!)
    if spine_gunmetal > 0.0:
        unp_mech = (hull_mask > 127) & (unpainted_mask < 127) & (~deck_mask)
        if unp_mech.any():
            u_lum = 0.2126 * base_rgb[..., 0] + 0.7152 * base_rgb[..., 1] + 0.0722 * base_rgb[..., 2]
            if detail_style == "diable":
                # Diable Avionics DNA: dark oiled charcoal-bronze mechanical spine + isolated bright ivory bridge island
                bridge_m = _build_bridge_mask((H, W), hulls)
                u01 = np.clip(base_rgb / 255.0, 0.0, 1.0)
                oiled = np.power(u01, 1.38) * np.array([0.66, 0.61, 0.56], dtype=np.float32).reshape(1, 1, 3) * 255.0
                spec_keep = 0.35 * smoothstep(195.0, 225.0, u_lum)[..., None]
                oiled = oiled * (1.0 - spec_keep) + base_rgb * spec_keep
                oiled = np.maximum(oiled, np.array([20.0, 17.0, 16.0], dtype=np.float32).reshape(1, 1, 3))
                ivory_bridge = np.clip(base_rgb * np.array([1.04, 1.03, 1.00], dtype=np.float32).reshape(1, 1, 3), 0.0, 250.0)
                bm3 = bridge_m[..., None]
                target_spine = oiled * (1.0 - bm3) + ivory_bridge * bm3
                unp_w = unp_mech.astype(np.float32)[..., None]
                base_rgb = base_rgb * (1.0 - unp_w) + target_spine * unp_w
            elif detail_style in ("scy", "boreal"):
                # Cool oiled graphite/polar-slate machinery + bright matte-white command bridge island
                bridge_m = _build_bridge_mask((H, W), hulls)
                keep_bridge = smoothstep(178.0, 224.0, u_lum)
                tone_w = (unp_mech.astype(np.float32) * (1.0 - bridge_m) * (1.0 - 0.78 * keep_bridge))[..., None]
                oil_mul = np.array(
                    [1.0 - 1.08 * spine_gunmetal, 1.0 - 0.96 * spine_gunmetal, 1.0 - 0.84 * spine_gunmetal],
                    dtype=np.float32,
                ).reshape(1, 1, 3)
                toned_spine = np.maximum(
                    np.clip(base_rgb * oil_mul, 0.0, 255.0),
                    np.array([18.0, 20.0, 23.0], dtype=np.float32).reshape(1, 1, 3),
                )
                base_rgb = base_rgb * (1.0 - tone_w) + toned_spine * tone_w
            elif detail_style == "equinox":
                # Subtle warm smoked-bronze spine harmonization while keeping ORA's bright silver spine & ivory bridges luminous
                bridge_m = _build_bridge_mask((H, W), hulls)
                keep_bridge = smoothstep(175.0, 222.0, u_lum)
                tone_w = (unp_mech.astype(np.float32) * (1.0 - bridge_m) * (1.0 - 0.78 * keep_bridge))[..., None]
                oil_mul = np.array(
                    [1.0 - 0.72 * spine_gunmetal, 1.0 - 0.96 * spine_gunmetal, 1.0 - 1.16 * spine_gunmetal],
                    dtype=np.float32,
                ).reshape(1, 1, 3)
                toned_spine = np.maximum(
                    np.clip(base_rgb * oil_mul, 0.0, 255.0),
                    np.array([20.0, 17.0, 15.0], dtype=np.float32).reshape(1, 1, 3),
                )
                base_rgb = base_rgb * (1.0 - tone_w) + toned_spine * tone_w
            else:
                keep_bridge = smoothstep(188.0, 232.0, u_lum)
                tone_w = (unp_mech.astype(np.float32) * (1.0 - 0.65 * keep_bridge))[..., None]
                warm_oil = np.array(
                    [1.0 - 0.78 * spine_gunmetal, 1.0 - 0.96 * spine_gunmetal, 1.0 - 1.12 * spine_gunmetal],
                    dtype=np.float32,
                ).reshape(1, 1, 3)
                toned_spine = np.clip(base_rgb * warm_oil, 0.0, 255.0)
                base_rgb = base_rgb * (1.0 - tone_w) + toned_spine * tone_w

    hull_f = hull_mask.astype(np.float32) / 255.0
    unp_f = unpainted_mask.astype(np.float32) / 255.0
    paint_alpha = (hull_f * unp_f)[..., None]

    # Always detect the 137 baked hull stencils from chromatic reference (so black/white base templates keep stencils)
    decal_w = extract_hull_decal_mask(d_ref, (hull_f * unp_f) > 0.5)[..., None]
    eff_paint_alpha = paint_alpha * (1.0 - decal_w)

    if stencil_rgb is not None and (decal_w > 0.2).any():
        d_lum = 0.2126 * d_ref[..., 0] + 0.7152 * d_ref[..., 1] + 0.0722 * d_ref[..., 2]
        d_sel = decal_w[..., 0] > 0.35
        d_med = float(np.median(d_lum[d_sel])) if d_sel.any() else 120.0
        d_ratio = np.clip(0.60 + 0.52 * (d_lum / max(d_med, 1.0)), 0.60, 1.25)[..., None]
        s_col = np.array(stencil_rgb, dtype=np.float32).reshape(1, 1, 3)
        stenciled = np.clip(s_col * d_ratio, 0.0, 250.0)
        keep_bright = (d_lum > 220.0)[..., None]
        retinted = np.where(keep_bright, raw_base_rgb, stenciled)
        base_rgb = base_rgb * (1.0 - decal_w) + retinted * decal_w

    w0, w1, w2 = pattern_weights[0][..., None], pattern_weights[1][..., None], pattern_weights[2][..., None]
    c0 = np.array(palette["base"], dtype=np.float32).reshape(1, 1, 3)
    c1 = np.array(palette["dark"], dtype=np.float32).reshape(1, 1, 3)
    c2 = np.array(palette["accent"], dtype=np.float32).reshape(1, 1, 3)
    pat_rgb = w0 * c0 + w1 * c1 + w2 * c2
    if pattern_weights.shape[0] >= 5:
        c3 = np.array(palette["charcoal"], dtype=np.float32).reshape(1, 1, 3)
        c4 = np.array(palette["warning"], dtype=np.float32).reshape(1, 1, 3)
        pat_rgb = pat_rgb + pattern_weights[3][..., None] * c3 + pattern_weights[4][..., None] * c4

    # Per-armor-plate subtle tonal & color-temperature variation (breaks flat digital fill cleanly inside seams)
    plate_val, plate_warm = build_plate_variation(
        hull_mask, unpainted_mask, panel_l, seed=weather_seed + 17, val_amp=plate_val_amp, warm_amp=plate_warm_amp
    )
    pat_rgb = pat_rgb * (1.0 + plate_val[..., None])
    pat_rgb = np.clip(
        pat_rgb + plate_warm[..., None] * np.array([18.0, 6.0, -14.0], dtype=np.float32).reshape(1, 1, 3),
        0.0,
        255.0,
    )

    # Style-specific architectural & micro-detail surface passes
    if detail_style == "diable":
        pat_rgb = _apply_diable_pat_details(
            pat_rgb, pattern_weights, hull_mask, unpainted_mask, panel_l, hulls, weather_seed
        )
    elif detail_style == "scy":
        pat_rgb = _apply_scy_pat_details(
            pat_rgb, pattern_weights, hull_mask, unpainted_mask, panel_l, hulls, weather_seed
        )
    elif detail_style == "solstice":
        w2_2d = pattern_weights[2]
        w2_edge = np.clip(ndimage.maximum_filter(w2_2d, size=3) - ndimage.minimum_filter(w2_2d, size=3), 0.0, 1.0)
        # Subtle 1px deep-navy hairline immediately bordering sailcloth ivory fractal shards
        trim_groove = w2_edge * (1.0 - w2_2d)
        pat_rgb = pat_rgb * (1.0 - 0.18 * trim_groove[..., None])

    # Subtle fore-to-aft spatial tonal gradient per hull (like Tartiflette's non-flat capital/cruiser shading)
    if hulls:
        grad_y = np.zeros((H, W), dtype=np.float32)
        for hull in hulls:
            x0, y0, x1, y1 = hull["bbox"]
            hh = max(y1 - y0, 1)
            grad_y[y0:y1, x0:x1] = np.linspace(0.05, -0.05, hh, dtype=np.float32)[:, None]
        pat_rgb = np.clip(pat_rgb * (1.0 + grad_y[..., None]), 0.0, 255.0)

    # Multi-octave space-worn paint mottling
    wrng = np.random.default_rng(weather_seed)
    n_macro = _value_noise_2d(H, W, 28, wrng)
    n_med = _value_noise_2d(H, W, 9, wrng)
    n_fine = _value_noise_2d(H, W, 3, wrng)
    mottle = 0.52 * n_macro + 0.33 * n_med + 0.15 * n_fine
    pat_rgb = pat_rgb * (1.0 + 0.065 * mottle[..., None])
    pat_rgb = np.clip(pat_rgb + n_macro[..., None] * np.array([2.4, 1.0, -2.0], dtype=np.float32).reshape(1, 1, 3), 0.0, 255.0)

    base_lum = 0.2126 * raw_base_rgb[..., 0] + 0.7152 * raw_base_rgb[..., 1] + 0.0722 * raw_base_rgb[..., 2]
    med_lum = float(np.median(base_lum[(hull_f * unp_f) > 0.5]))
    ao_ratio = np.clip(base_lum / max(med_lum, 1e-4), 0.42, 1.28)

    pat_lum01 = (0.2126 * pat_rgb[..., 0] + 0.7152 * pat_rgb[..., 1] + 0.0722 * pat_rgb[..., 2])[..., None] / 255.0
    light_paint = smoothstep(0.45, 0.78, pat_lum01)

    ao_dark = (0.58 + 0.44 * np.clip(ao_ratio, 0.42, 1.20))[..., None]
    ao_light = (0.54 + 0.44 * np.clip(ao_ratio, 0.38, 1.15))[..., None]
    pat_shaded = pat_rgb * (ao_dark * (1.0 - light_paint) + ao_light * light_paint)

    if detail_style == "solstice":
        # Two-value maritime steel-cerulean + deep-sea navy recessed outer flank armor plates
        recess_w = smoothstep(0.92, 0.62, ao_ratio) * pattern_weights[0]
        navy_mul = np.array([0.76, 0.82, 0.90], dtype=np.float32).reshape(1, 1, 3)
        pat_shaded = pat_shaded * (1.0 - recess_w[..., None] * (1.0 - navy_mul))

    # Cool metallic ambient bounce in deep shadows so dark stealth armor never crushes to flat void-black
    dark_ambient = np.array([12.0, 14.0, 19.0], dtype=np.float32).reshape(1, 1, 3)
    shadow_t = (1.0 - smoothstep(0.55, 0.95, ao_ratio))[..., None] * (1.0 - light_paint)
    pat_shaded = pat_shaded + dark_ambient * shadow_t * 0.45

    panel_f = panel_l.astype(np.float32) / 255.0
    if line_border_boost > 0.0:
        # Crisp 1px machined panel-line grooves + tight 1px silhouette edge border (NO sticker halo around paint zones!)
        panel_blur = ndimage.gaussian_filter(panel_f, sigma=0.75)
        grime_mul = 1.0 - (0.10 + 0.06 * line_border_boost) * (1.0 - panel_blur)
        seam_depth = np.power(np.clip(1.0 - panel_f, 0.0, 1.0), 0.82)
        eff_panel_op = np.clip(panel_opacity + 0.10 * light_paint[..., 0], 0.0, 0.90)
        if detail_style == "diable":
            # Authentic DA dusty-rose seams inside white stripes (capped <= 0.42, warm rosy groove tint)
            w2_2d = pattern_weights[2]
            eff_panel_op = eff_panel_op * (1.0 - w2_2d) + np.minimum(eff_panel_op, 0.42) * w2_2d
            seam_mul = ((1.0 - eff_panel_op * seam_depth) * grime_mul)[..., None]
            rosy_groove = np.array([0.88, 0.72, 0.72], dtype=np.float32).reshape(1, 1, 3)
            rose_w = (seam_depth * w2_2d)[..., None]
            seam_mul_rgb = seam_mul * (1.0 - 0.35 * rose_w + 0.35 * rose_w * rosy_groove)
        else:
            seam_mul_rgb = ((1.0 - eff_panel_op * seam_depth) * grime_mul)[..., None]

        # Tight 1px crisp dark machined edge hugging outer hull silhouette & unpainted spine boundary
        hull_ed = ndimage.distance_transform_edt(hull_mask > 127).astype(np.float32)
        unp_ed = ndimage.distance_transform_edt((hull_mask > 127) & (unpainted_mask > 127)).astype(np.float32)
        outer_str = 0.15 if detail_style == "diable" else (0.36 * line_border_boost)
        outer_rim = (1.0 - smoothstep(0.6, 1.55, hull_ed)) * outer_str
        spine_rim = (1.0 - smoothstep(0.6, 1.45, unp_ed)) * (0.22 * line_border_boost)

        border_mul = np.clip(1.0 - np.maximum(outer_rim, spine_rim), 0.60, 1.0)
        pat_lined = pat_shaded * seam_mul_rgb * border_mul[..., None]
        if detail_style == "diable":
            # Warm oxblood-charcoal black floor so pure black stays <= 1.8% and 1px silhouette rims stay L=20-27
            warm_floor = np.array([21.0, 15.0, 14.0], dtype=np.float32).reshape(1, 1, 3)
            in_solid = (hull_f > 0.80)[..., None]
            pat_lined = np.where(in_solid, np.maximum(pat_lined, warm_floor), pat_lined)
    else:
        panel_blur = ndimage.gaussian_filter(panel_f, sigma=1.25)
        grime_mul = 1.0 - 0.11 * (1.0 - panel_blur)
        eff_panel_op = np.clip(panel_opacity + 0.12 * light_paint[..., 0], 0.0, 0.88)
        pat_lined = pat_shaded * ((1.0 - eff_panel_op * (1.0 - panel_f)) * grime_mul)[..., None]

    # Bevel-preserve v2 + crisp cool metallic specular rim & subtle exposed-ridge scuffing
    hi_raw = (highlight_l.astype(np.float32) / 255.0)[..., None]
    if detail_style == "diable":
        # Crisp 1-2px warm vermilion leading catch-bevels ONLY (keeps weathered oxide S~55-58% like Pandemonium)
        hi_crisp = np.power(np.clip((hi_raw - 0.18) / 0.82, 0.0, 1.0), 1.65)
        v_gain = np.array([0.42, 0.40, 0.38], dtype=np.float32).reshape(1, 1, 3) * (highlight_opacity / 0.34)
        lifted_dark = pat_lined * (1.0 + hi_crisp * v_gain)
        over_d = np.maximum(lifted_dark - 196.0, 0.0)
        lifted_dark = np.where(lifted_dark > 196.0, 196.0 + 42.0 * np.tanh(over_d / 60.0), lifted_dark)
        dark_w = np.clip(1.0 - (pat_lined.max(axis=2, keepdims=True) / 165.0), 0.0, 1.0)
        rim = np.maximum(hi_raw - 0.60, 0.0) / 0.40
        v_rim = np.array([1.04, 0.78, 0.74], dtype=np.float32).reshape(1, 1, 3)
        out_dark = lifted_dark + rim * dark_w * (highlight_opacity * 54.0) * v_rim

        a = np.clip(pat_lined / 255.0, 0.0, 1.0)
        s = np.clip(0.50 + (hi_crisp - 0.16) * np.clip(highlight_opacity * 1.15, 0.25, 0.72), 0.0, 1.0)
        soft_light = (1.0 - 2.0 * s) * (a * a) + 2.0 * s * a
        cur_lum = 0.2126 * a[..., 0] + 0.7152 * a[..., 1] + 0.0722 * a[..., 2]
        blend_if = (1.0 - 0.50 * smoothstep(0.70, 0.94, cur_lum))[..., None]
        out_light = np.clip(a + (soft_light - a) * blend_if + rim * 0.10 * blend_if, 0.0, 0.93) * 255.0
        pat_hi = out_dark * (1.0 - light_paint) + out_light * light_paint
    else:
        gain_dark = 1.0 + (highlight_opacity * 1.85) * hi_raw
        lifted_dark = pat_lined * gain_dark
        over_d = np.maximum(lifted_dark - 200.0, 0.0)
        lifted_dark = np.where(lifted_dark > 200.0, 200.0 + 46.0 * np.tanh(over_d / 65.0), lifted_dark)
        dark_w = np.clip(1.0 - (pat_lined.max(axis=2, keepdims=True) / 140.0), 0.0, 1.0)
        rim = np.maximum(hi_raw - 0.48, 0.0) / 0.52
        rim_tint = np.array([0.92, 0.96, 1.06], dtype=np.float32).reshape(1, 1, 3)
        out_dark = lifted_dark + rim * dark_w * (highlight_opacity * 74.0) * rim_tint

        a = np.clip(pat_lined / 255.0, 0.0, 1.0)
        s = np.clip(0.50 + (hi_raw - 0.22) * np.clip(highlight_opacity * 1.25, 0.25, 0.78), 0.0, 1.0)
        soft_light = (1.0 - 2.0 * s) * (a * a) + 2.0 * s * a
        cur_lum = 0.2126 * a[..., 0] + 0.7152 * a[..., 1] + 0.0722 * a[..., 2]
        blend_if = (1.0 - 0.45 * smoothstep(0.68, 0.95, cur_lum))[..., None]
        out_light = np.clip(a + (soft_light - a) * blend_if + rim * 0.14 * blend_if, 0.0, 0.95) * 255.0

        pat_hi = out_dark * (1.0 - light_paint) + out_light * light_paint

        if detail_style == "scy":
            # Anti-blowout soft-knee highlight compression across slate (w0), light-grey (w1), and ochre (w2)
            p_lum = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            w0_3 = pattern_weights[0][..., None]
            l_s = np.where(p_lum > 106.0, 106.0 + 34.0 * np.tanh((p_lum - 106.0) / 55.0), p_lum)
            slate_comp = pat_hi * (l_s / np.maximum(p_lum, 1.0))
            ti_grey = np.concatenate([l_s * 0.95, l_s * 0.99, l_s * 1.04], axis=2)
            s_desat = smoothstep(102.0, 132.0, p_lum) * w0_3 * 0.28
            slate_fixed = slate_comp * (1.0 - s_desat) + ti_grey * s_desat
            pat_hi = pat_hi * (1.0 - w0_3) + slate_fixed * w0_3

            w1_3 = pattern_weights[1][..., None]
            p_lum2 = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            l_g = np.where(p_lum2 > 164.0, 164.0 + 24.0 * np.tanh((p_lum2 - 164.0) / 45.0), p_lum2)
            grey_fixed = pat_hi * (l_g / np.maximum(p_lum2, 1.0))
            pat_hi = pat_hi * (1.0 - w1_3) + grey_fixed * w1_3

            w2_3 = pattern_weights[2][..., None]
            p_lum3 = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            l_o = np.where(p_lum3 > 136.0, 136.0 + 34.0 * np.tanh((p_lum3 - 136.0) / 55.0), p_lum3)
            ochre_comp = pat_hi * (l_o / np.maximum(p_lum3, 1.0))
            amber_ref = np.concatenate(
                [np.minimum(l_o * 1.24, 224.0), np.minimum(l_o * 0.92, 184.0), np.minimum(l_o * 0.54, 118.0)],
                axis=2,
            )
            o_lock = smoothstep(126.0, 162.0, p_lum3) * w2_3 * 0.42
            ochre_fixed = ochre_comp * (1.0 - o_lock) + amber_ref * o_lock
            pat_hi = pat_hi * (1.0 - w2_3) + ochre_fixed * w2_3
        elif detail_style == "solstice":
            # Raised-deck electric-cyan & butter-yellow roll-off -> sculpted sunlit maritime steel-cerulean
            p_lum = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            w0_3 = pattern_weights[0][..., None]
            steel_ref = np.concatenate(
                [np.minimum(p_lum * 0.88, 220.0), np.minimum(p_lum * 0.98, 228.0), np.minimum(p_lum * 1.08, 236.0)],
                axis=2,
            )
            hi_desat = smoothstep(104.0, 165.0, p_lum) * w0_3 * 0.36
            pat_hi = pat_hi * (1.0 - hi_desat) + steel_ref * hi_desat
            blue_cap = smoothstep(145.0, 210.0, pat_hi[..., 2:3]) * w0_3
            pat_hi = pat_hi * (1.0 - 0.14 * blue_cap)
            # Keep sandstone gold warm antique brass on raised inner bevels so it never washes into sailcloth ivory
            w1_3 = pattern_weights[1][..., None]
            p_lum2 = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            l_sand = np.where(p_lum2 > 162.0, 162.0 + 34.0 * np.tanh((p_lum2 - 162.0) / 55.0), p_lum2)
            sand_fixed = pat_hi * (l_sand / np.maximum(p_lum2, 1.0))
            pat_hi = pat_hi * (1.0 - w1_3) + sand_fixed * w1_3
        elif detail_style == "equinox":
            # Prevent chalky parchment washout on raised inner decks (w0) and keep russet rich & non-neon (w1)
            w0_3 = pattern_weights[0][..., None]
            p_lum0 = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            l_pa = np.where(p_lum0 > 142.0, 142.0 + 30.0 * np.tanh((p_lum0 - 142.0) / 50.0), p_lum0)
            pa_fixed = pat_hi * (l_pa / np.maximum(p_lum0, 1.0))
            pat_hi = pat_hi * (1.0 - w0_3) + pa_fixed * w0_3
            w1_3 = pattern_weights[1][..., None]
            p_lum = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            l_cu = np.where(p_lum > 116.0, 116.0 + 34.0 * np.tanh((p_lum - 116.0) / 52.0), p_lum)
            cu_comp = pat_hi * (l_cu / np.maximum(p_lum, 1.0))
            cu_ref = np.concatenate(
                [np.minimum(l_cu * 1.24, 214.0), np.minimum(l_cu * 0.90, 174.0), np.minimum(l_cu * 0.74, 148.0)],
                axis=2,
            )
            cu_lock = smoothstep(92.0, 144.0, p_lum) * w1_3 * 0.36
            cu_fixed = cu_comp * (1.0 - cu_lock) + cu_ref * cu_lock
            pat_hi = pat_hi * (1.0 - w1_3) + cu_fixed * w1_3
        elif detail_style == "boreal":
            # Matte arctic snow anti-whiteout soft-knee (w0) so snow blocks never out-glare ORA's silver spine & bridge
            w0_3 = pattern_weights[0][..., None]
            p_lum = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
            l_fr = np.where(p_lum > 176.0, 176.0 + 22.0 * np.tanh((p_lum - 176.0) / 42.0), p_lum)
            frost_fixed = pat_hi * (l_fr / np.maximum(p_lum, 1.0))
            pat_hi = pat_hi * (1.0 - w0_3) + frost_fixed * w0_3

    scuff_str = 0.08 if detail_style == "diable" else 0.13
    scuff = rim * np.clip(0.55 + 0.45 * n_med[..., None], 0.0, 1.0) * scuff_str
    hi_lum = (0.2126 * pat_hi[..., 0] + 0.7152 * pat_hi[..., 1] + 0.0722 * pat_hi[..., 2])[..., None]
    pat_hi = pat_hi * (1.0 - scuff) + np.minimum(hi_lum + 16.0, 228.0) * scuff

    comp_rgb01 = np.clip((base_rgb * (1.0 - eff_paint_alpha) + np.clip(pat_hi, 0.0, 255.0) * eff_paint_alpha) / 255.0, 0.0, 1.0)

    # Premultiplied emissive sRGB Screen lights + crisp Normal bright lamp cores (with optional festive light retint)
    raw_l_rgb01 = lights_rgba[..., :3].astype(np.float32) / 255.0
    if lights_rgb is not None:
        l_lum = (0.2126 * raw_l_rgb01[..., 0] + 0.7152 * raw_l_rgb01[..., 1] + 0.0722 * raw_l_rgb01[..., 2])[..., None]
        l_max = raw_l_rgb01.max(axis=2, keepdims=True)
        # Preserve hot white-core desaturation on the brightest lamp filaments while shifting glow hue cleanly
        t_col = np.array(lights_rgb, dtype=np.float32).reshape(1, 1, 3) / 255.0
        t_peak = max(float(t_col.max()), 1e-4)
        t_norm = t_col / t_peak
        hot_w = smoothstep(0.76, 0.98, l_lum)
        recolored_l = l_max * (t_norm * (1.0 - 0.55 * hot_w) + 0.55 * hot_w)
        l_rgb01 = np.clip(recolored_l * deck_glow_boost[..., None], 0.0, 1.0)
    else:
        l_rgb01 = np.clip(raw_l_rgb01 * deck_glow_boost[..., None], 0.0, 1.0)
    l_a = lights_rgba[..., 3:4].astype(np.float32) / 255.0
    l_eff_rgb = l_rgb01 * l_a
    l_eff_a = l_a * l_rgb01.max(axis=2, keepdims=True)
    out_a = base_a + l_eff_a * (1.0 - base_a)
    b_p = comp_rgb01 * base_a
    out_p = b_p + l_eff_rgb - b_p * l_eff_rgb
    safe_a = np.where(out_a > 1e-6, out_a, 1.0)
    out_rgb01 = np.where(out_a > 1e-6, out_p / safe_a, 0.0)

    lamp_core = (lights_rgba[..., 3] == 255) & (lights_rgba[..., 0] >= 220) & (lights_rgba[..., 1] >= 120)
    if lamp_core.any():
        if lights_rgb is not None:
            out_rgb01[lamp_core] = np.clip(l_rgb01[lamp_core] * 0.72 + 0.28, 0.0, 1.0)
        else:
            out_rgb01[lamp_core] = lights_rgba[lamp_core, :3].astype(np.float32) / 255.0
        out_a[lamp_core, 0] = 1.0

    out = np.empty_like(base_rgba, dtype=np.uint8)
    out[..., :3] = np.clip(np.rint(out_rgb01 * 255.0), 0, 255).astype(np.uint8)
    out[..., 3:4] = np.clip(np.rint(out_a * 255.0), 0, 255).astype(np.uint8)
    return out


def find_best_offset(ref_a: np.ndarray, crop_a: np.ndarray) -> tuple[int, int, float]:
    rh, rw = ref_a.shape
    ch, cw = crop_a.shape
    base_y, base_x = (rh - ch) // 2, (rw - cw) // 2
    ref_b, crop_b = ref_a > 127, crop_a > 127
    best = (base_x, base_y, -1.0)
    for dy in range(-5, 6):
        for dx in range(-5, 6):
            y0, x0 = base_y + dy, base_x + dx
            y1, x1 = y0 + ch, x0 + cw
            if y0 < 0 or x0 < 0 or y1 > rh or x1 > rw:
                continue
            placed = np.zeros_like(ref_b)
            placed[y0:y1, x0:x1] = crop_b
            inter = int((ref_b & placed).sum())
            union = int((ref_b | placed).sum())
            iou = inter / max(union, 1)
            if iou > best[2]:
                best = (x0, y0, iou)
    return best


def recolor_from_greenfractal_ships(
    target_rgb: tuple[int, int, int],
    out_ships_dir: Path,
    fallback_sheet: np.ndarray,
    hulls: list[dict],
) -> tuple[float, float]:
    """Pixel-exact 1:1 clone of official GreenFractal/ships/ recoloring ONLY green splinter armor to target_rgb.
    Keeps all mid-grey [113,111,115] & light-white [204,205,209] splinters, spine, lights, and alpha 100% verbatim.
    Fighters without green splinters in official GreenFractal fall back to crisp matching 3-tone splinter sprites."""
    gf_dir = PJ_GRAPHICS / "GreenFractal" / "ships"
    ref_others = [PJ_GRAPHICS / s / "ships" for s in ("Gunmetal", "Imperial", "Aquamarine")]
    out_ships_dir.mkdir(parents=True, exist_ok=True)
    t_col = np.array(target_rgb, dtype=np.float32).reshape(1, 1, 3)
    hull_by_name = {h["name"]: h for h in hulls}
    ious: list[float] = []

    for p_gf in sorted(gf_dir.glob("*.png")):
        fn = p_gf.name
        name = p_gf.stem
        gf_arr = np.array(Image.open(p_gf).convert("RGBA"))
        rgb = gf_arr[..., :3].astype(np.float32)
        g_ex = rgb[..., 1] - np.maximum(rgb[..., 0], rgb[..., 2])

        # Multi-paintjob invariance mask isolates paintable armor cleanly from unpainted spine/lights/markings
        other_rgbs = [np.array(Image.open(d / fn).convert("RGBA"))[..., :3].astype(np.float32) for d in ref_others]
        stack = np.stack([rgb, *other_rgbs], axis=0)
        spread = (stack.max(axis=0) - stack.min(axis=0)).max(axis=2)
        paintable = smoothstep(8.0, 22.0, spread) * (gf_arr[..., 3] > 0).astype(np.float32)

        # Anti-aliased green-splinter weight (handles crisp edges cleanly without green fringes)
        green_core = (paintable > 0.5) & (g_ex > 6.0)
        if int(green_core.sum()) < 40:
            # Official GreenFractal fighters carry no green splinters — use our matching 3-tone splinter crop
            h = hull_by_name[name]
            x0, y0, x1, y1 = h["bbox"]
            rh, rw = gf_arr.shape[:2]
            crop = fallback_sheet[y0:y1, x0:x1].copy()
            ox, oy, iou = find_best_offset(gf_arr[..., 3], crop[..., 3])
            canvas = np.zeros((rh, rw, 4), dtype=np.uint8)
            canvas[oy:oy + crop.shape[0], ox:ox + crop.shape[1]] = crop
            canvas[canvas[..., 3] == 0, :3] = 0
            Image.fromarray(canvas, mode="RGBA").save(out_ships_dir / fn)
            ious.append(iou)
            continue

        # Smooth mask for all green splinter pixels including anti-aliased edge pixels touching grey/white splinters
        g_mask = smoothstep(1.5, 9.0, g_ex) * paintable
        gf_lum = 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]
        med_lum = float(np.median(gf_lum[green_core]))
        ratio = np.clip(gf_lum / max(med_lum, 1.0), 0.30, 1.85)
        # Preserve bevel highlights smoothly without turning red pink
        eff_r = np.where(ratio <= 1.25, ratio, 1.25 + 0.42 * np.tanh((ratio - 1.25) / 0.55))
        recolored = np.clip(t_col * eff_r[..., None], 0.0, 245.0)
        # Keep slight cool specular sheen on the brightest scratched bevel ridges (ratio > 1.35)
        ridge = np.clip((ratio - 1.32) / 0.50, 0.0, 1.0)[..., None]
        recolored = np.clip(recolored + ridge * np.array([22.0, 14.0, 16.0], dtype=np.float32).reshape(1, 1, 3), 0.0, 248.0)

        out = gf_arr.copy()
        gm3 = g_mask[..., None]
        out[..., :3] = np.clip(np.rint(rgb * (1.0 - gm3) + recolored * gm3), 0, 255).astype(np.uint8)
        out[out[..., 3] == 0, :3] = 0
        Image.fromarray(out, mode="RGBA").save(out_ships_dir / fn)
        ious.append(1.0)

    return float(min(ious)), float(np.mean(ious))


def slice_sheet(sheet: np.ndarray, out_ships_dir: Path, hulls: list[dict]) -> tuple[float, float]:
    ref_dir = PJ_GRAPHICS / "GreenFractal" / "ships"
    out_ships_dir.mkdir(parents=True, exist_ok=True)
    ious: list[float] = []
    for h in hulls:
        name = h["name"]
        x0, y0, x1, y1 = h["bbox"]
        ref_rgba = np.array(Image.open(ref_dir / f"{name}.png").convert("RGBA"))
        rh, rw = ref_rgba.shape[:2]
        crop = sheet[y0:y1, x0:x1].copy()
        ox, oy, iou = find_best_offset(ref_rgba[..., 3], crop[..., 3])
        canvas = np.zeros((rh, rw, 4), dtype=np.uint8)
        canvas[oy:oy + crop.shape[0], ox:ox + crop.shape[1]] = crop
        canvas[canvas[..., 3] == 0, :3] = 0
        Image.fromarray(canvas, mode="RGBA").save(out_ships_dir / f"{name}.png")
        ious.append(iou)
    return float(min(ious)), float(np.mean(ious))


def _build_weapon_trim_mask(wmask: np.ndarray, gf_lum: np.ndarray) -> np.ndarray:
    """Bilaterally symmetrical outer-cheek armor trim mask snapped to turret panel seams."""
    H, W = wmask.shape
    paintable = wmask > 0.35
    ys, xs = np.where(paintable)
    if len(xs) == 0:
        return np.zeros((H, W), dtype=np.float32)

    x0, x1, y0, y1 = int(xs.min()), int(xs.max()), int(ys.min()), int(ys.max())
    cx = 0.5 * (x0 + x1)
    half_w, span_y = max(0.5 * (x1 - x0), 1.0), max(float(y1 - y0), 1.0)
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    nx = np.abs(xx - cx) / half_w
    ny = (yy - y0) / span_y

    bright_plates = paintable & (gf_lum >= 120.0)
    lbl, n_comp = ndimage.label(bright_plates)
    trim = np.zeros((H, W), dtype=bool)
    plate_hits = 0
    for cid in range(1, n_comp + 1):
        comp = lbl == cid
        area = int(comp.sum())
        if area >= 4 and float(nx[comp].min()) >= 0.28 and float(np.median(nx[comp])) >= 0.58:
            trim |= comp
            plate_hits += area

    if plate_hits > 0:
        trim = ndimage.binary_dilation(trim, structure=np.ones((3, 3), dtype=bool)) & paintable

    frac = trim.sum() / max(int(paintable.sum()), 1)
    if frac < 0.18 or frac > 0.58:
        trim = paintable & ((nx >= 0.62) | ((nx >= 0.44) & (ny >= 0.18) & (ny <= 0.68) & (nx + 0.25 * (1.0 - ny) >= 0.64)))

    trim_f = trim.astype(np.float32)
    sub = trim_f[y0:y1 + 1, x0:x1 + 1]
    trim_f[y0:y1 + 1, x0:x1 + 1] = np.maximum(sub, sub[:, ::-1])
    return trim_f * (wmask > 0.1).astype(np.float32)


def _build_weapon_crown_mask(wmask: np.ndarray, trim_w: np.ndarray, gf_lum: np.ndarray) -> np.ndarray:
    """Bilaterally symmetrical center turret crown/cap accent mask for 3-tone weapon profiles."""
    H, W = wmask.shape
    paintable = (wmask > 0.35) & (trim_w < 0.25)
    ys, xs = np.where(wmask > 0.35)
    if len(xs) == 0:
        return np.zeros((H, W), dtype=np.float32)

    x0, x1, y0, y1 = int(xs.min()), int(xs.max()), int(ys.min()), int(ys.max())
    cx = 0.5 * (x0 + x1)
    half_w, span_y = max(0.5 * (x1 - x0), 1.0), max(float(y1 - y0), 1.0)
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    nx = np.abs(xx - cx) / half_w
    ny = (yy - y0) / span_y

    crown = paintable & (nx <= 0.36) & (ny >= 0.16) & (ny <= 0.78) & (gf_lum >= 145.0)
    if crown.sum() < 6:
        crown = paintable & (nx <= 0.30) & (ny >= 0.22) & (ny <= 0.72) & (gf_lum >= 120.0)

    cf = crown.astype(np.float32)
    sub = cf[y0:y1 + 1, x0:x1 + 1]
    cf[y0:y1 + 1, x0:x1 + 1] = np.maximum(sub, sub[:, ::-1])
    return cf * (wmask > 0.1).astype(np.float32)


def _build_weapon_recessed_rear_mask(wmask: np.ndarray, ratio: np.ndarray) -> np.ndarray:
    """Bilaterally symmetrical recessed rear-collar / shadow housing mask (Diable oxide-iron weapon DNA)."""
    H, W = wmask.shape
    paintable = wmask > 0.35
    ys, xs = np.where(paintable)
    if len(xs) == 0:
        return np.zeros((H, W), dtype=np.float32)
    x0, x1, y0, y1 = int(xs.min()), int(xs.max()), int(ys.min()), int(ys.max())
    span_y = max(float(y1 - y0), 1.0)
    yy = np.arange(H, dtype=np.float32)[:, None]
    ny = (yy - y0) / span_y
    rear = paintable & ((ny >= 0.74) | (ratio < 0.62))
    rf = rear.astype(np.float32)
    sub = rf[y0:y1 + 1, x0:x1 + 1]
    rf[y0:y1 + 1, x0:x1 + 1] = np.maximum(sub, sub[:, ::-1])
    return rf * (wmask > 0.1).astype(np.float32)


def _build_weapon_stripe_mask(
    wmask: np.ndarray,
    gf_lum: np.ndarray,
    ratio: np.ndarray,
    core_protect: np.ndarray,
    is_diable: bool,
) -> np.ndarray:
    """Crisp bilaterally symmetrical narrow transverse identification band across weapon breech/shroud."""
    H, W = wmask.shape
    paintable = wmask > 0.45
    ys, xs = np.where(paintable)
    if len(xs) == 0:
        return np.zeros((H, W), dtype=np.float32)
    x0, x1, y0, y1 = int(xs.min()), int(xs.max()), int(ys.min()), int(ys.max())
    span_y = max(float(y1 - y0), 1.0)
    yy = np.arange(H, dtype=np.float32)[:, None]

    if is_diable:
        # Authentic DA narrow rose-chalk transverse band (3px small/med, 4px large; ~8-14% area, zero giant blob)
        band_h = 4.0 if span_y >= 36.0 else 3.0
        y_mid = y0 + 0.44 * span_y
        band = paintable & (yy >= y_mid - 0.5 * band_h) & (yy < y_mid + 0.5 * band_h) & (gf_lum >= 90.0) & (core_protect < 0.20)
    else:
        # Authentic SCY 2px burnt ochre-amber transverse breech band (~4.5-7.5% area)
        band_h = 2.4 if span_y >= 24.0 else 1.8
        y_mid = y0 + (0.51 if span_y >= 24.0 else 0.55) * span_y
        band = paintable & (yy >= y_mid - 0.5 * band_h) & (yy < y_mid + 0.5 * band_h) & (ratio > 0.55) & (core_protect < 0.20)

    sf = band.astype(np.float32)
    sub = sf[y0:y1 + 1, x0:x1 + 1]
    sf[y0:y1 + 1, x0:x1 + 1] = np.maximum(sub, sub[:, ::-1])
    return sf * (wmask > 0.2).astype(np.float32)


def recolor_ora_weapons(
    profile_name: str,
    out_weapons_dir: Path,
    accent_override: tuple[int, int, int] | None = None,
    crown_override: tuple[int, int, int] | None = None,
    border_boost_override: float | None = None,
) -> int:
    prof = WEAPON_PROFILES[profile_name]
    out_weapons_dir.mkdir(parents=True, exist_ok=True)
    ref_sets = ["GreenFractal", "Gunmetal", "Imperial", "Invader", "Aquamarine"]
    gf_w = PJ_GRAPHICS / "GreenFractal" / "weapons"
    t_main = np.array(prof["main"], dtype=np.float32).reshape(1, 1, 3)
    acc_val = accent_override if accent_override is not None else prof["accent"]
    t_acc = np.array(acc_val, dtype=np.float32).reshape(1, 1, 3) if acc_val is not None else None
    accent_mode = prof.get("accent_mode")
    crown_val = crown_override if crown_override is not None else prof.get("crown")
    t_crown = np.array(crown_val, dtype=np.float32).reshape(1, 1, 3) if crown_val is not None else None
    stripe_val = prof.get("stripe")
    t_stripe = np.array(stripe_val, dtype=np.float32).reshape(1, 1, 3) if stripe_val is not None else None
    unp_gunmetal = float(prof.get("unpainted_gunmetal", 0.0) or 0.0)
    unp_style = str(prof.get("unpainted_style") or "warm")
    t_base = np.array(prof["base"], dtype=np.float32).reshape(1, 1, 3)
    rim_str = float(prof["rim_strength"])
    border_boost = float(prof.get("border_boost", 0.0)) if border_boost_override is None else float(border_boost_override)

    count = 0
    for wp in sorted(gf_w.glob("*.png")):
        is_under = wp.name in ("ora_sempiternalHB.png", "ora_sempiternalTB.png")
        t_steel = t_base if is_under else t_main

        arrs = [np.array(Image.open(PJ_GRAPHICS / s / "weapons" / wp.name).convert("RGBA")) for s in ref_sets]
        gf_arr, gm_arr = arrs[0], arrs[1]
        rgb_stack = np.stack([a[..., :3].astype(np.float32) for a in arrs], axis=0)
        spread = (rgb_stack.max(axis=0) - rgb_stack.min(axis=0)).max(axis=2)

        gm_rgb = gm_arr[..., :3].astype(np.float32)
        red_excess = np.minimum(gm_rgb[..., 0] - gm_rgb[..., 1], gm_rgb[..., 0] - gm_rgb[..., 2])
        core_protect = smoothstep(18.0, 32.0, red_excess) * (gf_arr[..., 3] > 20).astype(np.float32)
        wmask = smoothstep(4.0, 18.0, spread) * (1.0 - core_protect) * (gf_arr[..., 3] > 0).astype(np.float32)

        gf_rgb = gf_arr[..., :3].astype(np.float32)
        base_weapon_rgb = gf_rgb * (1.0 - core_protect[..., None]) + gm_rgb * core_protect[..., None]

        # Optional oiled-gunmetal toning on unpainted bare-metal barrels & turret cradles (preserves glowing cores!)
        if unp_gunmetal > 0.0:
            bare_w = ((1.0 - wmask) * (1.0 - core_protect) * (gf_arr[..., 3] > 20).astype(np.float32))
            if bare_w.any():
                u_lum = 0.2126 * base_weapon_rgb[..., 0] + 0.7152 * base_weapon_rgb[..., 1] + 0.0722 * base_weapon_rgb[..., 2]
                u01 = np.clip(base_weapon_rgb / 255.0, 0.0, 1.0)
                if unp_style == "cool":
                    oiled = np.power(u01, 1.18) * np.array([0.70, 0.74, 0.79], dtype=np.float32).reshape(1, 1, 3) * 255.0
                    spec_keep = 0.45 * smoothstep(195.0, 225.0, u_lum)[..., None]
                    floor_rgb = np.array([18.0, 20.0, 23.0], dtype=np.float32).reshape(1, 1, 3)
                else:
                    oiled = np.power(u01, 1.32) * np.array([0.64, 0.58, 0.54], dtype=np.float32).reshape(1, 1, 3) * 255.0
                    spec_keep = 0.40 * smoothstep(195.0, 225.0, u_lum)[..., None]
                    floor_rgb = np.array([20.0, 17.0, 16.0], dtype=np.float32).reshape(1, 1, 3)
                oiled = np.maximum(oiled * (1.0 - spec_keep) + base_weapon_rgb * spec_keep, floor_rgb)
                bw3 = bare_w[..., None]
                base_weapon_rgb = base_weapon_rgb * (1.0 - bw3) + oiled * bw3

        gf_lum = 0.2126 * gf_rgb[..., 0] + 0.7152 * gf_rgb[..., 1] + 0.0722 * gf_rgb[..., 2]
        m_bool = wmask > 0.65
        med = float(np.median(gf_lum[m_bool])) if m_bool.sum() > 10 else 195.0
        ratio = np.clip(gf_lum / max(med, 1.0), 0.20, 1.40)

        rim = np.maximum(ratio - 1.00, 0.0) * (24.0 if is_under else rim_str)
        main_lum = float(0.2126 * t_steel[0, 0, 0] + 0.7152 * t_steel[0, 0, 1] + 0.0722 * t_steel[0, 0, 2])
        if main_lum > 140.0:
            eff_ratio = np.where(ratio <= 1.12, ratio, 1.12 + 0.25 * np.tanh((ratio - 1.12) / 0.35))
            steel_rgb = np.clip(t_steel * eff_ratio[..., None] + rim[..., None] * 0.45, 0.0, 245.0)
        else:
            steel_rgb = np.clip(
                t_steel * ratio[..., None] + rim[..., None] * np.array([0.96, 0.98, 1.05], dtype=np.float32).reshape(1, 1, 3),
                0.0,
                250.0,
            )

        recolored = steel_rgb
        trim_w = np.zeros_like(wmask)
        if t_acc is not None and not is_under:
            if accent_mode == "recessed_rear":
                trim_w = _build_weapon_recessed_rear_mask(wmask, ratio)
            else:
                trim_w = _build_weapon_trim_mask(wmask, gf_lum)
            acc_ratio = np.where(ratio <= 1.18, ratio, 1.18 + 0.32 * np.tanh((ratio - 1.18) / 0.45))
            acc_rgb = np.clip(t_acc * acc_ratio[..., None], 0.0, 250.0)
            recolored = recolored * (1.0 - trim_w[..., None]) + acc_rgb * trim_w[..., None]

        if t_crown is not None and not is_under:
            crown_w = _build_weapon_crown_mask(wmask, trim_w, gf_lum)[..., None]
            c_ratio = np.where(ratio <= 1.12, ratio, 1.12 + 0.22 * np.tanh((ratio - 1.12) / 0.35))
            crown_rgb_img = np.clip(t_crown * c_ratio[..., None], 0.0, 248.0)
            recolored = recolored * (1.0 - crown_w) + crown_rgb_img * crown_w

        stripe_w = np.zeros_like(wmask)
        if t_stripe is not None and not is_under:
            is_diable_wpn = (profile_name == "diable_oxide_iron")
            stripe_w = _build_weapon_stripe_mask(wmask, gf_lum, ratio, core_protect, is_diable=is_diable_wpn)
            s_ratio = np.where(ratio <= 1.10, np.maximum(ratio, 0.72), 1.10 + 0.18 * np.tanh((ratio - 1.10) / 0.35))
            stripe_rgb_img = np.clip(t_stripe * s_ratio[..., None], 0.0, 242.0)
            recolored = recolored * (1.0 - stripe_w[..., None]) + stripe_rgb_img * stripe_w[..., None]

        out = gf_arr.copy()
        wm3 = wmask[..., None]
        final_rgb = base_weapon_rgb * (1.0 - wm3) + recolored * wm3
        if border_boost > 0.0:
            # Deepen dark weapon panel seams & add crisp 1px outer turret border without touching glowing cores
            groove = (1.0 - smoothstep(0.45, 0.78, ratio)) * (0.34 * border_boost)
            w_ed = ndimage.distance_transform_edt(gf_arr[..., 3] > 20).astype(np.float32)
            w_rim = (1.0 - smoothstep(0.8, 1.8, w_ed)) * (0.42 * border_boost)
            if t_acc is not None and not is_under:
                gxt, gyt = np.abs(np.gradient(trim_w))
                t_edge = np.clip(np.hypot(gxt, gyt) * 1.4, 0.0, 1.0) * (0.28 * border_boost)
            else:
                t_edge = 0.0
            w_border = (1.0 - np.maximum(np.maximum(groove, w_rim), t_edge) * (1.0 - core_protect))[..., None]
            final_rgb = np.clip(final_rgb * w_border, 0.0, 255.0)
        out[..., :3] = np.clip(np.rint(final_rgb), 0, 255).astype(np.uint8)
        out[out[..., 3] == 0, :3] = 0
        Image.fromarray(out, mode="RGBA").save(out_weapons_dir / wp.name)
        count += 1
    return count


def make_default_paintjob_json(accent_rgb: tuple[int, int, int]) -> dict:
    """Derive balanced Starsector engine/shield/vent RGBA values from an accent RGB."""
    r, g, b = accent_rgb
    peak = max(r, g, b, 1)
    bright = [int(min(255, round(c * (245.0 / peak)))) for c in (r, g, b)]
    alt = [int(min(255, round(c * 0.78))) for c in bright]
    ring = [int(min(255, round(c * 0.45 + 140))) for c in bright]
    core = [int(min(255, round(c * 0.25 + 190))) for c in bright]
    return {
        "engines": {
            "color": [*bright, 255],
            "campaignColor": [*bright, 255],
            "glowAlternateColor": [*alt, 255],
            "contrailColor": [*bright, 50],
            "contrailCampaignColor": [*bright, 80],
        },
        "shield": {
            "innerColor": [int(bright[0] * 0.9), int(bright[1] * 0.9), int(bright[2] * 0.9), 75],
            "ringColor": [*ring, 255],
        },
        "misc": {
            "ventCoreColor": [*core, 255],
            "ventFringeColor": [*alt, 255],
            "overloadColor": [*bright, 255],
            "explosionFlashColor": [*bright, 255],
        },
    }


def write_paintjob_configs(pkg_id: str, cfg: dict, pkg_dir: Path) -> None:
    pj_dir = pkg_dir / "paintjobs"
    pj_dir.mkdir(parents=True, exist_ok=True)
    pj_json = cfg.get("paintjob_json") or make_default_paintjob_json(cfg["palette"].get("accent", cfg["palette"]["base"]))
    for gf_f in sorted(PJ_CONFIG_DIR.glob("ORA_GreenFractal_*.paintjob")):
        new_name = gf_f.name.replace("ORA_GreenFractal_", f"ORA_{pkg_id}_")
        (pj_dir / new_name).write_text(json.dumps(pj_json, indent=2) + "\n")

    theme_desc = (cfg.get("description") or "").strip() or (
        f"{cfg['display_name']} livery."
    )
    unlocked_auto = "TRUE" if cfg.get("unlocked_automatically", True) else "FALSE"
    unlock_cond = (cfg.get("unlock_conditions") or "").strip()

    with (PJ_CONFIG_DIR / "magic_paintjobs.csv").open("r", encoding="utf-8", newline="") as f:
        pj_rows = list(csv.reader(f))
    pj_out = [pj_rows[0]]
    for row in pj_rows[1:]:
        if len(row) >= 9 and row[3] == "GreenFractal":
            new_row = list(row)
            new_row[0] = row[0].replace("GreenFractal", pkg_id)
            new_row[2] = cfg["display_name"]
            new_row[3] = pkg_id
            new_row[4] = row[4].replace("GreenFractal", pkg_id)
            new_row[5] = unlocked_auto
            new_row[7] = unlock_cond
            new_row[8] = theme_desc
            pj_out.append(new_row)
    with (pkg_dir / "snippet_magic_paintjobs.csv").open("w", encoding="utf-8", newline="") as f:
        csv.writer(f, lineterminator="\n").writerows(pj_out)

    with (PJ_CONFIG_DIR / "magic_weapon_paintjobs.csv").open("r", encoding="utf-8", newline="") as f:
        wpn_rows = list(csv.reader(f))
    wpn_out = [wpn_rows[0]]
    for row in wpn_rows[1:]:
        if len(row) >= 4 and row[1] == "GreenFractal":
            wpn_out.append([
                col.replace("Green Fractal", cfg["display_name"]).replace("GreenFractal", pkg_id)
                for col in row
            ])
    with (pkg_dir / "snippet_magic_weapon_paintjobs.csv").open("w", encoding="utf-8", newline="") as f:
        csv.writer(f, lineterminator="\n").writerows(wpn_out)


def install_package(pkg_id: str, pkg_dir: Path) -> None:
    """Install built package into mods/ORA/ idempotently (no duplicate CSV rows; preserves non-empty descriptions)."""
    dst_gfx = PJ_GRAPHICS / pkg_id
    for sub in ("ships", "weapons"):
        shutil.copytree(pkg_dir / sub, dst_gfx / sub, dirs_exist_ok=True)
    for pj_file in (pkg_dir / "paintjobs").glob("*.paintjob"):
        shutil.copy2(pj_file, PJ_CONFIG_DIR / pj_file.name)

    for csv_name in ("magic_paintjobs.csv", "magic_weapon_paintjobs.csv"):
        dst_csv = PJ_CONFIG_DIR / csv_name
        with dst_csv.open("r", encoding="utf-8", newline="") as f:
            existing_rows = list(csv.reader(f))
        with (pkg_dir / f"snippet_{csv_name}").open("r", encoding="utf-8", newline="") as f:
            snippet_rows = list(csv.reader(f))[1:]

        existing_idx = {
            row[0].strip(): idx
            for idx, row in enumerate(existing_rows)
            if idx > 0 and row and row[0].strip()
        }
        added_rows = []
        updated_desc = 0
        for srow in snippet_rows:
            sid = srow[0].strip()
            if sid not in existing_idx:
                added_rows.append(srow)
            elif csv_name == "magic_paintjobs.csv" and len(srow) >= 9:
                erow = existing_rows[existing_idx[sid]]
                # Preserve existing non-empty descriptions; only backfill if blank and snippet has one
                if len(erow) >= 9 and not erow[8].strip() and srow[8].strip():
                    erow[8] = srow[8].strip()
                    updated_desc += 1

        if added_rows or updated_desc:
            with dst_csv.open("w", encoding="utf-8", newline="") as f:
                csv.writer(f, lineterminator="\n").writerows(existing_rows + added_rows)
        msg = f"  Installed {csv_name}: +{len(added_rows)} rows (skipped {len(snippet_rows) - len(added_rows)} existing"
        if updated_desc:
            msg += f", backfilled {updated_desc} descriptions"
        print(msg + ")")


def parse_rgb(text: str) -> tuple[int, int, int]:
    parts = [int(p.strip()) for p in text.split(",")]
    if len(parts) != 3 or any(not (0 <= c <= 255) for c in parts):
        raise argparse.ArgumentTypeError(f"Invalid RGB '{text}' — expected R,G,B in 0..255")
    return (parts[0], parts[1], parts[2])


def _load_centered_sprite(path: Path, scale: float = 1.0, bg_rgb: tuple[int, int, int] = (18, 22, 30)) -> tuple[Image.Image, tuple[int, int]]:
    """Load RGBA sprite cropped to its visible alpha bbox for centered preview sheets (does not modify source files)."""
    im = Image.open(path).convert("RGBA")
    orig_sz = im.size
    bbox = im.getbbox()
    if bbox:
        im = im.crop(bbox)
    bg = Image.new("RGBA", im.size, (*bg_rgb, 255))
    rgb = Image.alpha_composite(bg, im).convert("RGB")
    if scale != 1.0:
        nw, nh = max(1, int(round(rgb.width * scale))), max(1, int(round(rgb.height * scale)))
        rgb = rgb.resize((nw, nh), Image.NEAREST)
    return rgb, orig_sz


def build_all_installed_comparison(out_path: Path) -> None:
    """Render visually centered side-by-side comparison of every installed ORA paintjob (ships + 3x weapons)."""
    pjs = sorted(d.name for d in PJ_GRAPHICS.iterdir() if d.is_dir() and (d / "ships").is_dir() and (d / "weapons").is_dir())
    rows = [
        ("ora_enlightenment.png", "ships", 1.0),
        ("ora_discernment.png", "ships", 1.0),
        ("ora_beatitude.png", "ships", 1.0),
        ("ora_communion.png", "ships", 2.0),
        ("ora_grace.png", "ships", 2.0),
        ("ora_awareness.png", "ships", 3.0),
        ("ora_callingT.png", "weapons", 3.0),
        ("ora_incantationT.png", "weapons", 3.0),
        ("ora_invocationT.png", "weapons", 3.0),
        ("ora_sempiternalH.png", "weapons", 3.0),
    ]
    pad, header_h, label_w, cell_w = 14, 42, 146, 260
    row_imgs, row_h = [], []
    for fn, sub, sc in rows:
        loaded = [_load_centered_sprite(PJ_GRAPHICS / name / sub / fn, sc, (20, 24, 32))[0] for name in pjs]
        row_imgs.append((f"{fn}\n({sc:g}x)", loaded))
        row_h.append(max(c.height for c in loaded) + pad)

    canvas = Image.new("RGB", (label_w + len(pjs) * cell_w + pad, header_h + sum(row_h) + pad), (18, 22, 30))
    draw = ImageDraw.Draw(canvas)
    font = ImageFont.load_default()
    for ci, name in enumerate(pjs):
        draw.text((label_w + ci * cell_w + 18, 14), name, fill=(235, 238, 245), font=font)
    yc = header_h
    for (rl, imgs), rh in zip(row_imgs, row_h):
        draw.text((10, yc + rh // 2 - 10), rl, fill=(215, 220, 230), font=font)
        for ci, im in enumerate(imgs):
            canvas.paste(im, (label_w + ci * cell_w + (cell_w - im.width) // 2, yc + (rh - im.height) // 2))
        yc += rh
    canvas.save(out_path)


def build_full_catalog_sheets(pkg_dirs: list[tuple[str, Path]], out_dir: Path) -> tuple[Path, Path]:
    """Render full-roster showcase sheets (all 17 ships/fighters by class + all 25 weapons at 3x) for built packages."""
    bg = (16, 20, 28)
    font = ImageFont.load_default()
    pad, gap, sub_h, sec_h = 16, 14, 22, 30
    names_lbl = " | ".join(pid for pid, _ in pkg_dirs)

    ship_groups = [
        ("CAPITALS (1x)", 1.0, ["ora_enlightenment", "ora_discernment"]),
        ("CRUISERS (1x)", 1.0, ["ora_beatitude", "ora_felicity", "ora_revelation", "ora_elevation"]),
        ("DESTROYERS (1.5x)", 1.5, ["ora_harmony", "ora_sanctuary", "ora_communion", "ora_grace"]),
        ("FRIGATES (2x)", 2.0, ["ora_ascension", "ora_mirth", "ora_bliss"]),
        ("FIGHTERS (3x)", 3.0, ["ora_wisdom", "ora_fervor", "ora_awareness", "ora_allure"]),
    ]
    sections, max_row_w, total_h = [], 0, 56
    for sec_title, sc, hnames in ship_groups:
        cards, max_sh = [], 0
        for hn in hnames:
            loaded = [_load_centered_sprite(pdir / "ships" / f"{hn}.png", sc, bg) for _, pdir in pkg_dirs]
            imgs = [it[0] for it in loaded]
            orig_sz = loaded[0][1]
            pair_w = sum(im.width for im in imgs) + 12 * max(len(imgs) - 1, 0)
            cw = max(pair_w + 24, 150)
            max_sh = max(max_sh, *(im.height for im in imgs))
            cards.append((hn.replace("ora_", ""), orig_sz, imgs, cw))
        row_w = pad * 2 + sum(c[3] for c in cards) + gap * (len(cards) - 1)
        max_row_w = max(max_row_w, row_w)
        row_h = sec_h + max_sh + sub_h + 20
        sections.append((sec_title, cards, max_sh, row_h))
        total_h += row_h + 14

    canvas_s = Image.new("RGB", (max_row_w, total_h + 10), bg)
    draw_s = ImageDraw.Draw(canvas_s)
    draw_s.text((pad, 14), f"ALL 17 ORA SHIPS & FIGHTERS  —  {names_lbl}", fill=(238, 244, 255), font=font)
    draw_s.line([(pad, 36), (max_row_w - pad, 36)], fill=(46, 56, 74))
    y = 46
    for sec_title, cards, max_sh, row_h in sections:
        draw_s.rectangle([pad, y, max_row_w - pad, y + 22], fill=(28, 34, 48))
        draw_s.text((pad + 8, y + 5), sec_title, fill=(195, 215, 240), font=font)
        cy, x = y + sec_h, pad
        for label, sz, imgs, cw in cards:
            box_h = max_sh + sub_h + 12
            draw_s.rectangle([x, cy, x + cw, cy + box_h], outline=(42, 50, 66), fill=(20, 24, 34))
            pair_w = sum(im.width for im in imgs) + 12 * max(len(imgs) - 1, 0)
            px = x + (cw - pair_w) // 2
            for idx, im in enumerate(imgs):
                canvas_s.paste(im, (px, cy + 6 + (max_sh - im.height) // 2))
                if idx + 1 < len(imgs):
                    draw_s.line([(px + im.width + 6, cy + 8), (px + im.width + 6, cy + max_sh + 4)], fill=(36, 44, 58))
                px += im.width + 12
            draw_s.text((x + 8, cy + max_sh + 10), f"{label} ({sz[0]}x{sz[1]})", fill=(210, 218, 232), font=font)
            x += cw + gap
        y += row_h + 14
    ships_out = out_dir / "catalog_all_ships_fighters.png"
    canvas_s.save(ships_out)

    weapon_groups = [
        ("LARGE WEAPONS — Turrets, Hardpoints & Under-Rings (3x)", [
            "ora_callingT", "ora_callingH", "ora_incantationT", "ora_incantationH", "ora_invocationT",
            "ora_invocationH", "ora_sempiternalT", "ora_sempiternalTB", "ora_sempiternalH", "ora_sempiternalHB",
        ]),
        ("MEDIUM WEAPONS — Turrets & Hardpoints (3x)", [
            "ora_animusT", "ora_animusH", "ora_echoesT", "ora_echoesH",
            "ora_eschewalT", "ora_eschewalH", "ora_prayerT", "ora_prayerH",
        ]),
        ("SMALL & FIGHTER WEAPONS — Turrets & Hardpoints (3x)", [
            "ora_choirT", "ora_choirH", "ora_litanyT", "ora_litanyH",
            "ora_recitalT", "ora_recitalH", "ora_eschewalF",
        ]),
    ]
    cols = 5 if len(pkg_dirs) <= 2 else 3
    cell_w = max(165 * len(pkg_dirs), 200)
    w_sections, w_total_h = [], 56
    for sec_title, wnames in weapon_groups:
        rows_sec = []
        for i in range(0, len(wnames), cols):
            chunk = wnames[i:i + cols]
            items, mh = [], 0
            for wn in chunk:
                loaded = [_load_centered_sprite(pdir / "weapons" / f"{wn}.png", 3.0, bg) for _, pdir in pkg_dirs]
                imgs = [it[0] for it in loaded]
                mh = max(mh, *(im.height for im in imgs))
                items.append((wn.replace("ora_", ""), loaded[0][1], imgs))
            rows_sec.append((items, mh))
        w_sections.append((sec_title, rows_sec))
        w_total_h += 30 + sum(mh + 38 for _, mh in rows_sec) + 8

    w_canvas_w = pad * 2 + cols * cell_w + gap * (cols - 1)
    canvas_w = Image.new("RGB", (w_canvas_w, w_total_h + 10), bg)
    draw_w = ImageDraw.Draw(canvas_w)
    draw_w.text((pad, 14), f"ALL 25 ORA WEAPONS (3x Zoom)  —  {names_lbl}", fill=(238, 244, 255), font=font)
    draw_w.line([(pad, 36), (w_canvas_w - pad, 36)], fill=(46, 56, 74))
    y = 46
    for sec_title, rows_sec in w_sections:
        draw_w.rectangle([pad, y, w_canvas_w - pad, y + 22], fill=(28, 34, 48))
        draw_w.text((pad + 8, y + 5), sec_title, fill=(195, 215, 240), font=font)
        y += 30
        for items, mh in rows_sec:
            box_h = mh + 28
            for ci, (label, sz, imgs) in enumerate(items):
                x = pad + ci * (cell_w + gap)
                draw_w.rectangle([x, y, x + cell_w, y + box_h], outline=(42, 50, 66), fill=(20, 24, 34))
                pair_w = sum(im.width for im in imgs) + 16 * max(len(imgs) - 1, 0)
                px = x + (cell_w - pair_w) // 2
                for idx, im in enumerate(imgs):
                    canvas_w.paste(im, (px, y + 6 + (mh - im.height) // 2))
                    if idx + 1 < len(imgs):
                        draw_w.line([(px + im.width + 8, y + 8), (px + im.width + 8, y + mh + 4)], fill=(36, 44, 58))
                    px += im.width + 16
                draw_w.text((x + 8, y + mh + 10), f"{label} ({sz[0]}x{sz[1]})", fill=(210, 218, 232), font=font)
            y += box_h + 10
        y += 8
    weapons_out = out_dir / "catalog_all_weapons.png"
    canvas_w.save(weapons_out)
    return ships_out, weapons_out


def main() -> None:
    parser = argparse.ArgumentParser(description="ORA Quick Paintjob Pipeline (requires artist-provided templates/).")
    parser.add_argument("--packages", nargs="+", help="Built-in or preset package IDs to build.")
    parser.add_argument("--preset-file", type=Path, help="JSON file defining one or more custom paintjob packages.")
    # Fast one-liner custom paintjob flags
    parser.add_argument("--custom-id", help="ID for a quick custom paintjob (e.g. CobaltShard).")
    parser.add_argument("--custom-name", help="In-game display name (e.g. 'Cobalt Shard').")
    parser.add_argument("--description", default=None, help="Optional concise MagicLib paintjob selector description (< 5 words).")
    parser.add_argument("--base-template", choices=list(BASE_TEMPLATE_FILES.keys()), default="red")
    parser.add_argument("--pattern", choices=[*PATTERN_GENERATORS.keys(), "greenfractal_recolor"], default="ora_fractal_asym")
    parser.add_argument("--colors", nargs=3, type=parse_rgb, metavar=("BASE", "SECONDARY", "ACCENT"), help="3 RGB colors (e.g. 38,68,112 126,132,140 28,32,42).")
    parser.add_argument("--stencil-rgb", type=parse_rgb, default=None, help="Optional unified stencil RGB (e.g. 200,178,96).")
    parser.add_argument("--lights-rgb", type=parse_rgb, default=None, help="Optional running/deck light retint RGB (e.g. 107,212,228).")
    parser.add_argument("--weapon-accent-rgb", type=parse_rgb, default=None, help="Optional custom weapon outer-cheek RGB.")
    parser.add_argument("--weapon-profile", choices=["auto", *WEAPON_PROFILES.keys()], default="auto")
    parser.add_argument("--panel-opacity", type=float, default=None, help="Override hull panel-seam Multiply opacity (default 0.56; 0.74 for crisp machined borders).")
    parser.add_argument("--line-border-boost", type=float, default=None, help="Override hull 1px dark silhouette/seam border boost (0.0=off, 0.65=crisp).")
    parser.add_argument("--highlight-opacity", type=float, default=None, help="Override hull bevel highlight opacity (default 0.35; 0.42 for crisp metal ridges).")
    parser.add_argument("--weapon-border-boost", type=float, default=None, help="Override weapon groove/outline border boost (0.0=off, 0.24=crisp).")
    parser.add_argument("--seed", type=int, default=108)
    parser.add_argument("--deck-target-lum", type=float, default=52.0)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--install", action="store_true", help="Install into graphics/ORA/paintjobs/ and data/config/paintjobs/.")
    parser.add_argument("--compare", action="store_true", help="Render comparison sheet of all installed ORA paintjobs.")
    parser.add_argument("--full-catalog", action="store_true", help="Render full 17-ship/fighter + 25-weapon catalog sheets for the built packages.")
    args = parser.parse_args()

    registry = dict(PACKAGES)
    selected: list[str] = []

    if args.preset_file:
        loaded = json.loads(args.preset_file.read_text())
        for pid, pcfg in loaded.items():
            # Convert JSON lists to RGB tuples cleanly
            pcfg["palette"] = {k: tuple(v) for k, v in pcfg["palette"].items()}
            if pcfg.get("stencil_rgb") is not None:
                pcfg["stencil_rgb"] = tuple(pcfg["stencil_rgb"])
            if pcfg.get("lights_rgb") is not None:
                pcfg["lights_rgb"] = tuple(pcfg["lights_rgb"])
            if pcfg.get("weapon_accent_rgb") is not None:
                pcfg["weapon_accent_rgb"] = tuple(pcfg["weapon_accent_rgb"])
            if pcfg.get("weapon_crown_rgb") is not None:
                pcfg["weapon_crown_rgb"] = tuple(pcfg["weapon_crown_rgb"])
            registry[pid] = pcfg
            if not args.packages:
                selected.append(pid)

    if args.custom_id:
        if not args.colors:
            parser.error("--custom-id requires --colors BASE SECONDARY ACCENT")
        registry[args.custom_id] = {
            "display_name": args.custom_name or args.custom_id,
            "description": args.description,
            "base_template": args.base_template,
            "pattern": args.pattern,
            "seed_offset": 0,
            "palette": {"base": args.colors[0], "dark": args.colors[1], "accent": args.colors[2]},
            "stencil_rgb": args.stencil_rgb,
            "lights_rgb": args.lights_rgb,
            "weapon_profile": "grey_steel" if args.weapon_profile == "auto" else args.weapon_profile,
            "weapon_accent_rgb": args.weapon_accent_rgb or args.colors[0],
        }
        selected.append(args.custom_id)

    if args.packages:
        for pid in args.packages:
            if pid not in registry:
                parser.error(f"Unknown package '{pid}'. Available: {', '.join(registry.keys())}")
            if pid not in selected:
                selected.append(pid)
    elif not selected:
        selected = list(PACKAGES.keys())

    # Verify artist template resources exist before doing any work
    for pid in selected:
        verify_artist_templates(registry[pid]["base_template"])

    hull_mask = np.array(Image.open(TEMPLATES_DIR / "10_hull_mask.png").convert("L"))
    unp_mask = np.array(Image.open(TEMPLATES_DIR / "11_unpainted_mask.png").convert("L"))
    panel_l = (255 - np.array(Image.open(TEMPLATES_DIR / "13_panel_lines_mask.png").convert("L"))).astype(np.uint8)
    hi_l = np.array(Image.open(TEMPLATES_DIR / "12_highlight_mask.png").convert("L"))
    lights_rgba = np.array(Image.open(TEMPLATES_DIR / "09_lights.png").convert("RGBA"))
    decal_ref_rgb = np.array(Image.open(TEMPLATES_DIR / BASE_TEMPLATE_FILES["red"]).convert("RGBA"))[..., :3].astype(np.float32)
    hulls = identify_hulls(hull_mask)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    built_dirs: list[tuple[str, Path]] = []
    for pid in selected:
        cfg = registry[pid]
        base_rgba = np.array(Image.open(TEMPLATES_DIR / BASE_TEMPLATE_FILES[cfg["base_template"]]).convert("RGBA"))
        pkg_dir = args.out_dir / pid
        pkg_dir.mkdir(parents=True, exist_ok=True)

        seed_off = int(cfg.get("seed_offset", 0))
        pat_name = "ora_fractal_asym" if cfg["pattern"] == "greenfractal_recolor" else cfg["pattern"]
        pw = build_pattern_weights(
            pat_name,
            hull_mask.shape,
            hulls,
            seed=args.seed + seed_off,
            hull_mask=hull_mask,
            unpainted_mask=unp_mask,
            panel_l=panel_l,
            highlight_l=hi_l,
        )
        eff_panel_op = float(cfg.get("panel_opacity", 0.56)) if args.panel_opacity is None else float(args.panel_opacity)
        eff_border = float(cfg.get("line_border_boost", 0.0)) if args.line_border_boost is None else float(args.line_border_boost)
        eff_hi_op = float(cfg.get("highlight_opacity", 0.35)) if args.highlight_opacity is None else float(args.highlight_opacity)
        eff_lights = args.lights_rgb if args.lights_rgb is not None else cfg.get("lights_rgb")
        comp = composite_ora_weathered(
            base_rgba=base_rgba,
            hull_mask=hull_mask,
            unpainted_mask=unp_mask,
            panel_l=panel_l,
            highlight_l=hi_l,
            lights_rgba=lights_rgba,
            pattern_weights=pw,
            palette=cfg["palette"],
            hulls=hulls,
            decal_ref_rgb=decal_ref_rgb,
            stencil_rgb=cfg.get("stencil_rgb"),
            lights_rgb=eff_lights,
            weather_seed=args.seed + seed_off,
            panel_opacity=eff_panel_op,
            line_border_boost=eff_border,
            highlight_opacity=eff_hi_op,
            deck_target_lum=args.deck_target_lum,
            plate_val_amp=float(cfg.get("plate_val_amp", 0.065)),
            plate_warm_amp=float(cfg.get("plate_warm_amp", 0.035)),
            spine_gunmetal=float(cfg.get("spine_gunmetal", 0.0)),
            detail_style=cfg.get("detail_style"),
        )
        Image.fromarray(comp, mode="RGBA").save(pkg_dir / f"{pid}_sheet.png")
        Image.fromarray(over_dark_bg(comp), mode="RGBA").save(pkg_dir / f"{pid}_on_dark.png")

        if cfg["pattern"] == "greenfractal_recolor":
            min_iou, mean_iou = recolor_from_greenfractal_ships(cfg["palette"]["base"], pkg_dir / "ships", comp, hulls)
        else:
            min_iou, mean_iou = slice_sheet(comp, pkg_dir / "ships", hulls)
        wprof = cfg.get("weapon_profile", "grey_steel") if args.weapon_profile == "auto" else args.weapon_profile
        wacc = args.weapon_accent_rgb or cfg.get("weapon_accent_rgb")
        wcrown = cfg.get("weapon_crown_rgb")
        wborder = args.weapon_border_boost if args.weapon_border_boost is not None else cfg.get("weapon_border_boost")
        n_wpn = recolor_ora_weapons(
            wprof,
            pkg_dir / "weapons",
            accent_override=wacc,
            crown_override=wcrown,
            border_boost_override=wborder,
        )
        write_paintjob_configs(pid, cfg, pkg_dir)
        built_dirs.append((pid, pkg_dir))
        print(f"Built {pid} -> {pkg_dir} (17 ships IoU min={min_iou:.4f} mean={mean_iou:.4f}, {n_wpn} weapons [{wprof}])")

        if args.install:
            install_package(pid, pkg_dir)

    if args.full_catalog and built_dirs:
        s_out, w_out = build_full_catalog_sheets(built_dirs, args.out_dir)
        print(f"Saved full catalog sheets: {s_out} & {w_out}")

    if args.compare:
        cmp_path = args.out_dir / "compare_all_ora_paintjobs.png"
        build_all_installed_comparison(cmp_path)
        print(f"Saved comparison sheet: {cmp_path}")


if __name__ == "__main__":
    try:
        main()
    except FileNotFoundError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
