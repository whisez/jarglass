import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * A jar with everything that is known to trip tools. Every readable class carries a sentence of its own
 * ("kanarya: ..."), so the check does not depend on the file name the engine chooses.
 */
final class Broken {
    /** sentence -> what is wrong with the class that carries it */
    final Map<String, String> canaries = new LinkedHashMap<>();
    private final List<Zips.Entry> entries = new ArrayList<>();
    private final Random random = new Random(42);

    private static byte[] type(String name, String canary, boolean badMethod) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, name, null, "java/lang/Object", null);
        MethodVisitor m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "text", "(I)Ljava/lang/String;", null, null);
        m.visitCode();
        Label other = new Label();
        m.visitVarInsn(Opcodes.ILOAD, 0);
        m.visitJumpInsn(Opcodes.IFLE, other);
        m.visitLdcInsn(canary);
        m.visitInsn(Opcodes.ARETURN);
        m.visitLabel(other);
        m.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        m.visitLdcInsn("");
        m.visitInsn(Opcodes.ARETURN);
        m.visitMaxs(1, 1);
        m.visitEnd();
        if (badMethod) {
            // takes two values from an empty stack, then falls off the end of the method
            m = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "broken", "()I", null, null);
            m.visitCode();
            m.visitInsn(Opcodes.IADD);
            m.visitVarInsn(Opcodes.ALOAD, 40);
            m.visitInsn(Opcodes.MONITORENTER);
            m.visitMaxs(1, 1);
            m.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private Zips.Entry add(String entry, byte[] data) {
        Zips.Entry e = new Zips.Entry(entry, data);
        entries.add(e);
        return e;
    }

    /** A sound class in a damaged or awkward entry. */
    private Zips.Entry sound(String entry, String className, String id, String what) {
        String canary = "kanarya: " + id;
        canaries.put(canary, what);
        return add(entry, type(className, canary, false));
    }

    static byte[] patch(byte[] b, int at, int value) {
        byte[] r = b.clone();
        r[at] = (byte) value;
        return r;
    }

    /** @param healthy classes that must come out as if nothing was wrong */
    byte[] build(Map<String, byte[]> healthy) throws IOException {
        add("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        healthy.forEach((n, b) -> { if (n.endsWith(".class")) add(n, b); });

        sound("broken/WrongCrc.class", "broken/WrongCrc", "crc", "yanlış CRC").badCrc();
        sound("broken/Locked.class", "broken/Locked", "sifreli-bayrak", "yerel başlıkta sahte \"şifreli\" bayrağı").encryptedFlag();
        sound("broken/FakeFolder.class/", "broken/FakeFolder", "sahte-klasor", "adı / ile biten sınıf (klasör gibi)");
        sound("broken/a.class", "broken/a", "kucuk-a", "a.class ve A.class (küçük)");
        sound("broken/A.class", "broken/A", "buyuk-a", "a.class ve A.class (büyük)");
        sound("broken/CON.class", "broken/CON", "con", "Windows'ta yasak ad: CON");
        sound("broken/aux.class", "broken/aux", "aux", "Windows'ta yasak ad: aux");
        String longName = "Uzun" + "Isim".repeat(55);
        sound("broken/" + longName + ".class", "broken/" + longName, "uzun-ad", "224 harflik sınıf adı");
        String deep = "d/".repeat(90);
        sound("broken/" + deep + "Deep.class", "broken/" + deep + "Deep", "derin-paket", "90 kat paket");
        sound("wrong/place/Moved.class", "broken/Moved", "yanlis-yer", "yanlış klasörde duran sınıf");
        sound("broken/T\u00fcrk\u00e7e\u011e\u0131.class", "broken/T\u00fcrk\u00e7e\u011e\u0131", "turkce", "Türkçe harfli ad");
        sound("../../broken/Slip.class", "broken/Slip", "zip-slip", "klasör dışına çıkmaya çalışan girdi adı");
        sound("broken/int.class", "broken/int", "anahtar-kelime", "adı Java anahtar kelimesi olan sınıf");
        sound("broken/Twice.class", "broken/Twice", "tekrarli", "aynı adla iki girdi (ikincisi çöp)");
        add("broken/Twice.class", "not a class".getBytes(StandardCharsets.UTF_8));

        String half = "kanarya: yarim-metot";
        canaries.put(half, "bir metodu geçersiz, diğeri sağlam sınıf");
        add("broken/HalfBad.class", type("broken/HalfBad", half, true));
        String future = "kanarya: gelecek";
        canaries.put(future, "bilinmeyen sınıf sürümü (99)");
        add("broken/Future.class", patch(type("broken/Future", future, false), 7, 99));

        byte[] victim = type("broken/Cut", "cut", false);
        add("broken/Cut.class", Arrays.copyOf(victim, victim.length * 6 / 10));
        add("broken/Empty.class", new byte[0]);
        add("broken/BadPool.class", patch(type("broken/BadPool", "pool", false), 10, 99));
        byte[] noise = new byte[2048];
        random.nextBytes(noise);
        noise[0] = (byte) 0xCA; noise[1] = (byte) 0xFE; noise[2] = (byte) 0xBA; noise[3] = (byte) 0xBE;
        add("broken/Noise.class", noise);
        add("broken/Text.class", "class Text {}".getBytes(StandardCharsets.UTF_8));
        add("../../outside.txt", "must not be written".getBytes(StandardCharsets.UTF_8));
        add("/absolute.txt", "must not be written".getBytes(StandardCharsets.UTF_8));
        add("C:\\outside.txt", "must not be written".getBytes(StandardCharsets.UTF_8));
        return Zips.write(entries);
    }
}
