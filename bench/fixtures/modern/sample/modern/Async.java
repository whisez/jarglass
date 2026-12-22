package sample.modern;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class Async {
    private Async() {}

    static CompletableFuture<Integer> load(ExecutorService ex, String s) {
        return CompletableFuture.supplyAsync(() -> {
            if (s.isEmpty()) throw new IllegalArgumentException("empty");
            return s.length();
        }, ex).thenCombine(CompletableFuture.supplyAsync(() -> 100, ex), Integer::sum);
    }

    static void test() throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        try {
            List<CompletableFuture<Integer>> all = List.of(load(ex, "abc"), load(ex, "de"));
            Log.p("async.all", CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApply(v -> all.stream().mapToInt(CompletableFuture::join).sum()).get(5, TimeUnit.SECONDS));
            Log.p("async.error", load(ex, "").handle((v, t) -> t == null ? "value " + v : (t instanceof CompletionException c ? c.getCause() : t).getMessage()).join());
            AtomicInteger n = new AtomicInteger();
            for (int i = 0; i < 50; i++) ex.execute(n::incrementAndGet);
            ex.shutdown();
            Log.p("async.count", ex.awaitTermination(5, TimeUnit.SECONDS) + "," + n);
        } finally {
            ex.shutdownNow();
        }
    }
}
