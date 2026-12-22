package data.scripts;

import org.dark.shaders.light.LightData;
import org.dark.shaders.util.ShaderLib;
import org.dark.shaders.util.TextureData;

public class ORA_ShaderIntegration {

    public static void init() {
        ShaderLib.init();
        LightData.readLightDataCSV("data/config/modFiles/ora_lights.csv");
        TextureData.readTextureDataCSV("data/config/modFiles/ora_maps.csv");
    }
}
