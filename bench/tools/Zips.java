import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Zip writer without dates or other varying bytes, so that the same input always gives the same file.
 * It also writes the damaged headers that java.util.zip refuses to produce.
 */
final class Zips {
    /** One entry. The flags describe deliberate damage. */
    static final class Entry {
        final String name;
        final byte[] data;
        boolean badCrc, encryptedFlag;

        Entry(String name, byte[] data) {
            this.name = name;
            this.data = data;
        }

        Entry badCrc() { badCrc = true; return this; }

        Entry encryptedFlag() { encryptedFlag = true; return this; }
    }

    private Zips() {}

    static byte[] write(List<Entry> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), central = new ByteArrayOutputStream();
        for (Entry e : entries) {
            byte[] name = e.name.getBytes(StandardCharsets.UTF_8);
            Deflater d = new Deflater(9, true);
            d.setInput(e.data);
            d.finish();
            byte[] buf = new byte[e.data.length + 64];
            ByteArrayOutputStream packed = new ByteArrayOutputStream();
            while (!d.finished()) packed.write(buf, 0, d.deflate(buf));
            d.end();
            CRC32 crc = new CRC32();
            crc.update(e.data);
            int sum = (int) crc.getValue() ^ (e.badCrc ? 0x5A5A5A5A : 0);
            int at = out.size();
            ByteBuffer h = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
            h.putInt(0x04034b50).putShort((short) 20).putShort((short) (0x800 | (e.encryptedFlag ? 1 : 0))).putShort((short) 8)
                    .putShort((short) 0).putShort((short) 0x21).putInt(sum).putInt(packed.size()).putInt(e.data.length)
                    .putShort((short) name.length).putShort((short) 0);
            out.write(h.array());
            out.write(name);
            packed.writeTo(out);
            ByteBuffer c = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
            c.putInt(0x02014b50).putShort((short) 20).putShort((short) 20).putShort((short) 0x800).putShort((short) 8)
                    .putShort((short) 0).putShort((short) 0x21).putInt(sum).putInt(packed.size()).putInt(e.data.length)
                    .putShort((short) name.length).putShort((short) 0).putShort((short) 0).putShort((short) 0).putShort((short) 0)
                    .putInt(0).putInt(at);
            central.write(c.array());
            central.write(name);
        }
        int at = out.size();
        central.writeTo(out);
        ByteBuffer end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        end.putInt(0x06054b50).putInt(0).putShort((short) entries.size()).putShort((short) entries.size()).putInt(central.size()).putInt(at).putShort((short) 0);
        out.write(end.array());
        return out.toByteArray();
    }

    /** Manifest first, the rest in name order. */
    static byte[] jar(Map<String, byte[]> files) throws IOException {
        List<Entry> l = new ArrayList<>();
        Map<String, byte[]> rest = new TreeMap<>(files);
        byte[] mf = rest.remove("META-INF/MANIFEST.MF");
        l.add(new Entry("META-INF/MANIFEST.MF", mf != null ? mf : "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
        rest.forEach((k, v) -> l.add(new Entry(k, v)));
        return write(l);
    }

    static Map<String, byte[]> read(Path zip) throws IOException {
        Map<String, byte[]> r = new TreeMap<>();
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) if (!e.isDirectory()) r.put(e.getName(), in.readAllBytes());
        }
        return r;
    }

    /** Every file below the folder, with forward slashes. */
    static Map<String, byte[]> folder(Path root) throws IOException {
        Map<String, byte[]> r = new TreeMap<>();
        if (!Files.isDirectory(root)) return r;
        try (var s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) r.put(root.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
        }
        return r;
    }
}
