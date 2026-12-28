package data.scripts.campaign.crisis;

import com.fs.starfarer.api.campaign.listeners.ColonyCrisesSetupListener;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;

/**
 * Attaches the Outer Rim Alliance Colony Crisis factor whenever Starsector
 * initializes HostileActivityEventIntel, and supports idempotent retroactive
 * attachment for existing mid/late-game saves.
 */
public class ORA_CrisisSetupListener implements ColonyCrisesSetupListener {

    @Override
    public void finishedAddingCrisisFactors(HostileActivityEventIntel intel) {
        attachIfMissing(intel);
    }

    public static void attachToExistingIntelIfNeeded() {
        HostileActivityEventIntel intel = HostileActivityEventIntel.get();
        if (intel != null) {
            attachIfMissing(intel);
        }
    }

    private static void attachIfMissing(HostileActivityEventIntel intel) {
        if (intel == null) {
            return;
        }
        if (intel.getFactorOfClass(ORA_HostileActivityFactor.class) == null) {
            intel.addFactor(new ORA_HostileActivityFactor(intel));
        }
    }
}
