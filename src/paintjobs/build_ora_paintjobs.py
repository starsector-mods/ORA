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
WEAPON_PROFILES: dict[str, dict[str, tuple[int, int, int] | float | None]] = {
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
        "main": (126, 134, 128),      # Muted sage-silver metallic (VernalBloom; calm glow backdrop)
        "accent": None,
        "crown": None,
        "base": (78, 84, 80),
        "rim_strength": 32.0,
    },
    "solstice_steel": {
        "main": (104, 118, 130),      # Muted coastal azure-pewter metallic (SolsticeAzure)
        "accent": None,
        "crown": None,
        "base": (66, 76, 86),
        "rim_strength": 36.0,
    },
    "ember_bronze": {
        "main": (116, 106, 94),       # Weathered autumn birch-bronze metallic (EquinoxEmber)
        "accent": None,
        "crown": None,
        "base": (74, 68, 62),
        "rim_strength": 34.0,
    },
    "boreal_silver": {
        "main": (118, 128, 144),      # Cool polar-slate frost metallic (BorealFrost; pairs with deep polar blue)
        "accent": None,
        "crown": None,
        "base": (66, 74, 88),
        "rim_strength": 34.0,
    },
    "diable_oxide_iron": {
        "main": (78, 74, 76),         # Warm dark forged Diable iron-gunmetal core (clean backdrop for ORA glows)
        "accent": (118, 56, 52),      # Subtle oxide terracotta outer armor cheeks (authentic Diable da turret DNA)
        "crown": None,
        "base": (52, 50, 52),
        "rim_strength": 38.0,
        "border_boost": 0.24,
    },
    "scy_gunmetal": {
        "main": (108, 122, 134),      # Desaturated SCY aerospace slate-steel housing
        "accent": (160, 164, 168),    # Clean matte SCY battleship-grey outer cheek plates
        "crown": None,
        "base": (68, 76, 84),
        "rim_strength": 36.0,
        "border_boost": 0.24,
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
            "base": (76, 102, 86),     # Soft spring meadow sage
            "dark": (158, 106, 118),   # Muted sakura blossom rose
            "accent": (194, 188, 174), # Warm sunlit petal cream
        },
        "stencil_rgb": (204, 186, 132),  # Soft pollen-gold hull stencils
        "lights_rgb": (182, 245, 206),   # Soft spring-jade deck & running lights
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
            "base": (52, 102, 134),    # Rich sunlit Aegean cerulean
            "dark": (192, 152, 98),    # Warm sun-drenched Mediterranean gold-sandstone
            "accent": (204, 198, 184), # Warm sunlit sailcloth ivory
        },
        "stencil_rgb": (224, 198, 128),  # Warm solstice gold stencils
        "lights_rgb": (255, 218, 118),   # Golden-hour solstice deck & running lights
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
            "base": (142, 126, 106),   # Warm weathered autumn birch-parchment (~60%, zero dark lava basalt)
            "dark": (132, 66, 52),     # Muted burnt-maple russet terracotta (~26%)
            "accent": (62, 68, 52),    # Deep harvest olive-moss anchor (~14%)
        },
        "stencil_rgb": (198, 172, 114),  # Warm muted harvest-gold stencils
        "lights_rgb": (244, 194, 118),   # Soft autumn lantern amber deck & running lights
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
            "base": (184, 190, 198),   # ~40% crisp arctic snow-frost
            "dark": (32, 48, 82),      # ~42% prominent deep polar midnight-blue (silhouette rim + bold digital masses)
            "accent": (96, 114, 140),  # ~18% cool frost-steel digital transition blocks
        },
        "stencil_rgb": (176, 216, 238),  # Crisp ice-crystal pale cyan stencils
        "lights_rgb": (180, 234, 255),   # Crisp polar ice-white deck & running lights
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
            "base": (136, 56, 50),     # ~74% rich uninterrupted Diable oxide terracotta-red (da/ships DNA)
            "dark": (56, 44, 42),      # ~14% subtle dark iron-umber stern/cowling plates (never blocky black)
            "accent": (218, 208, 202), # ~12% crisp hull-conforming off-white squadron bands (storm/hayle/pandemonium DNA)
        },
        "stencil_rgb": (200, 190, 182),  # Crisp bone-white hull stencils
        "lights_rgb": (107, 212, 228),   # Signature cold Diable cyan-teal optical & deck glow
        "panel_opacity": 0.74,
        "line_border_boost": 0.65,
        "highlight_opacity": 0.42,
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
            "base": (84, 106, 122),    # ~70% sleek unified SCY cool aerospace slate-blue (nemeanLion/lamia DNA)
            "dark": (152, 160, 166),   # ~25% cohesive architectural light cool-steel carapace/collar zones
            "accent": (204, 150, 56),  # ~5% razor-thin precision SCY ochre-gold seam/edge trim (lamia/alecto DNA)
        },
        "stencil_rgb": (176, 82, 62),    # Terracotta-red technical warning markings (SCY_keto flash DNA)
        "lights_rgb": (145, 200, 255),   # Crisp SCY sky-ice blue deck & running lights
        "panel_opacity": 0.74,
        "line_border_boost": 0.65,
        "highlight_opacity": 0.42,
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


