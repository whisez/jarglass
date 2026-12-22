package com.jarglass.engine;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JSON-lines event channel to the UI. Every line on the real stdout is one JSON object.
 * System.out is redirected to stderr so third party libraries can never corrupt the protocol.
 */
public final class Out {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final PrintStream OUT = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
    private static long lastProgress;
    private static volatile long events;
    private static volatile String stage = "başlangıç";

    static {
        System.setOut(System.err);
    }

    private Out() {}

    public static void init() {
        // forces static init (stdout redirect)
    }

    /** How many events were sent: as long as this grows the engine is alive. */
    static long events() { return events; }
    static String currentStage() { return stage; }

    public static synchronized void emit(String type, Map<String, Object> data) {
        events++;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        if (data != null) m.putAll(data);
        OUT.println(GSON.toJson(m));
        OUT.flush();
    }

    public static void emitObject(String type, Object obj) {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = GSON.fromJson(GSON.toJson(obj), LinkedHashMap.class);
        emit(type, m);
    }

    public static void log(String level, String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("msg", msg);
        emit("log", m);
    }

    public static void info(String msg) { log("info", msg); }
    public static void warn(String msg) { log("warn", msg); }
    public static void ok(String msg) { log("ok", msg); }

    public static void stage(String id, String label) {
        stage = label;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("label", label);
        emit("stage", m);
        lastProgress = 0;
    }

    private static long repairReached;

    /** Progress of the repair stage: three donors and the compiler, each owning a quarter of the bar. It never runs backwards. */
    public static synchronized void repair(int donor, int done, int total, String label) {
        long d = donor * 1000L + (total > 0 ? Math.min(1000L, done * 1000L / total) : 0);
        repairReached = d = Math.max(repairReached, d);
        progress("fallback", d, 4000, total > 0 ? label + " · " + Math.min(done, total) + "/" + total : label);
    }

    /** Throttled progress event (always emitted when done == total). */
    public static void progress(String stage, long done, long total, String current) {
        progress(stage, done, total, current, -1, -1);
    }

    /** files/filesTotal: written source files, when the stage writes any (otherwise -1). */
    public static void progress(String stage, long done, long total, String current, int files, int filesTotal) {
        long now = System.currentTimeMillis();
        synchronized (Out.class) {
            if (done < total && now - lastProgress < 70) return;
            lastProgress = now;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stage", stage);
        m.put("done", done);
        m.put("total", total);
        if (current != null) m.put("current", current);
        if (files >= 0) { m.put("files", files); m.put("filesTotal", filesTotal); }
        emit("progress", m);
    }
}
