package ca.spottedleaf.starlight.common.light;

import ca.spottedleaf.starlight.common.chunk.ExtendedChunk;
import ca.spottedleaf.starlight.common.thread.GlobalExecutors;
import ca.spottedleaf.starlight.common.thread.SchedulingUtil;
import ca.spottedleaf.starlight.common.util.CoordinateUtils;
import ca.spottedleaf.starlight.common.util.WorldUtil;
import ca.spottedleaf.starlight.common.world.ExtendedWorld;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongPriorityQueue;
import it.unimi.dsi.fastutil.longs.LongPriorityQueues;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortCollection;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;

public final class StarLightInterface {

    public static final TicketType CHUNK_WORK_TICKET = new TicketType(0L, TicketType.FLAG_LOADING);

    /**
     * Can be {@code null}, indicating the light is all empty.
     */
    protected final Level world;
    protected final LightChunkGetter lightAccess;

    protected final ArrayDeque<SkyStarLightEngine> cachedSkyPropagators;
    protected final ArrayDeque<BlockStarLightEngine> cachedBlockPropagators;

    protected final LightQueue lightQueue;

    protected final LayerLightEventListener skyReader;
    protected final LayerLightEventListener blockReader;
    protected final boolean isClientSide;

    protected final int minSection;
    protected final int maxSection;
    protected final int minLightSection;
    protected final int maxLightSection;

    public final LevelLightEngine lightEngine;

    private final boolean hasBlockLight;
    private final boolean hasSkyLight;

    public StarLightInterface(final LightChunkGetter lightAccess, final boolean hasSkyLight, final boolean hasBlockLight, final LevelLightEngine lightEngine) {
        this.lightAccess = lightAccess;
        this.world = lightAccess == null ? null : (Level)lightAccess.getLevel();
        this.cachedSkyPropagators = hasSkyLight && lightAccess != null ? new ArrayDeque<>() : null;
        this.cachedBlockPropagators = hasBlockLight && lightAccess != null ? new ArrayDeque<>() : null;
        this.isClientSide = !(this.world instanceof ServerLevel);
        if (this.world == null) {
            this.minSection = -4;
            this.maxSection = 19;
            this.minLightSection = -5;
            this.maxLightSection = 20;
        } else {
            this.minSection = WorldUtil.getMinSection(this.world);
            this.maxSection = WorldUtil.getMaxSection(this.world);
            this.minLightSection = WorldUtil.getMinLightSection(this.world);
            this.maxLightSection = WorldUtil.getMaxLightSection(this.world);
        }
        this.lightEngine = lightEngine;
        this.hasBlockLight = hasBlockLight;
        this.hasSkyLight = hasSkyLight;
        if (this.isClientSide || !GlobalExecutors.ENABLED) {
            this.lightQueue = new SimpleLightQueue(this);
        } else {
            this.lightQueue = new ConcurrentLightQueue(this);
        }
        this.skyReader = !hasSkyLight ? LayerLightEventListener.DummyLightLayerEventListener.INSTANCE : new LayerLightEventListener() {
            @Override
            public void checkBlock(final BlockPos blockPos) {
                StarLightInterface.this.lightEngine.checkBlock(blockPos.immutable());
            }

            @Override
            public void propagateLightSources(final ChunkPos chunkPos) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean hasLightWork() {
                // not really correct...
                return StarLightInterface.this.hasUpdates();
            }

            @Override
            public int runLightUpdates() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void setLightEnabled(final ChunkPos chunkPos, final boolean bl) {
                throw new UnsupportedOperationException();
            }

            @Override
            public DataLayer getDataLayerData(final SectionPos pos) {
                final ChunkAccess chunk = StarLightInterface.this.getAnyChunkNow(pos.getX(), pos.getZ());
                if (chunk == null || (!StarLightInterface.this.isClientSide && !chunk.isLightCorrect())) {
                    return null;
                }

                final int sectionY = pos.getY();

                if (sectionY > StarLightInterface.this.maxLightSection || sectionY < StarLightInterface.this.minLightSection) {
                    return null;
                }

//                if (((ExtendedChunk)chunk).scalablelux$getSkyEmptinessMap() == null) {
//                    return null;
//                }

                return ((ExtendedChunk)chunk).scalablelux$getSkyNibbles()[sectionY - StarLightInterface.this.minLightSection].toVanillaNibble();
            }

            @Override
            public int getLightValue(final BlockPos blockPos) {
                return StarLightInterface.this.getSkyLightValue(blockPos, StarLightInterface.this.getAnyChunkNow(blockPos.getX() >> 4, blockPos.getZ() >> 4));
            }

            @Override
            public void updateSectionStatus(final SectionPos pos, final boolean notReady) {
                StarLightInterface.this.sectionChange(pos, notReady);
            }
        };
        this.blockReader = !hasBlockLight ? LayerLightEventListener.DummyLightLayerEventListener.INSTANCE : new LayerLightEventListener() {
            @Override
            public void checkBlock(final BlockPos blockPos) {
                StarLightInterface.this.lightEngine.checkBlock(blockPos.immutable());
            }

            @Override
            public void propagateLightSources(final ChunkPos chunkPos) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean hasLightWork() {
                // not really correct...
                return StarLightInterface.this.hasUpdates();
            }

            @Override
            public int runLightUpdates() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void setLightEnabled(final ChunkPos chunkPos, final boolean bl) {
                throw new UnsupportedOperationException();
            }

            @Override
            public DataLayer getDataLayerData(final SectionPos pos) {
                final ChunkAccess chunk = StarLightInterface.this.getAnyChunkNow(pos.getX(), pos.getZ());

                if (chunk == null || pos.getY() < StarLightInterface.this.minLightSection || pos.getY() > StarLightInterface.this.maxLightSection) {
                    return null;
                }

                return ((ExtendedChunk)chunk).scalablelux$getBlockNibbles()[pos.getY() - StarLightInterface.this.minLightSection].toVanillaNibble();
            }

            @Override
            public int getLightValue(final BlockPos blockPos) {
                return StarLightInterface.this.getBlockLightValue(blockPos, StarLightInterface.this.getAnyChunkNow(blockPos.getX() >> 4, blockPos.getZ() >> 4));
            }

            @Override
            public void updateSectionStatus(final SectionPos pos, final boolean notReady) {
                StarLightInterface.this.sectionChange(pos, notReady);
            }
        };
    }