def labels_to_one_hot_ss(label_img: Image.Image, target_w: int, target_h: int) -> np.ndarray:
    arr = np.array(label_img, dtype=np.uint8)
    weights = np.zeros((3, target_h, target_w), dtype=np.float32)
    for k in (0, 1, 2):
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
    """Spring (Diable Lilium + Nes's SAW Reef): smooth sage-to-sakura gradient, organic dappled bloom & delicate cream contour piping."""
    h, w = hull_crop.shape
    max_dim = max(h, w)
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    med_edge = float(np.median(edge_dist[p_bool])) if p_bool.any() else 6.0

    n_lo = _value_noise_2d(h, w, max(10, min(34, max_dim // 6)), rng)
    n_md = _value_noise_2d(h, w, max(5, min(14, max_dim // 16)), rng)
    n_hi = _value_noise_2d(h, w, max(3, min(7, max_dim // 32)), rng)

    # Scale edge proximity to actual paintable rail thickness so narrow cruisers (Beatitude) bloom richly like capitals
    rim_scale = max(4.0, min(24.0, med_edge * 1.95))
    edge_prox = 1.0 - np.clip(edge_dist / rim_scale, 0.0, 1.0)
    prow_bloom = np.clip(1.0 - ny / 0.42, 0.0, 1.0) ** 1.25
    aft_whisper = np.clip((ny - 0.72) / 0.28, 0.0, 1.0) ** 1.35 * 0.62
    bloom_field = 0.62 * prow_bloom + 0.48 * (edge_prox ** 1.25) + aft_whisper + 0.34 * n_lo + 0.18 * n_md
    w_sakura = smoothstep(0.54, 0.90, bloom_field)

    dapple_band = smoothstep(0.30, 0.62, bloom_field) * (1.0 - 0.50 * w_sakura)
    dapple = smoothstep(0.24, 0.50, 0.65 * n_md + 0.35 * n_hi) * dapple_band
    w_sakura = np.clip(w_sakura + 0.72 * dapple, 0.0, 1.0)

    # Delicate Petal Cream contour pinstripe calibrated to rail width (~6-11% on every hull, never swallowing Beatitude)
    p_in = max(1.2, min(3.4, med_edge * 0.45))
    p_w = max(0.9, min(1.8, med_edge * 0.22))
    pipe = smoothstep(p_in - 0.6, p_in + 0.2, edge_dist) * (1.0 - smoothstep(p_in + p_w, p_in + p_w + 0.9, edge_dist))
    pipe = pipe * smoothstep(0.76, 0.14, ny)
    prow_mist = smoothstep(0.16, 0.01, ny) * smoothstep(0.55, 0.10, nx_sym) * (0.45 + 0.55 * smoothstep(-0.2, 0.4, n_lo))
    w_cream = np.clip(np.maximum(pipe * 0.85, prow_mist * 0.70), 0.0, 1.0)

    w2 = w_cream
    w1 = w_sakura * (1.0 - w2)
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)
    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_solstice_maritime(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Summer (Mayasuran Navy Elite + Homeworld): panel-locked architectural color blocking with guaranteed 62/26/12 balance."""
    h, w = hull_crop.shape
    max_dim = max(h, w)
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    w0 = np.ones((h, w), dtype=np.float32)
    w1 = np.zeros((h, w), dtype=np.float32)
    w2 = np.zeros((h, w), dtype=np.float32)

    flavor = int(rng.integers(0, 3))
    # Score every segmented armor plate by its architectural zone, then budget sandstone strictly to ~24-30% of hull!
    plate_info = []
    if n_plates > 0:
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if area < 4:
                continue
            py = float(ny[sl][pm].mean())
            px = float(nx_sym[sl][pm].mean())
            # Score for warm sandstone architectural blocking (prow shoulders + stern/flank anchors)
            if flavor == 0:
                s_score = max(1.0 - py / 0.34, (py - 0.68) / 0.32 * (0.4 + 0.6 * px))
                l_score = 1.0 - abs(py - 0.30) / 0.14
            elif flavor == 1:
                s_score = max(1.0 - py / 0.28, (py - 0.66) / 0.34)
                l_score = 1.0 - abs(py - 0.50) / 0.12
            else:
                s_score = max(1.0 - abs(py - 0.20) / 0.18, (py - 0.70) / 0.30)
                l_score = 1.0 - py / 0.16
            plate_info.append((pid, sl, pm, area, s_score, l_score))

    # Budget Sandstone plates cleanly to ~26% of paintable hull armor (never 0.3% and never 88%!)
    target_sand = total_px * (0.28 if max_dim > 60 else 0.30)
    used_sand = 0
    sand_pids: set[int] = set()
    for pid, sl, pm, area, s_score, _ in sorted(plate_info, key=lambda t: t[4], reverse=True):
        if s_score <= 0.05:
            break
        if used_sand + area <= target_sand * 1.18 or used_sand < target_sand * 0.55:
            w1[sl] = np.where(pm, 1.0, w1[sl])
            w0[sl] = np.where(pm, 0.0, w0[sl])
            used_sand += area
            sand_pids.add(pid)
        if used_sand >= target_sand:
            break

    # Budget Sailcloth Ivory accent plates strictly to ~7-10% (leaving ~62-66% rich Aegean Cerulean!)
    target_linen = total_px * (0.07 if max_dim > 60 else 0.14)
    used_linen = 0
    for pid, sl, pm, area, _, l_score in sorted(plate_info, key=lambda t: t[5], reverse=True):
        if pid in sand_pids or l_score <= 0.15:
            continue
        if used_linen + area <= target_linen * 1.25:
            w2[sl] = np.where(pm, 1.0, w2[sl])
            w0[sl] = np.where(pm, 0.0, w0[sl])
            used_linen += area
        if used_linen >= target_linen:
            break

    # Add ONE crisp Homeworld / Mayasuran symmetrical chevron/double-pinstripe collar (with subtle paint wear!)
    if max_dim > 60:
        W, H = w * SS, h * SS
        stripe_img = Image.new("L", (W, H), 0)
        sd = ImageDraw.Draw(stripe_img)
        cx = W * 0.5
        tw = max(2.2, min(4.8, H * 0.011)) * SS
        gap = tw * 1.15
        y_col = H * (0.28 if flavor != 2 else 0.62)
        dy = W * (0.20 if flavor != 1 else 0.14)
        for off in (0.0, tw + gap):
            sd.polygon([
                (cx, y_col + off), (W + 8, y_col + dy + off),
                (W + 8, y_col + dy + off + tw), (cx, y_col + off + tw),
                (-8, y_col + dy + off + tw), (-8, y_col + dy + off),
            ], fill=255)
        stripe = np.array(stripe_img, dtype=np.float32).reshape(h, SS, w, SS).mean(axis=(1, 3)) / 255.0
        chip = _value_noise_2d(h, w, 4, rng)
        stripe = np.clip(stripe * smoothstep(-0.35, 0.10, chip + 0.35), 0.0, 1.0)
        w2 = np.maximum(w2, stripe)
        w1 = w1 * (1.0 - stripe)
        w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)

    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_equinox_aggressor(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Autumn (JASDF F-15DJ Aggressor / Woodland Camo): bold hard-edged organic russet & olive-moss camo islands over birch-parchment."""
    h, w = hull_crop.shape
    max_dim = max(h, w)
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)

    c_big = max(14, min(42, max_dim // 5))
    c_mid = max(7, min(20, max_dim // 11))

    f_russet = 0.72 * _value_noise_2d(h, w, c_big, rng) + 0.28 * _value_noise_2d(h, w, c_mid, rng)
    f_olive = 0.72 * _value_noise_2d(h, w, c_big, rng) + 0.28 * _value_noise_2d(h, w, c_mid, rng)

    flip = 1.0 if rng.random() < 0.5 else -1.0
    xx = np.linspace(-1.0, 1.0, w, dtype=np.float32)[None, :] * flip
    bias_r = 0.22 * np.sin((ny * 2.2 - xx * 0.65) * math.pi)
    bias_o = 0.22 * np.cos((ny * 2.0 + xx * 0.75) * math.pi)

    # Crisp anti-aliased hard edges (hand-masked spray-booth aircraft camo, zero glowing veins!)
    w_russet = smoothstep(0.18, 0.25, f_russet + bias_r)
    w_olive = smoothstep(0.36, 0.43, f_olive + bias_o)

    if max_dim <= 60:
        w_russet = smoothstep(0.08, 0.16, f_russet + 0.30 * (0.5 - ny))
        w_olive = smoothstep(0.24, 0.32, f_olive + 0.30 * (ny - 0.5))

    w2 = w_olive
    w1 = w_russet * (1.0 - w2)
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)
    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_boreal_digital(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Winter (Nes's SAW Agent + Su-57 Digital): prominent deep polar midnight-blue rim & bold stepped digital masses balanced against snow-frost."""
    h, w = hull_crop.shape
    max_dim = max(h, w)
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)

    # Bold hull-hugging Deep Polar Midnight-Blue outer armor frame
    rim_w = 2.6 if max_dim <= 60 else (4.6 if max_dim <= 165 else 6.8)
    w_rim = 1.0 - smoothstep(rim_w * 0.78, rim_w * 1.12, edge_dist)

    def stepped_grid(cell: int) -> np.ndarray:
        gh, gw = max(2, (h + cell - 1) // cell), max(2, (w + cell - 1) // cell)
        g = rng.uniform(0.0, 1.0, size=(gh, gw)).astype(np.float32)
        return np.repeat(np.repeat(g, cell, axis=0), cell, axis=1)[:h, :w]

    if max_dim <= 60:
        c_mac, c_mid, c_mic = 7, 4, 2
    elif max_dim <= 165:
        c_mac, c_mid, c_mic = 14, 7, 3
    else:
        c_mac, c_mid, c_mic = 22, 11, 5

    g_mac = stepped_grid(c_mac)
    g_mid = stepped_grid(c_mid)
    g_mic = stepped_grid(c_mic)

    # Two broad asymmetric polar-night digital masses so deep midnight-blue commands ~42% of the hull alongside ~40% snow-white & ~18% frost-steel
    flip = 1.0 if rng.random() < 0.5 else -1.0
    xx = np.linspace(-1.0, 1.0, w, dtype=np.float32)[None, :] * flip
    yy = ny[:, :]
    z1 = np.exp(-(((xx + 0.36) ** 2) / 0.85 + ((yy - 0.25) ** 2) / 0.095))
    z2 = np.exp(-(((xx - 0.36) ** 2) / 0.85 + ((yy - 0.73) ** 2) / 0.105))
    zone = np.clip(np.maximum(z1, z2), 0.0, 1.0)

    dig_field = 0.50 * g_mac + 0.32 * g_mid + 0.18 * g_mic + 0.44 * zone
    # Crisp orthogonal stepped masks: prominent midnight-blue core blocks + frost-steel stepped edge bridges
    dig_frost = (dig_field > 0.58).astype(np.float32)
    dig_midnight = (dig_field > 0.72).astype(np.float32)

    w1 = np.clip(np.maximum(w_rim, dig_midnight), 0.0, 1.0)  # Prominent deep polar midnight-blue
    w2 = dig_frost * (1.0 - w1)                              # Cool frost-steel stepped transition
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)                    # Crisp snow-frost white
    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


def gen_diable_stripe(
    hull: dict,
    rng: np.random.Generator,
    hull_crop: np.ndarray,
    paintable_crop: np.ndarray,
    panel_crop: np.ndarray,
) -> np.ndarray:
    """Diable Avionics (da) hull-conforming livery (storm/hayle/pandemonium lineage):
    ~74% clean oxide terracotta-red, ~14% symmetrical stern/cowling dark iron-umber plates,
    ~12% silhouette-matched horizontal bulkhead bars & wing-swept chevrons (zero repeating diagonal wallpaper)."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    name = hull["name"]
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    total_px = max(int(p_bool.sum()), 1)
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    w0 = np.ones((h, w), dtype=np.float32)   # Clean oxide terracotta-red
    w1 = np.zeros((h, w), dtype=np.float32)  # Symmetrical dark iron-umber stern/cowling trim
    w2 = np.zeros((h, w), dtype=np.float32)  # Silhouette-conforming off-white squadron bands

    # Step 1: Symmetrical dark iron-umber structural caps ONLY at aft engine cowlings (and subtle prow tips on capitals)
    if max(h, w) > 60 and n_plates > 0:
        plate_info = []
        objs = ndimage.find_objects(plates)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if area < 5:
                continue
            py = float(ny[sl][pm].mean())
            # Keep dark plates strictly localized to aft engine cowlings (bottom ~14%) so the red body stays commanding
            score = (py - 0.82) / 0.18
            if name in ("ora_enlightenment", "ora_discernment") and py < 0.08:
                score = max(score, 0.75)
            if score > 0.05:
                plate_info.append((pid, sl, pm, area, score))

        target_dark = total_px * 0.11
        used_dark = 0
        for _, sl, pm, area, _ in sorted(plate_info, key=lambda t: t[4], reverse=True):
            if used_dark + area <= target_dark * 1.25:
                w1[sl] = np.where(pm, 1.0, w1[sl])
                used_dark += area
            if used_dark >= target_dark:
                break
        w1 = np.maximum(w1, w1[:, ::-1]) * p_bool.astype(np.float32)
    elif max(h, w) <= 60:
        w1 = (ny > 0.78).astype(np.float32) * p_bool.astype(np.float32)

    # Step 2: Hand-tailored hull-conforming white identification bands (no generic slanted wallpaper!)
    s_img = Image.new("L", (W, H), 0)
    sd = ImageDraw.Draw(s_img)
    cx = W * 0.5

    def h_band(y_frac: float, h_px: float, x_min_frac: float = 0.0, x_max_frac: float = 1.0) -> None:
        y0 = y_frac * H
        bh = h_px * SS
        sd.rectangle([x_min_frac * W, y0, x_max_frac * W, y0 + bh], fill=255)

    def sym_chevron(y_center_frac: float, slope_dy_frac: float, thick_px: float, x_start_sym: float = 0.0) -> None:
        # Symmetrical V-chevron following swept wings (like Diable hayle / pandemonium wings)
        yc = y_center_frac * H
        dy = slope_dy_frac * W
        tw = thick_px * SS
        dx0 = x_start_sym * cx
        # Right wing (\) and mirrored Left wing (/)
        sd.polygon([
            (cx + dx0, yc + dy * x_start_sym), (W + 4, yc + dy),
            (W + 4, yc + dy + tw), (cx + dx0, yc + dy * x_start_sym + tw),
        ], fill=255)
        sd.polygon([
            (cx - dx0, yc + dy * x_start_sym), (-4, yc + dy),
            (-4, yc + dy + tw), (cx - dx0, yc + dy * x_start_sym + tw),
        ], fill=255)

    if name == "ora_enlightenment":
        # Wide diamond-wing capital: symmetrical swept wing bands hugging the side wing flares + clean horizontal bow collar
        h_band(0.145, 11.0)
        h_band(0.175, 4.0)
        sym_chevron(0.325, 0.30, 12.0, x_start_sym=0.22)
        sym_chevron(0.365, 0.30, 4.5, x_start_sym=0.26)
    elif name == "ora_discernment":
        # Long fleet carrier (Diable Storm style!): clean horizontal twin deck-ID bars on mid-carrier flanks ONLY
        h_band(0.355, 13.0)
        h_band(0.392, 5.0)
        h_band(0.420, 11.0)
    elif name in ("ora_beatitude", "ora_felicity"):
        # Long narrow rail cruisers: crisp horizontal twin nose-collar rings + clean unbroken red lower hull
        h_band(0.165, 10.0)
        h_band(0.205, 4.5)
        h_band(0.232, 8.0)
    elif name == "ora_revelation":
        # Mid-bulge cruiser: symmetrical forward shoulder chevron following the hull flare + crisp aft horizontal tick
        sym_chevron(0.235, 0.24, 9.5, x_start_sym=0.10)
        sym_chevron(0.278, 0.24, 3.8, x_start_sym=0.15)
        h_band(0.755, 6.0)
    elif name == "ora_elevation":
        # Hammerhead T-cruiser: crisp horizontal paired wing bands across the upper hammerhead ONLY
        h_band(0.185, 11.0)
        h_band(0.235, 4.5)
        h_band(0.268, 8.5)
    elif name in ("ora_harmony", "ora_sanctuary"):
        # Elongated destroyers: clean horizontal twin shoulder bands (Storm style), leaving the rest solid oxide-red
        h_band(0.22, 9.0)
        h_band(0.275, 4.0)
    elif name == "ora_communion":
        # Twin-hull carrier: symmetrical horizontal launch-bay framing bands
        h_band(0.30, 8.5)
        h_band(0.41, 4.0)
        h_band(0.62, 6.5)
    elif name == "ora_grace":
        # Diamond destroyer: symmetrical 45-deg chevrons strictly parallel to its diamond leading edges (Hayle style!)
        sym_chevron(0.11, 0.48, 9.5, x_start_sym=0.0)
        sym_chevron(0.20, 0.48, 4.0, x_start_sym=0.0)
    elif name in ("ora_ascension", "ora_mirth"):
        # Wide frigates: clean symmetrical horizontal outer-wing identification bands
        h_band(0.34, 7.5, 0.0, 0.34)
        h_band(0.34, 7.5, 0.66, 1.0)
        h_band(0.48, 3.5, 0.0, 0.32)
        h_band(0.48, 3.5, 0.68, 1.0)
    elif name == "ora_bliss":
        # Narrow frigate: crisp horizontal twin nose collar rings
        h_band(0.21, 7.5)
        h_band(0.28, 3.5)
    else:
        # 4 Fighters (wisdom, fervor, awareness, allure): crisp symmetrical wingtip / leading-edge collar stripe
        if name in ("ora_awareness", "ora_allure"):
            sym_chevron(0.20, 0.34, 4.2, x_start_sym=0.10)
        else:
            h_band(0.30, 4.5)

    stripe = np.array(s_img, dtype=np.float32).reshape(h, SS, w, SS).mean(axis=(1, 3)) / 255.0
    # Break cleanly only at deep armor panel seams (zero blurry halo or speckled noise)
    seam_break = smoothstep(105.0, 175.0, panel_crop.astype(np.float32))
    w2 = np.clip(stripe * (0.55 + 0.45 * seam_break), 0.0, 1.0)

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
    """Scy Nation (SCY) architectural livery (SCY_lamia / SCY_nemeanLion / SCY_keto / SCY_alecto lineage):
    ~70% unified sleek cool slate-blue hull, ~25% cohesive hull-conforming light cool-steel carapace/collar zone,
    ~5% razor-thin precision ochre-gold seam pinstripe hugging that architectural boundary (zero hazard-tape wallpaper)."""
    h, w = hull_crop.shape
    W, H = w * SS, h * SS
    name = hull["name"]
    ny, nx_sym, edge_dist, in_hull = _hull_anatomy_fields(hull_crop, paintable_crop)
    p_bool = paintable_crop > 127
    plates, n_plates = _segment_armor_plates(paintable_crop, panel_crop)

    w0 = np.ones((h, w), dtype=np.float32)   # Unified sleek SCY cool slate-blue
    w1 = np.zeros((h, w), dtype=np.float32)  # Cohesive light cool-steel architectural carapace / bow collar
    w2 = np.zeros((h, w), dtype=np.float32)  # Razor-thin (2.5-3.5px) precision SCY ochre-gold edge trim

    # Draw cohesive architectural light-steel mask (channel 1) + precision thin ochre-gold seam pinstripe (channel 2)
    # directly aligned to each hull's real geometry (wings, launch bay, diamond prow, hammerhead)
    z_img = Image.new("L", (W, H), 0)
    zd = ImageDraw.Draw(z_img)
    cx = W * 0.5

    def h_zone_with_trim(y0_f: float, y1_f: float, trim_top: bool, trim_bot: bool, trim_px: float = 3.2) -> None:
        y0, y1 = y0_f * H, y1_f * H
        tw = trim_px * SS
        zd.rectangle([0, y0, W, y1], fill=1)
        if trim_top:
            zd.rectangle([0, y0 - tw, W, y0], fill=2)
        if trim_bot:
            zd.rectangle([0, y1, W, y1 + tw], fill=2)

    def chevron_zone_with_trim(y_top_f: float, y_bot_f: float, slope_dy_f: float, trim_px: float = 3.2, trim_top: bool = False, trim_bot: bool = True) -> None:
        yt, yb = y_top_f * H, y_bot_f * H
        dy = slope_dy_f * W
        tw = trim_px * SS
        zd.polygon([
            (cx, yt), (W + 4, yt + dy), (W + 4, yb + dy), (cx, yb),
            (-4, yb + dy), (-4, yt + dy),
        ], fill=1)
        if trim_top:
            zd.polygon([
                (cx, yt - tw), (W + 4, yt + dy - tw), (W + 4, yt + dy), (cx, yt),
                (-4, yt + dy), (-4, yt + dy - tw),
            ], fill=2)
        if trim_bot:
            zd.polygon([
                (cx, yb), (W + 4, yb + dy), (W + 4, yb + dy + tw), (cx, yb + tw),
                (-4, yb + dy + tw), (-4, yb + dy),
            ], fill=2)

    if name == "ora_enlightenment":
        # Broad light-steel wing carapace across the flared diamond mid-wings + razor-thin ochre lower bevel pinstripe (SCY_lamia!)
        chevron_zone_with_trim(0.28, 0.45, 0.28, trim_px=3.5, trim_top=False, trim_bot=True)
        # Subtle light-steel bow prow cap
        h_zone_with_trim(0.0, 0.11, trim_top=False, trim_bot=False)
    elif name == "ora_discernment":
        # Clean SCY_keto-inspired light-steel forward launch-bay carapace bounded by ONE crisp 3.5px ochre bulkhead line
        h_zone_with_trim(0.0, 0.265, trim_top=False, trim_bot=True, trim_px=3.5)
        # Subtle symmetrical ochre intake tick along the mid-hull flare step
        zd.rectangle([0, 0.34 * H, W * 0.18, 0.34 * H + 3.2 * SS], fill=2)
        zd.rectangle([W * 0.82, 0.34 * H, W, 0.34 * H + 3.2 * SS], fill=2)
    elif name in ("ora_beatitude", "ora_felicity"):
        # Sleek slate-blue long rails + crisp light-steel forward prow collar edged by a single 3px ochre pinstripe
        h_zone_with_trim(0.0, 0.23, trim_top=False, trim_bot=True, trim_px=3.2)
    elif name == "ora_revelation":
        # Cohesive light-steel mid-bulge carapace framed by razor-thin ochre fore & aft seam pinstripes
        h_zone_with_trim(0.24, 0.44, trim_top=True, trim_bot=True, trim_px=2.8)
    elif name == "ora_elevation":
        # Light-steel hammerhead upper wing carapace edged cleanly along the hammerhead underside by ONE 3.2px ochre line
        h_zone_with_trim(0.0, 0.31, trim_top=False, trim_bot=True, trim_px=3.2)
    elif name in ("ora_harmony", "ora_sanctuary"):
        # Clean light-steel forward bow carapace + crisp 2.8px ochre bulkhead separator
        h_zone_with_trim(0.0, 0.27, trim_top=False, trim_bot=True, trim_px=2.8)
    elif name == "ora_communion":
        # Twin-hull carrier: light-steel inner bay cheeks flanking the hangar + vertical 3px ochre bay-lip pinstripe
        zd.rectangle([W * 0.16, 0, W * 0.84, H], fill=1)
        tw = 3.0 * SS
        zd.rectangle([W * 0.16 - tw, 0, W * 0.16, H], fill=2)
        zd.rectangle([W * 0.84, 0, W * 0.84 + tw, H], fill=2)
    elif name == "ora_grace":
        # Diamond destroyer: light-steel forward diamond prow chevron + crisp 3px ochre bevel line parallel to its wings!
        chevron_zone_with_trim(-0.08, 0.19, 0.48, trim_px=3.2, trim_top=False, trim_bot=True)
    elif name in ("ora_ascension", "ora_mirth"):
        # Wide frigates (SCY_alecto style!): light-steel upper prow brow + neat symmetrical ochre aft intake bars
        h_zone_with_trim(0.0, 0.30, trim_top=False, trim_bot=False)
        tw = 3.0 * SS
        zd.rectangle([0, 0.72 * H, W * 0.30, 0.72 * H + tw], fill=2)
        zd.rectangle([W * 0.70, 0.72 * H, W, 0.72 * H + tw], fill=2)
    elif name == "ora_bliss":
        h_zone_with_trim(0.0, 0.28, trim_top=False, trim_bot=True, trim_px=2.8)
    else:
        # 4 Fighters (SCY_alecto style): light-steel forward nose carapace + razor-thin 2px symmetrical ochre collar/intake trim
        h_zone_with_trim(0.0, 0.34, trim_top=False, trim_bot=True, trim_px=2.0)

    raw_w = labels_to_one_hot_ss(z_img, w, h)
    w1 = raw_w[1]
    w2 = raw_w[2]

    # Snap small plate slivers cleanly to their majority steel/slate tone so panel lines act as true architectural borders!
    if max(h, w) > 60 and n_plates > 0:
        objs = ndimage.find_objects(plates)
        total_px = max(int(p_bool.sum()), 1)
        for pid, sl in enumerate(objs, 1):
            if sl is None:
                continue
            pm = plates[sl] == pid
            area = int(pm.sum())
            if 4 <= area <= total_px * 0.035:
                # Only snap base/light-steel transition; keep the razor-thin ochre trim intact
                if float(w2[sl][pm].mean()) < 0.08:
                    dom_light = float(w1[sl][pm].mean()) >= 0.50
                    w1[sl] = np.where(pm, 1.0 if dom_light else 0.0, w1[sl])

    # Crisp panel-seam break on the razor-thin ochre trim
    seam_break = smoothstep(105.0, 175.0, panel_crop.astype(np.float32))
    w2 = np.clip(w2 * (0.55 + 0.45 * seam_break), 0.0, 1.0)
    w1 = w1 * (1.0 - w2)
    w0 = np.clip(1.0 - w1 - w2, 0.0, 1.0)
    return np.stack([w0, w1, w2], axis=0).astype(np.float32)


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
) -> np.ndarray:
    H, W = sheet_shape
    weights = np.zeros((3, H, W), dtype=np.float32)
    weights[0] = 1.0
    gen_fn = PATTERN_GENERATORS[pattern_name]
    is_anat = pattern_name in ANATOMY_PATTERN_GENERATORS
    for i, hull in enumerate(hulls):
        x0, y0, x1, y1 = hull["bbox"]
        rng = np.random.default_rng(seed * 3137 + i * 9103)
        if is_anat:
            assert hull_mask is not None and unpainted_mask is not None and panel_l is not None
            hc = hull_mask[y0:y1, x0:x1]
            pc = ((hull_mask[y0:y1, x0:x1] > 127) & (unpainted_mask[y0:y1, x0:x1] > 127)).astype(np.uint8) * 255
            pl = panel_l[y0:y1, x0:x1]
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
        vals = rng.uniform(-0.065, 0.065, size=n + 1).astype(np.float32)
        warms = rng.uniform(-0.035, 0.035, size=n + 1).astype(np.float32)
        vals[0] = 0.0
        warms[0] = 0.0
        val_map = vals[lbl]
        warm_map = warms[lbl]
    val_map = ndimage.gaussian_filter(val_map, sigma=0.7)
    warm_map = ndimage.gaussian_filter(warm_map, sigma=0.7)
    return val_map, warm_map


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

    # Per-armor-plate subtle tonal & color-temperature variation (breaks flat digital fill cleanly inside seams)
    plate_val, plate_warm = build_plate_variation(hull_mask, unpainted_mask, panel_l, seed=weather_seed + 17)
    pat_rgb = pat_rgb * (1.0 + plate_val[..., None])
    pat_rgb = np.clip(
        pat_rgb + plate_warm[..., None] * np.array([18.0, 6.0, -14.0], dtype=np.float32).reshape(1, 1, 3),
        0.0,
        255.0,
    )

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
        seam_mul = (1.0 - eff_panel_op * seam_depth) * grime_mul

        # Tight 1px crisp dark machined edge hugging outer hull silhouette & unpainted spine boundary
        hull_ed = ndimage.distance_transform_edt(hull_mask > 127).astype(np.float32)
        unp_ed = ndimage.distance_transform_edt((hull_mask > 127) & (unpainted_mask > 127)).astype(np.float32)
        outer_rim = (1.0 - smoothstep(0.6, 1.55, hull_ed)) * (0.36 * line_border_boost)
        spine_rim = (1.0 - smoothstep(0.6, 1.45, unp_ed)) * (0.22 * line_border_boost)

        border_mul = np.clip(1.0 - np.maximum(outer_rim, spine_rim), 0.60, 1.0)
        pat_lined = pat_shaded * (seam_mul * border_mul)[..., None]
    else:
        panel_blur = ndimage.gaussian_filter(panel_f, sigma=1.25)
        grime_mul = 1.0 - 0.11 * (1.0 - panel_blur)
        eff_panel_op = np.clip(panel_opacity + 0.12 * light_paint[..., 0], 0.0, 0.88)
        pat_lined = pat_shaded * ((1.0 - eff_panel_op * (1.0 - panel_f)) * grime_mul)[..., None]

    # Bevel-preserve v2 + crisp cool metallic specular rim & subtle exposed-ridge scuffing
    hi_raw = (highlight_l.astype(np.float32) / 255.0)[..., None]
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
    scuff = rim * np.clip(0.55 + 0.45 * n_med[..., None], 0.0, 1.0) * 0.13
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
    crown_val = crown_override if crown_override is not None else prof.get("crown")
    t_crown = np.array(crown_val, dtype=np.float32).reshape(1, 1, 3) if crown_val is not None else None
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
            trim_w = _build_weapon_trim_mask(wmask, gf_lum)
            acc_ratio = np.where(ratio <= 1.18, ratio, 1.18 + 0.32 * np.tanh((ratio - 1.18) / 0.45))
            acc_rgb = np.clip(t_acc * acc_ratio[..., None], 0.0, 250.0)
            recolored = recolored * (1.0 - trim_w[..., None]) + acc_rgb * trim_w[..., None]

        if t_crown is not None and not is_under:
            crown_w = _build_weapon_crown_mask(wmask, trim_w, gf_lum)[..., None]
            c_ratio = np.where(ratio <= 1.12, ratio, 1.12 + 0.22 * np.tanh((ratio - 1.12) / 0.35))
            crown_rgb_img = np.clip(t_crown * c_ratio[..., None], 0.0, 248.0)
            recolored = recolored * (1.0 - crown_w) + crown_rgb_img * crown_w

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
