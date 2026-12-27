package ca.spottedleaf.starlight.common.integration.v0;

import ca.spottedleaf.starlight.common.light.StarLightInterface;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

public class ChunkSystemHooks {

    public static boolean isTicketThreadSafe() {
        return false;
    }

    public static boolean isNonFullTicket() {
        return false;
    }

    public static boolean avoidLightCopy() {
        return false;
    }

    // Only a chunk system observing applied mixins can certify the indexed
    // palette reader, its storage and the emission query. Otherwise use the reader.
    public static boolean canScanBlockSources() {
        return false;
    }

    public static boolean canScanSkySources() {
        return false;
    }

    public static void addLightTicket(ServerLevel world, ChunkPos pos) {
        world.getChunkSource().addTicketWithRadius(StarLightInterface.CHUNK_WORK_TICKET, pos, 0);
    }

    public static void removeLightTicket(ServerLevel world, ChunkPos pos) {
        world.getChunkSource().removeTicketWithRadius(StarLightInterface.CHUNK_WORK_TICKET, pos, 0);
    }

}
