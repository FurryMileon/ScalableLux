package ca.spottedleaf.starlight.common.util;

import ca.spottedleaf.starlight.common.chunk.ExtendedChunk;
import ca.spottedleaf.starlight.common.integration.v0.ChunkSystemHooks;
import ca.spottedleaf.starlight.common.light.SWMRNibbleArray;
import ca.spottedleaf.starlight.common.light.StarLightEngine;
import ca.spottedleaf.starlight.common.world.ExtendedSerializableChunkData;
import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.slf4j.Logger;

import java.util.List;
import java.util.ListIterator;

public final class SaveUtil {

    private static final Logger LOGGER = LogUtils.getLogger();

    public static void prepareSaveVanillaLightHook(final ServerLevel serverLevel, final ChunkAccess chunk, final SerializableChunkData data) {
        boolean lightCorrect = data.lightCorrect();
        ((ExtendedSerializableChunkData) (Object) data).scalablelux$setLightCorrect(false);
        try {
            prepareSaveVanillaLightHookReal(serverLevel, chunk, data);
            ((ExtendedSerializableChunkData) (Object) data).scalablelux$setLightCorrect(lightCorrect);
        } catch (final Throwable ex) {
            // failing to inject is not fatal so we catch anything here. if it fails, it will have correctly set lit to false
            // for Vanilla to relight on load and it will not set our lit tag so we will relight on load
            if (ex instanceof ThreadDeath) {
                throw (ThreadDeath)ex;
            }
            LOGGER.warn("Failed to inject light data into save data for chunk " + chunk.getPos() + ", chunk light will be recalculated on its next load", ex);
        }
    }

    private static void prepareSaveVanillaLightHookReal(final ServerLevel serverLevel, final ChunkAccess chunk, final SerializableChunkData data) {
        final boolean copy = !ChunkSystemHooks.avoidLightCopy();
        final SWMRNibbleArray[] block = ((ExtendedChunk)chunk).scalablelux$getBlockNibbles();
        final SWMRNibbleArray[] sky = ((ExtendedChunk)chunk).scalablelux$getSkyNibbles();
        final int minSection = WorldUtil.getMinLightSection(serverLevel);

        // Only sections present in the vanilla snapshot can receive light data.
        final ListIterator<SerializableChunkData.SectionData> iterator = data.sectionData().listIterator();
        while (iterator.hasNext()) {
            final SerializableChunkData.SectionData section = iterator.next();
            final int index = section.y() - minSection;
            final DataLayer blockLight = saveLayer(block[index], copy);
            final DataLayer skyLight = saveLayer(sky[index], copy);
            if (blockLight != section.blockLight() || skyLight != section.skyLight()) {
                iterator.set(new SerializableChunkData.SectionData(section.y(), section.chunkSection(), blockLight, skyLight));
            }
        }
    }

    private static DataLayer saveLayer(final SWMRNibbleArray nibble, final boolean copy) {
        final SWMRNibbleArray.SaveState saved = nibble.getSaveState(copy);
        return saved == null || saved.data == null ? null : new DataLayer(saved.data);
    }

    public static void loadVanillaLightHook(final Level world, final SerializableChunkData data, final ChunkAccess into) {
        try {
            loadVanillaLightHookReal(world, data, into);
        } catch (final Throwable ex) {
            // failing to inject is not fatal so we catch anything here. if it fails, then we simply relight. Not a problem, we get correct
            // lighting in both cases.
            if (ex instanceof ThreadDeath) {
                throw (ThreadDeath)ex;
            }
            LOGGER.warn("Failed to load light for chunk " + data.chunkPos() + ", light will be recalculated", ex);
        }
    }

    private static void loadVanillaLightHookReal(final Level world, final SerializableChunkData data, final ChunkAccess into) {
        if (into == null) {
            return;
        }
        final int minSection = WorldUtil.getMinLightSection(world);
        final int maxSection = WorldUtil.getMaxLightSection(world);

        ChunkStatus status = data.chunkStatus();
        boolean lit = into.isLightCorrect() && status.isOrAfter(ChunkStatus.LIGHT);

        into.setLightCorrect(false); // mark as unlit in case we fail parsing

        SWMRNibbleArray[] blockNibbles = StarLightEngine.getFilledEmptyLight(world);
        SWMRNibbleArray[] skyNibbles = StarLightEngine.getFilledEmptyLight(world);

        if (lit) {
            List<SerializableChunkData.SectionData> sectionData = data.sectionData();
            for (int i = 0, sectionDataSize = sectionData.size(); i < sectionDataSize; i++) {
                SerializableChunkData.SectionData section = sectionData.get(i);
                int y = section.y();

                if (section.blockLight() != null) {
                    // this is where our diff is
                    blockNibbles[y - minSection] = SWMRNibbleArray.fromVanilla(section.blockLight()); // clone for data safety
                }

                if (section.skyLight() != null) {
                    skyNibbles[y - minSection] = SWMRNibbleArray.fromVanilla(section.skyLight()); // clone for data safety
                }
            }
            // An omitted sky layer next to blocks is initialized darkness. An omitted
            // layer in an air gap inherits the bottom row of the next layer above.
            // Keep the latter null: forceLoadInChunk can still extrude it if a
            // neighbouring chunk needs a materialized layer for propagation.
            {
                final LevelChunkSection[] sections = into.getSections();
                boolean fillWithZero = false;
                for (int i = skyNibbles.length - 1; i >= 0; i--) {
                    if (!skyNibbles[i].isNullNibbleVisible()) {
                        fillWithZero = true;
                        continue;
                    }
                    // The light array has one padding section below the block array.
                    if (fillWithZero && (hasBlocks(sections, i) || hasBlocks(sections, i - 1) || hasBlocks(sections, i - 2))) {
                        skyNibbles[i].setNonNull();
                        skyNibbles[i].updateVisible();
                    }
                }
            }
        }

        ((ExtendedChunk)into).scalablelux$setBlockNibbles(blockNibbles);
        ((ExtendedChunk)into).scalablelux$setSkyNibbles(skyNibbles);

        into.setLightCorrect(lit); // now we set lit here, only after we've correctly parsed data
    }

    private static boolean hasBlocks(final LevelChunkSection[] sections, final int index) {
        return index >= 0 && index < sections.length && sections[index] != null && !sections[index].hasOnlyAir();
    }

    private SaveUtil() {}
}
