package com.jarglass.engine.benchmark.fixtures;

/** Benchmark fixture: a record (compact constructor, auto-generated accessors/equals/hashCode). */
public record RecordFixture(String name, int amount) {
    public RecordFixture {
        if (amount < 0) throw new IllegalArgumentException("amount < 0");
    }

    public RecordFixture doubled() {
        return new RecordFixture(name, amount * 2);
    }
}
