package data.scripts;

import exerelin.campaign.SectorManager;

public class ORA_NexIntegration {

    public static boolean isCorvusMode() {
        return SectorManager.getManager() != null && SectorManager.getManager().isCorvusMode();
    }
}
