package ca.spottedleaf.starlight.common.light;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.PalettedContainerFactory;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/** Run the test sources and resources as an additional Fabric mod during generation. */
public final class InitialLightTest {
    private static final Block[] SOLID = {
            Blocks.ANDESITE, Blocks.GRANITE, Blocks.DIORITE, Blocks.BASALT, Blocks.TUFF, Blocks.CALCITE,
            Blocks.DEEPSLATE, Blocks.DIRT, Blocks.GRAVEL, Blocks.SAND, Blocks.OBSIDIAN, Blocks.BEDROCK,
            Blocks.COAL_ORE, Blocks.COPPER_ORE, Blocks.IRON_ORE, Blocks.GOLD_ORE
    };
    private static final AtomicInteger captured = new AtomicInteger();
    private static final AtomicInteger fastSky = new AtomicInteger();
    private static final AtomicInteger fastBlock = new AtomicInteger();
    private static final AtomicInteger fastRandom = new AtomicInteger();
    private static final AtomicInteger completed = new AtomicInteger();

    public static void check(StarLightEngine engine, LightChunkGetter access) {
        final int sample = captured.getAndIncrement();
        if (sample >= 1024) return;
        if (sample == 0) {
            modifiedPalette(engine, access);
            modifiedSection(engine, access);
        }
        final InitialLight flood = new InitialLight(engine);
        if (compare(flood, copy(engine), access, "captured " + sample)) {
            (engine.skylightPropagator ? fastSky : fastBlock).incrementAndGet();
        }
        // Reuse the scratch on unrelated input, including immediately after a rejected flood.
        final StarLightEngine random = random(engine, sample);
        if (compare(flood, random, access, "random " + sample)) fastRandom.incrementAndGet();
        final int n = completed.incrementAndGet();
        if (n % 128 == 0) {
            System.out.printf("LUX-FLOOD matched %d captured and %d random; fast sky=%s block=%s random=%s%n",
                    n, n, fastSky, fastBlock, fastRandom);
            if (fastRandom.get() == 0) throw new AssertionError("bit flood never ran");
        }
    }

    // A mod can expose a different block from the indexed getter used by scalar propagation.
    // Fill a stone section with a plane of 256 sources; only the getter exposes the cavity.
    private static void modifiedPalette(StarLightEngine source, LightChunkGetter access) {
        final BlockStarLightEngine engine = new BlockStarLightEngine(source.world);
        engine.setupEncodeOffset(7, 0, 7);
        final PalettedContainerFactory factory = PalettedContainerFactory.create(source.world.registryAccess());
        final PalettedContainer<BlockState> states = new PalettedContainer<>(Blocks.STONE.defaultBlockState(),
                factory.blockStatesStrategy()) {
            @Override
            public BlockState get(int index) {
                return index == 0x888 ? Blocks.AIR.defaultBlockState() : super.get(index);
            }
        };
        final LevelChunkSection section = new LevelChunkSection(states, factory.createForBiomes());
        final int y = (engine.minSection << 4) + 7;
        engine.setChunkSectionInCache(0, engine.minSection, 0, section);
        engine.setNibbleInCache(0, engine.minSection, 0, new SWMRNibbleArray());
        for (int z = 0; z < 16; ++z) for (int x = 0; x < 16; ++x) {
            section.setBlockState(x, 7, z, Blocks.GLOWSTONE.defaultBlockState());
            engine.setLightLevel(x, y, z, 15);
            engine.appendToIncreaseQueue((x + (z << 6) + (y << 12) + engine.coordinateOffset & 0xfffffffL)
                    | 15L << 28 | 63L << 32);
        }
        final StarLightEngine scalar = copy(engine);
        scalar.performLightIncrease(access);
        new InitialLight(engine).propagateBlock(engine);
        engine.performLightIncrease(access);
        final int expected = scalar.getLightLevel(8, y + 1, 8), actual = engine.getLightLevel(8, y + 1, 8);
        if (expected != 14 || actual != expected) {
            throw new AssertionError("modified palette: scalar=" + expected + " flood=" + actual);
        }
    }

