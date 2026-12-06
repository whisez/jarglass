package com.jarglass.engine;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;

public final class Http {
    private Http() {}

    private static HttpURLConnection open(String url, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "JarGlass-Decompiler/1.0");
        return c;
    }

    public static boolean exists(String url) {
        try {
            HttpURLConnection c = open(url, "HEAD");
            int code = c.getResponseCode();
            c.disconnect();
            return code >= 200 && code < 300;
        } catch (IOException e) {
            return false;
        }
    }

    public static String getString(String url) throws IOException {
        HttpURLConnection c = open(url, "GET");
        int code = c.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code + " — " + url);
        try (InputStream in = c.getInputStream()) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /**
     * Downloads into the cache (once). When maxAgeMs > 0 the cached copy is refreshed after that age,
     * but a stale copy is still used if the network is unavailable.
     */
    public static Path cached(String url, Path target, String label, long maxAgeMs) throws IOException {
        if (Files.isRegularFile(target) && Files.size(target) > 0) {
            if (maxAgeMs <= 0) return target;
            FileTime t = Files.getLastModifiedTime(target);
            if (System.currentTimeMillis() - t.toMillis() < maxAgeMs) return target;
            try {
                return download(url, target, label);
            } catch (IOException e) {
                Out.warn("Ağ hatası, önbellekteki kopya kullanılıyor: " + label);
                return target;
            }
        }
        return download(url, target, label);
    }

    public static Path download(String url, Path target, String label) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return download0(url, target, label);
            } catch (IOException e) {
                last = e;
                try { Thread.sleep(600L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        throw last;
    }

    private static Path download0(String url, Path target, String label) throws IOException {
        Files.createDirectories(target.getParent());
        HttpURLConnection c = open(url, "GET");
        int code = c.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code + " — " + url);
        long total = c.getContentLengthLong();
        Path tmp = target.resolveSibling(target.getFileName() + ".part");
        try (InputStream in = c.getInputStream(); OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                out.write(buf, 0, r);
                done += r;
                if (total > 0) Out.progress("download", done, total, label);
            }
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        return target;
    }
}
