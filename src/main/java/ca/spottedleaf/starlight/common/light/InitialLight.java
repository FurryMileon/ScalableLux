package ca.spottedleaf.starlight.common.light;

import ca.spottedleaf.starlight.common.blockstate.ExtendedAbstractBlockState;
import ca.spottedleaf.starlight.common.integration.v0.ChunkSystemHooks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/** A single engine's scratch, used only while lighting a fresh centre column. */
final class InitialLight {
    private static final long WEST = 0x0001000100010001L;
    private static final long EAST = WEST << 15;
    private static final long LOW_BITS = 0x1111111111111111L;
    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final boolean PLAIN_SKY_READS = ChunkSystemHooks.canScanSkySources()
            && StarLightEngine.AIR_BLOCK_STATE.getClass() == BlockState.class;

    // One word holds four rows. The word index is (encodedY << 2) | (z >> 2), so the engine's
    // two padding sections become guard words above and below, and the section stride is 64.
    private final long[] current;
    private final long[] next;
    private final long[] open;
    private final int[][] emitters = new int[16][];
    private final int[] sizes = new int[16];

    InitialLight(StarLightEngine engine) {
        final int words = engine.sectionCache.length / 25 * 64;
        this.current = new long[words];
        this.next = new long[words];
        this.open = new long[words];
    }

    // Only skip reads proven to return ordinary air. Nonzero ids still use the
    // section getter, including its face and opacity semantics.
    private static long[] airFirstWords(LevelChunkSection section) {
        final var data = LightPalette.plainData(section);
        return data != null && data.palette().valueFor(0) == StarLightEngine.AIR_BLOCK_STATE
                ? data.storage().getRaw() : null;
    }

    private static long occupied(long row) {
        final long pairs = row | row >>> 1;
        return Long.compress(pairs | pairs >>> 2, LOW_BITS);
    }

    private static long occupied(long[] rows, int first) {
        final long a = rows[first], b = rows[first + 1], c = rows[first + 2], d = rows[first + 3];
        if ((a | b | c | d) == 0) return 0;
        return occupied(a) | occupied(b) << 16 | occupied(c) << 32 | occupied(d) << 48;
    }

    // Fresh sky sections are full above the highest non-empty section and uninitialised
    // below it. Scan downwards in four-row groups. A cleared column never opens again.
    // Leave the one-way offers from higher empty sections in the scalar queue.
    boolean scanSky(SkyStarLightEngine engine, int chunkX, int highest, int chunkZ) {
        // The initial layer and empty sections skip per-cell tests even without
        // packed reads. A mod changing air itself must keep the column algorithm.
        if (((ExtendedAbstractBlockState)StarLightEngine.AIR_BLOCK_STATE).scalablelux$isConditionallyFullOpaque()
                || StarLightEngine.AIR_BLOCK_STATE.getLightDampening() != 0) return false;
        final int top = (highest + 1 + engine.chunkOffsetY) << 6;
        final SWMRNibbleArray above = engine.getNibbleFromCache(chunkX, highest + 1, chunkZ);
        final boolean[] empty = engine.getEmptinessMap(chunkX, chunkZ);
        if (above == null || !above.isInitialisedUpdating() || empty == null || empty[highest - engine.minSection]) {
            return false; // inconsistent emptiness information: retain the per-column start test
        }

        final long[] seeds = this.current;
        Arrays.fill(seeds, 0L);
        Arrays.fill(this.sizes, 0);
        engine.checkNullSection(chunkX, highest + 1, chunkZ, false);
        Arrays.fill(seeds, top, top + 4, -1L);
        int low = top;
        sections:
        for (int sy = highest; sy >= engine.minLightSection; --sy) {
            engine.checkNullSection(chunkX, sy, chunkZ, false);
            final SWMRNibbleArray nibble = engine.getNibbleFromCache(chunkX, sy, chunkZ);
            if (nibble == null || nibble.isInitialisedUpdating()) return false;
            final LevelChunkSection section = engine.getChunkSection(chunkX, sy, chunkZ);
            final boolean air = section == null || section.hasOnlyAir();
            final long[] rows = PLAIN_SKY_READS && !air ? airFirstWords(section) : null;
            for (int y = 15; y >= 0; --y) {
                long active = 0;
                for (int group = 0; group < 4; ++group) {
                    final int word = low - 4 + group;
                    long bits = seeds[word + 4];
                    if (bits != 0 && !air) {
                        final long candidates = rows == null ? bits : bits & occupied(rows, (word & 63) << 2);
                        for (long left = candidates; left != 0; left &= left - 1) {
                            final int bit = Long.numberOfTrailingZeros(left);
                            final BlockState state = section.getBlockState(bit & 15, y, (group << 2) | (bit >>> 4));
                            if (((ExtendedAbstractBlockState)state).scalablelux$isConditionallyFullOpaque()) {
                                // A shaped source needs the face test on both sides. All writes
                                // so far are unconditional 15s; replaying them is idempotent.
                                return false;
                            }
                            if (state.getLightDampening() > 0) bits &= ~(1L << bit);
                        }
                    }
                    if (bits == 0) continue;
                    active |= bits;
                    seeds[word] = bits;
                    write(nibble, word & 63, bits, 15);
                }
                if (active == 0) break sections;
                low -= 4;
            }
        }
        // A wave can travel up to 14 cells below the last direct source. Never
        // overwrite an unscanned, prefilled section if the emptiness map was stale.
        final int below = (low >>> 6) - engine.chunkOffsetY - 1;
        final SWMRNibbleArray lower = engine.getNibbleFromCache(chunkX, below, chunkZ);
        if (lower != null && lower.isInitialisedUpdating()) return false;
        this.spread(engine, low, top + 3);
        return true;
    }

