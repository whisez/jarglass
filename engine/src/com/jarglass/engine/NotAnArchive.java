package com.jarglass.engine;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Says what a file is when no archive could be found in it. Looks at the bytes only; nothing is unpacked or decrypted. */
final class NotAnArchive {
    private NotAnArchive() {}

    private static final int ENOUGH = 4096, SAMPLE = 4 << 20;

    static String describe(byte[] b) {
        String other = otherFormat(b);
        if (other != null) return "bir JAR değil: aslında " + other;
        if (b.length >= ENOUGH && !mentionsZip(b) && looksRandom(b))
            return "şifreli ya da bilinmeyen bir biçimde: içinde ZIP kaydı yok, baytları rastgele veri gibi";
        return "geçerli bir JAR/ZIP değil ya da boş";
    }

    private static String otherFormat(byte[] b) {
        if (starts(b, '7', 'z', 0xBC, 0xAF, 0x27, 0x1C)) return "7z arşivi";
        if (starts(b, 'R', 'a', 'r', '!', 0x1A, 0x07)) return "RAR arşivi";
        if (starts(b, 0x1F, 0x8B, 0x08)) return "GZIP dosyası";
        if (starts(b, 0xFD, '7', 'z', 'X', 'Z', 0x00)) return "XZ dosyası";
        if (starts(b, 'M', 'Z') && b.length > 64) return "Windows programı (EXE/DLL)";
        if (starts(b, 0xCA, 0xFE, 0xBA, 0xBE)) return "tek bir Java sınıfı (.class)";
        String head = new String(b, 0, Math.min(b.length, 256), StandardCharsets.ISO_8859_1).stripLeading().toLowerCase(Locale.ROOT);
        if (head.startsWith("<!doctype html") || head.startsWith("<html")) return "web sayfası (HTML)";
        return null;
    }

    private static boolean starts(byte[] b, int... magic) {
        if (b.length < magic.length) return false;
        for (int i = 0; i < magic.length; i++) if ((b[i] & 0xff) != magic[i]) return false;
        return true;
    }

    /** A record of a damaged archive. Random data holds one of these by chance about once in a gigabyte. */
    private static boolean mentionsZip(byte[] b) {
        for (int i = 0; i + 4 <= b.length; i++) {
            if (b[i] != 'P' || b[i + 1] != 'K') continue;
            int kind = b[i + 2] << 8 | b[i + 3];
            if (kind == 0x0304 || kind == 0x0102 || kind == 0x0506) return true;
        }
        return false;
    }

    /** Every byte value about equally often, at the start as well as at the end. */
    private static boolean looksRandom(byte[] b) {
        int n = Math.min(SAMPLE, b.length);
        return even(b, 0, n) && even(b, b.length - n, n) && even(b, 0, ENOUGH);
    }

    private static boolean even(byte[] b, int from, int n) {
        int[] count = new int[256];
        for (int i = from; i < from + n; i++) count[b[i] & 0xff]++;
        double entropy = 0;
        for (int c : count) if (c > 0) entropy -= (double) c / n * (Math.log((double) c / n) / Math.log(2));
        return entropy > (n > 1 << 16 ? 7.99 : 7.9);
    }
}
