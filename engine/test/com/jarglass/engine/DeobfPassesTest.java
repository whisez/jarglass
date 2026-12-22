package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import javax.tools.*;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The deobfuscation steps on samples made here: each sample is compiled, turned into the obfuscated shape, run, cleaned
 * and run again. Only classes this test has written itself are ever executed.
 */
class DeobfPassesTest {

    // ------------------------------------------------------------------ tools

    /** Compiles one source file without debug names (as obfuscated jars come), or with them. */
    private static Map<String, byte[]> compile(String unit, String source, boolean names) {
        try {
            Path dir = Files.createTempDirectory("jarglass-test");
            try {
                JavaCompiler c = ToolProvider.getSystemJavaCompiler();
                JavaFileObject f = new SimpleJavaFileObject(URI.create("string:///" + unit + ".java"), JavaFileObject.Kind.SOURCE) {
                    @Override public CharSequence getCharContent(boolean ignore) { return source; }
                };
                StringBuilder log = new StringBuilder();
                boolean ok = c.getTask(null, null, d -> log.append(d).append('\n'), List.of("-d", dir.toString(), names ? "-g" : "-g:none", "--release", "17", "-proc:none"), null, List.of(f)).call();
                assertTrue(ok, log.toString());
                Map<String, byte[]> out = new LinkedHashMap<>();
                try (var s = Files.walk(dir)) {
                    for (Path p : s.filter(Files::isRegularFile).sorted().toList()) out.put(dir.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
                }
                return out;
            } finally {
                try (var s = Files.walk(dir)) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); }
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static ClassNode parse(byte[] b) {
        ClassNode cn = new ClassNode();
        new ClassReader(b).accept(cn, ClassReader.SKIP_FRAMES);
        return cn;
    }

    private static byte[] write(ClassNode cn) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cn.accept(cw);
        return cw.toByteArray();
    }

    private static void edit(Map<String, byte[]> jar, String entry, Consumer<ClassNode> change) {
        ClassNode cn = parse(jar.get(entry));
        change.accept(cn);
        jar.put(entry, write(cn));
    }

    private static MethodNode method(Map<String, byte[]> jar, String entry, String name) {
        return parse(jar.get(entry)).methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    private static Map<String, byte[]> copy(Map<String, byte[]> jar) { return new LinkedHashMap<>(jar); }

    private static long count(MethodNode m, java.util.function.Predicate<AbstractInsnNode> what) {
        return Arrays.stream(m.instructions.toArray()).filter(what).count();
    }

    private static boolean calls(MethodNode m, String name) {
        return count(m, in -> in instanceof MethodInsnNode i && i.name.equals(name)) > 0;
    }

    /** Runs a static method; the engine writes no stack maps, so they are added for the JVM first. */
    private static Object run(Map<String, byte[]> jar, String cls, String method, Object... args) throws Exception {
        ClassLoader l = new ClassLoader(DeobfPassesTest.class.getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] b = jar.get(name.replace('.', '/') + ".class");
                if (b == null) throw new ClassNotFoundException(name);
                ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                    @Override protected String getCommonSuperClass(String a, String c) { return a.equals(c) ? a : "java/lang/Object"; }
                };
                new ClassReader(b).accept(cw, ClassReader.SKIP_FRAMES);
                byte[] ready = cw.toByteArray();
                return defineClass(name, ready, 0, ready.length);
            }
        };
        for (java.lang.reflect.Method m : l.loadClass(cls).getDeclaredMethods())
            if (m.getName().equals(method)) { m.setAccessible(true); return m.invoke(null, args); }
        throw new NoSuchMethodException(method);
    }

    private static DeobfPasses.Totals deobf(Map<String, byte[]> jar, String... passes) {
        DeobfPasses.Totals t = new DeobfPasses.Totals();
        DeobfPasses.run(jar, passes.length == 0 ? null : List.of(passes), t);
        return t;
    }

    private static final String PLAIN = """
            package p; import java.util.*; import java.util.function.*;
            public class A {
              enum Kind { ONE, TWO }
              interface Shape<T> { T of(T in); }
              static class Upper implements Shape<String> { public String of(String in) { return in.toUpperCase(); } }
              private static final String[] NAMES = { "alpha", "beta" };
              static int pick(String s) { switch (s) { case "a": return 1; case "b": return 2; default: return 3; } }
              static int machine(int n) { int state = 0, r = n; while (true) { switch (state) { case 0: r += 2; state = 1; break; case 1: r *= 3; state = 2; break; default: return r; } } }
              static String wrap(String s) { try { return new Upper().of(s); } catch (NullPointerException e) { return "none"; } finally { NAMES[0].length(); } }
              static String all(int n) {
                Supplier<String> late = () -> NAMES[1] + n;
                StringBuilder b = new StringBuilder();
                for (Kind k : Kind.values()) b.append(k).append(switch (k) { case ONE -> 1; case TWO -> 2; });
                return b + late.get() + pick("b") + machine(n) + wrap("q") + wrap(null);
              }
            }""";

    // ------------------------------------------------------------------ the pass system

    @Test
    void ordinaryClasses_comeOutByteForByteTheSame() {
        for (boolean names : new boolean[]{true, false}) {
            Map<String, byte[]> jar = compile("A", PLAIN, names), before = copy(jar);
            // an unnamed state machine cannot be told from a flattened method, and may be straightened
            if (!names) before.put("p/A.class", null);
            deobf(jar);
            for (String k : before.keySet()) if (before.get(k) != null) assertArrayEquals(before.get(k), jar.get(k), k);
        }
    }

    @Test
    void ordinaryClasses_behaveTheSame_withoutNames() throws Exception {
        Map<String, byte[]> jar = compile("A", PLAIN, false);
        Object want = run(jar, "p.A", "all", 7);
        DeobfPasses.Totals t = deobf(jar);
        assertEquals(want, run(jar, "p.A", "all", 7));
        assertEquals(0, t.passes.values().stream().mapToInt(o -> o.undone).sum());
    }

    @Test
    void aStepThatBreaksAClass_isUndoneForThatClassOnly() {
        Map<String, byte[]> jar = compile("A", PLAIN + " class B { static int two() { return 2; } }", true), before = copy(jar);
        DeobfPasses.Totals t = new DeobfPasses.Totals();
        DeobfPasses.run(jar, t, List.of(new DeobfPasses.Pass("broken", "Bozan", (e, x, r) -> {
            edit(e, "p/A.class", cn -> cn.methods.stream().filter(m -> m.name.equals("pick")).forEach(m -> m.instructions.insert(new InsnNode(Opcodes.IADD)))); // nothing to add
            edit(e, "p/B.class", cn -> cn.methods.stream().filter(m -> m.name.equals("two")).forEach(m -> m.instructions.set(m.instructions.getFirst(), new InsnNode(Opcodes.ICONST_3))));
        })));
        DeobfPasses.Outcome o = t.passes.get("broken");
        assertEquals(1, o.undone);
        assertEquals(1, o.changed);
        assertArrayEquals(before.get("p/A.class"), jar.get("p/A.class"), "the broken class must be the old one again");
        assertEquals(Opcodes.ICONST_3, Arrays.stream(method(jar, "p/B.class", "two").instructions.toArray()).filter(i -> i.getOpcode() >= 0).findFirst().orElseThrow().getOpcode(), "the sound change stays");
    }

    @Test
    void aStepThatRemovesAMethodStillInUse_isUndone() {
        Map<String, byte[]> jar = compile("A", PLAIN, true), before = copy(jar);
        DeobfPasses.Totals t = new DeobfPasses.Totals();
        DeobfPasses.run(jar, t, List.of(new DeobfPasses.Pass("greedy", "Silen", (e, x, r) -> edit(e, "p/A.class", cn -> cn.methods.removeIf(m -> m.name.equals("pick"))))));
        assertEquals(1, t.passes.get("greedy").undone);
        assertArrayEquals(before.get("p/A.class"), jar.get("p/A.class"));
    }

    @Test
    void aStepThatFails_leavesNothingBehind_andTheNextOneStillRuns() {
        Map<String, byte[]> jar = compile("A", PLAIN, true), before = copy(jar);
        List<String> ran = new ArrayList<>();
        DeobfPasses.Totals t = new DeobfPasses.Totals();
        DeobfPasses.run(jar, t, List.of(
                new DeobfPasses.Pass("fails", "Çöken", (e, x, r) -> { e.remove("p/A.class"); e.put("p/New.class", new byte[]{1}); throw new IllegalStateException("x"); }),
                new DeobfPasses.Pass("next", "Sonraki", (e, x, r) -> ran.add("next"))));
        assertNotNull(t.passes.get("fails").error);
        assertEquals(before.keySet(), new LinkedHashSet<>(new TreeSet<>(jar.keySet())));
        for (String k : before.keySet()) assertArrayEquals(before.get(k), jar.get(k), k);
        assertEquals(List.of("next"), ran);
    }

    /** "dup; iadd" elli kez: ifade ağacının boyutu int'e sığmaz, sınır yine de tutmalı. */
    @Test
    void anExpressionThatDoublesItself_doesNotHangTheFolding() {
        MethodNode m = new MethodNode(Opcodes.ACC_STATIC, "f", "(I)I", null, null);
        LabelNode end = new LabelNode();
        m.visitVarInsn(Opcodes.ILOAD, 0);
        for (int i = 0; i < 63; i++) { m.visitInsn(Opcodes.DUP); m.visitInsn(Opcodes.IADD); }
        m.instructions.add(new JumpInsnNode(Opcodes.IFEQ, end));
        m.visitInsn(Opcodes.ICONST_1);
        m.visitInsn(Opcodes.IRETURN);
        m.instructions.add(end);
        m.visitInsn(Opcodes.ICONST_0);
        m.visitInsn(Opcodes.IRETURN);
        m.maxStack = 2;
        m.maxLocals = 1;
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> Opaque.fold("p/A", m, Map.of(), new Opaque.Stats()));
    }

    @Test
    void order_isTheOneAsked_andStepsLeftOutDoNotRun() {
        DeobfPasses.Totals t = deobf(compile("A", PLAIN, true), "fold", "nosuchstep", "calls", "fold");
        assertEquals(List.of("fold", "calls"), new ArrayList<>(t.passes.keySet()));
        assertEquals(DeobfPasses.ids(), new ArrayList<>(deobf(compile("A", PLAIN, true)).passes.keySet()));
        DeobfPasses.Totals none = new DeobfPasses.Totals();
        DeobfPasses.run(compile("A", PLAIN, true), List.of(), none);
        assertTrue(none.passes.isEmpty(), "an empty list means every step is switched off");
    }

    @Test
    void aStepSwitchedOff_leavesItsPatternAlone() throws Exception {
        Map<String, byte[]> off = compile("F", FLAT, false), on = copy(off);
        deobf(off, "fold", "leftovers");
        assertEquals(1, count(method(off, "p/F.class", "calc"), in -> in instanceof TableSwitchInsnNode || in instanceof LookupSwitchInsnNode));
        deobf(on, "flatten");
        assertEquals(0, count(method(on, "p/F.class", "calc"), in -> in instanceof TableSwitchInsnNode || in instanceof LookupSwitchInsnNode));
    }

    // ------------------------------------------------------------------ flattened control flow

    private static final String FLAT = """
            package p; public class F {
              static int calc(int n) {
                int r = 0, i = 0; int s = 71;
                while (true) switch (s) {
                  case 71: r = 5; s = 12; break;
                  case 12: s = i < n ? 33 : 90; break;
                  case 33: if ((i & 1) == 0) { r += i * 3; s = 48; } else { r ^= i; s = 48; } break;
                  case 48: i++; s = 12; break;
                  case 90: return r;
                  default: throw new IllegalStateException();
                }
              }
              static int unsure(int n) {
                int s = n;
                while (true) switch (s) { case 0: s = 1; break; case 1: s = 2; break; case 2: return 9; default: return -1; }
              }
            }""";

    @Test
    void flattenedMethod_losesItsDispatcher_andStillComputesTheSame() throws Exception {
        Map<String, byte[]> jar = compile("F", FLAT, false), before = copy(jar);
        DeobfPasses.Totals t = deobf(jar, "flatten");
        assertEquals(1, t.flat.methods);
        MethodNode m = method(jar, "p/F.class", "calc");
        assertEquals(0, count(m, in -> in instanceof TableSwitchInsnNode || in instanceof LookupSwitchInsnNode));
        assertEquals(0, count(m, in -> in instanceof IntInsnNode i && (i.operand == 71 || i.operand == 33)), "the state values are gone too");
        for (int n = -1; n < 12; n++) assertEquals(run(before, "p.F", "calc", n), run(jar, "p.F", "calc", n), "n=" + n);
    }

    @Test
    void aStateThatComesFromOutside_isLeftAlone() throws Exception {
        Map<String, byte[]> jar = compile("F", FLAT, false);
        deobf(jar, "flatten");
        assertEquals(1, count(method(jar, "p/F.class", "unsure"), in -> in instanceof TableSwitchInsnNode || in instanceof LookupSwitchInsnNode));
        assertEquals(9, run(jar, "p.F", "unsure", 0));
        assertEquals(-1, run(jar, "p.F", "unsure", 5));
    }

    @Test
    void aNamedStateVariable_andAStringSwitch_areSomebodysSource() {
        Map<String, byte[]> named = compile("F", FLAT, true), before = copy(named);
        deobf(named, "flatten");
        assertArrayEquals(before.get("p/F.class"), named.get("p/F.class"));
        Map<String, byte[]> jar = compile("A", PLAIN, false);
        deobf(jar, "flatten");
        assertEquals(2, count(method(jar, "p/A.class", "pick"), in -> in instanceof TableSwitchInsnNode || in instanceof LookupSwitchInsnNode), "javac's two switches of a string switch");
    }

    // ------------------------------------------------------------------ opaque conditions, constants

    @Test
    void conditionsThatHoldForEveryNumber_disappear_andRealOnesStay() throws Exception {
        Map<String, byte[]> jar = compile("O", """
                package p; public class O {
                  static int fake(int x) { if ((x * x + x) % 2 != 0) return -1; if ((x * (x + 1) & 1) == 1) return -2; return x + (3 * 4 ^ 5); }
                  static int real(int x) { if ((x * x + 3 * x) % 4 == 0) return 1; if ((x & 1) == 1) return 2; return 3; }
                  static int edge(int x) { if (x * 7 % 3 == 0) return 1; return x / 0 == 1 ? 4 : 5; }
                }""", false), before = copy(jar);
        DeobfPasses.Totals t = deobf(jar, "fold");
        assertEquals(0, count(method(jar, "p/O.class", "fake"), in -> in instanceof JumpInsnNode));
        assertTrue(t.opaque.branches >= 2);
        assertEquals(2, count(method(jar, "p/O.class", "real"), in -> in instanceof JumpInsnNode && in.getOpcode() != Opcodes.GOTO));
        for (int x : new int[]{0, 1, 2, 3, 5, 8, -1, -7, 46341, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            assertEquals(run(before, "p.O", "fake", x), run(jar, "p.O", "fake", x));
            assertEquals(run(before, "p.O", "real", x), run(jar, "p.O", "real", x));
        }
        assertThrows(java.lang.reflect.InvocationTargetException.class, () -> run(jar, "p.O", "edge", 1), "a division by zero is not folded away");
    }

    @Test
    void sumsOfLiterals_overflowLikeTheJvm() throws Exception {
        Map<String, byte[]> jar = compile("C", "package p; public class C { static long v() { int a = 0; a += 0; return 0; } }", false);
        edit(jar, "p/C.class", cn -> {
            MethodNode m = cn.methods.stream().filter(x -> x.name.equals("v")).findFirst().orElseThrow();
            m.instructions.clear();
            for (Object o : new Object[]{Integer.MAX_VALUE, 3}) m.instructions.add(new LdcInsnNode(o));
            m.instructions.add(new InsnNode(Opcodes.IADD));
            m.instructions.add(new LdcInsnNode(35));
            m.instructions.add(new InsnNode(Opcodes.ISHL));
            m.instructions.add(new InsnNode(Opcodes.I2L));
            m.instructions.add(new LdcInsnNode(0x1234567890L));
            m.instructions.add(new InsnNode(Opcodes.LXOR));
            m.instructions.add(new InsnNode(Opcodes.LRETURN));
        });
        long want = (long) ((Integer.MAX_VALUE + 3) << 35) ^ 0x1234567890L;
        assertEquals(want, run(jar, "p.C", "v"));
        deobf(jar, "fold");
        MethodNode m = method(jar, "p/C.class", "v");
        assertEquals(2, count(m, in -> in.getOpcode() >= 0), "one literal and the return");
        assertEquals(want, run(jar, "p.C", "v"));
    }

    // ------------------------------------------------------------------ hidden calls

    private static final String HIDDEN = """
            package p; import java.lang.invoke.*;
            public class H {
              static int twice(int x) { return x * 2; }
              private static int hid(int x) { return 0; }
              private static int len(String s) { return 0; }
              private static String open(String s) { char[] c = s.toCharArray(); for (int i = 0; i < c.length; i++) c[i] ^= 9; return new String(c); }
              private static CallSite boot(MethodHandles.Lookup l, String n, MethodType t, String o, String m, String d, int k) throws Exception {
                Class<?> c = Class.forName(open(o).replace('/', '.'), false, l.lookupClass().getClassLoader());
                MethodType real = MethodType.fromMethodDescriptorString(open(d), l.lookupClass().getClassLoader());
                MethodHandle h = k == 0 ? l.findStatic(c, open(m), real) : l.findVirtual(c, open(m), real);
                return new ConstantCallSite(h.asType(t));
              }
              static int go(int x) { return hid(x) + len("four"); }
            }""";

    private static String shut(String s) {
        char[] c = s.toCharArray();
        for (int i = 0; i < c.length; i++) c[i] ^= 9;
        return new String(c);
    }

    @Test
    void callsBehindABootstrap_becomePlainCallsAgain() throws Exception {
        Map<String, byte[]> jar = compile("H", HIDDEN, false);
        edit(jar, "p/H.class", cn -> {
            String desc = cn.methods.stream().filter(m -> m.name.equals("boot")).findFirst().orElseThrow().desc;
            Handle boot = new Handle(Opcodes.H_INVOKESTATIC, "p/H", "boot", desc, false);
            for (MethodNode m : cn.methods)
                if (m.name.equals("go"))
                    for (AbstractInsnNode in : m.instructions.toArray())
                        if (in instanceof MethodInsnNode mi)
                            m.instructions.set(in, mi.name.equals("hid")
                                    ? new InvokeDynamicInsnNode("a", "(I)I", boot, shut("p/H"), shut("twice"), shut("(I)I"), 0)
                                    : new InvokeDynamicInsnNode("b", "(Ljava/lang/String;)I", boot, shut("java/lang/String"), shut("length"), shut("()I"), 1));
            cn.methods.removeIf(m -> m.name.equals("hid") || m.name.equals("len"));
        });
        assertEquals(46, run(jar, "p.H", "go", 21));
        DeobfPasses.Totals t = deobf(jar, "calls");
        assertEquals(2, t.calls.resolved);
        assertEquals(0, t.calls.left);
        MethodNode go = method(jar, "p/H.class", "go");
        assertEquals(0, count(go, in -> in instanceof InvokeDynamicInsnNode));
        assertTrue(calls(go, "twice") && calls(go, "length"));
        assertTrue(parse(jar.get("p/H.class")).methods.stream().noneMatch(m -> m.name.equals("boot")), "the bootstrap has no use left");
        assertEquals(46, run(jar, "p.H", "go", 21));
    }

    @Test
    void aBootstrapThatNeedsTheRunningProgram_isCountedAsLeft() {
        Map<String, byte[]> jar = compile("H", HIDDEN.replace("open(m), real) : l.findVirtual", "System.getenv(\"X\"), real) : l.findVirtual"), false);
        edit(jar, "p/H.class", cn -> {
            String desc = cn.methods.stream().filter(m -> m.name.equals("boot")).findFirst().orElseThrow().desc;
            for (MethodNode m : cn.methods)
                for (AbstractInsnNode in : m.instructions.toArray())
                    if (in instanceof MethodInsnNode mi && mi.name.equals("hid"))
                        m.instructions.set(in, new InvokeDynamicInsnNode("a", "(I)I", new Handle(Opcodes.H_INVOKESTATIC, "p/H", "boot", desc, false), shut("p/H"), shut("twice"), shut("(I)I"), 0));
        });
        DeobfPasses.Totals t = deobf(jar, "calls");
        assertEquals(0, t.calls.resolved);
        assertEquals(1, t.calls.left);
        assertEquals(1, count(method(jar, "p/H.class", "go"), in -> in instanceof InvokeDynamicInsnNode));
    }

    // ------------------------------------------------------------------ hidden numbers and texts

    @Test
    void numbersFromAPool_comeBack_evenWhenTheIndexIsHiddenInAnotherPool() throws Exception {
        Map<String, byte[]> jar = compile("N", """
                package p; public class N {
                  private static final int[] a; private static final int[] b;
                  static { int[] x = new int[4]; for (int i = 0; i < 4; i++) x[i] = i * 7919 ^ 0x5bd1e995; a = x; int[] y = new int[3]; y[0] = 1 ^ x[2]; y[1] = 3 ^ x[1]; y[2] = 77; b = y; }
                  static int go(int n) { return n + (123456 ^ a[2]) - a[b[0] ^ a[2]]; }
                }""", false);
        Object want = run(jar, "p.N", "go", 5);
        DeobfPasses.Totals t = deobf(jar);
        assertTrue(t.strings.numbersFolded >= 2, "folded " + t.strings.numbersFolded);
        MethodNode go = method(jar, "p/N.class", "go");
        assertEquals(0, count(go, in -> in.getOpcode() == Opcodes.IALOAD || in.getOpcode() == Opcodes.GETSTATIC));
        assertEquals(want, run(jar, "p.N", "go", 5));
    }

    @Test
    void aTableTheProgramChanges_isNotAPool() throws Exception {
        Map<String, byte[]> jar = compile("N", """
                package p; public class N {
                  private static final int[] a = { 5, 6, 7 };
                  static void bump() { a[1] = 40; }
                  static int go() { bump(); return 9 ^ a[1]; }
                }""", false);
        deobf(jar);
        assertEquals(9 ^ 40, run(jar, "p.N", "go"));
    }

    @Test
    void readableText_isNotTakenForCiphertext() throws Exception {
        String src = """
                package p; public class T {
                  static String caesar(String s, int k) { char[] c = s.toCharArray(); for (int i = 0; i < c.length; i++) { if (Character.isLetter(c[i])) c[i] ^= k; } return new String(c); }
                  static String go() { return caesar("Hello, world", 32); }
                }""";
        Map<String, byte[]> jar = compile("T", src, false);
        deobf(jar);
        assertTrue(calls(method(jar, "p/T.class", "go"), "caesar"), "an ordinary helper keeps its call");
        assertEquals("hELLO, WORLD", run(jar, "p.T", "go"));
        Map<String, byte[]> hidden = compile("T", src.replace("\"Hello, world\", 32", "\"\\u4a10\\u4a3d\\u4a34\", 19033"), false);
        Object want = run(hidden, "p.T", "go");
        deobf(hidden);
        assertFalse(calls(method(hidden, "p/T.class", "go"), "caesar"));
        assertEquals(want, run(hidden, "p.T", "go"));
    }

    // ------------------------------------------------------------------ reflection

    private static final String REFLECT = """
            package p; public class R {
              static int add(int a, long b) { return (int) (a + b); }
              static String name(Object o) { return "n" + o; }
              static void boom() { throw new IllegalStateException("x"); }
              static int one() throws Exception { return (Integer) Class.forName("p.R").getDeclaredMethod("add", int.class, long.class).invoke(null, 5, 6L); }
              static Object two() throws Exception { return R.class.getDeclaredMethod("name", Object.class).invoke(null, "q"); }
              static Object three(String s) throws Exception { return String.class.getMethod("substring", int.class).invoke(s, 2); }
              static String caught() { try { Class.forName("p.R").getDeclaredMethod("boom").invoke(null); return "no"; } catch (Exception e) { return e.getClass().getSimpleName(); } }
              static Object unknown(String n) throws Exception { return Class.forName("p.R").getDeclaredMethod(n).invoke(null); }
              static Object missing() throws Exception { return Class.forName("p.R").getDeclaredMethod("gone").invoke(null); }
              static String all() throws Exception { return one() + "|" + two() + "|" + three("abcd") + "|" + caught(); }
            }""";

    @Test
    void reflectionWithFixedNames_becomesADirectCall() throws Exception {
        Map<String, byte[]> jar = compile("R", REFLECT, false);
        Object want = run(jar, "p.R", "all");
        assertEquals("11|nq|cd|InvocationTargetException", want);
        DeobfPasses.Totals t = deobf(jar, "reflect");
        assertEquals(3, t.reflect.direct);
        assertEquals(3, t.reflect.left);
        assertTrue(calls(method(jar, "p/R.class", "one"), "add"));
        assertTrue(calls(method(jar, "p/R.class", "two"), "name"));
        assertTrue(calls(method(jar, "p/R.class", "three"), "substring"));
        for (String m : List.of("one", "two", "three")) assertFalse(calls(method(jar, "p/R.class", m), "invoke"), m);
        // the catch block would see another exception, the name is not known, the method does not exist
        for (String m : List.of("caught", "unknown", "missing")) assertTrue(calls(method(jar, "p/R.class", m), "invoke"), m);
        assertEquals(want, run(jar, "p.R", "all"));
        assertEquals(0, t.passes.get("reflect").undone);
    }

    // ------------------------------------------------------------------ bridge names

    private static final String BRIDGE = """
            package p; public class G {
              interface Visit<T> { T see(Integer v); }
              static class Base implements Visit<String> { public String see(Integer v) { return "b" + v; } }
              static class Sub extends Base { public String see(Integer v) { return super.see(v) + "s"; } }
              static String go() { Visit<String> a = new Base(), b = new Sub(); return a.see(1) + b.see(2) + new Sub().see(3); }
            }""";

    /** Gives the methods behind the bridges another name, as an obfuscator does that keeps overloads apart. */
    private static void split(Map<String, byte[]> jar, String entry) {
        edit(jar, entry, cn -> {
            for (MethodNode m : cn.methods) {
                if (m.desc.equals("(Ljava/lang/Integer;)Ljava/lang/String;") && m.name.equals("see")) m.name = "zz";
                for (AbstractInsnNode in : m.instructions) if (in instanceof MethodInsnNode mi && mi.name.equals("see") && mi.desc.endsWith("String;")) mi.name = "zz";
            }
        });
    }

    @Test
    void aMethodTornFromItsBridge_getsTheNameBack_inTheWholeFamily() throws Exception {
        Map<String, byte[]> jar = compile("G", BRIDGE, false);
        for (String c : List.of("p/G.class", "p/G$Base.class", "p/G$Sub.class")) split(jar, c);
        assertEquals("b1b2sb3s", run(jar, "p.G", "go"));
        DeobfPasses.Totals t = deobf(jar, "bridges");
        assertEquals(2, t.bridges.renamed);
        for (String c : List.of("p/G$Base.class", "p/G$Sub.class")) assertTrue(parse(jar.get(c)).methods.stream().noneMatch(m -> m.name.equals("zz")), c);
        assertEquals("b1b2sb3s", run(jar, "p.G", "go"));
    }

    @Test
    void aFamilyThatCannotBeRenamedWhole_isLeftAlone() throws Exception {
        Map<String, byte[]> jar = compile("G", BRIDGE, false);
        for (String c : List.of("p/G.class", "p/G$Base.class", "p/G$Sub.class")) split(jar, c);
        edit(jar, "p/G$Sub.class", cn -> cn.methods.removeIf(m -> (m.access & Opcodes.ACC_BRIDGE) != 0)); // overrides zz, says nothing about its name
        Map<String, byte[]> before = copy(jar);
        deobf(jar, "bridges");
        for (String k : before.keySet()) assertArrayEquals(before.get(k), jar.get(k), k);
    }

    // ------------------------------------------------------------------ encrypted archives

    private static byte[] noise(int n) {
        byte[] b = new byte[n];
        new Random(7).nextBytes(b);
        b[0] = 'x';
        return b;
    }

    private static final String LOADER = """
            package p; public class L extends ClassLoader {
              Class<?> open(byte[] b) throws Exception { return defineClass(null, b, 0, b.length); }
              static byte[] key(byte[] b) throws Exception { return javax.crypto.Cipher.getInstance("AES").doFinal(b); }
            }""";

    @Test
    void closedVault_isReported_onlyForALoaderWithEncryptedData() {
        Map<String, byte[]> vault = compile("L", LOADER, false);
        assertNull(DeobfPasses.closedVault(vault), "a class loader alone is not a vault");
        vault.put("META-INF/x.bin", noise(60_000));
        assertEquals("META-INF/x.bin", DeobfPasses.closedVault(vault));

        Map<String, byte[]> plain = compile("A", PLAIN, false);
        plain.put("data/x.bin", noise(60_000));
        assertNull(DeobfPasses.closedVault(plain), "random looking data without a loader");

        for (byte[] magic : new byte[][]{{'P', 'K', 3, 4}, {0x1f, (byte) 0x8b, 8, 0}, {(byte) 0x89, 'P', 'N', 'G'}, {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0}, {'O', 'g', 'g', 'S'}, {'I', 'D', '3', 3}}) {
            Map<String, byte[]> media = compile("L", LOADER, false);
            byte[] b = noise(60_000);
            System.arraycopy(magic, 0, b, 0, 4);
            media.put("assets/a.dat", b);
            assertNull(DeobfPasses.closedVault(media), "packed file " + Arrays.toString(magic));
        }
        Map<String, byte[]> text = compile("L", LOADER, false);
        text.put("a.txt", "Bu bir metin dosyasıdır. ".repeat(500).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertNull(DeobfPasses.closedVault(text));
    }

    @Test
    void closedVault_scoresZero() {
        SourceValidationEngine.UnitReport r = SourceValidationEngine.validateUnit("Ana JAR", Map.of(), 2, 0, 0);
        assertTrue(r.score() > 90);
        r.closedVault = true;
        assertEquals(0, r.score());
    }

    // ------------------------------------------------------------------ what the decompiler must not see as ordinary code

    @Test
    void renamedLambdaBodies_capturedVariables_andAccessConstructors_stayHidden() {
        Map<String, byte[]> jar = compile("Y", """
                package p; public class Y {
                  static Runnable late(int n) { return () -> System.out.println(n); }
                  static Object local(String s) { return new Object() { @Override public String toString() { return s; } }; }
                }""", false);
        edit(jar, "p/Y.class", cn -> {
            for (MethodNode m : cn.methods) {
                if (m.name.startsWith("lambda$")) m.name = "qq";
                for (AbstractInsnNode in : m.instructions)
                    if (in instanceof InvokeDynamicInsnNode d) { Handle h = (Handle) d.bsmArgs[1]; d.bsmArgs[1] = new Handle(h.getTag(), h.getOwner(), "qq", h.getDesc(), false); }
            }
        });
        edit(jar, "p/Y$1.class", cn -> {
            for (FieldNode f : cn.fields) f.name = "ww";
            for (MethodNode m : cn.methods) for (AbstractInsnNode in : m.instructions) if (in instanceof FieldInsnNode f && f.owner.equals("p/Y$1")) f.name = "ww";
        });
        ClassNode y = parse(Hygiene.fix(jar.get("p/Y.class"))), inner = parse(Hygiene.fix(jar.get("p/Y$1.class")));
        assertNotEquals(0, y.methods.stream().filter(m -> m.name.equals("qq")).findFirst().orElseThrow().access & Opcodes.ACC_SYNTHETIC);
        assertNotEquals(0, inner.fields.get(0).access & Opcodes.ACC_SYNTHETIC);
        // a method only flagged synthetic to hide it from readers is shown
        edit(jar, "p/Y.class", cn -> cn.methods.stream().filter(m -> m.name.equals("late")).forEach(m -> m.access |= Opcodes.ACC_SYNTHETIC));
        assertEquals(0, parse(Hygiene.fix(jar.get("p/Y.class"))).methods.stream().filter(m -> m.name.equals("late")).findFirst().orElseThrow().access & Opcodes.ACC_SYNTHETIC);
    }
}