    static boolean isDense(StarLightEngine engine) {
        return engine.increaseQueueInitialLength >= 64;
    }

    boolean propagateBlock(StarLightEngine engine) {
        final int count = engine.increaseQueueInitialLength;
        // A shaped source needs its outgoing face checked. All subsequent shaped arrivals
        // go to the scalar queue below, so no cell in a bit frontier ever needs that check.
        for (int i = 0; i < count; ++i) {
            if ((engine.increaseQueue[i] & StarLightEngine.FLAG_HAS_SIDED_TRANSPARENT_BLOCKS) != 0) return false;
        }
        final long[] front = this.current;
        Arrays.fill(front, 0L);
        int low = front.length, high = 0;
        Arrays.fill(this.sizes, 0);
        for (int i = 0; i < count; ++i) {
            final long source = engine.increaseQueue[i];
            final int level = (int)source >>> 28;
            // The engine centres the chunk at (31,31) in a 64 by 64 queue coordinate space.
            final int x = ((int)source & 63) - 24;
            final int z = ((int)source >>> 6 & 63) - 24;
            final int w = ((int)source >>> 12 & 65535) * 4 + (z >>> 2);
            final int position = (w << 6) | ((z & 3) << 4) | x;
            if (level == 15) {
                front[w] |= 1L << position;
            } else if (level > 1) {
                // Only the weaker emitters need buckets: 15s seed the first frontier directly.
                final int n = this.sizes[level]++;
                int[] list = this.emitters[level];
                if (list == null) list = this.emitters[level] = new int[16];
                if (n == list.length) list = this.emitters[level] = Arrays.copyOf(list, n * 2);
                list[n] = position;
            }
            low = Math.min(low, w);
            high = Math.max(high, w);
        }
        engine.increaseQueueInitialLength = 0;
        this.spread(engine, low, high);
        return true;
    }

    private void spread(StarLightEngine engine, int low, int high) {
        long[] front = this.current, back = this.next;
        // Every hop costs at least one level. The top sky sources cover their entire
        // layer and do not propagate upwards.
        final int first = Math.max(64, low - 14 * 4 & ~3);
        final int last = Math.min(front.length - 65, (high + (engine.skylightPropagator ? 0 : 14 * 4)) | 3);
        Arrays.fill(back, first - 4, last + 5, 0L);
        for (int w = first; w <= last; ++w) this.open[w] = ~front[w];
        for (int level = 15; level > 1; --level) {
            for (int i = 0; i < this.sizes[level]; ++i) {
                final int position = this.emitters[level][i];
                // A stronger path may already have visited this source. Even an opaque
                // emitter may start a wave, so test its actual light rather than open.
                if (engine.nibbleCache[(position >>> 12) * 25 + 12].getUpdating(position & 4095) > level) continue;
                final int w = position >>> 6;
                front[w] |= 1L << position;
                this.open[w] &= ~(1L << position);
                low = Math.min(low, w);
                high = Math.max(high, w);
            }
            if (low > high) continue;
            int newLow = front.length, newHigh = 0;
            for (int w = Math.max(first, low - 4); w <= Math.min(last, high + 4); ++w) {
                final long bits = front[w];
                if (bits != 0) spreadOut(engine, w, bits, level);
                long incoming = bits << 1 & ~WEST | bits >>> 1 & ~EAST | bits << 16 | bits >>> 16;
                if ((w & 3) != 0) incoming |= front[w - 1] >>> 48;
                if ((w & 3) != 3) incoming |= front[w + 1] << 48;
                if (level != 15 || !engine.skylightPropagator) incoming |= front[w - 4];
                incoming |= front[w + 4];
                incoming &= this.open[w];
                final long reached = incoming == 0 ? 0 : this.enter(engine, front, w, incoming, level);
                back[w] = reached;
                if (reached == 0) continue;
                newLow = Math.min(newLow, w);
                newHigh = w;
                write(engine.nibbleCache[(w >>> 6) * 25 + 12], w & 63, reached, level - 1);
            }
            Arrays.fill(front, low, high + 1, 0L);
            final long[] swap = front;
            front = back;
            back = swap;
            low = newLow;
            high = newHigh;
        }
    }

