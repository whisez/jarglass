package sample.plain;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Varints, bit packing and a type registry: ordinary network code. */
final class Packet {
    interface Codec<T> {
        void write(DataOutputStream out, T v) throws IOException;
        T read(DataInputStream in) throws IOException;
    }

    static final Codec<Integer> VAR_INT = new Codec<Integer>() {
        @Override
        public void write(DataOutputStream out, Integer v) throws IOException {
            int i = v;
            while ((i & -128) != 0) {
                out.writeByte(i & 127 | 128);
                i >>>= 7;
            }
            out.writeByte(i);
        }

        @Override
        public Integer read(DataInputStream in) throws IOException {
            int r = 0, n = 0;
            byte b;
            do {
                b = in.readByte();
                r |= (b & 127) << n++ * 7;
                if (n > 5) throw new IOException("VarInt too big");
            } while ((b & 128) == 128);
            return r;
        }
    };

    static final Codec<String> UTF = new Codec<String>() {
        @Override public void write(DataOutputStream out, String v) throws IOException { out.writeUTF(v); }
        @Override public String read(DataInputStream in) throws IOException { return in.readUTF(); }
    };

    static final Codec<UUID> ID = new Codec<UUID>() {
        @Override
        public void write(DataOutputStream out, UUID v) throws IOException {
            out.writeLong(v.getMostSignificantBits());
            out.writeLong(v.getLeastSignificantBits());
        }

        @Override public UUID read(DataInputStream in) throws IOException { return new UUID(in.readLong(), in.readLong()); }
    };

    private static final Map<Class<?>, Codec<?>> CODECS = new LinkedHashMap<>();

    static {
        register(Integer.class, VAR_INT);
        register(String.class, UTF);
        register(UUID.class, ID);
    }

    static <T> void register(Class<T> c, Codec<? super T> codec) { CODECS.put(c, codec); }

    @SuppressWarnings("unchecked")
    static byte[] encode(Object... values) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            for (Object v : values) {
                int id = 0;
                for (Map.Entry<Class<?>, Codec<?>> e : CODECS.entrySet()) {
                    if (e.getKey() == v.getClass()) {
                        out.writeByte(id);
                        ((Codec<Object>) e.getValue()).write(out, v);
                        break;
                    }
                    id++;
                }
            }
        }
        return bytes.toByteArray();
    }

    static String decode(byte[] b) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
        StringBuilder sb = new StringBuilder();
        Codec<?>[] all = CODECS.values().toArray(new Codec<?>[0]);
        for (int id; (id = in.read()) != -1; ) sb.append(all[id].read(in)).append(';');
        return sb.toString();
    }

    static long pack(int x, int y, int z) { return ((long) x & 0x3FFFFFF) << 38 | ((long) z & 0x3FFFFFF) << 12 | (long) y & 0xFFF; }

    static String unpack(long p) { return (p >> 38) + "," + (p << 52 >> 52) + "," + (p << 26 >> 38); }

    static void test() throws IOException {
        byte[] b = encode(300, "\u00e7ok", -1, new UUID(1, 2));
        Log.p("packet.size", b.length + "," + b[1] + "," + b[2]);
        Log.p("packet.back", decode(b));
        Log.p("packet.pos", pack(-5, 70, 1200) + ":" + unpack(pack(-5, 70, 1200)));
        try {
            VAR_INT.read(new DataInputStream(new ByteArrayInputStream(new byte[]{-1, -1, -1, -1, -1, -1})));
        } catch (IOException e) {
            Log.p("packet.big", e.getMessage());
        }
    }
}
