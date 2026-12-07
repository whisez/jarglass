package com.jarglass.engine.benchmark.fixtures;

/** Benchmark fixture: an enum with a per-constant field and a Java 17 switch expression (incl. arrow + yield). */
public enum EnumSwitchFixture {
    LOW(1), MEDIUM(5), HIGH(10);

    private final int weight;

    EnumSwitchFixture(int weight) { this.weight = weight; }

    public String describe() {
        return switch (this) {
            case LOW -> "low (" + weight + ")";
            case MEDIUM -> "medium (" + weight + ")";
            case HIGH -> {
                String tag = "high";
                yield tag + " (" + weight + ")";
            }
        };
    }
}