    // Inspect only first arrivals, through the same indexed getter as performLightIncrease.
    // A mod may expose a different block here than is encoded in the palette storage.
    private long enter(StarLightEngine engine, long[] front, int word, long incoming, int level) {
        final int section = (word >>> 6) * 25 + 12;
        if (engine.nibbleCache[section] == null) {
            this.open[word] = 0;
            return 0;
        }
        // With unit attenuation the first arrival is maximal. Opaque cells are also final.
        this.open[word] ^= incoming;
        for (long left = incoming; left != 0; left &= left - 1) {
            final int position = (word << 6) | Long.numberOfTrailingZeros(left);
            final BlockState state = engine.getBlockState(section, position & 4095);
            if (state != null) {
                final int opacity = state.getLightDampening();
                if (opacity <= 1 && !((ExtendedAbstractBlockState)state).scalablelux$isConditionallyFullOpaque()) continue;
                if (opacity < 15) {
                    // A weaker arrival from another side may be the first open face.
                    this.open[word] |= 1L << position;
                    defer(engine, front, position, level);
                }
            }
            incoming &= ~(1L << position);
        }
        return incoming;
    }

    // Send the original, directed offers into a shaped or unusually attenuating cell.
    // Scalar propagation handles the rest of these paths, including any brighter returns.
    private static void defer(StarLightEngine engine, long[] front, int target, int level) {
        for (StarLightEngine.AxisDirection direction : StarLightEngine.AXIS_DIRECTIONS) {
            if (engine.skylightPropagator && level == 15 && direction.y > 0) continue;
            final int x = (target & 15) - direction.x;
            final int z = (target >>> 4 & 15) - direction.z;
            if (((x | z) & ~15) != 0) continue;
            final int y = (target >>> 8) - direction.y;
            final int from = x | z << 4 | y << 8;
            if ((front[from >>> 6] & (1L << from)) != 0) {
                offer(engine, x, y, z, level, 1 << direction.ordinal());
            }
        }
    }

    // Write four groups of 16 nibbles in SWMR order. Each reached cell is either dark or
    // contains an emitter of at most this level: replace, don't OR, those four bits.
    private static void write(SWMRNibbleArray nibble, int word, long bits, int level) {
        nibble.swapUpdatingAndMarkDirty();
        final byte[] bytes = nibble.storageUpdating;
        for (int offset = word << 5; bits != 0; bits >>>= 16, offset += 8) {
            final long lanes = Long.expand(bits, LOW_BITS);
            LONGS.set(bytes, offset, (long)LONGS.get(bytes, offset) & ~(lanes * 15) | lanes * level);
        }
    }

    // Neighbours may have arbitrary previous light. Hand just the outgoing edges to the
    // existing queue, which can also propagate back into the centre if a detour is better.
    private static void spreadOut(StarLightEngine engine, int word, long bits, int level) {
        final int row = (word & 3) << 2;
        final long zFace = row == 0 ? 0xffffL : row == 12 ? 0xffffL << 48 : 0L;
        final int section = (word >>> 6) * 25 + 12;
        for (long edge = bits & (WEST | EAST | zFace); edge != 0; edge &= edge - 1) {
            final int b = Long.numberOfTrailingZeros(edge);
            final int x = b & 15, z = row | (b >>> 4), y = word >>> 2;
            int directions = 0;
            if (x == 0 || x == 15) {
                final SWMRNibbleArray target = engine.nibbleCache[section + (x == 0 ? -1 : 1)];
                if (target != null && target.getUpdating(x ^ 15, y, z) < level - 1) directions |= x == 0 ? 2 : 1;
            }
            if (z == 0 || z == 15) {
                final SWMRNibbleArray target = engine.nibbleCache[section + (z == 0 ? -5 : 5)];
                if (target != null && target.getUpdating(x, y, z ^ 15) < level - 1) directions |= z == 0 ? 8 : 4;
            }
            if (directions != 0) offer(engine, x, y, z, level, directions);
        }
    }

    private static void offer(StarLightEngine engine, int x, int y, int z, int level, int directions) {
        engine.appendToIncreaseQueue(x + 24 | (z + 24) << 6 | y << 12 | (long)level << 28 | (long)directions << 32);
    }
}
