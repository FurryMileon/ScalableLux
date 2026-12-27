package ca.spottedleaf.starlight.common.light;

import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Run with the game's classes and ScalableLux on the class path. */
public final class NibblePublicationTest {
    public static void main(String[] args) throws Exception {
        final SWMRNibbleArray light = new SWMRNibbleArray();
        light.setFull();
        final byte[] initial = light.storageUpdating;
        if (light.getVisible(4095) != 0) throw new AssertionError("early publication");
        light.updateVisible();
        if (initial != light.getSaveState(false).data) throw new AssertionError("first publish cloned the buffer");

        // Reuse the writer's pool and start another update while the previous result is visible.
        final SWMRNibbleArray other = new SWMRNibbleArray();
        other.setZero();
        light.set(0, 3);
        light.set(4095, 7);
        final FutureTask<SWMRNibbleArray.SaveState> read = new FutureTask<>(() -> {
            for (int i = 0; i < 4096; ++i) {
                if (light.getVisible(i) != 15) throw new AssertionError("unpublished update at " + i);
            }
            return light.getSaveState();
        });
        Thread.startVirtualThread(read);
        final SWMRNibbleArray.SaveState saved = read.get(5, TimeUnit.SECONDS);
        light.updateVisible();
        if (light.getVisible(0) != 3 || light.getVisible(4095) != 7 || light.getVisible(1) != 15) {
            throw new AssertionError("second publish");
        }
        final SWMRNibbleArray restored = new SWMRNibbleArray(saved.data, saved.state);
        if (!Arrays.equals(restored.toVanillaNibble().getData(), newFullArray())) throw new AssertionError("save changed");
        light.setUninitialised();
        light.updateVisible();
        light.set(4095, 4);
        light.updateVisible();
        if (light.getVisible(0) != 0 || light.getVisible(4095) != 4) throw new AssertionError("stale pool bytes");

        // The last nonzero nibble of an initialized section must survive saving, even
        // when the section is temporarily hidden from the client during a decrease.
        light.setHidden();
        light.updateVisible();
        final SWMRNibbleArray.SaveState hidden = light.getSaveState();
        if (light.toVanillaNibble() != null || hidden == null || hidden.state != SWMRNibbleArray.INIT_STATE_HIDDEN
                || (hidden.data[hidden.data.length - 1] & 0xff) != 0x40) throw new AssertionError("hidden light lost");
        light.set(4095, 0);
        light.updateVisible();
        if (light.getSaveState() != null) throw new AssertionError("all-zero hidden light must be omitted");
        light.setNonNull();
        light.updateVisible();
        final SWMRNibbleArray.SaveState dark = light.getSaveState();
        if (dark == null || dark.data != null || dark.state != SWMRNibbleArray.INIT_STATE_UNINIT) {
            throw new AssertionError("all-zero visible light must save as uninitialized");
        }
    }

    private static byte[] newFullArray() {
        final byte[] bytes = new byte[SWMRNibbleArray.ARRAY_SIZE];
        Arrays.fill(bytes, (byte)-1);
        return bytes;
    }
}
