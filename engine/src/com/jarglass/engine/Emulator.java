package com.jarglass.engine;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * A small, sandboxed JVM interpreter used to run string-decryption code of obfuscators WITHOUT loading or
 * executing the jar's classes. Everything runs inside this interpreter:
 * <ul>
 *   <li>only pure JDK classes are reachable (String, StringBuilder, boxing types, Math, Arrays, Character...);
 *       no files, network, threads, reflection, class loading or System calls;</li>
 *   <li>static methods/fields of the jar's own classes are interpreted, their static initialisers emulated;</li>
 *   <li>{@code new Throwable().getStackTrace()} and {@code Thread.currentThread().getStackTrace()} return the
 *       emulated call stack (protectors key their ciphers on the calling class/method);</li>
 *   <li>every run has an instruction budget and a call depth limit.</li>
 * </ul>
 * Anything outside that sandbox aborts the emulation; the caller then leaves the code untouched.
 */
final class Emulator {
    static final class Fail extends RuntimeException {
        Fail(String m) { super(m, null, false, false); }
    }

    /** An exception thrown inside the emulated program. */
    static final class EmuThrow extends RuntimeException {
        final Object value; // EmuThrowable or a real JDK exception

        EmuThrow(Object value) { super(null, null, false, false); this.value = value; }
    }

    /** {@code new Throwable()} inside the sandbox. */
    static final class EmuThrowable {
        final String type;
        final StackTraceElement[] trace;
        String message;

        EmuThrowable(String type, StackTraceElement[] trace) { this.type = type; this.trace = trace; }
    }

    private static final Set<String> ALLOWED = Set.of(
            "java/lang/String", "java/lang/StringBuilder", "java/lang/StringBuffer", "java/lang/Integer", "java/lang/Long",
            "java/lang/Short", "java/lang/Byte", "java/lang/Character", "java/lang/Boolean", "java/lang/Math",
            "java/lang/StrictMath", "java/lang/Float", "java/lang/Double", "java/util/Arrays", "java/lang/StackTraceElement",
            "java/lang/CharSequence", "java/lang/Number",
            // pure in-memory crypto/encoding used by string ciphers (no I/O)
            "java/security/MessageDigest", "javax/crypto/Cipher", "javax/crypto/spec/SecretKeySpec", "javax/crypto/spec/IvParameterSpec",
            "javax/crypto/SecretKeyFactory", "javax/crypto/spec/DESKeySpec", "javax/crypto/spec/DESedeKeySpec",
            "java/util/Base64", "java/util/Base64$Decoder", "java/util/Base64$Encoder", "java/nio/charset/Charset",
            // key tables and per-thread cipher caches (ZKM)
            "java/util/Map", "java/util/HashMap", "java/util/concurrent/ConcurrentMap", "java/util/concurrent/ConcurrentHashMap");

    /**
     * A heap instance of an in-jar class, built and used entirely inside the sandbox. Lets the emulator run
     * instance-based ciphers ({@code new Decryptor(key).decrypt(s)}, an increasingly common pattern as obfuscators
     * move away from static helpers) the same way it already runs static ones.
     */
    static final class EmuObject {
        final String type;
        final Map<String, Object> fields = new HashMap<>();
        private final Emulator emu;
        EmuObject(String type, Emulator emu) { this.type = type; this.emu = emu; }
        // used as a map key: the class' own equals/hashCode decide, and they are interpreted as well
        @Override public int hashCode() {
            return emu.overrides(type, "hashCode", "()I")
                    ? (Integer) emu.invokeInstance(type, "hashCode", "()I", this, new Object[0], emu.frames.size(), true) : super.hashCode();
        }
        @Override public boolean equals(Object o) {
            return emu.overrides(type, "equals", "(Ljava/lang/Object;)Z")
                    ? (Integer) emu.invokeInstance(type, "equals", "(Ljava/lang/Object;)Z", this, new Object[]{o}, emu.frames.size(), true) != 0 : this == o;
        }
        @Override public String toString() { return "<" + type + ">"; }
    }

    /** {@code Foo.class} inside the sandbox (descriptor form). */
    static final class EmuClass {
        final String desc;
        EmuClass(String desc) { this.desc = desc; }
        String binaryName() { return Type.getType(desc).getClassName(); }
    }

    /** A {@code java.lang.reflect.Method} obtained from an {@link EmuClass}. */
    static final class EmuMethod {
        final String owner, name;
        final String[] params;
        EmuMethod(String owner, String name, String[] params) { this.owner = owner; this.name = name; this.params = params; }
    }

    // ---- bootstrap methods of hidden calls: what would be looked up is recorded, nothing is ever looked up
    /** The member a bootstrap method asked for. Ends the emulation: what follows only wraps the handle. */
    static final class HandleFound extends RuntimeException {
        final String find, owner, name, desc;
        HandleFound(String find, String owner, String name, String desc) { super(null, null, false, false); this.find = find; this.owner = owner; this.name = name; this.desc = desc; }
    }
    static final class EmuLookup {
        final String owner;
        EmuLookup(String owner) { this.owner = owner; }
    }
    static final class EmuMethodType {
        final String desc;
        EmuMethodType(String desc) { this.desc = desc; }
    }
    private boolean bootstrap;

    /** Interprets {@code bsm} for one call site. @return the member it asked for, or null */
    HandleFound resolveBootstrap(Handle bsm, String callerClass, String name, String desc, Object[] staticArgs) {
        Type[] at = Type.getArgumentTypes(bsm.getDesc());
        Object[] args = new Object[at.length];
        args[0] = new EmuLookup(callerClass);
        args[1] = name;
        args[2] = new EmuMethodType(desc);
        boolean packed = at.length == 4 && at[3].getDescriptor().equals("[Ljava/lang/Object;");
        if (packed) args[3] = staticArgs.clone();
        else {
            if (at.length != 3 + staticArgs.length) return null;
            for (int i = 0; i < staticArgs.length; i++) args[3 + i] = staticArgs[i] instanceof Type t ? t.getSort() == Type.METHOD ? new EmuMethodType(t.getDescriptor()) : new EmuClass(t.getDescriptor()) : staticArgs[i];
        }
        bootstrap = true;
        try {
            call(bsm.getOwner(), bsm.getName(), bsm.getDesc(), args, null);
        } catch (HandleFound f) {
            return f;
        } catch (RuntimeException e) {
            if (debug) System.err.println("bootstrap " + bsm.getOwner() + "." + bsm.getName() + ": " + e.getMessage());
        } finally {
            bootstrap = false;
        }
        return null;
    }

    private Object bootstrapCall(String owner, String name, Object target, Object[] a, boolean isStatic) {
        if (owner.equals("java/lang/Class") && isStatic && name.equals("forName") && a[0] instanceof String n)
            return new EmuClass(n.startsWith("[") ? n.replace('.', '/') : "L" + n.replace('.', '/') + ";");
        if (owner.equals("java/lang/invoke/MethodType")) {
            if (isStatic && name.equals("fromMethodDescriptorString") && a[0] instanceof String d) return new EmuMethodType(d);
            if (target instanceof EmuMethodType t && (name.equals("toMethodDescriptorString") || name.equals("descriptorString"))) return t.desc;
            if (isStatic && name.equals("methodType") && a[0] instanceof EmuClass r) {
                StringBuilder d = new StringBuilder("(");
                for (int i = 1; i < a.length; i++) {
                    if (a[i] instanceof EmuClass p) d.append(p.desc);
                    else if (a[i] instanceof Object[] ps) for (Object p : ps) { if (!(p instanceof EmuClass pc)) throw new Fail("methodType"); d.append(pc.desc); }
                    else throw new Fail("methodType");
                }
                return new EmuMethodType(d + ")" + r.desc);
            }
        }
        if (target instanceof EmuLookup l) {
            if (name.equals("lookupClass")) return new EmuClass("L" + l.owner + ";");
            if (name.startsWith("find") && a.length >= 2 && a[0] instanceof EmuClass c && c.desc.startsWith("L")) {
                String on = c.desc.substring(1, c.desc.length() - 1);
                if (name.equals("findConstructor") && a[1] instanceof EmuMethodType t) throw new HandleFound(name, on, "<init>", t.desc);
                if (a.length >= 3 && a[1] instanceof String n && a[2] instanceof EmuMethodType t) throw new HandleFound(name, on, n, t.desc);
                if (a.length >= 3 && a[1] instanceof String n && a[2] instanceof EmuClass t) throw new HandleFound(name, on, n, t.desc);
            }
        }
        throw new Fail("bootstrap: " + owner + "." + name);
    }

