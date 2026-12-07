package com.jarglass.engine.benchmark.fixtures;

import java.io.IOException;

/** Benchmark fixture: try-with-resources (two resources) + multi-catch. */
public final class TryResourcesFixture {
    static final class Res implements AutoCloseable {
        final String name;
        boolean failOnClose;
        Res(String name, boolean failOnClose) { this.name = name; this.failOnClose = failOnClose; }
        void use() throws IOException { if (name.isEmpty()) throw new IOException("empty"); }
        @Override public void close() throws IOException { if (failOnClose) throw new IOException("close failed: " + name); }
    }

    public String run(String a, String b) {
        try (Res r1 = new Res(a, false); Res r2 = new Res(b, false)) {
            r1.use();
            r2.use();
            return r1.name + "+" + r2.name;
        } catch (IOException | IllegalStateException e) {
            return "error: " + e.getMessage();
        } finally {
            System.out.println("done");
        }
    }
}
