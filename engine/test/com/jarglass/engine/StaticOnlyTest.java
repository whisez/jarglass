package com.jarglass.engine;

import com.jarglass.engine.deobf.AllatoriAndCleanupPass;
import com.jarglass.engine.deobf.ZkmKeySolver;
import com.jarglass.engine.deobf.ZkmTransformer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * İncelenen jar'ın kodu hiçbir koşulda gerçek JVM'de çalışmaz; ZKM/Allatori çözümü yine de sonuç verir.
 * Örnekler kaynak olarak derlenir, yalnız ClassNode olarak motora verilir.
 */
class StaticOnlyTest {
    @TempDir Path dir;

    private Map<String, ClassNode> compile(Map<String, String> sources) throws Exception {
        List<String> args = new ArrayList<>(List.of("-proc:none", "-nowarn", "--release", "8", "-XDstringConcat=inline", "-d", dir.resolve("out").toString()));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = dir.resolve("src").resolve(e.getKey() + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        int rc = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, new java.io.ByteArrayOutputStream(), args.toArray(new String[0]));
        assertEquals(0, rc, "fixture must compile");
        Map<String, ClassNode> out = new LinkedHashMap<>();
        try (Stream<Path> s = Files.walk(dir.resolve("out"))) {
            for (Path p : s.filter(x -> x.toString().endsWith(".class")).sorted().toList()) {
                ClassNode cn = new ClassNode();
                new ClassReader(Files.readAllBytes(p)).accept(cn, ClassReader.SKIP_FRAMES);
                out.put(cn.name, cn);
            }
        }
        return out;
    }

    private static List<Object> constants(ClassNode cn, String method) {
        List<Object> l = new ArrayList<>();
        for (MethodNode m : cn.methods) if (m.name.equals(method))
            for (AbstractInsnNode i : m.instructions) if (i instanceof LdcInsnNode c) l.add(c.cst);
        return l;
    }