    private static final Set<String> BANNED_METHODS = Set.of("getClass", "wait", "notify", "notifyAll", "getChars",
            // host properties, and regular expressions / padding whose cost the step budget cannot see
            "getInteger", "getLong", "getBoolean", "matches", "replaceAll", "replaceFirst", "indent");

    private final Map<String, ClassNode> classes;
    private final Map<String, Map<String, Object>> statics = new HashMap<>();
    private final Set<String> initialising = new HashSet<>();
    private final Set<String> brokenInit = new HashSet<>();
    private final Deque<String[]> frames = new ArrayDeque<>(); // {owner, method} — top first
    private long budget;
    private static final long STEPS_PER_RUN = 3_000_000;
    /** Array slots and characters one run may allocate or copy; the engine JVM exits on a real OutOfMemoryError. */
    private static final long HEAP_PER_RUN = 32_000_000;
    private long heap;
    private long spent;

    private void begin() {
        if (budget > 0) spent += STEPS_PER_RUN - budget; else spent += STEPS_PER_RUN;
        budget = STEPS_PER_RUN;
        heap = HEAP_PER_RUN;
    }

    /** Instructions interpreted so far. */
    long spent() { return spent; }

    private void charge(long n) {
        if (n < 0 || (heap -= n) < 0) throw new Fail("memory budget");
    }

    private static long sizeOf(Object v) {
        return v instanceof CharSequence s ? s.length() : v != null && v.getClass().isArray() ? Array.getLength(v) : 0;
    }

    /** Charges what a JDK call can copy or allocate, before it runs. */
    private void chargeCall(String owner, String name, Object target, Object[] args) {
        long n = sizeOf(target);
        for (Object a : args) n += sizeOf(a);
        for (Object a : args) {
            if (!(a instanceof Integer i)) continue;
            if (name.equals("repeat")) n += sizeOf(target) * Math.max(0L, i);
            else if (name.equals("setLength") || name.equals("ensureCapacity") || name.startsWith("copyOf")
                    || name.equals("<init>") && !owner.equals("java/lang/String")) n += Math.max(0, i);
        }
        charge(n);
        if (name.equals("format") || name.equals("formatted") || name.equals("split"))
            for (Object a : name.equals("split") ? args : new Object[]{target, args.length > 0 ? args[0] : null, args.length > 1 ? args[1] : null})
                if (a instanceof String s && (name.equals("split") ? s.matches(".*[*+{(].*") : s.matches("(?s).*\\d{4,}.*"))) throw new Fail("costly pattern");
        if (owner.equals("javax/crypto/SecretKeyFactory") && name.equals("getInstance") && !String.valueOf(args[0]).startsWith("DES"))
            throw new Fail("key factory " + args[0]);
    }

    private boolean overrides(String type, String name, String desc) {
        for (String t = type; t != null && classes.containsKey(t); t = classes.get(t).superName)
            if (method(classes.get(t), name, desc) != null) return true;
        return false;
    }

    /** Runs the static initialiser and fails unless it ran to its end. */
    void initialise(String owner) {
        begin();
        frames.clear();
        ensureInit(owner, 0);
        if (brokenInit.contains(owner)) throw new Fail("static initialiser of " + owner + " left the sandbox");
    }

    Emulator(Map<String, ClassNode> classes) {
        this.classes = classes;
    }

    // ------------------------------------------------------------------ entry points

    /** Runs a static method with the given arguments; {@code caller} adds the calling frame to stack traces. */
    Object call(String owner, String name, String desc, Object[] args, String[] caller) {
        begin();
        frames.clear();
        if (caller != null) frames.push(caller);
        try {
            return invokeStatic(owner, name, desc, args, 0);
        } finally {
            frames.clear();
        }
    }

    /**
     * Constructs a new instance of an in-jar class inside the sandbox and runs its {@code <init>}. The result is an
     * opaque handle usable only with {@link #callInstance}; it is never a real Java object.
     */
    Object callConstructor(String owner, String desc, Object[] args, String[] caller) {
        begin();
        frames.clear();
        if (caller != null) frames.push(caller);
        try {
            return construct(owner, desc, args, 0);
        } finally {
            frames.clear();
        }
    }

    /**
     * Runs an instance method on an object previously built by {@link #callConstructor}. {@code virtual} selects
     * dispatch on the object's actual runtime type (plain calls) rather than the statically declared owner
     * (super/private calls, as {@code invokespecial} does).
     */
    Object callInstance(String owner, String name, String desc, Object receiver, Object[] args, boolean virtual, String[] caller) {
        begin();
        frames.clear();
        if (caller != null) frames.push(caller);
        try {
            return invokeInstance(owner, name, desc, receiver, args, 0, virtual);
        } finally {
            frames.clear();
        }
    }

    /** Static field value after the owner's static initialiser ran in the sandbox ({@link #UNKNOWN} if unavailable). */
    Object staticValue(String owner, String name) {
        if (!classes.containsKey(owner)) return UNKNOWN;
        begin();
        try {
            ensureInit(owner, 0);
        } catch (RuntimeException e) {
            return UNKNOWN;
        }
        Map<String, Object> m = statics.get(owner);
        return m == null || !m.containsKey(name) || !trusted(owner, name) ? UNKNOWN : m.get(name);
    }

    /**
     * After a static initialiser aborted (it reached something outside the sandbox, e.g. an anti-debug check),
     * a field is still trusted when every assignment to it lies before the point where the emulation stopped:
     * protectors build their string pools first and run their checks afterwards.
     */
    private boolean trusted(String owner, String name) {
        if (!brokenInit.contains(owner)) return true;
        Integer failAt = failIndex.get(owner);
        MethodNode clinit = method(classes.get(owner), "<clinit>", "()V");
        if (failAt == null || clinit == null) return false;
        int last = -1;
        for (AbstractInsnNode in : clinit.instructions)
            if (in.getOpcode() == Opcodes.PUTSTATIC && ((FieldInsnNode) in).owner.equals(owner) && ((FieldInsnNode) in).name.equals(name))
                last = clinit.instructions.indexOf(in);
        return last >= 0 && last < failAt;
    }

    private final Map<String, Integer> failIndex = new HashMap<>();
    private final Map<Object, Integer> monitors = new IdentityHashMap<>();
    boolean debug;

    static final Object UNKNOWN = new Object() {
        @Override public String toString() { return "<unknown>"; }
    };

    // ------------------------------------------------------------------ class state

    private void ensureInit(String owner, int depth) {
        if (statics.containsKey(owner)) return;
        ClassNode cn = classes.get(owner);
        if (cn == null) throw new Fail("not in jar: " + owner);
        Map<String, Object> fields = new HashMap<>();
        for (FieldNode f : cn.fields)
            if ((f.access & Opcodes.ACC_STATIC) != 0) fields.put(f.name, f.value != null ? f.value : defaultValue(f.desc));
        statics.put(owner, fields);
        MethodNode clinit = method(cn, "<clinit>", "()V");
        if (clinit == null) return;
        initialising.add(owner);
        frames.push(new String[]{owner, "<clinit>"});
        try {
            run(cn, clinit, null, new Object[0], depth + 1);
        } catch (RuntimeException e) {
            if (debug) System.err.println("init " + owner + " stopped at " + failIndex.get(owner) + ": " + e.getMessage()
                    + (e instanceof EmuThrow t ? " throw " + t.value : ""));
            brokenInit.add(owner); // keep what was computed; values read later are rejected
        } finally {
            frames.pop();
            initialising.remove(owner);
        }
    }