    public boolean hasSkyLight() {
        return this.hasSkyLight;
    }

    public boolean hasBlockLight() {
        return this.hasBlockLight;
    }

    public int getSkyLightValue(final BlockPos blockPos, final ChunkAccess chunk) {
        if (!this.hasSkyLight) {
            return 0;
        }
        final int x = blockPos.getX();
        int y = blockPos.getY();
        final int z = blockPos.getZ();

        final int minSection = this.minSection;
        final int maxSection = this.maxSection;
        final int minLightSection = this.minLightSection;
        final int maxLightSection = this.maxLightSection;

        if (chunk == null || (!this.isClientSide && !chunk.isLightCorrect()) || !chunk.getPersistedStatus().isOrAfter(ChunkStatus.LIGHT)) {
            return 15;
        }

        int sectionY = y >> 4;

        if (sectionY > maxLightSection) {
            return 15;
        }

        if (sectionY < minLightSection) {
            sectionY = minLightSection;
            y = sectionY << 4;
        }

        final SWMRNibbleArray[] nibbles = ((ExtendedChunk)chunk).scalablelux$getSkyNibbles();
        final SWMRNibbleArray immediate = nibbles[sectionY - minLightSection];

        if (!immediate.isNullNibbleVisible()) {
            return immediate.getVisible(x, y, z);
        }

        final boolean[] emptinessMap = ((ExtendedChunk)chunk).scalablelux$getSkyEmptinessMap();

        if (emptinessMap == null) {
            return 15;
        }

        // are we above this chunk's lowest empty section?
        int lowestY = minLightSection - 1;
        for (int currY = maxSection; currY >= minSection; --currY) {
            if (emptinessMap[currY - minSection]) {
                continue;
            }

            // should always be full lit here
            lowestY = currY;
            break;
        }

        if (sectionY > lowestY) {
            return 15;
        }

        // this nibble is going to depend solely on the skylight data above it
        // find first non-null data above (there does exist one, as we just found it above)
        for (int currY = sectionY + 1; currY <= maxLightSection; ++currY) {
            final SWMRNibbleArray nibble = nibbles[currY - minLightSection];
            if (!nibble.isNullNibbleVisible()) {
                return nibble.getVisible(x, 0, z);
            }
        }

        // should never reach here
        return 15;
    }

