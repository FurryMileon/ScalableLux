package ca.spottedleaf.starlight.common.light;

import ca.spottedleaf.starlight.mixin.common.chunk.PalettedContainerAccess;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

final class LightPalette {
    private LightPalette() {}

    // The caller must first check the chunk system's mixin guard. Even in an
    // unmodified game a mod can supply its own implementation for any of these.
    static PalettedContainer.Data<BlockState> plainData(final LevelChunkSection section) {
        if (section == null || section.getClass() != LevelChunkSection.class) return null;
        final PalettedContainer<BlockState> states = section.states;
        if (states.getClass() != PalettedContainer.class) return null;
        final Strategy<?> strategy = ((PalettedContainerAccess)states).scalablelux$getStrategy();
        if (strategy.getClass().getNestHost() != Strategy.class || strategy.countPerAxis() != 16
                || strategy.globalMap() != Block.BLOCK_STATE_REGISTRY) return null;
        final PalettedContainer.Data<BlockState> data = states.data;
        if (data.palette().getClass() != LinearPalette.class || !(data.storage() instanceof SimpleBitStorage storage)
                || storage.getClass() != SimpleBitStorage.class || storage.getBits() != 4 || storage.getSize() != 4096) {
            return null;
        }
        return data;
    }
}