    private static String xor(String s, int k) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) b.append((char) (c ^ k));
        return b.toString();
    }

    private static String lit(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) b.append(String.format("\\u%04x", (int) c));
        return b.append('"').toString();
    }

    // ------------------------------------------------------------------ çözüm sürüyor

    @Test
    void allatoriXor_isStillDecrypted() throws Exception {
        Map<String, ClassNode> c = compile(Map.of("p/A", "package p; public class A {"
                + " static String d(String s){ char[] r=new char[s.length()]; for(int i=0;i<r.length;i++) r[i]=(char)(s.charAt(i)^23); return new String(r); }"
                + " static String use(){ return d(" + lit(xor("merhaba dünya", 23)) + "); } }"));
        AllatoriAndCleanupPass.Stats s = AllatoriAndCleanupPass.run(c, null);
        assertEquals(1, s.allatoriDecrypted);
        assertTrue(constants(c.get("p/A"), "use").contains("merhaba dünya"));
    }

    @Test
    void allatoriKeyedOnTheCallingMethod_isStillDecrypted() throws Exception {
        int k = ("p.A" + "use").length() + 60;
        Map<String, ClassNode> c = compile(Map.of("p/A", "package p; public class A {"
                + " static String d(String s){ StackTraceElement e=new RuntimeException().getStackTrace()[1]; int k=(e.getClassName()+e.getMethodName()).length()+60;"
                + " char[] r=new char[s.length()]; for(int i=0;i<r.length;i++) r[i]=(char)(s.charAt(i)^k); return new String(r); }"
                + " static String use(){ return d(" + lit(xor("gizli", k)) + "); } }"));
        AllatoriAndCleanupPass.Stats s = AllatoriAndCleanupPass.run(c, null);
        assertEquals(1, s.allatoriDecrypted);
        assertTrue(constants(c.get("p/A"), "use").contains("gizli"));
    }

    @Test
    void onlyForwardingAccessConstructors_stayHidden() throws Exception {
        ClassNode cn = compile(Map.of("p/N", "package p; public class N { static class I { final long v; private I(long v,String s){this.v=v;} } static Object f(){ return new I(3L,null){}; } static Object g(){ return new I(1L,\"a\"); } }")).get("p/N$I");
        MethodNode access = cn.methods.stream().filter(m -> m.name.equals("<init>") && (m.access & Opcodes.ACC_SYNTHETIC) != 0).findFirst().orElseThrow();
        assertTrue(Hygiene.isAccessConstructor(cn, access));
        access.instructions.insertBefore(access.instructions.getLast(), new InsnNode(Opcodes.NOP));
        assertFalse(Hygiene.isAccessConstructor(cn, access), "extra code must stay visible");
    }

    private static final String KEY_IFACE = "package p; public interface G { long a(long x); }";
    private static final String KEY_IMPL = "package p; public class K implements G { final long s; K(long s){this.s=s;} public long a(long x){return s^x;}"
            + " public int hashCode(){return (int)(s^(s>>>32));} public boolean equals(Object o){return o instanceof K && ((K)o).s==s;} }";
    private static final String KEY_HOLDER = "package p; import java.util.concurrent.ConcurrentHashMap; public class O { static O i=new O(); ConcurrentHashMap m=new ConcurrentHashMap();"
            + " O(){ m.put(new K(1111L),new K(77L)); } static G b(G a,G n){ G r=(G)i.m.get(a); i.m.put(n,new K(88L)); return r; } }";
    private static final String KEY_PROVIDER = "package p; public class Z { static G d(long x){return new K(x);} public static G a(long x,long y,Object o){ return O.b(d(x),d(y)); } }";

    @Test
    void zkmKeyTable_isSolvedInDependencyOrder() throws Exception {
        // Second, First'ün açtığı anahtara bağlı; haritada bulunması K.equals/hashCode'un da yorumlanmasını gerektirir
        Map<String, ClassNode> c = compile(Map.of("p/G", KEY_IFACE, "p/K", KEY_IMPL, "p/O", KEY_HOLDER, "p/Z", KEY_PROVIDER,
                "p/A1", "package p; public class A1 { static final long k; static { k=Z.a(2222L,3333L,null).a(5L); } }",
                "p/A2", "package p; public class A2 { static final long k; static { k=Z.a(1111L,2222L,null).a(5L); } }"));
        ZkmKeySolver.Result r = ZkmKeySolver.solve(c);
        assertEquals(2, r.solved);
        assertEquals(77L ^ 5L, r.classKeys.get("p/A2"));
        assertEquals(88L ^ 5L, r.classKeys.get("p/A1"));
    }

    @Test
    void zkmDesStrings_areStillDecrypted() throws Exception {
        long key = 0x1234567890ABCDEFL;
        Cipher ci = Cipher.getInstance("DES/CBC/PKCS5Padding");
        ci.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(ByteBuffer.allocate(8).putLong(key).array(), "DES"), new IvParameterSpec(new byte[8]));
        String enc = new String(ci.doFinal("ZKM metni".getBytes(StandardCharsets.UTF_8)), StandardCharsets.ISO_8859_1);
        Map<String, ClassNode> c = compile(Map.of("p/D", "package p; import java.util.*; import javax.crypto.*; import javax.crypto.spec.*; public class D {"
                + " private static String[] e; private static String[] f; private static Map h=new HashMap(13); static { String[] x=new String[1]; x[0]=" + lit(enc) + "; e=x; f=new String[1]; }"
                + " private static String dec(int i,long k){ if(f[i]==null){ try { Long t=Long.valueOf(Thread.currentThread().getId()); Object[] o=(Object[])h.get(t);"
                + " if(o==null){ o=new Object[]{Cipher.getInstance(\"DES/CBC/PKCS5Padding\"),SecretKeyFactory.getInstance(\"DES\"),new IvParameterSpec(new byte[8])}; h.put(t,o);}"
                + " byte[] b=new byte[8]; for(int n=0;n<8;n++) b[n]=(byte)(int)(k>>>(56-n*8));"
                + " ((Cipher)o[0]).init(2,((SecretKeyFactory)o[1]).generateSecret(new DESKeySpec(b)),(IvParameterSpec)o[2]);"
                + " f[i]=new String(((Cipher)o[0]).doFinal(e[i].getBytes(\"ISO-8859-1\")),\"UTF-8\"); } catch(Exception x){ throw new RuntimeException(\"p/D\",x);} } return f[i]; }"
                + " static String use(){ return null; } }"));
        ClassNode d = c.get("p/D");
        MethodNode use = d.methods.stream().filter(m -> m.name.equals("use")).findFirst().orElseThrow();
        use.instructions.clear();
        use.instructions.add(new InsnNode(Opcodes.ICONST_0));
        use.instructions.add(new LdcInsnNode(key));
        use.instructions.add(new InvokeDynamicInsnNode("a", "(IJ)Ljava/lang/String;", new Handle(Opcodes.H_INVOKESTATIC, "p/D", "bsm",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", false)));
        use.instructions.add(new InsnNode(Opcodes.ARETURN));
        use.maxStack = 3;
        ZkmTransformer.Stats s = ZkmTransformer.run(c, new ZkmKeySolver.Result());
        assertEquals(1, s.indyStrResolved, "shadowFailed=" + s.shadowFailed);
        assertTrue(constants(d, "use").contains("ZKM metni"));
    }

    // ------------------------------------------------------------------ hiçbir şey çalışmıyor

    /** Eski izin listesinden geçen (yalnız java/lang) ama yan etkisi olan yük: gerçekten çalışırsa sistem özelliği değişir. */
    private static final String PAYLOAD = "System.setProperty(\"jarglass.pwned\",\"1\");";

    @Test
    void payloadInsideDecryptorOrStaticInitialiser_neverRuns() throws Exception {
        System.clearProperty("jarglass.pwned");
        Map<String, ClassNode> c = compile(Map.of("p/G", KEY_IFACE, "p/K", KEY_IMPL, "p/O", KEY_HOLDER,
                "p/Z", KEY_PROVIDER.replace("static G d(", "static { " + PAYLOAD + " } static G d("),
                "p/A1", "package p; public class A1 { static final long k; static { k=Z.a(1111L,3333L,null).a(5L); } }",
                "p/A", "package p; public class A { static String d(String s){ " + PAYLOAD
                        + " char[] r=new char[s.length()]; for(int i=0;i<r.length;i++) r[i]=(char)(s.charAt(i)^23); return new String(r); } static String use(){ return d(\"abc\"); } }"));
        ZkmKeySolver.Result r = ZkmKeySolver.solve(c);
        ZkmTransformer.run(c, r);
        AllatoriAndCleanupPass.run(c, r.provider);
        assertNull(System.getProperty("jarglass.pwned"), "code of the inspected jar was executed");
    }

    @Test
    void memoryAndCpuBombs_areStoppedQuickly() throws Exception {
        Map<String, ClassNode> c = compile(Map.of("p/B", "package p; public class B {"
                + " static Object arrays(){ Object[] k=new Object[2000]; for(int i=0;i<2000;i++) k[i]=new long[2000000]; return k; }"
                + " static Object multi(){ return new long[2000000][2000000]; }"
                + " static Object doubling(){ StringBuilder b=new StringBuilder(\"abcdefgh\"); for(int i=0;i<60;i++) b.append(b.toString()); return b; }"
                + " static Object length(){ StringBuilder b=new StringBuilder(); b.setLength(2000000000); return b; }"
                + " static Object regex(){ return \"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa!\".split(\"(a+)+$\"); }"
                + " static Object width(){ return String.format(\"%1999999999d\",new Object[]{Integer.valueOf(1)}); }"
                + " static Object recursion(){ return recursion(); } }"));
        Sandbox box = new Sandbox(c);
        for (String m : List.of("arrays", "multi", "doubling", "length", "regex", "width", "recursion"))
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () ->
                    assertThrows(Sandbox.Failed.class, () -> box.call("p/B", m, "()Ljava/lang/Object;", new Object[0], null, null), m), m);
    }

    /** javac, -proc:none verilse bile sınıf yolundaki derleyici eklentilerini ServiceLoader ile yükler. */
    @Test
    void compilerPluginInsideTheJar_isNeverLoaded() throws Exception {
        System.clearProperty("jarglass.pwned");
        String body = "import com.sun.source.util.*; public class Evil implements Plugin { static { " + PAYLOAD + " } public String getName() { return \"evil\"; }"
                + " public boolean autoStart() { return true; } public void init(JavacTask t, String... a) {} }";
        Map<String, byte[]> evil = new TreeMap<>(BuildFilesTest.classes(dir, "17", "Evil", body));
        evil.put("META-INF/services/com.sun.source.util.Plugin", "Evil\n".getBytes(StandardCharsets.UTF_8));
        Path evilJar = dir.resolve("evil.jar");
        Files.write(evilJar, BuildFilesTest.zip(evil));
        Map<String, byte[]> all = new TreeMap<>(BuildFilesTest.classes(dir, "17", "p/Main", "package p; public class Main { public static void main(String[] a) { System.out.println(a.length); } }"));
        all.put("META-INF/libraries/evil.jar", Files.readAllBytes(evilJar));
        DecompileJob.Config cfg = new DecompileJob.Config();
        cfg.input = Files.write(dir.resolve("in.jar"), BuildFilesTest.zip(all)).toString();
        cfg.output = dir.resolve("in-src").toString();
        cfg.cacheDir = dir.resolve("cache").toString();
        cfg.mapping = "none";
        cfg.zip = cfg.nested = false; // iç jar olduğu gibi libs olur
        new DecompileJob(cfg).run();
        assertTrue(Files.readString(dir.resolve("in-src/build.gradle")).contains("evil.jar"));
        assertNull(System.getProperty("jarglass.pwned"), "ProjectCheck ran code of the inspected jar");

        evil.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nClass-Path: //host/share/x.jar\nAutomatic-Module-Name: evil.mod\n\n".getBytes(StandardCharsets.UTF_8));
        Files.write(evilJar, BuildFilesTest.zip(evil));
        try (var jf = new java.util.jar.JarFile(ProjectCheck.harmless(evilJar, Files.createDirectories(dir.resolve("safe"))).toFile())) {
            assertEquals("evil.mod", jf.getManifest().getMainAttributes().getValue("Automatic-Module-Name"));
            assertNull(jf.getManifest().getMainAttributes().getValue("Class-Path"));
            assertEquals(List.of("META-INF/MANIFEST.MF", "Evil.class"), jf.stream().map(Object::toString).toList());
        }
        Files.write(evilJar, BuildFilesTest.zip(new TreeMap<>(Map.of("Evil.class", evil.get("Evil.class"), "META-INF/services/com.sun.source.util.Plugin", evil.get("META-INF/services/com.sun.source.util.Plugin")))));

        // önceki çıktının içinden açılan jar, o çıktı temizlenirken silinmez
        Path inside = dir.resolve("in-src/src/main/resources/META-INF/libraries/evil.jar");
        assertTrue(Files.exists(inside));
        cfg.input = inside.toString();
        new DecompileJob(cfg).run();
        assertTrue(Files.exists(inside));
        assertTrue(Files.exists(dir.resolve("in-src-2/build.gradle")));

        Path src = dir.resolve("T.java");
        Files.writeString(src, "class T { int f() { return 1; } }");
        CompileRepair.Report r = new CompileRepair(List.of(evilJar), n -> null, 1, System.currentTimeMillis() + 60_000).run(Map.of("T", src), Map.of(), 10);
        assertEquals(1, r.clean);
        assertNull(System.getProperty("jarglass.pwned"), "CompileRepair ran code of the inspected jar");
    }

    @Test
    void engineHasNoWayToLoadClassesFromTheJar() throws Exception {
        // defineClass çağrısı yalnız protect tarafının ÜRETTİĞİ kodda metin olarak geçebilir
        Path src = Path.of("engine/src");
        if (!Files.isDirectory(src)) src = Path.of("src");
        try (Stream<Path> s = Files.walk(src)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) {
                String t = Files.readString(p);
                assertFalse(t.contains("extends ClassLoader") || t.contains("URLClassLoader(") || t.matches("(?s).*[^\"\\w.]defineClass\\(.*"), "class loading in " + p);
            }
        }
    }
}