    public int getBlockLightValue(final BlockPos blockPos, final ChunkAccess chunk) {
        if (!this.hasBlockLight) {
            return 0;
        }
        final int y = blockPos.getY();
        final int cy = y >> 4;

        final int minLightSection = this.minLightSection;
        final int maxLightSection = this.maxLightSection;

        if (cy < minLightSection || cy > maxLightSection) {
            return 0;
        }

        if (chunk == null) {
            return 0;
        }

        final SWMRNibbleArray nibble = ((ExtendedChunk)chunk).scalablelux$getBlockNibbles()[cy - minLightSection];
        return nibble.getVisible(blockPos.getX(), y, blockPos.getZ());
    }

    public int getRawBrightness(final BlockPos pos, final int ambientDarkness) {
        final ChunkAccess chunk = this.getAnyChunkNow(pos.getX() >> 4, pos.getZ() >> 4);

        final int sky = this.getSkyLightValue(pos, chunk) - ambientDarkness;
        // Don't fetch the block light level if the skylight level is 15, since the value will never be higher.
        if (sky == 15) {
            return 15;
        }
        final int block = this.getBlockLightValue(pos, chunk);
        return Math.max(sky, block);
    }

    public LayerLightEventListener getSkyReader() {
        return this.skyReader;
    }

    public LayerLightEventListener getBlockReader() {
        return this.blockReader;
    }

    public boolean hasSectionSkyLight(SectionPos sectionPos) {
        final ChunkAccess chunk = this.getAnyChunkNow(sectionPos.x(), sectionPos.z());

        if (sectionPos.y() > this.maxLightSection || sectionPos.y() < this.minLightSection) {
            return false;
        }

        return chunk != null && !((ExtendedChunk) chunk).scalablelux$getSkyNibbles()[sectionPos.y() - this.minLightSection].isNullNibbleVisible();
    }

    public boolean hasSectionBlockLight(SectionPos sectionPos) {
        final ChunkAccess chunk = this.getAnyChunkNow(sectionPos.x(), sectionPos.z());

        if (sectionPos.y() > this.maxLightSection || sectionPos.y() < this.minLightSection) {
            return false;
        }

        return chunk != null && !((ExtendedChunk) chunk).scalablelux$getBlockNibbles()[sectionPos.y() - this.minLightSection].isNullNibbleVisible();
    }

    public boolean isClientSide() {
        return this.isClientSide;
    }

    public ChunkAccess getAnyChunkNow(final int chunkX, final int chunkZ) {
        if (this.world == null) {
            // empty world
            return null;
        }
        return ((ExtendedWorld)this.world).scalablelux$getAnyChunkImmediately(chunkX, chunkZ);
    }

    public boolean hasUpdates() {
        return !this.lightQueue.isEmpty();
    }

    public Level getWorld() {
        return this.world;
    }

    public LightChunkGetter getLightAccess() {
        return this.lightAccess;
    }

    protected final SkyStarLightEngine getSkyLightEngine() {
        if (this.cachedSkyPropagators == null) {
            return null;
        }
        final SkyStarLightEngine ret;
        synchronized (this.cachedSkyPropagators) {
            ret = this.cachedSkyPropagators.pollFirst();
        }

        if (ret == null) {
            return new SkyStarLightEngine(this.world);
        }
        return ret;
    }

    protected final void releaseSkyLightEngine(final SkyStarLightEngine engine) {
        if (this.cachedSkyPropagators == null) {
            return;
        }
        synchronized (this.cachedSkyPropagators) {
            this.cachedSkyPropagators.addFirst(engine);
        }
    }

    protected final BlockStarLightEngine getBlockLightEngine() {
        if (this.cachedBlockPropagators == null) {
            return null;
        }
        final BlockStarLightEngine ret;
        synchronized (this.cachedBlockPropagators) {
            ret = this.cachedBlockPropagators.pollFirst();
        }

        if (ret == null) {
            return new BlockStarLightEngine(this.world);
        }
        return ret;
    }

    protected final void releaseBlockLightEngine(final BlockStarLightEngine engine) {
        if (this.cachedBlockPropagators == null) {
            return;
        }
        synchronized (this.cachedBlockPropagators) {
            this.cachedBlockPropagators.addFirst(engine);
        }
    }

