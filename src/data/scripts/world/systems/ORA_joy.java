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
import com.fs.starfarer.api.impl.campaign.DerelictShipEntityPlugin;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.StarTypes;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.ids.Terrain;
import com.fs.starfarer.api.impl.campaign.procgen.StarSystemGenerator;
import com.fs.starfarer.api.impl.campaign.procgen.themes.BaseThemeGenerator;
import com.fs.starfarer.api.impl.campaign.procgen.themes.SalvageSpecialAssigner;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial;
import com.fs.starfarer.api.impl.campaign.terrain.AsteroidFieldTerrainPlugin.AsteroidFieldParams;
import com.fs.starfarer.api.util.Misc;
import org.magiclib.util.MagicCampaign;
import java.awt.Color;
import static data.scripts.util.ORA_txt.txt;

public class ORA_joy implements SectorGeneratorPlugin {

    @Override
    public void generate(SectorAPI sector) {

        StarSystemAPI system = sector.createStarSystem(txt("joy_system"));
        system.addTag(Tags.THEME_CORE);
        system.addTag(Tags.THEME_CORE_POPULATED);
        system.setBackgroundTextureFilename("graphics/ORA/backgrounds/ora_joy.jpg");
        system.getMemoryWithoutUpdate().set(MusicPlayerPluginImpl.MUSIC_SET_MEM_KEY, "ora_system_minor");

        // create the star and generate the hyperspace anchor for this system
        PlanetAPI star = system.initStar("joy_starA", // unique id for this star
                StarTypes.BLUE_GIANT, // id in planets.json
                900f,
                500f);		// radius (in pixels at default zoom)
        system.setLightColor(new Color(200, 230, 255)); // light color in entire system, affects all entities

        system.getLocation().set(-14000, 11000);

        SectorEntityToken barycenter = system.addCustomEntity("ora_barycenter",
                txt("joy_center"),
                "ora_barycenter",
                Factions.NEUTRAL);
        barycenter.setFixedLocation(0, 0);

        star.setCircularOrbit(barycenter, 0, 350, 10);

        PlanetAPI joy0 = system.addPlanet("joy_0", barycenter, txt("joy_starB"), "star_white", 180, 175, 1400, 10);

        system.setType(StarSystemGenerator.StarSystemType.BINARY_CLOSE);
        system.setSecondary(joy0);

        //ASTEROID BELT
        system.addAsteroidBelt(barycenter, 500, 4000, 512, 190, 210);
        system.addRingBand(barycenter, "misc", "ora_ringsC", 1024f, 0, new Color(0.5f, 0.5f, 1, 0.25f), 1024f, 3800, 170f);
        system.addRingBand(barycenter, "misc", "ora_ringsC", 1024f, 0, new Color(0.5f, 0.5f, 1, 0.25f), 1024f, 4200, 230f);

        system.addRingBand(barycenter, "misc", "ora_ringsD", 1024f, 0, new Color(0.5f, 0.5f, 1, 0.5f), 1024f, 4000, 200f, Terrain.RING, txt("joy_ring1"));

        system.addRingBand(barycenter, "misc", "ora_ringsR", 1024f, 0, new Color(0.5f, 0.5f, 1, 1), 1024f, 3900, 180f);
        system.addRingBand(barycenter, "misc", "ora_ringsR", 1024f, 0, new Color(0.5f, 0.5f, 1, 1), 1024f, 4100, 220f);

        SectorEntityToken joy_station1 = system.addCustomEntity("ora_fortress",
                txt("joy_station1"),
                "station_side05",
                "pirates");
        joy_station1.setCircularOrbitPointingDown(barycenter, 270, 4000, 200);
        joy_station1.setCustomDescriptionId("ora_fortress");
        joy_station1.setInteractionImage("illustrations", "pirate_station");

        addDerelict(system, barycenter, "wolf_d_pirates_Attack", ShipRecoverySpecial.ShipCondition.BATTERED, 4050, (StarSystemGenerator.random.nextFloat() < 0.3f));
        addDerelict(system, barycenter, "buffalo_pirates_Standard", ShipRecoverySpecial.ShipCondition.AVERAGE, 3900, (StarSystemGenerator.random.nextFloat() < 0.4f));
        addDerelict(system, barycenter, "cerberus_d_pirates_Standard", ShipRecoverySpecial.ShipCondition.AVERAGE, 4000, (StarSystemGenerator.random.nextFloat() < 0.4f));

        SectorEntityToken joy_station2 = system.addCustomEntity("ora_listeningpost",
                txt("joy_station2"),
                "station_side03",
                Factions.PERSEAN);
        joy_station2.setCircularOrbitPointingDown(barycenter, 60, 4750, 230);
        joy_station2.setCustomDescriptionId("ora_listeningpost");
        joy_station2.setInteractionImage("illustrations", "ora_orbital");

        //6000
        PlanetAPI joy1 = system.addPlanet("joy_satiate", barycenter, txt("joy_planetA"), "terran-eccentric", 66, 200, 6000, 400);
        joy1.setCustomDescriptionId("ora_satiate");

        SectorEntityToken joy_station3 = system.addCustomEntity("ora_famine",
                txt("joy_stationA"),
                "station_side02",
                Factions.INDEPENDENT);
        joy_station3.setCircularOrbitPointingDown(joy1, -33, 300, 25);
        joy_station3.setCustomDescriptionId("ora_famine");
        joy_station3.setInteractionImage("illustrations", "space_bar");

        //JUMP POINT
        JumpPointAPI jumpPoint1 = Global.getFactory().createJumpPoint("joy_jumpPointA", txt("joy_jp1"));
        OrbitAPI orbit = Global.getFactory().createCircularOrbit(barycenter, 126, 6000, 400);
        jumpPoint1.setOrbit(orbit);
        jumpPoint1.setRelatedPlanet(joy1);
        jumpPoint1.setStandardWormholeToHyperspaceVisual();
        system.addEntity(jumpPoint1);

        //3000
        PlanetAPI joy2 = system.addPlanet("joy_2", barycenter, txt("joy_planetB"), "gas_giant", 240, 300, 8500, 800);

        PlanetAPI joy21 = system.addPlanet("joy_21", joy2, txt("joy_planetB1"), "barren-bombarded", 60, 50, 450, 30);
        PlanetAPI joy22 = system.addPlanet("ora_suffering", joy2, txt("joy_planetB2"), "toxic", 200, 60, 600, 50);
        joy22.setCustomDescriptionId("ora_suffering");
        joy22.setInteractionImage("illustrations", "vacuum_colony");
        Misc.initConditionMarket(joy22);
        joy22.getMarket().addCondition(Conditions.DENSE_ATMOSPHERE);
        joy22.getMarket().addCondition(Conditions.TOXIC_ATMOSPHERE);
        joy22.getMarket().addCondition(Conditions.IRRADIATED);
        joy22.getMarket().addCondition(Conditions.EXTREME_WEATHER);
        joy22.getMarket().addCondition(Conditions.RUINS_EXTENSIVE);
        joy22.getMarket().addCondition(Conditions.VOLATILES_DIFFUSE);

        PlanetAPI joy23 = system.addPlanet("joy_23", joy2, txt("joy_planetC"), "toxic_cold", 90, 30, 775, 120);

        //RELAY
        SectorEntityToken relay = system.addCustomEntity("joy_relay",
                null,
                "comm_relay",
                Factions.INDEPENDENT);
        relay.setCircularOrbit(barycenter, 240 + 60, 8500, 800);

        //LAGRANGE ASTEROIDS
        SectorEntityToken asteroidField1 = system.addTerrain(Terrain.ASTEROID_FIELD,
                new AsteroidFieldParams(
                        1000f, // min radius
                        1500f, // max radius
                        40, // min asteroid count
                        60, // max asteroid count
                        4f, // min asteroid radius
                        16f, txt("joy_fieldL5a")));
        asteroidField1.setCircularOrbit(barycenter, 240 + 60, 8500, 800);

        SectorEntityToken asteroidField2 = system.addTerrain(Terrain.ASTEROID_FIELD,
                new AsteroidFieldParams(
                        1000f, // min radius
                        1500f, // max radius
                        40, // min asteroid count
                        60, // max asteroid count
                        4f, // min asteroid radius
                        16f, txt("joy_fieldL4a")));
        asteroidField2.setCircularOrbit(barycenter, 240 - 60, 8500, 800);

        //GIANT
        PlanetAPI joy3 = system.addPlanet("joy_3", barycenter, txt("joy_planetD"), "ice_giant", 120, 400, 17000, 2500);

        PlanetAPI joy31 = system.addPlanet("joy_31", joy3, txt("joy_planetD1"), "frozen", 33, 50, 900, 900);
        joy31.setCustomDescriptionId("ora_ailment");
        joy31.setInteractionImage("illustrations", "abandoned_station");

        Misc.setAbandonedStationMarket("ora_ailment_market", joy31);
        if (joy31.getMarket() != null) {
            joy31.getMarket().setName(txt("joy_planetD1m"));
            float extLootMult = Misc.isExtended() ? Global.getSettings().getFloat("ext_commoditySalvageDropFraction") : 1f;
            if (!Misc.isExtended()) {
                joy31.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addMothballedShip(FleetMemberType.SHIP, "tarsus_d_Standard", "ISS Cold Comfort");
            }
            if (Misc.isExtended() && Misc.usePartsBasedDModRepairs()) {
                joy31.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.PARTS, 1);
            }
            joy31.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.VOLATILES, Math.max(1, Math.round(45 * extLootMult)));
            joy31.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.SUPPLIES, Math.max(1, Math.round(12 * extLootMult)));
            joy31.getMarket().getSubmarket(Submarkets.SUBMARKET_STORAGE).getCargo().addCommodity(Commodities.FUEL, Math.max(1, Math.round(15 * extLootMult)));
        }

        SectorEntityToken locationA = system.addCustomEntity("joy_stableA", null, "stable_location", Factions.NEUTRAL);
        locationA.setCircularOrbit(joy3, 167, 1750, 2200);

        system.addRingBand(joy3, "misc", "ora_ringsS", 256f, 3, new Color(0.7f, 0.8f, 1, 0.75f), 128f, 700, 70f, Terrain.RING, txt("joy_ring2"));
        system.addRingBand(joy3, "misc", "ora_ringsS", 256f, 0, new Color(0.7f, 0.8f, 1, 0.5f), 256f, 1200, 120f, Terrain.RING, txt("joy_ring3"));

        //LAGRANGE ASTEROIDS
        SectorEntityToken asteroidField3 = system.addTerrain(Terrain.ASTEROID_FIELD,
                new AsteroidFieldParams(
                        500f, // min radius
                        750f, // max radius
                        10, // min asteroid count
                        20, // max asteroid count
                        4f, // min asteroid radius
                        16f, txt("joy_fieldL5b")));
        asteroidField3.setCircularOrbit(barycenter, 120 + 60, 17000, 2500);

        SectorEntityToken asteroidField4 = system.addTerrain(Terrain.ASTEROID_FIELD,
                new AsteroidFieldParams(
                        500f, // min radius
                        750f, // max radius
                        10, // min asteroid count
                        20, // max asteroid count
                        4f, // min asteroid radius
                        16f, txt("joy_fieldL4b")));
        asteroidField4.setCircularOrbit(barycenter, 120 - 60, 17000, 2500);

        system.autogenerateHyperspaceJumpPoints(true, true);
        MagicCampaign.hyperspaceCleanup(system);
    }

    protected void addDerelict(StarSystemAPI system, SectorEntityToken focus, String variantId,
            ShipRecoverySpecial.ShipCondition condition, float orbitRadius, boolean recoverable) {
        if (Misc.isExtended()) {
            if (condition.ordinal() < ShipRecoverySpecial.ShipCondition.BATTERED.ordinal()) {
                condition = ShipRecoverySpecial.ShipCondition.BATTERED;
            }
            if (recoverable && StarSystemGenerator.random.nextFloat() >= Misc.getDerelictRecoverableFraction()) {
                recoverable = false;
            }
        }
        DerelictShipEntityPlugin.DerelictShipData params = new DerelictShipEntityPlugin.DerelictShipData(
                new ShipRecoverySpecial.PerShipData(variantId, condition), false);
        SectorEntityToken ship = BaseThemeGenerator.addSalvageEntity(system, Entities.WRECK, Factions.NEUTRAL, params);
        ship.setDiscoverable(true);

        float orbitDays = orbitRadius / (10f + StarSystemGenerator.random.nextFloat() * 5f);
        ship.setCircularOrbit(focus, StarSystemGenerator.random.nextFloat() * 360f, orbitRadius, orbitDays);

        if (recoverable) {
            boolean badCondition = Misc.isExtended() && Global.getSettings().getBoolean("ext_reduceDerelictQuality");
            SalvageSpecialAssigner.ShipRecoverySpecialCreator creator = new SalvageSpecialAssigner.ShipRecoverySpecialCreator(null, 0, 0, badCondition, null, null);
            Misc.setSalvageSpecial(ship, creator.createSpecial(ship, null));
        }
    }
}