    // A modded section blocks a vertical ray in a row of stored air. The independent
    // indexed reader still sees air, so the cell receives 14 rather than direct 15.
    private static void modifiedSection(StarLightEngine source, LightChunkGetter access) {
        final SkyStarLightEngine sky = new SkyStarLightEngine(source.world);
        sky.setupEncodeOffset(7, 0, 7);
        final int sy = sky.minSection;
        final LevelChunkSection section = new LevelChunkSection(PalettedContainerFactory.create(source.world.registryAccess())) {
            @Override
            public BlockState getBlockState(int x, int y, int z) {
                return x == 8 && y == 8 && z == 8 ? Blocks.STONE.defaultBlockState() : super.getBlockState(x, y, z);
            }
        };
        for (int z = 0; z < 16; ++z) for (int x = 0; x < 16; ++x) {
            section.setBlockState(x, 0, z, Blocks.STONE.defaultBlockState());
        }
        sky.setChunkSectionInCache(0, sy, 0, section);
        sky.setEmptinessMapCache(0, 0, new boolean[sky.maxSection - sy + 1]);
        sky.setNibbleInCache(0, sy, 0, new SWMRNibbleArray());
        final SWMRNibbleArray above = new SWMRNibbleArray();
        above.setFull();
        sky.setNibbleInCache(0, sy + 1, 0, above);
        compare(new InitialLight(sky), sky, access, "modified section");
        final int value = sky.getLightLevel(8, (sy << 4) + 8, 8);
        if (value != 14) throw new AssertionError("modified section level " + value);
    }

    private static void columns(SkyStarLightEngine sky, int chunkX, int highest, int chunkZ) {
        for (int z = chunkZ << 4; z < (chunkZ + 1) << 4; ++z) {
            for (int x = chunkX << 4; x < (chunkX + 1) << 4; ++x) {
                sky.tryPropagateSkylight(sky.world, x, (highest + 1) << 4, z, false, false);
            }
        }
    }

    private static boolean compare(InitialLight flood, StarLightEngine actual, LightChunkGetter access, String sample) {
        final StarLightEngine scalar = copy(actual);
        final boolean fast;
        if (actual instanceof SkyStarLightEngine sky) {
            final int x = 2 - sky.chunkOffsetX, z = 2 - sky.chunkOffsetZ;
            int highest = sky.maxSection;
            while (sky.getChunkSection(x, highest, z) == null || sky.getChunkSection(x, highest, z).hasOnlyAir()) --highest;
            columns((SkyStarLightEngine)scalar, x, highest, z);
            fast = flood.scanSky(sky, x, highest, z);
            if (!fast) columns(sky, x, highest, z);
        } else {
            fast = InitialLight.isDense(actual) && flood.propagateBlock(actual);
        }
        scalar.performLightIncrease(access);
        actual.performLightIncrease(access);
        for (int section = 0; section < scalar.nibbleCache.length; ++section) {
            final SWMRNibbleArray a = scalar.nibbleCache[section], b = actual.nibbleCache[section];
            if (a == null && b == null) continue;
            if (a == null || b == null || a.stateUpdating != b.stateUpdating || a.isDirty() != b.isDirty()
                    || !Arrays.equals(a.storageUpdating, b.storageUpdating)) {
                throw new AssertionError(sample + " sky=" + actual.skylightPropagator + " fast=" + fast
                        + " section=" + section + " byte=" + (a == null || b == null || a.storageUpdating == null
                        || b.storageUpdating == null ? -1 : Arrays.mismatch(a.storageUpdating, b.storageUpdating)));
            }
        }
        return fast;
    }

    private static StarLightEngine empty(StarLightEngine from) {
        return from.skylightPropagator ? new SkyStarLightEngine(from.world) : new BlockStarLightEngine(from.world);
    }

    private static StarLightEngine copy(StarLightEngine from) {
        final StarLightEngine to = empty(from);
        to.setupEncodeOffset(31 - from.encodeOffsetX, 0, 31 - from.encodeOffsetZ);
        System.arraycopy(from.sectionCache, 0, to.sectionCache, 0, from.sectionCache.length);
        System.arraycopy(from.chunkCache, 0, to.chunkCache, 0, from.chunkCache.length);
        System.arraycopy(from.emptinessMapCache, 0, to.emptinessMapCache, 0, from.emptinessMapCache.length);
        if (from instanceof SkyStarLightEngine sky) {
            System.arraycopy(sky.nullPropagationCheckCache, 0, ((SkyStarLightEngine)to).nullPropagationCheckCache,
                    0, sky.nullPropagationCheckCache.length);
        }
        to.increaseQueueInitialLength = from.increaseQueueInitialLength;
        to.increaseQueue = Arrays.copyOf(from.increaseQueue, from.increaseQueue.length);
        for (int i = 0; i < from.nibbleCache.length; ++i) {
            final SWMRNibbleArray n = from.nibbleCache[i];
            if (n == null) continue;
            final SWMRNibbleArray c = new SWMRNibbleArray(n.storageUpdating == null ? null : n.storageUpdating.clone(), n.stateUpdating);
            c.updatingDirty = n.updatingDirty;
            c.stateVisible = n.stateVisible;
            if (c.updatingDirty) c.storageVisible = null;
            to.nibbleCache[i] = c;
        }
        return to;
    }

