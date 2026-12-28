package data.scripts.world.systems;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.JumpPointAPI;
import com.fs.starfarer.api.campaign.OrbitAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SectorGeneratorPlugin;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.MusicPlayerPluginImpl;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.StarTypes;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.ids.Terrain;
import com.fs.starfarer.api.impl.campaign.procgen.StarAge;
import com.fs.starfarer.api.impl.campaign.procgen.StarSystemGenerator;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin;
import com.fs.starfarer.api.util.Misc;
import org.magiclib.util.MagicCampaign;
import java.awt.Color;
import static data.scripts.util.ORA_txt.txt;

public class ORA_malachite implements SectorGeneratorPlugin {

    @Override
    public void generate(SectorAPI sector) {

        StarSystemAPI system = sector.createStarSystem(txt("mlct_system"));
        system.addTag(Tags.THEME_CORE);
        system.addTag(Tags.THEME_CORE_POPULATED);
        system.getMemoryWithoutUpdate().set(MusicPlayerPluginImpl.MUSIC_SET_MEM_KEY, "ora_system_major");
        system.setBackgroundTextureFilename("graphics/ORA/backgrounds/ora_malachite.jpg");

        // create the star and generate the hyperspace anchor for this system
        PlanetAPI star = system.initStar("mlct_starA", // unique id for this star
                StarTypes.WHITE_DWARF, // id in planets.json
                250f,
                250);		// radius (in pixels at default zoom)
        system.setLightColor(new Color(245, 250, 255)); // light color in entire system, affects all entities

        system.getLocation().set(-20000, 8500);

        //2000
        PlanetAPI mlcht0 = system.addPlanet("mlcht_0", star, txt("mlct_planetA"), "barren-bombarded", 60, 60, 2000, 110);

        //4500
        PlanetAPI mlcht1 = system.addPlanet("ora_marble", star, txt("mlct_planetB"), "tundra", 160, 220, 4500, 300);
        mlcht1.setCustomDescriptionId("ora_marble");

        PlanetAPI mlcht11 = system.addPlanet("mlcht_11", mlcht1, txt("mlct_planetB1"), "barren", 60, 50, 600, 30);
        mlcht11.setCustomDescriptionId("ora_amethyst");

        SectorEntityToken mlcht_station1 = system.addCustomEntity("ora_spore",
                txt("mlct_stationB"),
                "ora_sporeship",
                "ORA");
        mlcht_station1.setCircularOrbitPointingDown(mlcht1, 240, 360, 30);

        //JUMP POINT
        JumpPointAPI jumpPoint1 = Global.getFactory().createJumpPoint("mlct_jumpPointA", txt("mlct_jp1"));
        OrbitAPI orbit = Global.getFactory().createCircularOrbit(star, 220, 4500, 300);
        jumpPoint1.setOrbit(orbit);
        jumpPoint1.setRelatedPlanet(mlcht1);
        jumpPoint1.setStandardWormholeToHyperspaceVisual();
        system.addEntity(jumpPoint1);

        //6000
        PlanetAPI mlcht2 = system.addPlanet("mlcht_2", star, txt("mlct_planetC"), "irradiated", 30, 115, 6000, 600);

        SectorEntityToken mlcht_station2 = system.addCustomEntity("ora_refinery",
                txt("mlct_stationC"),
                "station_pirate_type",
                Factions.INDEPENDENT);
        mlcht_station2.setCircularOrbitPointingDown(mlcht2, 120, 300, 40);
        mlcht_station2.setCustomDescriptionId("ora_refinery");
        mlcht_station2.setInteractionImage("illustrations", "abandoned_station3");

        DebrisFieldTerrainPlugin.DebrisFieldParams params = new DebrisFieldTerrainPlugin.DebrisFieldParams(
                250f, // field radius - should not go above 1000 for performance reasons
                1f, // density, visual - affects number of debris pieces
                10000000f, // duration in days
                0f); // days the field will keep generating glowing pieces
        params.source = DebrisFieldTerrainPlugin.DebrisFieldSource.SALVAGE;
        params.baseSalvageXP = 250; // base XP for scavenging in field
        SectorEntityToken dilapidatedDebris = Misc.addDebrisField(system, params, StarSystemGenerator.random);
        dilapidatedDebris.setSensorProfile(0.2f);
        dilapidatedDebris.setDiscoverable(true);
        dilapidatedDebris.setCircularOrbit(mlcht2, 120, 300, 40);
        dilapidatedDebris.setId("malachite_stationDebris");

        //9000
        //ASTEROID BELT
        system.addAsteroidBelt(star, 300, 9000, 1024, 1900, 2100);

        //RELAY
        SectorEntityToken relay = system.addCustomEntity("mlcht_relay", txt("mlct_relay"),
                "comm_relay",
                "ORA");
        relay.setCircularOrbit(star, 255, 9000, 2000);

        SectorEntityToken locationA = system.addCustomEntity("mlcht_stableA", null, "stable_location", Factions.NEUTRAL);
        locationA.setCircularOrbit(star, 255 + 120, 9000, 2000);

        SectorEntityToken locationB = system.addCustomEntity("mlcht_stableB", null, "stable_location", Factions.NEUTRAL);
        locationB.setCircularOrbit(star, 255 - 120, 9000, 2000);

        //CACHES
        float extLootMult = Misc.isExtended() ? Global.getSettings().getFloat("ext_commoditySalvageDropFraction") : 1f;

        SectorEntityToken ast1 = system.addCustomEntity("mlcht_ast1", txt("mlct_POI1"),
                "ora_asteroid_1",
                Factions.NEUTRAL);
        ast1.setCircularOrbit(star, 85, 9000, 2000);
        ast1.setCustomDescriptionId("ora_cache1");
        ast1.setInteractionImage("illustrations", "ora_cache");
        ast1.setDiscoverable(Boolean.TRUE);
        ast1.setSensorProfile(0.4f);
        ast1.setDiscoveryXP(500f);

        Misc.setAbandonedStationMarket("mlcht_ast1_market", ast1);
        if (ast1.getMarket() != null) {
            ast1.getMarket().setName(txt("mlct_POI1m"));
            if (!Misc.isExtended()) {
                ast1.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addMothballedShip(FleetMemberType.SHIP, "cerberus_d_pirates_Standard", "ISS Pale Reaver");
            }
            if (Misc.isExtended() && Misc.usePartsBasedDModRepairs()) {
                ast1.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.PARTS, 1);
            }
            ast1.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.SUPPLIES, Math.max(1, Math.round(13 * extLootMult)));
            ast1.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.FUEL, Math.max(1, Math.round(10 * extLootMult)));
        }

        SectorEntityToken ast2 = system.addCustomEntity("mlcht_ast2", txt("mlct_POI2"),
                "ora_asteroid_2",
                Factions.NEUTRAL);
        ast2.setCircularOrbit(star, 295, 9000, 2000);
        ast2.setCustomDescriptionId("ora_cache2");
        ast2.setInteractionImage("illustrations", "ora_cache");
        ast2.setDiscoverable(Boolean.TRUE);
        ast2.setSensorProfile(0.4f);
        ast2.setDiscoveryXP(500f);

        Misc.setAbandonedStationMarket("mlcht_ast2_market", ast2);
        if (ast2.getMarket() != null) {
            ast2.getMarket().setName(txt("mlct_POI2m"));
            ast2.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.SUPPLIES, Math.max(1, Math.round(15 * extLootMult)));
            ast2.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.FUEL, Math.max(1, Math.round(12 * extLootMult)));
            ast2.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.HAND_WEAPONS, Math.max(1, Math.round(15 * extLootMult)));
            ast2.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.DRUGS, Math.max(1, Math.round(8 * extLootMult)));
            ast2.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.LOBSTER, Math.max(1, Math.round(4 * extLootMult)));
        }

        SectorEntityToken ast3 = system.addCustomEntity("mlcht_ast3", txt("mlct_POI3"),
                "ora_asteroid_3",
                Factions.NEUTRAL);
        ast3.setCircularOrbit(star, 230, 9000, 2000);
        ast3.setDiscoverable(Boolean.TRUE);
        ast3.setSensorProfile(0.2f);
        ast3.setDiscoveryXP(250f);

        SectorEntityToken ast4 = system.addCustomEntity("mlcht_ast4", txt("mlct_POI4"),
                "ora_asteroid_3",
                Factions.NEUTRAL);
        ast4.setCircularOrbit(star, 185, 9000, 2000);
        ast4.setCustomDescriptionId("ora_cache3");
        ast4.setInteractionImage("illustrations", "ora_cache");
        ast4.setDiscoverable(Boolean.TRUE);
        ast4.setSensorProfile(0.3f);
        ast4.setDiscoveryXP(400f);

        Misc.setAbandonedStationMarket("mlcht_ast4_market", ast4);
        if (ast4.getMarket() != null) {
            ast4.getMarket().setName(txt("mlct_POI4m"));
            if (!Misc.isExtended()) {
                ast4.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addMothballedShip(FleetMemberType.SHIP, "hermes_d_Standard", "ISS New Frontier");
            }
            ast4.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.SUPPLIES, Math.max(1, Math.round(8 * extLootMult)));
            ast4.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.FUEL, Math.max(1, Math.round(4 * extLootMult)));
            ast4.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.FOOD, Math.max(1, Math.round(5 * extLootMult)));
        }

        SectorEntityToken ast5 = system.addCustomEntity("mlcht_ast5", txt("mlct_POI5"),
                "ora_asteroid_4",
                Factions.NEUTRAL);
        ast5.setCircularOrbit(star, 125, 9000, 2000);
        ast5.setDiscoverable(Boolean.TRUE);
        ast5.setSensorProfile(0.2f);
        ast5.setDiscoveryXP(250f);

        SectorEntityToken ast6 = system.addCustomEntity("mlcht_ast6", txt("mlct_POI6"),
                "ora_asteroid_4",
                Factions.NEUTRAL);
        ast6.setCircularOrbit(star, 355, 9000, 2000);
        ast6.setDiscoverable(Boolean.TRUE);
        ast6.setSensorProfile(0.2f);
        ast6.setDiscoveryXP(250f);

        for (int i = 0; i < 2; i++) {
            //battle debris
            DebrisFieldTerrainPlugin.DebrisFieldParams debrisParams = new DebrisFieldTerrainPlugin.DebrisFieldParams(
                    100f, // field radius - should not go above 1000 for performance reasons
                    1f, // density, visual - affects number of debris pieces
                    360f + StarSystemGenerator.random.nextFloat() * 1500f, // duration in days
                    0f); // days the field will keep generating glowing pieces
            debrisParams.source = DebrisFieldTerrainPlugin.DebrisFieldSource.SALVAGE;
            debrisParams.baseDensity = 1;
            debrisParams.density = 1;
            debrisParams.baseSalvageXP = 200;
            SectorEntityToken debrisWreckage = Misc.addDebrisField(system, debrisParams, StarSystemGenerator.random);
            debrisWreckage.setDiscoverable(true);
            debrisWreckage.setDiscoveryXP(200f);
            debrisWreckage.setCircularOrbit(
                    star,
                    360f * StarSystemGenerator.random.nextFloat(),
                    9000,
                    2000
            );

            debrisWreckage.addDropRandom("supply", Math.max(1, Math.round(20 * extLootMult)), Math.max(1, Math.round(500 * extLootMult)));
            debrisWreckage.addDropRandom("weapons1", Math.max(1, Math.round(10 * extLootMult)), Math.max(1, Math.round(150 * extLootMult)));

            debrisWreckage.setId("ora_malachite_debris" + i);
        }

        system.addRingBand(star, "misc", "ora_ringsC", 1024f, 0, new Color(170, 200, 255, 100), 1024f, 9000, 1750f);

        system.addRingBand(star, "misc", "ora_ringsD", 1024f, 0, new Color(180, 210, 255, 255), 1024f, 8900, 1500f);
        system.addRingBand(star, "misc", "ora_ringsD", 1024f, 0, new Color(180, 230, 255, 255), 1024f, 9100, 2500f);

        system.addRingBand(star, "misc", "ora_ringsR", 1024f, 0, new Color(180, 200, 255, 255), 1024f, 9000, 2250f, Terrain.RING, txt("mlct_ring1"));

        PlanetAPI mlcht3 = system.addPlanet("mlcht_3", star, txt("mlct_planetD"), "rocky_ice", 290, 400, 13000, 4000);
        mlcht3.setCustomDescriptionId("ora_jade");
        system.addRingBand(mlcht3, "misc", "ora_ringsI", 256, 2, Color.WHITE, 220f, 700f, 35f, Terrain.RING, txt("mlct_ring2"));
        system.addRingBand(mlcht3, "misc", "ora_ringsI", 256, 2, Color.WHITE, 180f, 580f, 25f);
        SectorEntityToken mlcht_station3 = system.addCustomEntity("ora_collector",
                txt("mlct_stationD"),
                "station_pirate_type",
                Factions.NEUTRAL);
        mlcht_station3.setCircularOrbitPointingDown(mlcht3, 62, 820f, 40f);
        mlcht_station3.setCustomDescriptionId("ora_iceCollector");
        mlcht_station3.setInteractionImage("illustrations", "cargo_loading");

        Misc.setAbandonedStationMarket("ora_collector_market", mlcht_station3);
        if (mlcht_station3.getMarket() != null) {
            mlcht_station3.getMarket().setName(txt("mlct_stationD"));
        }

        StarSystemGenerator.addOrbitingEntities(system, star, StarAge.OLD,
                2, 4, // min/max entities to add
                15000, // radius to start adding at
                4, // name offset - next planet will be <system name> <roman numeral of this parameter + 1>
                true); // whether to use custom or system-name based names

        system.autogenerateHyperspaceJumpPoints(true, true);
        MagicCampaign.hyperspaceCleanup(system);
    }
}
