package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.integration.*;
import org.joml.*;
import java.util.*;

/** What terrain shaders are given besides the pack's own values. */
public final class TerrainDrawUniforms {
    /** The inspected Windows reference uses eight subtexel bits independently of the physical limit. */
    public static final int WINDOWS_REFERENCE_SUBTEXEL_BITS=8;
    private TerrainDrawUniforms(){}

    public static float textureShrink(int actualAtlasExtent){
        if(actualAtlasExtent<=0)throw new IllegalArgumentException("Actual atlas extent must be positive");
        return (float)((1d/32768)-(1d/actualAtlasExtent)/(1<<WINDOWS_REFERENCE_SUBTEXEL_BITS));
    }
    public static float[] lightmapMatrix(){
        return new float[]{1f/256,0,0,0,0,1f/256,0,0,0,0,1f/256,0,.03125f,.03125f,.03125f,1};
    }
}
