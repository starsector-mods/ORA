package data.missions.ora_testingRange;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.mission.FleetSide;
import com.fs.starfarer.api.mission.MissionDefinitionAPI;
import com.fs.starfarer.api.mission.MissionDefinitionPlugin;

public class MissionDefinition implements MissionDefinitionPlugin {

    private static final String PLAYER_FLAGSHIP = "ora_enlightenment_artillery";

    private static final String[] PLAYER_CAPITALS = {
        "ora_discernment_combat"
    };

    private static final String[] PLAYER_CRUISERS = {
        "ora_beatitude_artillery",
        "ora_revelation_artillery",
        "ora_elevation_blaster",
        "ora_felicity_support"
    };

    private static final String[] PLAYER_DESTROYERS = {
        "ora_harmony_blaster",
        "ora_grace_pulse",
        "ora_sanctuary_blaster",
        "ora_communion_support"
    };

    private static final String[] PLAYER_FRIGATES = {
        "ora_ascension_combat",
        "ora_mirth_blaster",
        "ora_bliss_pulse"
    };

    private static final String ENEMY_TARGET_VARIANT = "condor_Support";
    private static final int ENEMY_TARGET_COUNT = 6;

    @Override
    public void defineMission(MissionDefinitionAPI api) {
        api.initFleet(FleetSide.PLAYER, "ANS", FleetGoal.ATTACK, false);
        api.initFleet(FleetSide.ENEMY, "HSS", FleetGoal.ATTACK, true);

        api.setFleetTagline(FleetSide.PLAYER, "Testing grounds");
        api.setFleetTagline(FleetSide.ENEMY, "Targets");

        api.addBriefingItem("Evaluate ORA ship systems, weapon loadouts, and broadside handling.");
        api.addBriefingItem("Full playable Alliance Navy hull roster available for deployment.");

        addShip(api, FleetSide.PLAYER, PLAYER_FLAGSHIP, true);
        addShipList(api, FleetSide.PLAYER, PLAYER_CAPITALS);
        addShipList(api, FleetSide.PLAYER, PLAYER_CRUISERS);
        addShipList(api, FleetSide.PLAYER, PLAYER_DESTROYERS);
        addShipList(api, FleetSide.PLAYER, PLAYER_FRIGATES);

        addRepeatedShip(api, FleetSide.ENEMY, ENEMY_TARGET_VARIANT, ENEMY_TARGET_COUNT);

        float width = 15000f;
        float height = 11000f;
        api.initMap(-width / 2f, width / 2f, -height / 2f, height / 2f);

        float minX = -width / 2f;
        float minY = -height / 2f;

        for (int i = 0; i < 7; i++) {
            float x = (float) Math.random() * width - width / 2f;
            float y = (float) Math.random() * height - height / 2f;
            float radius = 100f + (float) Math.random() * 800f;
            api.addNebula(x, y, radius);
        }

        api.addObjective(minX + width * 0.7f, minY + height * 0.25f, "sensor_array");
        api.addObjective(minX + width * 0.8f, minY + height * 0.75f, "nav_buoy");
        api.addObjective(minX + width * 0.2f, minY + height * 0.25f, "nav_buoy");
    }

    private static void addShip(MissionDefinitionAPI api, FleetSide side, String variantId, boolean isFlagship) {
        if (variantId == null || Global.getSettings().getVariant(variantId) == null) {
            return;
        }
        api.addToFleet(side, variantId, FleetMemberType.SHIP, isFlagship);
    }

    private static void addShipList(MissionDefinitionAPI api, FleetSide side, String[] variantIds) {
        if (variantIds == null) {
            return;
        }
        for (int i = 0; i < variantIds.length; i++) {
            addShip(api, side, variantIds[i], false);
        }
    }

    private static void addRepeatedShip(MissionDefinitionAPI api, FleetSide side, String variantId, int count) {
        for (int i = 0; i < count; i++) {
            addShip(api, side, variantId, false);
        }
    }
}
