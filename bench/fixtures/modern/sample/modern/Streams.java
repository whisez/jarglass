package sample.modern;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collector;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

final class Streams {
    private Streams() {}

    record Mob(String name, String biome, int hp, List<String> drops) {}

    static final List<Mob> MOBS = List.of(
            new Mob("zombie", "plains", 20, List.of("flesh", "iron")),
            new Mob("husk", "desert", 20, List.of("flesh")),
            new Mob("creeper", "plains", 18, List.of("powder")),
            new Mob("slime", "swamp", 16, List.of("ball", "ball")),
            new Mob("golem", "plains", 100, List.of("iron", "poppy")));

    static Map<String, Double> averageByBiome() {
        return MOBS.stream().collect(Collectors.groupingBy(Mob::biome, TreeMap::new, Collectors.averagingInt(Mob::hp)));
    }

    static List<String> dropRanking() {
        return MOBS.stream()
                .flatMap(m -> m.drops().stream().map(d -> Map.entry(d, m.hp())))
                .collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.summingInt(Map.Entry::getValue)))
                .entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(e -> e.getKey() + ":" + e.getValue())
                .toList();
    }

    static <T, K extends Comparable<? super K>> Optional<Map.Entry<K, Long>> mostCommon(Stream<? extends T> s, Function<? super T, ? extends K> key) {
        Map<K, Long> counts = s.collect(Collectors.groupingBy(key, HashMap::new, Collectors.counting()));
        return counts.entrySet().stream().max(Map.Entry.<K, Long>comparingByValue().thenComparing(e -> e.getKey(), Comparator.reverseOrder()));
    }

    static <T> Collector<T, ?, List<List<T>>> chunks(int size) {
        return Collector.of(ArrayList::new, (acc, t) -> {
            if (acc.isEmpty() || acc.get(acc.size() - 1).size() == size) acc.add(new ArrayList<>());
            acc.get(acc.size() - 1).add(t);
        }, (a, b) -> { a.addAll(b); return a; });
    }

    static void test() {
        Log.p("st.average", averageByBiome());
        Log.p("st.drops", dropRanking());
        Log.p("st.common", mostCommon(MOBS.stream(), Mob::hp).map(e -> e.getKey() + "x" + e.getValue()).orElse("none"));
        Log.p("st.chunks", Stream.of(1, 2, 3, 4, 5).collect(chunks(2)));
        Log.p("st.triples", IntStream.rangeClosed(1, 20).boxed()
                .flatMap(a -> IntStream.rangeClosed(a, 20).filter(b -> Math.sqrt(a * a + b * b) % 1 == 0).mapToObj(b -> new int[]{a, b, (int) Math.sqrt(a * a + b * b)}))
                .filter(t -> t[2] <= 20).map(t -> t[0] + "-" + t[1] + "-" + t[2]).collect(Collectors.joining(" ", "[", "]")));
        Map<Boolean, List<String>> parts = MOBS.stream().collect(Collectors.partitioningBy(m -> m.hp() > 18, Collectors.mapping(Mob::name, Collectors.toList())));
        Log.p("st.parts", parts.get(true) + "/" + parts.get(false));
        Log.p("st.map", MOBS.stream().collect(Collectors.toMap(Mob::biome, m -> 1, Integer::sum, LinkedHashMap::new)));
        Log.p("st.reduce", Stream.iterate(new long[]{0, 1}, f -> new long[]{f[1], f[0] + f[1]}).limit(30).map(f -> f[0]).reduce(0L, Long::sum));
        Object[] arr = MOBS.stream().map(Mob::name).filter(n -> n.contains("e")).toArray(String[]::new);
        Log.p("st.array", arr.length + arr.getClass().getSimpleName());
        Log.p("st.teeing", Stream.of(4, 9, 2).collect(Collectors.teeing(Collectors.minBy(Comparator.<Integer>naturalOrder()), Collectors.maxBy(Comparator.<Integer>naturalOrder()), (a, b) -> a.orElseThrow() + ".." + b.orElseThrow())));
    }
}
