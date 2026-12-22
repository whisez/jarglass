package com.jarglass.engine;

import org.objectweb.asm.tree.ClassNode;

import java.util.Map;

/**
 * The only way any part of the engine evaluates code of the inspected jar: a thin public face of {@link Emulator}.
 * Classes are read as ASM trees and interpreted; nothing is ever defined or initialised in this JVM.
 */
public final class Sandbox {
    /** The code left the sandbox, ran out of budget or threw: the caller keeps the original bytecode. */
    public static final class Failed extends Exception {
        Failed(String m) { super(m, null, false, false); }
    }

    /** Upper bound over the whole life of one sandbox, so a jar full of slow decoys cannot stall a job. */
    private static final long TOTAL_STEPS = 400_000_000L;

    private final Emulator emu;

    public Sandbox(Map<String, ClassNode> classes) {
        emu = new Emulator(classes);
    }

    private interface Body { Object run(); }

    private Object guarded(Body b) throws Failed {
        if (emu.spent() > TOTAL_STEPS) throw new Failed("total budget");
        try {
            return b.run();
        } catch (RuntimeException | StackOverflowError e) {
            throw new Failed(String.valueOf(e.getMessage()));
        }
    }

    /** Static call; caller class/method (may be null) appear in emulated stack traces. */
    public Object call(String owner, String name, String desc, Object[] args, String callerClass, String callerMethod) throws Failed {
        return guarded(() -> emu.call(owner, name, desc, args, callerClass == null ? null : new String[]{callerClass, callerMethod}));
    }

    /** Virtual call on an object that came out of this sandbox. */
    public Object callVirtual(String owner, String name, String desc, Object receiver, Object... args) throws Failed {
        return guarded(() -> emu.callInstance(owner, name, desc, receiver, args, true, null));
    }

    /** Runs the static initialiser; fails unless it completed. */
    public void initialise(String owner) throws Failed {
        guarded(() -> { emu.initialise(owner); return null; });
    }

    /** Static field value, or null when it is null, missing or could not be computed reliably. */
    public Object staticField(String owner, String name) throws Failed {
        Object v = guarded(() -> emu.staticValue(owner, name));
        return v == Emulator.UNKNOWN ? null : v;
    }

    /** Instance field of an object that came out of this sandbox, or null. */
    public static Object instanceField(Object obj, String name) {
        return obj instanceof Emulator.EmuObject o ? o.fields.get(name) : null;
    }

    /** Descriptor of a primitive class literal ({@code int.class} -> "I"), otherwise null. */
    public static String primitiveDescriptor(Object v) {
        return v instanceof Emulator.EmuClass c && c.desc.length() == 1 ? c.desc : null;
    }
}
