package data.scripts.util;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.loading.VariantSource;
import com.fs.starfarer.api.util.Misc;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.log4j.Logger;
import org.magiclib.paintjobs.MagicPaintjobHullMod;
import org.magiclib.paintjobs.MagicPaintjobManager;
import org.magiclib.paintjobs.MagicPaintjobSpec;

/**
 * Low-overhead cached paintjob queries, safe application, and deleted-paintjob detection for ORA.
 * Avoids repeated linear scans of MagicPaintjobManager's global paintjob registry.
 */
public final class ORA_PaintjobUtil {

    public static final String ORA_MOD_ID = "ORA";
    private static final String TAG_NO_BASE_PAINTJOBS = "ML_NoBasePaintjobs";
    private static final Logger LOG = Global.getLogger(ORA_PaintjobUtil.class);

    private static volatile boolean cacheBuilt = false;
    private static Map<String, List<MagicPaintjobSpec>> byHull = Collections.emptyMap();
    private static Map<String, List<MagicPaintjobSpec>> byFamily = Collections.emptyMap();
    private static Map<String, Map<String, MagicPaintjobSpec>> byHullAndFamily = Collections.emptyMap();

    private ORA_PaintjobUtil() {
    }

    /**
     * Clears the cached ORA paintjob indexes so they rebuild on next query.
     */
    public static synchronized void invalidateCache() {
        cacheBuilt = false;
        byHull = Collections.emptyMap();
        byFamily = Collections.emptyMap();
        byHullAndFamily = Collections.emptyMap();
    }

    private static void ensureCache() {
        if (cacheBuilt) {
            return;
        }
        synchronized (ORA_PaintjobUtil.class) {
            if (cacheBuilt) {
                return;
            }
            if (!MagicPaintjobManager.isEnabled()) {
                return;
            }

            Set<MagicPaintjobSpec> all = MagicPaintjobManager.getPaintjobs(true, true, true, true);
            if (all == null || all.isEmpty()) {
                return;
            }

            Map<String, List<MagicPaintjobSpec>> hullMap = new HashMap<>();
            Map<String, List<MagicPaintjobSpec>> familyMap = new HashMap<>();
            Map<String, Map<String, MagicPaintjobSpec>> hullFamilyMap = new HashMap<>();

            for (MagicPaintjobSpec spec : all) {
                if (spec == null || !ORA_MOD_ID.equals(spec.getModId())) {
                    continue;
                }
                String family = spec.getPaintjobFamily();
                if (family != null && !family.isEmpty()) {
                    familyMap.computeIfAbsent(family, k -> new ArrayList<>()).add(spec);
                }
                List<String> hullIds = spec.getHullIds();
                if (hullIds == null) {
                    continue;
                }
                for (String hullId : hullIds) {
                    if (hullId == null || hullId.isEmpty()) {
                        continue;
                    }
                    hullMap.computeIfAbsent(hullId, k -> new ArrayList<>()).add(spec);
                    if (family != null && !family.isEmpty()) {
                        hullFamilyMap
                                .computeIfAbsent(hullId, k -> new HashMap<>())
                                .putIfAbsent(family, spec);
                    }
                }
            }

            for (Map.Entry<String, List<MagicPaintjobSpec>> entry : hullMap.entrySet()) {
                entry.setValue(Collections.unmodifiableList(entry.getValue()));
            }
            for (Map.Entry<String, List<MagicPaintjobSpec>> entry : familyMap.entrySet()) {
                entry.setValue(Collections.unmodifiableList(entry.getValue()));
            }
            for (Map.Entry<String, Map<String, MagicPaintjobSpec>> entry : hullFamilyMap.entrySet()) {
                entry.setValue(Collections.unmodifiableMap(entry.getValue()));
            }

            byHull = Collections.unmodifiableMap(hullMap);
            byFamily = Collections.unmodifiableMap(familyMap);
            byHullAndFamily = Collections.unmodifiableMap(hullFamilyMap);
            cacheBuilt = true;
        }
    }