    public LightQueue.ChunkTasks blockChange(final BlockPos pos) {
        if (this.world == null || pos.getY() < WorldUtil.getMinBlockY(this.world) || pos.getY() > WorldUtil.getMaxBlockY(this.world)) { // empty world
            return null;
        }

        return this.lightQueue.queueBlockChange(pos);
    }

    public LightQueue.ChunkTasks sectionChange(final SectionPos pos, final boolean newEmptyValue) {
        if (this.world == null) { // empty world
            return null;
        }

        return this.lightQueue.queueSectionChange(pos, newEmptyValue);
    }

    public void forceLoadInChunk(final ChunkAccess chunk, final Boolean[] emptySections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.forceHandleEmptySectionChanges(this.lightAccess, chunk, emptySections);
            }
            if (blockEngine != null) {
                blockEngine.forceHandleEmptySectionChanges(this.lightAccess, chunk, emptySections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void loadInChunk(final int chunkX, final int chunkZ, final Boolean[] emptySections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.handleEmptySectionChanges(this.lightAccess, chunkX, chunkZ, emptySections);
            }
            if (blockEngine != null) {
                blockEngine.handleEmptySectionChanges(this.lightAccess, chunkX, chunkZ, emptySections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void lightChunk(final ChunkAccess chunk, final Boolean[] emptySections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.light(this.lightAccess, chunk, emptySections);
            }
            if (blockEngine != null) {
                blockEngine.light(this.lightAccess, chunk, emptySections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void relightChunks(final Set<ChunkPos> chunks, final Consumer<ChunkPos> chunkLightCallback,
                              final IntConsumer onComplete) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.relightChunks(this.lightAccess, chunks, blockEngine == null ? chunkLightCallback : null,
                        blockEngine == null ? onComplete : null);
            }
            if (blockEngine != null) {
                blockEngine.relightChunks(this.lightAccess, chunks, chunkLightCallback, onComplete);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void checkChunkEdges(final int chunkX, final int chunkZ) {
        this.checkSkyEdges(chunkX, chunkZ);
        this.checkBlockEdges(chunkX, chunkZ);
    }

    public void checkSkyEdges(final int chunkX, final int chunkZ) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
        }
    }

    public void checkBlockEdges(final int chunkX, final int chunkZ) {
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();
        try {
            if (blockEngine != null) {
                blockEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ);
            }
        } finally {
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void checkSkyEdges(final int chunkX, final int chunkZ, final ShortCollection sections) {
        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();

        try {
            if (skyEngine != null) {
                skyEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ, sections);
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
        }
    }

    public void checkBlockEdges(final int chunkX, final int chunkZ, final ShortCollection sections) {
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();
        try {
            if (blockEngine != null) {
                blockEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ, sections);
            }
        } finally {
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public void scheduleChunkLight(final ChunkPos pos, final Runnable run) {
        this.lightQueue.queueChunkLighting(pos, run);
    }

    public CompletableFuture<Void> syncFuture(final int chunkX, final int chunkZ) {
        return this.lightQueue.getChunkSyncFuture(chunkX, chunkZ).thenApply(Function.identity());
    }

    public void propagateChanges() {
        if (this.lightQueue.isEmpty()) {
            return;
        }

        if (this.lightQueue instanceof ConcurrentLightQueue) {
            this.schedulePropagation0((ThreadedLevelLightEngine) this.lightEngine);
            return;
        }

        SimpleLightQueue queue = (SimpleLightQueue) this.lightQueue;

        final SkyStarLightEngine skyEngine = this.getSkyLightEngine();
        final BlockStarLightEngine blockEngine = this.getBlockLightEngine();

        try {
            LightQueue.ChunkTasks task;
            while ((task = queue.removeFirstTask()) != null) {
                try {
                    handleUpdateInternal(task, skyEngine, blockEngine);
                } finally {
                    queue.finishTask(task);
                }
            }
        } finally {
            this.releaseSkyLightEngine(skyEngine);
            this.releaseBlockLightEngine(blockEngine);
        }
    }

    public boolean needsScheduling() {
        if (this.lightQueue instanceof ConcurrentLightQueue concurrentLightQueue) {
            return !concurrentLightQueue.dirtyPos.isEmpty();
        } else {
            return this.hasUpdates();
        }
    }

    private static final AtomicInteger INSTANCE_COUNTER = new AtomicInteger(0);
    private final int instanceId = INSTANCE_COUNTER.getAndIncrement();

    private void schedulePropagation0(ThreadedLevelLightEngine threadedLevelLightEngine) {
        ConcurrentLightQueue queue = (ConcurrentLightQueue) this.lightQueue;
        while (true) {
            final long pos;
            LongPriorityQueue dirtyPos = queue.dirtyPos;
            synchronized (dirtyPos) {
                if (dirtyPos.isEmpty()) break;
                pos = dirtyPos.dequeueLong();
            }
            SchedulingUtil.scheduleTask(
                    this.instanceId,
                    () -> {
                        final LightQueue.ChunkTasks tasks = queue.takeTask(pos);
                        try {
                            // The generation runnable borrows its own engines. Only take a
                            // second pair if this key has also accumulated live updates.
                            if (tasks.changedPositions.isEmpty() && tasks.changedSectionSet == null
                                    && tasks.queuedEdgeChecksSky == null && tasks.queuedEdgeChecksBlock == null) {
                                this.handleUpdateInternal(tasks, null, null);
                            } else {
                                final SkyStarLightEngine sky = this.getSkyLightEngine();
                                final BlockStarLightEngine block = this.getBlockLightEngine();
                                try {
                                    this.handleUpdateInternal(tasks, sky, block);
                                } finally {
                                    this.releaseSkyLightEngine(sky);
                                    this.releaseBlockLightEngine(block);
                                }
                            }
                        } finally {
                            queue.finishTask(tasks);
                            threadedLevelLightEngine.tryScheduleUpdate();
                        }
                    },
                    CoordinateUtils.getChunkX(pos),
                    CoordinateUtils.getChunkZ(pos),
                    // setupCaches only exposes nibbles and sections in the inner 3x3. The outer
                    // ring supplies status and emptiness maps, written only at a task's centre.
                    // Two 3x3 locks intersect for every pair of centres at distance <= 2,
                    // covering both nibble overlap and every outer-ring reader vs its writer.
                    1
            );
        }
    }

    private void handleUpdateInternal(LightQueue.ChunkTasks task, SkyStarLightEngine skyEngine, BlockStarLightEngine blockEngine) {
        if (task.lightTasks != null) {
            for (final Runnable run : task.lightTasks) {
                try {
                    run.run();
                } catch (RuntimeException ex) {
                    // An independently submitted runnable must not strand the other
                    // generation futures or drop the queued edits sharing its batch.
                    ex.printStackTrace();
                }
            }
        }

        final long coordinate = task.chunkCoordinate;
        final int chunkX = CoordinateUtils.getChunkX(coordinate);
        final int chunkZ = CoordinateUtils.getChunkZ(coordinate);

        final Set<BlockPos> positions = task.changedPositions;
        final Boolean[] sectionChanges = task.changedSectionSet;

        try {
            if (!positions.isEmpty() || sectionChanges != null) {
                if (skyEngine != null) {
                    skyEngine.blocksChangedInChunk(this.lightAccess, chunkX, chunkZ, positions, sectionChanges);
                }
                if (blockEngine != null) {
                    blockEngine.blocksChangedInChunk(this.lightAccess, chunkX, chunkZ, positions, sectionChanges);
                }
            }
            if (skyEngine != null && task.queuedEdgeChecksSky != null) {
                skyEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ, task.queuedEdgeChecksSky);
            }
            if (blockEngine != null && task.queuedEdgeChecksBlock != null) {
                blockEngine.checkChunkEdges(this.lightAccess, chunkX, chunkZ, task.queuedEdgeChecksBlock);
            }
        } catch (RuntimeException | Error failure) {
            if (!this.isClientSide) {
                // Updates can cross chunk boundaries or fail halfway through publication.
                // Mark the entire write footprint for relighting before the completion
                // barrier releases the LIGHT ticket and permits an unload/save.
                for (int dz = -1; dz <= 1; ++dz) {
                    for (int dx = -1; dx <= 1; ++dx) {
                        final ChunkAccess chunk = (ChunkAccess)this.lightAccess.getChunkForLighting(chunkX + dx, chunkZ + dz);
                        if (chunk != null && chunk.isLightCorrect()) {
                            chunk.setLightCorrect(false);
                        }
                    }
                }
            }
            throw failure;
        }
    }


    public static final class ConcurrentLightQueue implements LightQueue {

        protected final StampedLock tasksLock = new StampedLock();
        protected final Long2ObjectOpenHashMap<ChunkTasks> chunkTasks = new Long2ObjectOpenHashMap<>() {
            @Override
            protected void rehash(int newN) {
                if (n < newN) {
                    super.rehash(newN);
                }
            }
        };
        protected final StarLightInterface manager;
        protected final LongPriorityQueue dirtyPos = LongPriorityQueues.synchronize(new LongArrayFIFOQueue());
        // taken from chunkTasks but not finished yet, so that sync futures still cover them
        private final ConcurrentHashMap<Long, ChunkTasks> runningTasks = new ConcurrentHashMap<>();

        public ConcurrentLightQueue(final StarLightInterface manager) {
            this.manager = manager;
        }

        @Override
        public boolean isEmpty() {
            return this.chunkTasks.isEmpty();
        }

        @Override
        public synchronized LightQueue.ChunkTasks queueBlockChange(final BlockPos pos) {
            return this.enqueueImpl(CoordinateUtils.getChunkKey(pos), tasks -> tasks.changedPositions.add(pos.immutable()));
        }

        @Override
        public synchronized LightQueue.ChunkTasks queueSectionChange(final SectionPos pos, final boolean newEmptyValue) {
            return this.enqueueImpl(CoordinateUtils.getChunkKey(pos), tasks -> {
                if (tasks.changedSectionSet == null) {
                    tasks.changedSectionSet = new Boolean[this.manager.maxSection - this.manager.minSection + 1];
                }
                tasks.changedSectionSet[pos.getY() - this.manager.minSection] = Boolean.valueOf(newEmptyValue);
            });
        }

        @Override
        public synchronized LightQueue.ChunkTasks queueChunkLighting(final ChunkPos pos, final Runnable lightTask) {
            return this.enqueueImpl(CoordinateUtils.getChunkKey(pos), tasks -> {
                if (tasks.lightTasks == null) {
                    tasks.lightTasks = new ArrayList<>(1);
                }
                tasks.lightTasks.add(lightTask);
            });
        }

        @Override
        public synchronized LightQueue.ChunkTasks queueChunkSkylightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            return this.enqueueImpl(CoordinateUtils.getChunkKey(pos), tasks -> {
                ShortOpenHashSet queuedEdges = tasks.queuedEdgeChecksSky;
                if (queuedEdges == null) {
                    queuedEdges = tasks.queuedEdgeChecksSky = new ShortOpenHashSet();
                }
                queuedEdges.addAll(sections);
            });
        }

        @Override
        public synchronized LightQueue.ChunkTasks queueChunkBlocklightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            return this.enqueueImpl(CoordinateUtils.getChunkKey(pos), tasks -> {
                ShortOpenHashSet queuedEdges = tasks.queuedEdgeChecksBlock;
                if (queuedEdges == null) {
                    queuedEdges = tasks.queuedEdgeChecksBlock = new ShortOpenHashSet();
                }
                queuedEdges.addAll(sections);
            });
        }

        @Override
        public CompletableFuture<Void> getChunkSyncFuture(final int chunkX, final int chunkZ) {
            final long key = CoordinateUtils.getChunkKey(chunkX, chunkZ);
            // pending tasks run after the running ones, so their future covers both
            ChunkTasks tasks = this.getChunkTasksOrNull(key);
            if (tasks == null) {
                tasks = this.runningTasks.get(key);
            }
            if (tasks == null) {
                return CompletableFuture.completedFuture(null);
            } else {
                return tasks.onComplete;
            }
        }

        public ChunkTasks takeTask(long key) {
            ChunkTasks tasks;
            long stamp = this.tasksLock.writeLock();
            try {
                tasks = this.chunkTasks.remove(key);
                // inside the lock, so a reader that no longer sees it pending sees it running
                this.runningTasks.put(key, Objects.requireNonNull(tasks));
            } finally {
                this.tasksLock.unlockWrite(stamp);
            }
            synchronized (tasks) {
                tasks.isExecuting = true;
            }
            return tasks;
        }

        private void finishTask(final ChunkTasks tasks) {
            // Always release the light ticket and sync waiters, including on failure.
            tasks.onComplete.complete(null);
            this.runningTasks.remove(tasks.chunkCoordinate, tasks);
        }

        private ChunkTasks enqueueImpl(long key, Consumer<ChunkTasks> action) {
            retry:
            while (true) {
                final ChunkTasks tasks = this.getOrCreateChunkTasks(key);
                synchronized (tasks) {
                    if (tasks.isExecuting) {
                        continue retry;
                    }
                    action.accept(tasks);
                    if (!tasks.isQueued) {
                        tasks.isQueued = true;
                        this.dirtyPos.enqueue(key);
                    }
                    return tasks;
                }
            }
        }

        private ChunkTasks getChunkTasksOrNull(long key) {
            long stamp = this.tasksLock.tryOptimisticRead();
            if (stamp != 0L) {
                try {
                    ChunkTasks tasks = this.chunkTasks.get(key);
                    if (this.tasksLock.validate(stamp)) {
                        return tasks;
                    }
                    // fall through
                } catch (Throwable ignored) {
                    // fall through
                }
            }

            stamp = this.tasksLock.readLock();
            try {
                return this.chunkTasks.get(key);
            } finally {
                this.tasksLock.unlockRead(stamp);
            }
        }

        private ChunkTasks getOrCreateChunkTasks(long key) {
            long stamp = this.tasksLock.tryOptimisticRead();
            ChunkTasks tasks;
            boolean tryReadAgain = true;
            if (stamp != 0L) {
                try {
                    tasks = this.chunkTasks.get(key);
                    if (this.tasksLock.validate(stamp)) {
                        tryReadAgain = false;
                        if (tasks != null) {
                            return tasks;
                        }
                    }
                    // fall through
                } catch (Throwable ignored) {
                    // fall through
                }
            }
            long writeStamp;
            if (tryReadAgain) {
                stamp = this.tasksLock.readLock();
                try {
                    tasks = this.chunkTasks.get(key);
                } catch (Throwable t) {
                    t.printStackTrace();
                    this.tasksLock.unlockRead(stamp);
                    throw t;
                }
                if (tasks != null) {
                    this.tasksLock.unlockRead(stamp);
                    return tasks;
                }
                tasks = new ChunkTasks(key); // move creation out of write lock region
                writeStamp = this.tasksLock.tryConvertToWriteLock(stamp);
                if (writeStamp == 0L) {
                    this.tasksLock.unlockRead(stamp);
                    writeStamp = this.tasksLock.writeLock();
                }
            } else {
                tasks = new ChunkTasks(key); // move creation out of write lock region
                writeStamp = this.tasksLock.writeLock();
            }
            try {
                ChunkTasks inMap = this.chunkTasks.putIfAbsent(key, tasks);
                if (inMap != null) {
                    tasks = inMap; // return the correct thing
                }
            } finally {
                this.tasksLock.unlockWrite(writeStamp);
            }
            return tasks;
        }
    }

    public static final class SimpleLightQueue implements LightQueue {
        protected final Long2ObjectLinkedOpenHashMap<ChunkTasks> chunkTasks = new Long2ObjectLinkedOpenHashMap<>();
        protected final StarLightInterface manager;
        protected volatile boolean queueDirty = false;
        private ChunkTasks lastRemovedTask; // may still be running

        public SimpleLightQueue(final StarLightInterface manager) {
            this.manager = manager;
        }

        public synchronized boolean isEmpty() {
            return this.chunkTasks.isEmpty();
        }

        public synchronized LightQueue.ChunkTasks queueBlockChange(final BlockPos pos) {
            final ChunkTasks tasks = this.chunkTasks.computeIfAbsent(CoordinateUtils.getChunkKey(pos), ChunkTasks::new);
            tasks.changedPositions.add(pos.immutable());
            this.queueDirty = true;
            return tasks;
        }

        public synchronized LightQueue.ChunkTasks queueSectionChange(final SectionPos pos, final boolean newEmptyValue) {
            final ChunkTasks tasks = this.chunkTasks.computeIfAbsent(CoordinateUtils.getChunkKey(pos), ChunkTasks::new);

            if (tasks.changedSectionSet == null) {
                tasks.changedSectionSet = new Boolean[this.manager.maxSection - this.manager.minSection + 1];
            }
            tasks.changedSectionSet[pos.getY() - this.manager.minSection] = Boolean.valueOf(newEmptyValue);

            this.queueDirty = true;
            return tasks;
        }

        public synchronized LightQueue.ChunkTasks queueChunkLighting(final ChunkPos pos, final Runnable lightTask) {
            final ChunkTasks tasks = this.chunkTasks.computeIfAbsent(CoordinateUtils.getChunkKey(pos), ChunkTasks::new);
            if (tasks.lightTasks == null) {
                tasks.lightTasks = new ArrayList<>(1);
            }
            tasks.lightTasks.add(lightTask);

            this.queueDirty = true;
            return tasks;
        }

        public synchronized LightQueue.ChunkTasks queueChunkSkylightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            final ChunkTasks tasks = this.chunkTasks.computeIfAbsent(CoordinateUtils.getChunkKey(pos), ChunkTasks::new);

            ShortOpenHashSet queuedEdges = tasks.queuedEdgeChecksSky;
            if (queuedEdges == null) {
                queuedEdges = tasks.queuedEdgeChecksSky = new ShortOpenHashSet();
            }
            queuedEdges.addAll(sections);

            this.queueDirty = true;
            return tasks;
        }

        public synchronized LightQueue.ChunkTasks queueChunkBlocklightEdgeCheck(final SectionPos pos, final ShortCollection sections) {
            final ChunkTasks tasks = this.chunkTasks.computeIfAbsent(CoordinateUtils.getChunkKey(pos), ChunkTasks::new);

            ShortOpenHashSet queuedEdges = tasks.queuedEdgeChecksBlock;
            if (queuedEdges == null) {
                queuedEdges = tasks.queuedEdgeChecksBlock = new ShortOpenHashSet();
            }
            queuedEdges.addAll(sections);

            this.queueDirty = true;
            return tasks;
        }

        public synchronized CompletableFuture<Void> getChunkSyncFuture(final int chunkX, final int chunkZ) {
            final long key = CoordinateUtils.getChunkKey(chunkX, chunkZ);
            ChunkTasks tasks = this.chunkTasks.get(key);
            if (tasks == null && this.lastRemovedTask != null && this.lastRemovedTask.chunkCoordinate == key) {
                tasks = this.lastRemovedTask;
            }
            if (tasks == null) {
                return CompletableFuture.completedFuture(null);
            } else {
                return tasks.onComplete;
            }
        }

        public void removeChunk(final ChunkPos pos) {
            final ChunkTasks tasks;
            synchronized (this) {
                tasks = this.chunkTasks.remove(CoordinateUtils.getChunkKey(pos));
            }
            if (tasks != null) {
                tasks.onComplete.complete(null);
            }
            this.queueDirty = true;
        }

        public synchronized ChunkTasks removeFirstTask() {
            if (this.chunkTasks.isEmpty()) {
                return null;
            }
            return this.lastRemovedTask = this.chunkTasks.removeFirst();
        }

        private void finishTask(final ChunkTasks task) {
            task.onComplete.complete(null);
            synchronized (this) {
                if (this.lastRemovedTask == task) this.lastRemovedTask = null;
            }
        }
    }

    public static sealed interface LightQueue permits SimpleLightQueue, ConcurrentLightQueue {
        boolean isEmpty();

        ChunkTasks queueBlockChange(BlockPos pos);

        ChunkTasks queueSectionChange(SectionPos pos, boolean newEmptyValue);

        ChunkTasks queueChunkLighting(ChunkPos pos, Runnable lightTask);

        ChunkTasks queueChunkSkylightEdgeCheck(SectionPos pos, ShortCollection sections);

        ChunkTasks queueChunkBlocklightEdgeCheck(SectionPos pos, ShortCollection sections);

        CompletableFuture<Void> getChunkSyncFuture(int chunkX, int chunkZ);

        public static final class ChunkTasks {
            public final Set<BlockPos> changedPositions = new ObjectOpenHashSet<>();
            public Boolean[] changedSectionSet;
            public ShortOpenHashSet queuedEdgeChecksSky;
            public ShortOpenHashSet queuedEdgeChecksBlock;
            public List<Runnable> lightTasks;

            public boolean isTicketAdded = false;
            public final CompletableFuture<Void> onComplete = new CompletableFuture<>();

            public boolean isQueued = false;
            public boolean isExecuting = false;

            public final long chunkCoordinate;

            public ChunkTasks(final long chunkCoordinate) {
                this.chunkCoordinate = chunkCoordinate;
            }
        }
    }
}
