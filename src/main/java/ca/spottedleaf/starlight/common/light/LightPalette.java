package ca.spottedleaf.starlight.common.light;

import ca.spottedleaf.starlight.common.integration.v0.ChunkSystemHooks;
import ca.spottedleaf.starlight.mixin.common.chunk.PalettedContainerAccess;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

final class LightPalette {
    static final boolean PLAIN_BLOCK_READS = ChunkSystemHooks.canScanBlockSources();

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

    // A nonstandard BlockState can compute emission dynamically. Use -1 for
    // the virtual-reader path; a valid four-bit palette uses at most 16 bits.
    static int emittingIds(final Palette<BlockState> palette) {
        int emittingIds = 0;
        for (int id = 0, len = palette.getSize(); id < len; ++id) {
            final BlockState state = palette.valueFor(id);
            if (state.getClass() != BlockState.class) return -1;
            final int emission = state.getLightEmission();
            if ((emission & 15) != emission) return -1;
            if (emission != 0) emittingIds |= 1 << id;
        }
        return emittingIds;
    }
}
