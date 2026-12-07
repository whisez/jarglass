package com.jarglass.engine.benchmark.fixtures;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Benchmark fixture: lambdas, method references, invokedynamic (LambdaMetafactory). */
public final class LambdaFixture {
    public Runnable makeRunnable(String tag) {
        return () -> System.out.println("running " + tag);
    }

    public List<String> upperAll(List<String> in) {
        Function<String, String> up = String::toUpperCase;
        return in.stream().map(up).filter(s -> !s.isEmpty()).collect(Collectors.toList());
    }
}
