package data.scripts.util;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import java.util.Map;
import org.apache.log4j.Logger;
import org.magiclib.paintjobs.MagicPaintjobHullMod;
import org.magiclib.paintjobs.MagicPaintjobManager;

/**
 * Deleted-paintjob cleanup strictly scoped to ORA paintjobs and ORA hulls.
 */
public final class ORA_PaintjobUtil {

    private static final String ORA_PAINTJOB_PREFIX = "ORA_";
    private static final String ORA_HULL_PREFIX = "ora_";
    private static final Logger LOG = Global.getLogger(ORA_PaintjobUtil.class);

    private ORA_PaintjobUtil() {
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

    private static boolean isOraPaintjobId(String paintjobId) {
        return paintjobId != null && paintjobId.startsWith(ORA_PAINTJOB_PREFIX);
    }

    private static boolean isOraHull(ShipVariantAPI variant) {
        return variant != null
                && variant.getHullSpec() != null
                && variant.getHullSpec().getHullId() != null
                && variant.getHullSpec().getHullId().startsWith(ORA_HULL_PREFIX);
    }

    private static boolean isPaintjobRegistered(String paintjobId) {
        return paintjobId != null && !paintjobId.isEmpty()
                && MagicPaintjobManager.getPaintjob(paintjobId) != null;
    }

    /**
     * Removes stale ORA paintjob tags and orphaned ML_skinSwap hullmods on ORA hulls
     * from a variant (and its modules). Leaves non-ORA paintjobs and valid paintjobs untouched.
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
            if (!isOraPaintjobId(appliedId) || isPaintjobRegistered(appliedId)) {
                return false;
            }
            LOG.warn("Detected deleted ORA paintjob '" + appliedId + "' on " + label + "; removing stale skin state.");
            MagicPaintjobManager.removePaintjobFromShip(variant);
            return true;
        }
        if (isOraHull(variant) && variant.hasHullMod(MagicPaintjobHullMod.ID)) {
            LOG.warn("Detected orphaned ML_skinSwap hullmod without paintjob tag on ORA hull " + label + "; removing.");
            MagicPaintjobManager.removePaintjobFromShip(variant);
            return true;
        }
        return false;
    }

    /**
     * Scans a fleet once and cleans up any members carrying deleted ORA paintjobs
     * or orphaned ML_skinSwap hullmods on ORA hulls.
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
}
