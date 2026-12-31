package data.scripts.world.systems;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.JumpPointAPI;
import com.fs.starfarer.api.campaign.OrbitAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SectorGeneratorPlugin;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.impl.MusicPlayerPluginImpl;
import com.fs.starfarer.api.impl.campaign.DerelictShipEntityPlugin;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.StarTypes;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.ids.Terrain;
import com.fs.starfarer.api.impl.campaign.procgen.StarAge;
import com.fs.starfarer.api.impl.campaign.procgen.StarSystemGenerator;
import com.fs.starfarer.api.impl.campaign.procgen.themes.BaseThemeGenerator;
import com.fs.starfarer.api.impl.campaign.procgen.themes.SalvageSpecialAssigner;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial;
import com.fs.starfarer.api.impl.campaign.terrain.AsteroidFieldTerrainPlugin;
import com.fs.starfarer.api.util.Misc;
import org.magiclib.util.MagicCampaign;
import java.awt.Color;
import static data.scripts.util.ORA_txt.txt;

public class ORA_valis implements SectorGeneratorPlugin {

    @Override
    public void generate(SectorAPI sector) {

        StarSystemAPI system = sector.createStarSystem(txt("vls_system"));
        system.addTag(Tags.THEME_CORE);
        system.addTag(Tags.THEME_CORE_POPULATED);
        system.getMemoryWithoutUpdate().set(MusicPlayerPluginImpl.MUSIC_SET_MEM_KEY, "ora_system_minor");
        system.setBackgroundTextureFilename("graphics/ORA/backgrounds/ora_valis.jpg");

        // create the star and generate the hyperspace anchor for this system
        PlanetAPI star = system.initStar("vls_starA", // unique id for this star
                StarTypes.BLUE_GIANT, // id in planets.json
                1000f,
                550f);		// radius (in pixels at default zoom)
        system.setLightColor(new Color(210, 230, 255)); // light color in entire system, affects all entities

        system.getLocation().set(-10000, 9000);

        SectorEntityToken vls_nebula = Misc.addNebulaFromPNG("data/campaign/terrain/ora_valis_nebula.png",
                0, 0, // center of nebula
                system, // location to add to
                "terrain", "ora_nebula", // texture to use, uses xxx_map for map
                4, 4, StarAge.OLD); // dust_cloud00_sheet / dust_cloud01_sheet are 4x4 sprite sheets

        //2000
        PlanetAPI vls0 = system.addPlanet("vls_0", star, txt("vls_planetA"), "lava_minor", 90, 50, 2000, 110);

        PlanetAPI vls1 = system.addPlanet("vls_1", star, txt("vls_planetB"), "toxic", 180, 100, 3000, 160);

        //JUMP POINT
        JumpPointAPI jumpPoint1 = Global.getFactory().createJumpPoint("vls_jumpPointA", txt("vls_jp1"));
        OrbitAPI orbit = Global.getFactory().createCircularOrbit(star, 240, 3000, 160);
        jumpPoint1.setOrbit(orbit);
        jumpPoint1.setRelatedPlanet(vls1);
        jumpPoint1.setStandardWormholeToHyperspaceVisual();
        system.addEntity(jumpPoint1);

        //4500
        PlanetAPI vls2 = system.addPlanet("ora_chindi", star, txt("vls_planetC"), "arid", 200, 220, 5000, 250);
        vls2.setCustomDescriptionId("ora_chindi");
        vls2.setInteractionImage("illustrations", "eochu_bres");

        PlanetAPI vls21 = system.addPlanet("ora_spin", vls2, txt("vls_planetC1"), "barren-desert", 90, 30, 450, 30);
        vls21.setCustomDescriptionId("ora_spin");
        vls21.setInteractionImage("illustrations", "desert_moons_ruins");

        PlanetAPI vls22 = system.addPlanet("ora_vortex", vls2, txt("vls_planetC2"), "desert", 310, 50, 600, 60);

        //6000
        PlanetAPI vls3 = system.addPlanet("ora_omale", star, txt("vls_planetD"), "rocky_metallic", 275, 180, 6000, 400);
        vls3.setCustomDescriptionId("ora_omale");
        vls3.setInteractionImage("illustrations", "mine");

        SectorEntityToken vls_station1 = system.addCustomEntity("ora_relay",
                txt("vls_stationD"),
                "ora_recycled_type",
                Factions.NEUTRAL);
        vls_station1.setCircularOrbitPointingDown(vls3, 20, 300, 40);
        vls_station1.setCustomDescriptionId("ora_relay");
        vls_station1.setInteractionImage("illustrations", "abandoned_station2");

        Misc.setAbandonedStationMarket("ora_relay_market", vls_station1);
        if (vls_station1.getMarket() != null) {
            vls_station1.getMarket().setName(txt("vls_stationDm"));
        }

        //RELAY
        SectorEntityToken relay = system.addCustomEntity("vls_relay",
                null,
                "comm_relay",
                "ORA");
        relay.setCircularOrbit(star, 275 + 60, 6000, 400);

        system.addRingBand(star, "misc", "ora_ringsD", 1024f, 0, new Color(255, 210, 180, 255), 1024f, 9500, 800f);
        system.addAsteroidBelt(star, 120, 9500, 1000, 800, 850, Terrain.ASTEROID_BELT, txt("vls_ring1"));

        PlanetAPI vls39 = system.addPlanet("ora_janus", star, txt("vls_planetE"), "rocky_ice", 310, 150, 12000, 1000);
        vls39.setCustomDescriptionId("ora_janus");
        vls39.setInteractionImage("illustrations", "mine");

        SectorEntityToken locationB = system.addCustomEntity("vls_stableB", null, "stable_location", Factions.NEUTRAL);
        locationB.setCircularOrbit(star, 10, 12000, 1000);

        PlanetAPI companion = system.addPlanet("ora_deepsix",
                star,
                txt("vls_starB"),
                StarTypes.RED_SUPERGIANT,
                140,
                800,
                22000f,
                12000f);
        system.addCorona(companion, 1300, 5f, 0.5f, 1f);

        system.setType(StarSystemGenerator.StarSystemType.BINARY_FAR);
        system.setSecondary(companion);

        system.addRingBand(companion, "misc", "ora_ringsD", 1024f, 0, new Color(255, 210, 180, 255), 1024f, 1900, 175f);
        system.addRingBand(companion, "misc", "ora_ringsD", 1024f, 0, new Color(255, 230, 160, 255), 1024f, 2100, 225f);

        system.addRingBand(companion, "misc", "ora_ringsR", 1024f, 0, new Color(255, 200, 170, 255), 1024f, 2000, 200f);

        system.addAsteroidBelt(companion, 90, 2000, 500, 150, 250, Terrain.ASTEROID_BELT, txt("vls_ring2"));

        PlanetAPI vls4 = system.addPlanet("ora_tschai", companion, txt("vls_planetF"), "tundra", 200, 200, 3500, 300);
        vls4.setCustomDescriptionId("ora_tschai");
        vls4.setInteractionImage("illustrations", "urban00");

        //JUMP POINT
        JumpPointAPI jumpPoint2 = Global.getFactory().createJumpPoint("vls_jumpPointB", txt("vls_jp2"));
        jumpPoint2.setOrbit(Global.getFactory().createCircularOrbit(companion, 260, 3500, 300));
        jumpPoint2.setRelatedPlanet(vls4);
        jumpPoint2.setStandardWormholeToHyperspaceVisual();
        system.addEntity(jumpPoint2);

        SectorEntityToken locationA = system.addCustomEntity("vls_stableA", null, "stable_location", Factions.NEUTRAL);
        locationA.setCircularOrbit(companion, 12, 4250, 350);

        //LAGRANGE ASTEROIDS
        SectorEntityToken asteroidField1 = system.addTerrain(Terrain.ASTEROID_FIELD,
                new AsteroidFieldTerrainPlugin.AsteroidFieldParams(
                        1500f, // min radius
                        2000f, // max radius
                        10, // min asteroid count
                        30, // max asteroid count
                        8f, // min asteroid radius
                        32f, txt("vls_fieldL5")));
        asteroidField1.setCircularOrbit(star, 140 + 60, 21000, 12000);

        SectorEntityToken asteroidField2 = system.addTerrain(Terrain.ASTEROID_FIELD,
                new AsteroidFieldTerrainPlugin.AsteroidFieldParams(
                        1500f, // min radius
                        2000f, // max radius
                        10, // min asteroid count
                        30, // max asteroid count
                        8f, // min asteroid radius
                        32f, txt("vls_fieldL4")));
        asteroidField2.setCircularOrbit(star, 140 - 60, 21000, 12000);

        SectorEntityToken vls_station2 = system.addCustomEntity("ora_lumenStation",
                txt("vls_station1"),
                "ora_lumen_type",
                "ORA");
        vls_station2.setCircularOrbitPointingDown(star, 140 + 60, 21000, 12000);

        SectorEntityToken vls_station3 = system.addCustomEntity("ora_lumenRing",
                txt("vls_station2"),
                "ora_lumen_ring",
                Factions.NEUTRAL);
        vls_station3.setCircularOrbitWithSpin(star, 140 + 60, 21000, 12000, 45, 45);

        JumpPointAPI jumpPoint3 = Global.getFactory().createJumpPoint("vls_jumpPointC", txt("vls_jp3"));
        jumpPoint3.setOrbit(Global.getFactory().createCircularOrbit(star, 140 + 67, 21000, 12000));
        jumpPoint3.setStandardWormholeToHyperspaceVisual();
        system.addEntity(jumpPoint3);

        addDerelict(system, asteroidField2, "mule_d_Standard", ShipRecoverySpecial.ShipCondition.BATTERED, 250f, (StarSystemGenerator.random.nextFloat() < 0.3f));
        addDerelict(system, asteroidField2, "kite_Standard", ShipRecoverySpecial.ShipCondition.BATTERED, 350f, (StarSystemGenerator.random.nextFloat() < 0.4f));
        addDerelict(system, asteroidField2, "tarsus_d_Standard", ShipRecoverySpecial.ShipCondition.BATTERED, 450f, (StarSystemGenerator.random.nextFloat() < 0.3f));

        MagicCampaign.createDebrisField(
                "valis_debrisL4", 500, 0.5f, 1000000, 0, 0,
                0, null, 0,
                0, false, 0,
                star, 140 - 60, 21000, 12000);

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

        float orbitDays = 180f + StarSystemGenerator.random.nextFloat() * 180f;
        ship.setCircularOrbit(focus, StarSystemGenerator.random.nextFloat() * 360f, orbitRadius, orbitDays);

        if (recoverable) {
            boolean badCondition = Misc.isExtended() && Global.getSettings().getBoolean("ext_reduceDerelictQuality");
            SalvageSpecialAssigner.ShipRecoverySpecialCreator creator = new SalvageSpecialAssigner.ShipRecoverySpecialCreator(null, 0, 0, badCondition, null, null);
            Misc.setSalvageSpecial(ship, creator.createSpecial(ship, null));
        }
    }
}
