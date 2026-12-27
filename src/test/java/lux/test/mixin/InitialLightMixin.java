package lux.test.mixin;

import ca.spottedleaf.starlight.common.light.BlockStarLightEngine;
import ca.spottedleaf.starlight.common.light.InitialLightTest;
import ca.spottedleaf.starlight.common.light.SkyStarLightEngine;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LightChunkGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockStarLightEngine.class)
abstract class InitialLightMixin {
    @Inject(method = "propagateSources", at = @At("HEAD"))
    private void checkIncrease(LightChunkGetter access, CallbackInfo ci) {
        InitialLightTest.check((BlockStarLightEngine)(Object)this, access);
    }
}

@Mixin(SkyStarLightEngine.class)
abstract class InitialSkyMixin {
    @Inject(method = "lightChunk", at = @At(value = "INVOKE",
            target = "Lca/spottedleaf/starlight/common/light/SkyStarLightEngine;lightSky(III)Z"))
    private void checkColumns(LightChunkGetter access, ChunkAccess chunk, boolean needsEdgeChecks, CallbackInfo ci) {
        InitialLightTest.check((SkyStarLightEngine)(Object)this, access);
    }
}