    private static Object defaultValue(String desc) {
        return switch (desc.charAt(0)) {
            case 'Z', 'B', 'C', 'S', 'I' -> 0;
            case 'J' -> 0L;
            case 'F' -> 0f;
            case 'D' -> 0d;
            default -> null;
        };
    }

    private static MethodNode method(ClassNode cn, String name, String desc) {
        for (MethodNode m : cn.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
        return null;
    }

    private Object invokeStatic(String owner, String name, String desc, Object[] args, int depth) {
        if (depth > 40) throw new Fail("too deep");
        ClassNode cn = classes.get(owner);
        if (cn == null) return jdk(owner, name, desc, null, args, true);
        ensureInit(owner, depth);
        MethodNode m = method(cn, name, desc);
        if (m == null) {
            // inherited static: walk up the jar hierarchy
            String sup = cn.superName;
            while (sup != null && classes.containsKey(sup)) {
                MethodNode sm = method(classes.get(sup), name, desc);
                if (sm != null) return invokeStatic(sup, name, desc, args, depth);
                sup = classes.get(sup).superName;
            }
            throw new Fail("missing method " + owner + "." + name);
        }
        if ((m.access & Opcodes.ACC_NATIVE) != 0 || m.instructions.size() == 0) throw new Fail("native/abstract");
        frames.push(new String[]{owner, name});
        try {
            return run(cn, m, null, args, depth + 1);
        } finally {
            frames.pop();
        }
    }

    /**
     * Instance-method call on an {@link EmuObject}. {@code virtual} resolves the method starting at the object's
     * actual type (invokevirtual/invokeinterface); otherwise resolution starts at {@code declaredOwner} itself
     * (invokespecial: super calls, private calls, and {@code <init>}).
     */
    private Object invokeInstance(String declaredOwner, String name, String desc, Object receiver, Object[] args, int depth, boolean virtual) {
        if (depth > 40) throw new Fail("too deep");
        if (!(receiver instanceof EmuObject obj)) throw new Fail("not an emulated instance: " + declaredOwner);
        String search = virtual ? obj.type : declaredOwner;
        ClassNode cn = null;
        MethodNode m = null;
        while (search != null && classes.containsKey(search)) {
            cn = classes.get(search);
            m = method(cn, name, desc);
            if (m != null) break;
            search = cn.superName;
        }
        if (m == null) {
            cn = defaultMethodOwner(virtual ? obj.type : declaredOwner, name, desc);
            if (cn != null) m = method(cn, name, desc);
        }
        if (m == null) throw new Fail("missing instance method " + declaredOwner + "." + name);
        if ((m.access & Opcodes.ACC_STATIC) != 0) throw new Fail("static/instance mismatch " + declaredOwner + "." + name);
        if ((m.access & Opcodes.ACC_NATIVE) != 0 || m.instructions.size() == 0) throw new Fail("native/abstract instance method");
        ensureInit(cn.name, depth);
        frames.push(new String[]{cn.name, name});
        try {
            return run(cn, m, receiver, args, depth + 1);
        } finally {
            frames.pop();
        }
    }

    /** The in-jar interface that supplies a default method for {@code type}. */
    private ClassNode defaultMethodOwner(String type, String name, String desc) {
        Deque<String> queue = new ArrayDeque<>(List.of(type));
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            String t = queue.poll();
            ClassNode cn = classes.get(t);
            if (cn == null || !seen.add(t)) continue;
            MethodNode m = method(cn, name, desc);
            if (m != null && m.instructions.size() > 0) return cn;
            if (cn.superName != null) queue.add(cn.superName);
            if (cn.interfaces != null) queue.addAll(cn.interfaces);
        }
        return null;
    }

    /** Default (non-static) field values of an in-jar type and every in-jar superclass above it. */
    private void initFields(EmuObject obj, String owner) {
        String cur = owner;
        while (cur != null && classes.containsKey(cur)) {
            ClassNode cn = classes.get(cur);
            for (FieldNode f : cn.fields)
                if ((f.access & Opcodes.ACC_STATIC) == 0) obj.fields.putIfAbsent(f.name, defaultValue(f.desc));
            cur = cn.superName;
        }
    }

    // ------------------------------------------------------------------ JDK whitelist

