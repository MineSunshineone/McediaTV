package top.tobyprime.mcedia_mtv.client.worldui;

import java.util.Objects;

/** Coordinates version-specific render and input resource cleanup from shared client lifecycle code. */
public final class MtvWorldUiRenderResources {
    private static final MtvWorldUiRenderResources INSTANCE = new MtvWorldUiRenderResources();

    private Runnable textureCleanup = () -> { };
    private Runnable inputReset = () -> { };

    public static MtvWorldUiRenderResources getInstance() {
        return INSTANCE;
    }

    public synchronized void setTextureCleanup(Runnable textureCleanup) {
        this.textureCleanup = Objects.requireNonNull(textureCleanup, "textureCleanup");
    }

    public synchronized void setInputReset(Runnable inputReset) {
        this.inputReset = Objects.requireNonNull(inputReset, "inputReset");
    }

    public void clear() {
        Runnable cleanup;
        Runnable reset;
        synchronized (this) {
            cleanup = textureCleanup;
            reset = inputReset;
        }
        reset.run();
        cleanup.run();
    }
}