    /**
     * O(1) lookup of all ORA paintjobs registered for the given hull (resolving base-hull skins).
     */
    public static List<MagicPaintjobSpec> getForHull(ShipHullSpecAPI hullSpec) {
        if (hullSpec == null || !MagicPaintjobManager.isEnabled()) {
            return Collections.emptyList();
        }
        ensureCache();
        List<MagicPaintjobSpec> direct = byHull.get(hullSpec.getHullId());
        if (direct != null) {
            return direct;
        }
        if (!hullSpec.hasTag(TAG_NO_BASE_PAINTJOBS)) {
            String baseHullId = hullSpec.getBaseHullId();
            if (baseHullId != null && !baseHullId.equals(hullSpec.getHullId())) {
                List<MagicPaintjobSpec> base = byHull.get(baseHullId);
                if (base != null) {
                    return base;
                }
            }
        }
        return Collections.emptyList();
    }

    /**
     * O(1) lookup of all ORA paintjobs in the given paintjob family.
     */
    public static List<MagicPaintjobSpec> getForFamily(String family) {
        if (family == null || family.isEmpty() || !MagicPaintjobManager.isEnabled()) {
            return Collections.emptyList();
        }
        ensureCache();
        List<MagicPaintjobSpec> specs = byFamily.get(family);
        return specs != null ? specs : Collections.emptyList();
    }

    /**
     * O(1) lookup of the ORA paintjob matching a hull and paintjob family.
     */
    public static MagicPaintjobSpec getForHullAndFamily(ShipHullSpecAPI hullSpec, String family) {
        if (hullSpec == null || family == null || family.isEmpty() || !MagicPaintjobManager.isEnabled()) {
            return null;
        }
        ensureCache();
        Map<String, MagicPaintjobSpec> direct = byHullAndFamily.get(hullSpec.getHullId());
        if (direct != null) {
            MagicPaintjobSpec match = direct.get(family);
            if (match != null) {
                return match;
            }
        }
        if (!hullSpec.hasTag(TAG_NO_BASE_PAINTJOBS)) {
            String baseHullId = hullSpec.getBaseHullId();
            if (baseHullId != null && !baseHullId.equals(hullSpec.getHullId())) {
                Map<String, MagicPaintjobSpec> base = byHullAndFamily.get(baseHullId);
                if (base != null) {
                    return base.get(family);
                }
            }
        }
        return null;
    }

    /**
     * Extracts the raw paintjob ID from a variant's ML_paintjob-* tag without querying specs.
     */
    public static String getAppliedPaintjobId(ShipVariantAPI variant) {
        if (variant == null) {
            return null;
        }
        for (String tag : variant.getTags()) {
            if (tag != null && tag.startsWith(MagicPaintjobHullMod.PAINTJOB_TAG_PREFIX)) {
                return tag.substring(MagicPaintjobHullMod.PAINTJOB_TAG_PREFIX.length());
            }
        }
        return null;
    }

    /**
     * O(1) check for whether a paintjob ID is currently registered in MagicLib.
     */
    public static boolean isPaintjobRegistered(String paintjobId) {
        return paintjobId != null && !paintjobId.isEmpty()
                && MagicPaintjobManager.getPaintjob(paintjobId) != null;
    }

    /**
     * Returns the missing paintjob ID if the variant references a paintjob that has been deleted
     * or removed from the active mod list; returns null if the paintjob is valid or none is set.
     */
    public static String getDeletedPaintjobId(ShipVariantAPI variant) {
        String appliedId = getAppliedPaintjobId(variant);
        if (appliedId == null) {
            return null;
        }
        return isPaintjobRegistered(appliedId) ? null : appliedId;
    }