    private Object jdk(String owner, String name, String desc, Object target, Object[] args, boolean isStatic) {
        if (bootstrap && (owner.startsWith("java/lang/invoke/") || owner.equals("java/lang/Class"))) return bootstrapCall(owner, name, target, args, isStatic);
        // emulated stack traces
        if (owner.equals("java/lang/Throwable") || owner.endsWith("Exception") || owner.endsWith("Error")) {
            if (target instanceof EmuThrowable t) {
                if (name.equals("getStackTrace")) return t.trace.clone();
                if (name.equals("getMessage") || name.equals("getLocalizedMessage")) return t.message;
            }
            throw new Fail("throwable." + name);
        }
        if (owner.equals("java/lang/Thread")) {
            if (isStatic && name.equals("currentThread")) return CURRENT_THREAD;
            if (target == CURRENT_THREAD && name.equals("getStackTrace")) {
                StackTraceElement[] t = trace();
                StackTraceElement[] r = new StackTraceElement[t.length + 1];
                r[0] = new StackTraceElement("java.lang.Thread", "getStackTrace", null, -1);
                System.arraycopy(t, 0, r, 1, t.length);
                return r;
            }
            if (target == CURRENT_THREAD && (name.equals("getId") || name.equals("threadId"))) return 1L;
            throw new Fail("thread." + name);
        }
        if (owner.startsWith("[") && name.equals("clone") && target != null && target.getClass().isArray()) {
            int n = Array.getLength(target);
            charge(n);
            Object copy = Array.newInstance(target.getClass().getComponentType(), n);
            System.arraycopy(target, 0, copy, 0, n);
            return copy;
        }
        if (owner.equals("java/lang/System") && name.equals("arraycopy")) {
            System.arraycopy(args[0], (Integer) args[1], args[2], (Integer) args[3], (Integer) args[4]);
            return null;
        }
        if (owner.equals("java/lang/Object") && !isStatic && (name.equals("hashCode") || name.equals("equals") || name.equals("toString"))
                && (target instanceof String || target instanceof Number || target instanceof Character)) {
            owner = Type.getInternalName(target.getClass());
        }
        if (!ALLOWED.contains(owner) || BANNED_METHODS.contains(name)) throw new Fail("not allowed: " + owner + "." + name);
        chargeCall(owner, name, target, args);
        try {
            Class<?> c = Class.forName(owner.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            Type[] at = Type.getArgumentTypes(desc);
            Class<?>[] pt = new Class<?>[at.length];
            for (int i = 0; i < at.length; i++) pt[i] = javaClass(at[i]);
            Object[] conv = new Object[args.length];
            for (int i = 0; i < args.length; i++) conv[i] = convert(args[i], pt[i]);
            if (name.equals("<init>")) {
                return c.getConstructor(pt).newInstance(conv);
            }
            Method m;
            try {
                m = c.getMethod(name, pt);
            } catch (NoSuchMethodException e) {
                // "invokestatic Integer.intValue(Integer)": an instance method called with its receiver as first argument
                if (!isStatic || pt.length == 0 || !pt[0].isAssignableFrom(c) && pt[0] != c) throw e;
                Method vm = c.getMethod(name, Arrays.copyOfRange(pt, 1, pt.length));
                if (Modifier.isStatic(vm.getModifiers())) throw e;
                if (conv[0] == null) throw new EmuThrow(new NullPointerException());
                return fromJava(vm.invoke(conv[0], Arrays.copyOfRange(conv, 1, conv.length)), Type.getReturnType(desc));
            }
            if (Modifier.isStatic(m.getModifiers()) != isStatic) throw new Fail("static mismatch");
            Object r = m.invoke(isStatic ? null : target, conv);
            return fromJava(r, Type.getReturnType(desc));
        } catch (java.lang.reflect.InvocationTargetException ite) {
            throw emulated(ite.getCause());
        } catch (Fail | EmuThrow e) {
            throw e;
        } catch (Exception e) {
            throw new Fail("jdk call failed: " + owner + "." + name + " " + e);
        }
    }

    /** What a JDK call threw: aborts from nested interpretation stay aborts, the rest is visible to the emulated code. */
    private static RuntimeException emulated(Throwable t) {
        if (t instanceof Fail || t instanceof EmuThrow) return (RuntimeException) t;
        return t instanceof VirtualMachineError ? new Fail("vm limit " + t) : new EmuThrow(t);
    }

    private static final Object CURRENT_THREAD = new Object();

    private StackTraceElement[] trace() {
        StackTraceElement[] t = new StackTraceElement[frames.size()];
        int i = 0;
        for (String[] f : frames) {
            ClassNode cn = classes.get(f[0]);
            t[i++] = new StackTraceElement(f[0].replace('/', '.'), f[1], cn == null ? null : cn.sourceFile, -1);
        }
        return t;
    }

    /** Static fields of JDK classes the sandbox knows: primitive class literals and standard charsets. */
    private static Object jdkStatic(String owner, String name) {
        if (name.equals("TYPE")) {
            String d = switch (owner) {
                case "java/lang/Integer" -> "I"; case "java/lang/Long" -> "J"; case "java/lang/Character" -> "C";
                case "java/lang/Byte" -> "B"; case "java/lang/Short" -> "S"; case "java/lang/Boolean" -> "Z";
                case "java/lang/Float" -> "F"; case "java/lang/Double" -> "D"; case "java/lang/Void" -> "V";
                default -> null;
            };
            if (d != null) return new EmuClass(d);
        }
        if (owner.equals("java/nio/charset/StandardCharsets")) {
            try {
                return java.nio.charset.StandardCharsets.class.getField(name).get(null);
            } catch (Exception e) {
                throw new Fail("charset " + name);
            }
        }
        throw new Fail("static of " + owner);
    }

    /** Reflection on emulated classes: {@code X.class.getMethod("m", ...).invoke(target, args)}. */
    private Object reflect(Object target, String name, Object[] a, int depth) {
        if (target instanceof EmuClass c) {
            switch (name) {
                case "getName", "getTypeName", "getCanonicalName" -> { return c.binaryName(); }
                case "getSimpleName" -> { String n = c.binaryName(); return n.substring(Math.max(n.lastIndexOf('.'), n.lastIndexOf('$')) + 1); }
                case "desiredAssertionStatus" -> { return 0; }
                case "getClassLoader" -> { if (bootstrap) return null; throw new Fail("Class." + name); }
                case "getMethod", "getDeclaredMethod" -> {
                    if (!(a[0] instanceof String mn) || c.desc.charAt(0) != 'L') throw new Fail("getMethod");
                    Object[] ps = a.length > 1 && a[1] != null ? (Object[]) a[1] : new Object[0];
                    String[] params = new String[ps.length];
                    for (int i = 0; i < ps.length; i++) {
                        if (!(ps[i] instanceof EmuClass pc)) throw new Fail("param class");
                        params[i] = pc.desc;
                    }
                    return new EmuMethod(Type.getType(c.desc).getInternalName(), mn, params);
                }
                default -> throw new Fail("Class." + name);
            }
        }
        EmuMethod m = (EmuMethod) target;
        switch (name) {
            case "setAccessible" -> { return null; }
            case "getName" -> { return m.name; }
            case "invoke" -> {
                Object recv = a[0];
                Object[] args = a.length > 1 && a[1] != null ? ((Object[]) a[1]).clone() : new Object[0];
                if (args.length != m.params.length) throw new Fail("arity");
                StringBuilder pd = new StringBuilder("(");
                for (String p : m.params) pd.append(p);
                pd.append(')');
                if (classes.containsKey(m.owner)) {
                    ClassNode cn = classes.get(m.owner);
                    for (MethodNode mn : cn.methods) {
                        if (!mn.name.equals(m.name) || !mn.desc.startsWith(pd.toString())) continue;
                        if ((mn.access & Opcodes.ACC_STATIC) == 0) throw new Fail("reflective instance call");
                        Type[] at = Type.getArgumentTypes(mn.desc);
                        for (int i = 0; i < args.length; i++) args[i] = unbox(args[i], at[i]);
                        return box(invokeStatic(m.owner, mn.name, mn.desc, args, depth), Type.getReturnType(mn.desc));
                    }
                    throw new Fail("reflective method missing");
                }
                // a whitelisted JDK method, invoked for real on in-sandbox values
                if (!ALLOWED.contains(m.owner) || BANNED_METHODS.contains(m.name)) throw new Fail("reflect " + m.owner + "." + m.name);
                chargeCall(m.owner, m.name, recv, args);
                try {
                    Class<?> oc = Class.forName(m.owner.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
                    Class<?>[] pt = new Class<?>[m.params.length];
                    for (int i = 0; i < pt.length; i++) pt[i] = javaClass(Type.getType(m.params[i]));
                    Method jm = oc.getMethod(m.name, pt);
                    for (int i = 0; i < args.length; i++) args[i] = convert(boxedToInt(args[i]), pt[i]);
                    return jm.invoke(Modifier.isStatic(jm.getModifiers()) ? null : recv, args);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw emulated(ite.getCause());
                } catch (Fail | EmuThrow e) {
                    throw e;
                } catch (Exception e) {
                    throw new Fail("reflect failed " + e);
                }
            }
            default -> throw new Fail("Method." + name);
        }
    }

    private static Object boxedToInt(Object v) {
        if (v instanceof Character c) return (int) c;
        if (v instanceof Byte b) return (int) b;
        if (v instanceof Short s) return (int) s;
        if (v instanceof Boolean b) return b ? 1 : 0;
        return v;
    }

    /** Boxed reflective argument -> interpreter representation. */
    private static Object unbox(Object v, Type t) {
        return t.getSort() >= Type.BOOLEAN && t.getSort() <= Type.INT ? boxedToInt(v) : v;
    }

    /** Interpreter value -> what Method.invoke would return. */
    private static Object box(Object v, Type t) {
        if (!(v instanceof Integer i)) return v;
        return switch (t.getSort()) {
            case Type.CHAR -> (char) (int) i;
            case Type.BOOLEAN -> i != 0;
            case Type.BYTE -> (byte) (int) i;
            case Type.SHORT -> (short) (int) i;
            default -> v;
        };
    }

    private static Class<?> javaClass(Type t) throws ClassNotFoundException {
        return switch (t.getSort()) {
            case Type.BOOLEAN -> boolean.class;
            case Type.CHAR -> char.class;
            case Type.BYTE -> byte.class;
            case Type.SHORT -> short.class;
            case Type.INT -> int.class;
            case Type.LONG -> long.class;
            case Type.FLOAT -> float.class;
            case Type.DOUBLE -> double.class;
            case Type.ARRAY -> Class.forName(t.getDescriptor().replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            default -> Class.forName(t.getClassName(), false, ClassLoader.getPlatformClassLoader());
        };
    }

    /** Interpreter stores all int-like values as Integer; the JDK wants the exact primitive. */
    private static Object convert(Object v, Class<?> to) {
        if (v instanceof Integer i) {
            if (to == char.class) return (char) (int) i;
            if (to == boolean.class) return i != 0;
            if (to == byte.class) return (byte) (int) i;
            if (to == short.class) return (short) (int) i;
        }
        return v;
    }

    private static Object fromJava(Object r, Type rt) {
        if (r instanceof Character ch) return (int) ch;
        if (r instanceof Boolean b) return b ? 1 : 0;
        if (r instanceof Byte b) return (int) b;
        if (r instanceof Short s) return (int) s;
        if (rt.getSort() == Type.VOID) return null;
        return r;
    }

    // ------------------------------------------------------------------ the interpreter

    private Object run(ClassNode cn, MethodNode m, Object thisRef, Object[] args, int depth) {
        Object[] locals = new Object[Math.max(m.maxLocals, 1) + 2];
        int li = 0;
        boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
        if (isStatic != (thisRef == null)) throw new Fail("static/instance mismatch");
        if (!isStatic) locals[li++] = thisRef;
        int argIdx = 0;
        for (Type t : Type.getArgumentTypes(m.desc)) {
            locals[li] = args[argIdx++];
            li += t.getSize();
        }
        Object[] stack = new Object[Math.max(m.maxStack, 4) + 8];
        int sp = 0;
        AbstractInsnNode in = m.instructions.getFirst();
        while (in != null) {
            if (--budget < 0) throw new Fail("budget");
            int op = in.getOpcode();
            if (op < 0) { in = in.getNext(); continue; }
            try {
                switch (op) {
                    case Opcodes.NOP -> {}
                    case Opcodes.ACONST_NULL -> stack[sp++] = null;
                    case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5 ->
                            stack[sp++] = op - Opcodes.ICONST_0;
                    case Opcodes.LCONST_0, Opcodes.LCONST_1 -> stack[sp++] = (long) (op - Opcodes.LCONST_0);
                    case Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> stack[sp++] = (float) (op - Opcodes.FCONST_0);
                    case Opcodes.DCONST_0, Opcodes.DCONST_1 -> stack[sp++] = (double) (op - Opcodes.DCONST_0);
                    case Opcodes.BIPUSH, Opcodes.SIPUSH -> stack[sp++] = ((IntInsnNode) in).operand;
                    case Opcodes.LDC -> {
                        Object c = ((LdcInsnNode) in).cst;
                        if (c instanceof Type t && (t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY)) c = new EmuClass(t.getDescriptor());
                        else if (c instanceof Type || c instanceof Handle || c instanceof org.objectweb.asm.ConstantDynamic) throw new Fail("ldc " + c);
                        stack[sp++] = c;
                    }
                    case Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD -> stack[sp++] = locals[((VarInsnNode) in).var];
                    case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE -> locals[((VarInsnNode) in).var] = stack[--sp];
                    case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD, Opcodes.AALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> {
                        int idx = (Integer) stack[--sp];
                        Object arr = stack[--sp];
                        if (arr == null) throw new EmuThrow(new NullPointerException());
                        if (idx < 0 || idx >= Array.getLength(arr)) throw new EmuThrow(new ArrayIndexOutOfBoundsException(idx));
                        Object v = Array.get(arr, idx);
                        stack[sp++] = fromJava(v, Type.INT_TYPE);
                    }
                    case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE, Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE -> {
                        Object v = stack[--sp];
                        int idx = (Integer) stack[--sp];
                        Object arr = stack[--sp];
                        if (arr == null) throw new EmuThrow(new NullPointerException());
                        if (idx < 0 || idx >= Array.getLength(arr)) throw new EmuThrow(new ArrayIndexOutOfBoundsException(idx));
                        Class<?> ct = arr.getClass().getComponentType();
                        Object store = ct == char.class ? (Object) (char) (int) (Integer) v : ct == byte.class ? (Object) (byte) (int) (Integer) v
                                : ct == short.class ? (Object) (short) (int) (Integer) v : ct == boolean.class ? (Object) ((Integer) v != 0) : v;
                        Array.set(arr, idx, store);
                    }
                    case Opcodes.POP -> sp--;
                    case Opcodes.POP2 -> { if (isWide(stack[sp - 1])) sp--; else sp -= 2; }
                    case Opcodes.DUP -> { stack[sp] = stack[sp - 1]; sp++; }
                    case Opcodes.DUP_X1 -> { Object a = stack[sp - 1], b = stack[sp - 2]; stack[sp - 2] = a; stack[sp - 1] = b; stack[sp] = a; sp++; }
                    case Opcodes.DUP_X2 -> {
                        Object a = stack[sp - 1], b = stack[sp - 2];
                        if (isWide(b)) { stack[sp - 2] = a; stack[sp - 1] = b; stack[sp] = a; sp++; }
                        else { Object c = stack[sp - 3]; stack[sp - 3] = a; stack[sp - 2] = c; stack[sp - 1] = b; stack[sp] = a; sp++; }
                    }
                    case Opcodes.DUP2 -> {
                        if (isWide(stack[sp - 1])) { stack[sp] = stack[sp - 1]; sp++; }
                        else { stack[sp] = stack[sp - 2]; stack[sp + 1] = stack[sp - 1]; sp += 2; }
                    }
                    case Opcodes.DUP2_X1 -> {
                        if (isWide(stack[sp - 1])) { Object a = stack[sp - 1], b = stack[sp - 2]; stack[sp - 2] = a; stack[sp - 1] = b; stack[sp] = a; sp++; }
                        else { Object a = stack[sp - 1], b = stack[sp - 2], c = stack[sp - 3]; stack[sp - 3] = b; stack[sp - 2] = a; stack[sp - 1] = c; stack[sp] = b; stack[sp + 1] = a; sp += 2; }
                    }
                    case Opcodes.DUP2_X2 -> {
                        // the stack here holds one slot per *value* regardless of its real JVM word count (see
                        // isWide/DUP2/DUP2_X1 above); the four spec forms collapse to two wideness checks
                        Object v1 = stack[sp - 1];
                        if (isWide(v1)) {
                            Object v2 = stack[sp - 2];
                            if (isWide(v2)) { // form 4: wide, wide
                                stack[sp - 2] = v1; stack[sp - 1] = v2; stack[sp] = v1; sp++;
                            } else { // form 2: wide, cat1, cat1
                                Object v3 = stack[sp - 3];
                                stack[sp - 3] = v1; stack[sp - 2] = v3; stack[sp - 1] = v2; stack[sp] = v1; sp++;
                            }
                        } else {
                            Object v2 = stack[sp - 2];
                            if (isWide(stack[sp - 3])) { // form 3: cat1, cat1, wide
                                Object v3 = stack[sp - 3];
                                stack[sp - 3] = v2; stack[sp - 2] = v1; stack[sp - 1] = v3; stack[sp] = v2; stack[sp + 1] = v1; sp += 2;
                            } else { // form 1: cat1, cat1, cat1, cat1
                                Object v3 = stack[sp - 3], v4 = stack[sp - 4];
                                stack[sp - 4] = v2; stack[sp - 3] = v1; stack[sp - 2] = v4; stack[sp - 1] = v3; stack[sp] = v2; stack[sp + 1] = v1; sp += 2;
                            }
                        }
                    }
                    case Opcodes.SWAP -> { Object a = stack[sp - 1]; stack[sp - 1] = stack[sp - 2]; stack[sp - 2] = a; }
                    case Opcodes.IADD -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] + b; }
                    case Opcodes.ISUB -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] - b; }
                    case Opcodes.IMUL -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] * b; }
                    case Opcodes.IDIV -> { int b = (Integer) stack[--sp]; if (b == 0) throw new EmuThrow(new ArithmeticException("/ by zero")); stack[sp - 1] = (Integer) stack[sp - 1] / b; }
                    case Opcodes.IREM -> { int b = (Integer) stack[--sp]; if (b == 0) throw new EmuThrow(new ArithmeticException("/ by zero")); stack[sp - 1] = (Integer) stack[sp - 1] % b; }
                    case Opcodes.INEG -> stack[sp - 1] = -(Integer) stack[sp - 1];
                    case Opcodes.ISHL -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] << b; }
                    case Opcodes.ISHR -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] >> b; }
                    case Opcodes.IUSHR -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] >>> b; }
                    case Opcodes.IAND -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] & b; }
                    case Opcodes.IOR -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] | b; }
                    case Opcodes.IXOR -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Integer) stack[sp - 1] ^ b; }
                    case Opcodes.LADD -> { long b = (Long) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] + b; }
                    case Opcodes.LSUB -> { long b = (Long) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] - b; }
                    case Opcodes.LMUL -> { long b = (Long) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] * b; }
                    case Opcodes.LDIV -> { long b = (Long) stack[--sp]; if (b == 0) throw new EmuThrow(new ArithmeticException("/ by zero")); stack[sp - 1] = (Long) stack[sp - 1] / b; }
                    case Opcodes.LREM -> { long b = (Long) stack[--sp]; if (b == 0) throw new EmuThrow(new ArithmeticException("/ by zero")); stack[sp - 1] = (Long) stack[sp - 1] % b; }
                    case Opcodes.LNEG -> stack[sp - 1] = -(Long) stack[sp - 1];
                    case Opcodes.LSHL -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] << b; }
                    case Opcodes.LSHR -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] >> b; }
                    case Opcodes.LUSHR -> { int b = (Integer) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] >>> b; }
                    case Opcodes.LAND -> { long b = (Long) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] & b; }
                    case Opcodes.LOR -> { long b = (Long) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] | b; }
                    case Opcodes.LXOR -> { long b = (Long) stack[--sp]; stack[sp - 1] = (Long) stack[sp - 1] ^ b; }
                    case Opcodes.FADD -> { float b = (Float) stack[--sp]; stack[sp - 1] = (Float) stack[sp - 1] + b; }
                    case Opcodes.FSUB -> { float b = (Float) stack[--sp]; stack[sp - 1] = (Float) stack[sp - 1] - b; }
                    case Opcodes.FMUL -> { float b = (Float) stack[--sp]; stack[sp - 1] = (Float) stack[sp - 1] * b; }
                    case Opcodes.FDIV -> { float b = (Float) stack[--sp]; stack[sp - 1] = (Float) stack[sp - 1] / b; }
                    case Opcodes.FREM -> { float b = (Float) stack[--sp]; stack[sp - 1] = (Float) stack[sp - 1] % b; }
                    case Opcodes.FNEG -> stack[sp - 1] = -(Float) stack[sp - 1];
                    case Opcodes.DADD -> { double b = (Double) stack[--sp]; stack[sp - 1] = (Double) stack[sp - 1] + b; }
                    case Opcodes.DSUB -> { double b = (Double) stack[--sp]; stack[sp - 1] = (Double) stack[sp - 1] - b; }
                    case Opcodes.DMUL -> { double b = (Double) stack[--sp]; stack[sp - 1] = (Double) stack[sp - 1] * b; }
                    case Opcodes.DDIV -> { double b = (Double) stack[--sp]; stack[sp - 1] = (Double) stack[sp - 1] / b; }
                    case Opcodes.DREM -> { double b = (Double) stack[--sp]; stack[sp - 1] = (Double) stack[sp - 1] % b; }
                    case Opcodes.DNEG -> stack[sp - 1] = -(Double) stack[sp - 1];
                    case Opcodes.IINC -> { IincInsnNode ii = (IincInsnNode) in; locals[ii.var] = (Integer) locals[ii.var] + ii.incr; }
                    case Opcodes.I2L -> stack[sp - 1] = (long) (Integer) stack[sp - 1];
                    case Opcodes.I2F -> stack[sp - 1] = (float) (Integer) stack[sp - 1];
                    case Opcodes.I2D -> stack[sp - 1] = (double) (Integer) stack[sp - 1];
                    case Opcodes.L2I -> stack[sp - 1] = (int) (long) (Long) stack[sp - 1];
                    case Opcodes.L2F -> stack[sp - 1] = (float) (Long) stack[sp - 1];
                    case Opcodes.L2D -> stack[sp - 1] = (double) (Long) stack[sp - 1];
                    case Opcodes.F2I -> stack[sp - 1] = (int) (float) (Float) stack[sp - 1];
                    case Opcodes.F2L -> stack[sp - 1] = (long) (float) (Float) stack[sp - 1];
                    case Opcodes.F2D -> stack[sp - 1] = (double) (Float) stack[sp - 1];
                    case Opcodes.D2I -> stack[sp - 1] = (int) (double) (Double) stack[sp - 1];
                    case Opcodes.D2L -> stack[sp - 1] = (long) (double) (Double) stack[sp - 1];
                    case Opcodes.D2F -> stack[sp - 1] = (float) (double) (Double) stack[sp - 1];
                    case Opcodes.I2B -> stack[sp - 1] = (int) (byte) (int) (Integer) stack[sp - 1];
                    case Opcodes.I2C -> stack[sp - 1] = (int) (char) (int) (Integer) stack[sp - 1];
                    case Opcodes.I2S -> stack[sp - 1] = (int) (short) (int) (Integer) stack[sp - 1];
                    case Opcodes.LCMP -> { long b = (Long) stack[--sp]; stack[sp - 1] = Long.compare((Long) stack[sp - 1], b); }
                    case Opcodes.FCMPL, Opcodes.FCMPG -> {
                        float b = (Float) stack[--sp], a = (Float) stack[sp - 1];
                        stack[sp - 1] = Float.isNaN(a) || Float.isNaN(b) ? (op == Opcodes.FCMPG ? 1 : -1) : Float.compare(a, b);
                    }
                    case Opcodes.DCMPL, Opcodes.DCMPG -> {
                        double b = (Double) stack[--sp], a = (Double) stack[sp - 1];
                        stack[sp - 1] = Double.isNaN(a) || Double.isNaN(b) ? (op == Opcodes.DCMPG ? 1 : -1) : Double.compare(a, b);
                    }
                    case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE -> {
                        int v = (Integer) stack[--sp];
                        boolean j = switch (op) {
                            case Opcodes.IFEQ -> v == 0; case Opcodes.IFNE -> v != 0; case Opcodes.IFLT -> v < 0;
                            case Opcodes.IFGE -> v >= 0; case Opcodes.IFGT -> v > 0; default -> v <= 0;
                        };
                        if (j) { in = ((JumpInsnNode) in).label; continue; }
                    }
                    case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE, Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE -> {
                        int b = (Integer) stack[--sp], a = (Integer) stack[--sp];
                        boolean j = switch (op) {
                            case Opcodes.IF_ICMPEQ -> a == b; case Opcodes.IF_ICMPNE -> a != b; case Opcodes.IF_ICMPLT -> a < b;
                            case Opcodes.IF_ICMPGE -> a >= b; case Opcodes.IF_ICMPGT -> a > b; default -> a <= b;
                        };
                        if (j) { in = ((JumpInsnNode) in).label; continue; }
                    }
                    case Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> {
                        Object b = stack[--sp], a = stack[--sp];
                        if ((a == b) == (op == Opcodes.IF_ACMPEQ)) { in = ((JumpInsnNode) in).label; continue; }
                    }
                    case Opcodes.IFNULL, Opcodes.IFNONNULL -> {
                        Object a = stack[--sp];
                        if ((a == null) == (op == Opcodes.IFNULL)) { in = ((JumpInsnNode) in).label; continue; }
                    }
                    case Opcodes.GOTO -> { in = ((JumpInsnNode) in).label; continue; }
                    case Opcodes.TABLESWITCH -> {
                        TableSwitchInsnNode t = (TableSwitchInsnNode) in;
                        int v = (Integer) stack[--sp];
                        in = v < t.min || v > t.max ? t.dflt : t.labels.get(v - t.min);
                        continue;
                    }
                    case Opcodes.LOOKUPSWITCH -> {
                        LookupSwitchInsnNode t = (LookupSwitchInsnNode) in;
                        int v = (Integer) stack[--sp];
                        int k = t.keys.indexOf(v);
                        in = k < 0 ? t.dflt : t.labels.get(k);
                        continue;
                    }
                    case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN -> { return stack[--sp]; }
                    case Opcodes.RETURN -> { return null; }
                    case Opcodes.GETSTATIC -> {
                        FieldInsnNode f = (FieldInsnNode) in;
                        if (!classes.containsKey(f.owner)) {
                            stack[sp++] = jdkStatic(f.owner, f.name);
                            break;
                        }
                        ensureInit(f.owner, depth);
                        if (!initialising.contains(f.owner) && !trusted(f.owner, f.name)) throw new Fail("broken init " + f.owner);
                        Map<String, Object> s = statics.get(f.owner);
                        if (!s.containsKey(f.name)) throw new Fail("no field");
                        stack[sp++] = s.get(f.name);
                    }
                    case Opcodes.PUTSTATIC -> {
                        FieldInsnNode f = (FieldInsnNode) in;
                        if (!classes.containsKey(f.owner)) throw new Fail("put static of " + f.owner);
                        ensureInit(f.owner, depth);
                        statics.get(f.owner).put(f.name, stack[--sp]);
                    }
                    case Opcodes.GETFIELD -> {
                        FieldInsnNode f = (FieldInsnNode) in;
                        Object ref = stack[--sp];
                        if (ref == null) throw new EmuThrow(new NullPointerException());
                        if (!(ref instanceof EmuObject obj)) throw new Fail("getfield on non-object " + f.owner + "." + f.name);
                        if (!obj.fields.containsKey(f.name)) throw new Fail("no instance field " + f.owner + "." + f.name);
                        stack[sp++] = obj.fields.get(f.name);
                    }
                    case Opcodes.PUTFIELD -> {
                        FieldInsnNode f = (FieldInsnNode) in;
                        Object v = stack[--sp];
                        Object ref = stack[--sp];
                        if (ref == null) throw new EmuThrow(new NullPointerException());
                        if (!(ref instanceof EmuObject obj)) throw new Fail("putfield on non-object " + f.owner + "." + f.name);
                        obj.fields.put(f.name, v);
                    }
                    case Opcodes.INVOKESTATIC, Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKEINTERFACE -> {
                        MethodInsnNode mi = (MethodInsnNode) in;
                        Type[] at = Type.getArgumentTypes(mi.desc);
                        Object[] a = new Object[at.length];
                        for (int i = at.length - 1; i >= 0; i--) a[i] = stack[--sp];
                        Object target = op == Opcodes.INVOKESTATIC ? null : stack[--sp];
                        Object r;
                        if (op == Opcodes.INVOKESTATIC) r = invokeStatic(mi.owner, mi.name, mi.desc, a, depth);
                        else if (op == Opcodes.INVOKESPECIAL && mi.name.equals("<init>") && target instanceof Pending) {
                            // NEW placeholder on the stack: replace it (and its DUP copies) with the real object
                            Object made = construct(mi.owner, mi.desc, a, depth);
                            for (int i = 0; i < sp; i++) if (stack[i] == target) stack[i] = made;
                            for (int i = 0; i < locals.length; i++) if (locals[i] == target) locals[i] = made;
                            r = null;
                        } else {
                            if (target == null) throw new EmuThrow(new NullPointerException());
                            if (target instanceof EmuClass || target instanceof EmuMethod) {
                                r = reflect(target, mi.name, a, depth);
                                if (Type.getReturnType(mi.desc).getSort() != Type.VOID) stack[sp++] = r;
                                break;
                            }
                            if (target instanceof EmuObject) {
                                // a super()/this() chain reaching plain Object: a true no-op, nothing to run
                                if (op == Opcodes.INVOKESPECIAL && mi.name.equals("<init>") && mi.owner.equals("java/lang/Object")) r = null;
                                // invokespecial dispatches statically from the declared owner (super/private calls
                                // and <init>); invokevirtual/invokeinterface resolve from the object's actual type
                                else r = invokeInstance(mi.owner, mi.name, mi.desc, target, a, depth, op != Opcodes.INVOKESPECIAL);
                            } else {
                                String owner = mi.owner;
                                if (target instanceof String && (owner.equals("java/lang/Object") || owner.equals("java/lang/CharSequence"))) owner = "java/lang/String";
                                r = jdk(owner, mi.name, mi.desc, target, a, false);
                            }
                        }
                        if (Type.getReturnType(mi.desc).getSort() != Type.VOID) stack[sp++] = r;
                    }
                    case Opcodes.INVOKEDYNAMIC -> {
                        InvokeDynamicInsnNode d = (InvokeDynamicInsnNode) in;
                        if (!d.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory")) throw new Fail("indy");
                        Type[] at = Type.getArgumentTypes(d.desc);
                        Object[] a = new Object[at.length];
                        for (int i = at.length - 1; i >= 0; i--) a[i] = stack[--sp];
                        for (Object v : a) charge(sizeOf(v));
                        stack[sp++] = concat(d, at, a);
                    }
                    case Opcodes.NEW -> {
                        String t = ((TypeInsnNode) in).desc;
                        stack[sp++] = new Pending(t);
                    }
                    case Opcodes.NEWARRAY -> {
                        int n = (Integer) stack[--sp];
                        if (n < 0 || n > 2_000_000) throw new Fail("array size");
                        charge(n);
                        stack[sp++] = switch (((IntInsnNode) in).operand) {
                            case Opcodes.T_BOOLEAN -> new boolean[n]; case Opcodes.T_CHAR -> new char[n]; case Opcodes.T_FLOAT -> new float[n];
                            case Opcodes.T_DOUBLE -> new double[n]; case Opcodes.T_BYTE -> new byte[n]; case Opcodes.T_SHORT -> new short[n];
                            case Opcodes.T_INT -> new int[n]; default -> new long[n];
                        };
                    }
                    case Opcodes.ANEWARRAY -> {
                        int n = (Integer) stack[--sp];
                        if (n < 0 || n > 2_000_000) throw new Fail("array size");
                        charge(n);
                        String t = ((TypeInsnNode) in).desc;
                        stack[sp++] = t.equals("java/lang/String") ? new String[n] : new Object[n];
                    }
                    case Opcodes.ARRAYLENGTH -> {
                        Object arr = stack[--sp];
                        if (arr == null) throw new EmuThrow(new NullPointerException());
                        stack[sp++] = Array.getLength(arr);
                    }
                    case Opcodes.ATHROW -> {
                        Object ex = stack[--sp];
                        throw new EmuThrow(ex);
                    }
                    case Opcodes.CHECKCAST -> {}
                    case Opcodes.INSTANCEOF -> {
                        Object v = stack[--sp];
                        String t = ((TypeInsnNode) in).desc;
                        stack[sp++] = instanceOf(v, t) ? 1 : 0;
                    }
                    case Opcodes.MONITORENTER -> {
                        Object o = stack[--sp];
                        if (o == null) throw new EmuThrow(new NullPointerException());
                        monitors.merge(o, 1, Integer::sum);
                    }
                    case Opcodes.MONITOREXIT -> {
                        // protectors exit monitors they never entered: the IllegalMonitorStateException is their loop exit
                        Object o = stack[--sp];
                        if (o == null) throw new EmuThrow(new NullPointerException());
                        Integer held = monitors.get(o);
                        if (held == null) throw new EmuThrow(new IllegalMonitorStateException());
                        if (held == 1) monitors.remove(o); else monitors.put(o, held - 1);
                    }
                    case Opcodes.MULTIANEWARRAY -> {
                        MultiANewArrayInsnNode ma = (MultiANewArrayInsnNode) in;
                        int dims = ma.dims;
                        if (dims < 1 || dims > 8) throw new Fail("multianewarray dims");
                        int[] counts = new int[dims];
                        for (int i = dims - 1; i >= 0; i--) {
                            int c = (Integer) stack[--sp];
                            if (c < 0 || c > 2_000_000) throw new Fail("array size");
                            counts[i] = c;
                        }
                        long slots = 1;
                        for (int c : counts) { slots *= Math.max(1, c); charge(slots); }
                        try {
                            Type elem = Type.getType(ma.desc.substring(dims));
                            stack[sp++] = Array.newInstance(javaClass(elem), counts);
                        } catch (Throwable t) {
                            throw new Fail("multianewarray type " + ma.desc);
                        }
                    }
                    default -> throw new Fail("opcode " + op);
                }
                in = in.getNext();
            } catch (Fail f) {
                if (m.name.equals("<clinit>")) failIndex.putIfAbsent(cn.name, m.instructions.indexOf(in));
                throw f;
            } catch (EmuThrow t) {
                AbstractInsnNode handler = handler(m, in, t.value);
                if (handler == null) {
                    if (m.name.equals("<clinit>")) failIndex.putIfAbsent(cn.name, m.instructions.indexOf(in));
                    throw t;
                }
                sp = 0;
                stack[sp++] = t.value;
                in = handler;
            } catch (ClassCastException | NullPointerException | ArrayIndexOutOfBoundsException e) {
                if (m.name.equals("<clinit>")) failIndex.putIfAbsent(cn.name, m.instructions.indexOf(in));
                throw new Fail("type confusion " + e);
            }
        }
        throw new Fail("fell off");
    }

    private static boolean isWide(Object o) {
        return o instanceof Long || o instanceof Double;
    }

    /** Placeholder between NEW and the constructor call. */
    private static final class Pending {
        final String type;
        Pending(String type) { this.type = type; }
    }

    private Object construct(String owner, String desc, Object[] args, int depth) {
        if (owner.equals("java/lang/Throwable") || owner.equals("java/lang/Exception") || owner.equals("java/lang/RuntimeException")
                || owner.equals("java/lang/Error") || owner.equals("java/lang/IllegalStateException")
                || owner.equals("java/lang/IllegalArgumentException")) {
            EmuThrowable t = new EmuThrowable(owner, trace());
            if (args.length > 0 && args[0] instanceof String s) t.message = s;
            return t;
        }
        if (classes.containsKey(owner)) {
            EmuObject obj = new EmuObject(owner, this);
            initFields(obj, owner);
            invokeInstance(owner, "<init>", desc, obj, args, depth, false);
            return obj;
        }
        if (owner.equals("java/lang/Object")) return new Object(); // lock objects
        return jdk(owner, "<init>", desc, null, args, false);
    }

    private static String concat(InvokeDynamicInsnNode d, Type[] at, Object[] a) {
        String recipe = d.bsmArgs.length > 0 && d.bsmArgs[0] instanceof String s ? s : null;
        StringBuilder sb = new StringBuilder();
        if (recipe == null) {
            for (int i = 0; i < a.length; i++) sb.append(show(a[i], at[i]));
            return sb.toString();
        }
        int ai = 0, ci = 1;
        for (char c : recipe.toCharArray()) {
            if (c == '\u0001') { sb.append(show(a[ai], at[ai])); ai++; }
            else if (c == '\u0002') sb.append(d.bsmArgs[ci++]);
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String show(Object v, Type t) {
        if (v instanceof Integer i) {
            if (t.getSort() == Type.CHAR) return String.valueOf((char) (int) i);
            if (t.getSort() == Type.BOOLEAN) return String.valueOf(i != 0);
        }
        if (v instanceof EmuThrowable || v instanceof Pending) throw new Fail("concat object");
        return String.valueOf(v);
    }

    private AbstractInsnNode handler(MethodNode m, AbstractInsnNode at, Object ex) {
        int idx = m.instructions.indexOf(at);
        String type = ex instanceof EmuThrowable t ? t.type : ex == null ? "java/lang/NullPointerException" : Type.getInternalName(ex.getClass());
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            int s = m.instructions.indexOf(t.start), e = m.instructions.indexOf(t.end);
            if (idx < s || idx >= e) continue;
            if (t.type == null || t.type.equals(type) || t.type.equals("java/lang/Throwable")
                    || t.type.equals("java/lang/Exception") && !type.endsWith("Error")
                    || t.type.equals("java/lang/RuntimeException") && !type.endsWith("Error") && !type.equals("java/lang/Exception")
                    || isSubclass(ex, t.type))
                return t.handler;
        }
        return null;
    }

    /**
     * {@code INSTANCEOF} inside the sandbox. This feeds directly into branch decisions during
     * constant folding, so a wrong-but-silent answer is worse than aborting: whenever the type
     * relationship can't be fully resolved (an in-jar type checked against another in-jar type
     * that isn't actually an ancestor, or an opaque emulator-internal value), this throws
     * {@link Fail} instead of guessing, so the caller leaves the original call alone.
     */
    private boolean instanceOf(Object v, String t) {
        if (v == null) return false; // JLS: instanceof on null is always false
        if (v instanceof EmuClass || v instanceof EmuMethod || v instanceof EmuThrowable || v instanceof Pending) {
            throw new Fail("instanceof on opaque emulator value");
        }
        if (t.startsWith("[")) {
            try {
                Class<?> c = Class.forName(t.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
                return c.isInstance(v);
            } catch (Throwable e) {
                throw new Fail("instanceof array type " + t);
            }
        }
        if (v instanceof EmuObject obj) {
            Boolean r = classHierarchyMatches(obj.type, t);
            if (r != null) return r;
            throw new Fail("instanceof unresolved emulated type " + obj.type + " vs " + t);
        }
        // a real host value (String, boxed primitive, native array, real Throwable, …)
        try {
            Class<?> c = Class.forName(t.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            return c.isInstance(v);
        } catch (Throwable e) {
            throw new Fail("instanceof type " + t);
        }
    }

    /**
     * Walks the in-jar class hierarchy (superclass + interfaces, recursively) of {@code startType}
     * looking for {@code target}. Returns {@code true}/{@code false} once fully resolved — including
     * by falling back to real reflection the moment the walk reaches an ancestor outside the jar
     * (every in-jar hierarchy eventually bottoms out at {@code java/lang/Object}) — or {@code null}
     * when neither side can be resolved (e.g. {@code target} itself is an in-jar-only interface that
     * isn't actually reachable from {@code startType}'s known ancestors).
     */
    private Boolean classHierarchyMatches(String startType, String target) {
        Deque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(startType);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (!seen.add(cur)) continue;
            if (cur.equals(target)) return true;
            ClassNode cn = classes.get(cur);
            if (cn != null) {
                if (cn.superName != null) queue.add(cn.superName);
                if (cn.interfaces != null) queue.addAll(cn.interfaces);
            } else {
                try {
                    Class<?> c = Class.forName(cur.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
                    Class<?> tc = Class.forName(target.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
                    return tc.isAssignableFrom(c);
                } catch (Throwable e) {
                    return null;
                }
            }
        }
        return false;
    }

    private static boolean isSubclass(Object ex, String type) {
        if (ex == null || ex instanceof EmuThrowable) return false;
        try {
            Class<?> c = Class.forName(type.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            return c.isInstance(ex);
        } catch (Exception e) {
            return false;
        }
    }
}