    private static StarLightEngine random(StarLightEngine source, int seed) {
        final StarLightEngine engine = (seed & 1) == 0 ? new BlockStarLightEngine(source.world) : new SkyStarLightEngine(source.world);
        final Random rng = new Random(123456789L + seed);
        final int x0 = rng.nextInt(-200000, 200000) << 4;
        final int z0 = rng.nextInt(-200000, 200000) << 4;
        engine.setupEncodeOffset(x0 + 7, 0, z0 + 7);
        final PalettedContainerFactory factory = PalettedContainerFactory.create(source.world.registryAccess());
        final int height = Math.min(3, engine.maxSection - engine.minSection + 1);
        final int base = rng.nextInt(engine.minSection, engine.maxSection - height + 2);
        final int y0 = base << 4;
        for (int sy = base - 1; sy <= base + height; ++sy) {
            for (int dx = -1; dx <= 1; ++dx) for (int dz = -1; dz <= 1; ++dz) {
                final boolean center = (dx | dz) == 0;
                if (!center && rng.nextBoolean()) continue;
                if (center && (sy == base - 1 || sy == base + height) && rng.nextBoolean()) continue;
                final SWMRNibbleArray n = new SWMRNibbleArray();
                // Simulate a sky section initialised as empty before the source scan.
                if (center && sy == base + 1 && seed % 16 == 5) n.setFull();
                if (!center) {
                    if (rng.nextInt(5) == 0) n.setFull();
                    else for (int i = 0; i < 80; ++i) n.set(rng.nextInt(4096), rng.nextInt(16));
                    if (rng.nextInt(4) == 0) {
                        // A spill into an already lit neighbour can meet a shape or re-enter
                        // the centre through a cheaper detour around a wall.
                        final LevelChunkSection side = new LevelChunkSection(factory);
                        for (int i = 0; i < 128; ++i) {
                            side.setBlockState(dx == 0 ? rng.nextInt(16) : dx > 0 ? 0 : 15, rng.nextInt(16),
                                    dz == 0 ? rng.nextInt(16) : dz > 0 ? 0 : 15, Blocks.STONE_SLAB.defaultBlockState());
                        }
                        engine.setChunkSectionInCache((x0 >> 4) + dx, sy, (z0 >> 4) + dz, side);
                    }
                }
                engine.setNibbleInCache((x0 >> 4) + dx, sy, (z0 >> 4) + dz, n);
            }
            if (sy < base || sy >= base + height) continue;
            final LevelChunkSection section = new LevelChunkSection(factory);
            for (int i = rng.nextInt(1, 4097); i > 0; --i) {
                section.setBlockState(rng.nextInt(16), rng.nextInt(16), rng.nextInt(16),
                        (rng.nextInt(4) == 0 ? Blocks.WATER : Blocks.STONE).defaultBlockState());
            }
            if ((seed & 8) != 0) {
                // Force a wider-than-four-bit palette, including the last id in every row.
                for (int z = 0; z < 16; ++z) for (int x = 0; x < 16; ++x) {
                    section.setBlockState(x, 7, z, SOLID[x].defaultBlockState());
                }
            }
            if (seed % 8 <= 1) section.setBlockState(15, 15, 15, Blocks.STONE_SLAB.defaultBlockState());
            if (seed % 8 == 3) section.setBlockState(0, 0, 0, Blocks.ICE.defaultBlockState());
            engine.setChunkSectionInCache(x0 >> 4, sy, z0 >> 4, section);
        }
        if (engine.skylightPropagator) {
            final SWMRNibbleArray top = new SWMRNibbleArray();
            top.setFull();
            engine.setNibbleInCache(x0 >> 4, base + height, z0 >> 4, top);
            engine.setEmptinessMapCache(x0 >> 4, z0 >> 4, new boolean[engine.maxSection - engine.minSection + 1]);
            return engine;
        }
        for (int z = z0; z < z0 + 16; ++z) for (int x = x0; x < x0 + 16; ++x) {
            for (int y = y0 + (height << 4) - 1; y >= y0; --y) {
                if (rng.nextInt(12) != 0) continue;
                final boolean weaker = seed % 8 == 2 || seed % 8 == 4 && rng.nextBoolean();
                final int level = weaker ? rng.nextInt(1, 15) : 15;
                engine.setLightLevel(x, y, z, level);
                engine.appendToIncreaseQueue((x + (z << 6) + (y << 12) + engine.coordinateOffset & 0xfffffffL)
                        | (long)level << 28 | 63L << 32);
            }
        }
        return engine;
    }
}