    /**
     * Returns true if the variant (or any of its modules) carries a deleted paintjob ID
     * or an orphaned ML_skinSwap hullmod without a paintjob tag.
     */
    public static boolean hasDeletedOrOrphanedPaintjob(ShipVariantAPI variant) {
        if (variant == null) {
            return false;
        }
        if (isSingleVariantDeletedOrOrphaned(variant)) {
            return true;
        }
        Map<String, String> modules = variant.getStationModules();
        if (modules != null && !modules.isEmpty()) {
            for (String slotId : modules.keySet()) {
                ShipVariantAPI moduleVariant = variant.getModuleVariant(slotId);
                if (isSingleVariantDeletedOrOrphaned(moduleVariant)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean hasDeletedOrOrphanedPaintjob(FleetMemberAPI member) {
        return member != null && hasDeletedOrOrphanedPaintjob(member.getVariant());
    }

    private static boolean isSingleVariantDeletedOrOrphaned(ShipVariantAPI variant) {
        if (variant == null) {
            return false;
        }
        String appliedId = getAppliedPaintjobId(variant);
        if (appliedId != null) {
            return !isPaintjobRegistered(appliedId);
        }
        return variant.hasHullMod(MagicPaintjobHullMod.ID);
    }

    /**
     * Removes stale paintjob tags and orphaned ML_skinSwap hullmods from a variant (and its modules)
     * when the referenced paintjob has been deleted. Leaves valid paintjobs untouched.
     */
    public static boolean cleanupDeletedPaintjob(ShipVariantAPI variant, String shipLabel) {
        if (variant == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }
        boolean cleaned = cleanupSingleVariant(variant, shipLabel);
        Map<String, String> modules = variant.getStationModules();
        if (modules != null && !modules.isEmpty()) {
            for (String slotId : modules.keySet()) {
                ShipVariantAPI moduleVariant = variant.getModuleVariant(slotId);
                if (cleanupSingleVariant(moduleVariant, shipLabel + " [" + slotId + "]")) {
                    cleaned = true;
                }
            }
        }
        return cleaned;
    }

    public static boolean cleanupDeletedPaintjob(FleetMemberAPI member) {
        if (member == null || member.getVariant() == null) {
            return false;
        }
        String label = member.getShipName() != null ? member.getShipName() : member.getHullId();
        return cleanupDeletedPaintjob(member.getVariant(), label);
    }

    private static boolean cleanupSingleVariant(ShipVariantAPI variant, String label) {
        if (variant == null) {
            return false;
        }
        String appliedId = getAppliedPaintjobId(variant);
        if (appliedId != null) {
            if (isPaintjobRegistered(appliedId)) {
                return false;
            }
            LOG.warn("Detected deleted paintjob '" + appliedId + "' on " + label + "; removing stale skin state.");
            MagicPaintjobManager.removePaintjobFromShip(variant);
            return true;
        }
        if (variant.hasHullMod(MagicPaintjobHullMod.ID)) {
            LOG.warn("Detected orphaned ML_skinSwap hullmod without paintjob tag on " + label + "; removing.");
            MagicPaintjobManager.removePaintjobFromShip(variant);
            return true;
        }
        return false;
    }

    /**
     * Scans a fleet once and cleans up any members carrying deleted or orphaned paintjobs.
     */
    public static int cleanupDeletedPaintjobsInFleet(CampaignFleetAPI fleet) {
        if (fleet == null || fleet.getFleetData() == null || !MagicPaintjobManager.isEnabled()) {
            return 0;
        }
        int cleaned = 0;
        for (FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
            if (cleanupDeletedPaintjob(member)) {
                cleaned++;
            }
        }
        return cleaned;
    }

    /**
     * Applies an ORA paintjob family to a fleet member (and its matching modules), optionally cloning
     * the variant first so stock/shared variants are never mutated in place.
     */
    public static boolean applyFamily(FleetMemberAPI member, String family, boolean cloneVariant) {
        if (member == null || member.getVariant() == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }
        MagicPaintjobSpec spec = getForHullAndFamily(member.getHullSpec(), family);
        if (spec == null) {
            return false;
        }
        ShipVariantAPI variant = member.getVariant();
        if (cloneVariant) {
            variant = variant.clone();
            variant.setHullVariantId(member.getHullId() + "_" + Misc.genUID());
            variant.setSource(VariantSource.REFIT);
            variant.setOriginalVariant(null);
            member.setVariant(variant, false, false);
        }
        MagicPaintjobManager.applyPaintjob(variant, spec);

        Map<String, String> modules = variant.getStationModules();
        if (modules != null && !modules.isEmpty()) {
            for (String slotId : modules.keySet()) {
                ShipVariantAPI moduleVariant = variant.getModuleVariant(slotId);
                if (moduleVariant == null) {
                    continue;
                }
                MagicPaintjobSpec moduleSpec = getForHullAndFamily(moduleVariant.getHullSpec(), family);
                if (moduleSpec != null) {
                    MagicPaintjobManager.applyPaintjob(moduleVariant, moduleSpec);
                }
            }
        }
        return true;
    }
}
