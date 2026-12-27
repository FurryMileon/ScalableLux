package ca.spottedleaf.starlight.mixin.common.chunk;

import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PalettedContainer.class)
public interface PalettedContainerAccess {
    @Accessor("strategy")
    Strategy<?> scalablelux$getStrategy();
}
