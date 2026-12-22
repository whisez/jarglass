package com.jarglass.cancel;

import java.util.concurrent.CancellationException;

/**
 * Called from every loop of the woven decompilers (com.jarglass.engine.Interruptible). It lives outside the engine
 * package because the protected build renames the classes there, but not the decompilers that call this one.
 */
public final class Checkpoint {
    private Checkpoint() {}

    public static void check() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("iptal edildi");
    }
}
