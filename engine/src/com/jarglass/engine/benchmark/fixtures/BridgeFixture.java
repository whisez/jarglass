package com.jarglass.engine.benchmark.fixtures;

import java.util.Comparator;

/**
 * Benchmark fixture: implementing a generic interface with a concrete type parameter makes javac emit a
 * synthetic bridge method ({@code compare(Object, Object)} bridging to {@code compare(String, String)}).
 */
public final class BridgeFixture implements Comparator<String> {
    @Override
    public int compare(String a, String b) {
        return a.length() - b.length();
    }
}
