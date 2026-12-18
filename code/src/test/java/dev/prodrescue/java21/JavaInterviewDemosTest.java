package dev.prodrescue.java21;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Self-contained Java 21 test suite (zero external dependencies).
 * Run via ./run-tests.sh from the repository root.
 */
public final class JavaInterviewDemosTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        run("virtualThreadsFanOutRunsAllTasksOnVirtualThreads",
                JavaInterviewDemosTest::virtualThreadsFanOutRunsAllTasksOnVirtualThreads);
        run("virtualThreadsFanOutOutperformsSerialBlockingWait",
                JavaInterviewDemosTest::virtualThreadsFanOutOutperformsSerialBlockingWait);
        run("virtualThreadsRejectsNonPositiveTaskCount",
                JavaInterviewDemosTest::virtualThreadsRejectsNonPositiveTaskCount);
        run("nonPinningGuardSerializesVirtualThreadCriticalSection",
                JavaInterviewDemosTest::nonPinningGuardSerializesVirtualThreadCriticalSection);
        run("stripedCounterHasZeroLostUpdatesUnderContention",
                JavaInterviewDemosTest::stripedCounterHasZeroLostUpdatesUnderContention);
        run("deadlockFreeTransfersConserveTotalBalance",
                JavaInterviewDemosTest::deadlockFreeTransfersConserveTotalBalance);
        run("transferRejectsInsufficientFunds",
                JavaInterviewDemosTest::transferRejectsInsufficientFunds);
        run("transferSameAccountIsNoOp",
                JavaInterviewDemosTest::transferSameAccountIsNoOp);
        run("transferRejectsNonPositiveAmount",
                JavaInterviewDemosTest::transferRejectsNonPositiveAmount);
        run("boundedLruCacheNeverExceedsMaxEntries",
                JavaInterviewDemosTest::boundedLruCacheNeverExceedsMaxEntries);
        run("boundedLruCacheEvictsLeastRecentlyAccessedKey",
                JavaInterviewDemosTest::boundedLruCacheEvictsLeastRecentlyAccessedKey);
        run("boundedLruCacheRejectsNonPositiveCapacity",
                JavaInterviewDemosTest::boundedLruCacheRejectsNonPositiveCapacity);
        run("atomicKeyLoaderInvokesLoaderOncePerKeyUnderContention",
                JavaInterviewDemosTest::atomicKeyLoaderInvokesLoaderOncePerKeyUnderContention);
        run("sealedLookupResultPatternMatchingCoversAllCases",
                JavaInterviewDemosTest::sealedLookupResultPatternMatchingCoversAllCases);
        run("immutableOrderEventDefensivelyCopiesItems",
                JavaInterviewDemosTest::immutableOrderEventDefensivelyCopiesItems);
        run("immutableOrderEventRejectsBlankOrEmptyInputs",
                JavaInterviewDemosTest::immutableOrderEventRejectsBlankOrEmptyInputs);
        run("collidingComparableKeysPreserveLookupCorrectness",
                JavaInterviewDemosTest::collidingComparableKeysPreserveLookupCorrectness);

        System.out.println();
        System.out.printf("Test summary: %d passed, %d failed, %d total%n",
                passed, failed, passed + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void virtualThreadsFanOutRunsAllTasksOnVirtualThreads() throws Exception {
        int tasks = 200;
        ConcurrencyDemos.FanOutSummary summary =
                ConcurrencyDemos.runVirtualThreadsFanOut(tasks, Duration.ofMillis(20));
        assertEquals(tasks, summary.completedTasks(), "all tasks must complete");
        assertEquals(tasks, summary.virtualThreadExecutions(), "every task must execute on a virtual thread");
    }

    private static void virtualThreadsFanOutOutperformsSerialBlockingWait() throws Exception {
        // 100 tasks sleeping 30ms each would take >= 3000ms serially; on virtual threads it finishes well under 1500ms.
        ConcurrencyDemos.FanOutSummary summary =
                ConcurrencyDemos.runVirtualThreadsFanOut(100, Duration.ofMillis(30));
        assertEquals(100, summary.completedTasks(), "all 100 tasks must complete");
        assertTrue(summary.elapsedMillis() < 1500,
                "expected concurrent virtual-thread fan-out < 1500ms, got " + summary.elapsedMillis() + "ms");
    }

    private static void virtualThreadsRejectsNonPositiveTaskCount() {
        assertThrows(IllegalArgumentException.class,
                () -> ConcurrencyDemos.runVirtualThreadsFanOut(0, Duration.ofMillis(1)));
    }

    private static void nonPinningGuardSerializesVirtualThreadCriticalSection() throws Exception {
        ConcurrencyDemos.NonPinningGuard guard = new ConcurrencyDemos.NonPinningGuard();
        int tasks = 64;
        List<Future<Long>> futures = new ArrayList<>(tasks);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < tasks; i++) {
                final long val = i;
                futures.add(pool.submit(() -> guard.executeGuarded(() -> {
                    Thread.sleep(2);
                    return val * 2;
                })));
            }
            long sum = 0;
            for (Future<Long> f : futures) {
                sum += f.get();
            }
            assertEquals((long) tasks, guard.guardedOperations(), "all guarded operations must be counted");
            assertEquals((long) (tasks - 1) * tasks, sum, "sum of returned values must match");
        }
    }

    private static void stripedCounterHasZeroLostUpdatesUnderContention() throws Exception {
        ConcurrencyDemos.StripedCounter counter = new ConcurrencyDemos.StripedCounter();
        int workers = 32;
        int incrementsPerWorker = 10_000;
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>(workers);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < workers; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        gate.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    for (int j = 0; j < incrementsPerWorker; j++) {
                        counter.increment();
                    }
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertEquals((long) workers * incrementsPerWorker, counter.sum(), "no lost increments allowed");
    }

    private static void deadlockFreeTransfersConserveTotalBalance() throws Exception {
        ConcurrencyDemos.Account a = new ConcurrencyDemos.Account(101L, 100_000L);
        ConcurrencyDemos.Account b = new ConcurrencyDemos.Account(202L, 100_000L);
        long total = ConcurrencyDemos.runConcurrentTransfers(a, b, 16, 500, 10L);
        assertEquals(200_000L, total, "total balance must be strictly conserved");
    }

    private static void transferRejectsInsufficientFunds() {
        ConcurrencyDemos.Account from = new ConcurrencyDemos.Account(1L, 50L);
        ConcurrencyDemos.Account to = new ConcurrencyDemos.Account(2L, 10L);
        boolean ok = ConcurrencyDemos.transferDeadlockFree(from, to, 100L);
        assertTrue(!ok, "transfer exceeding balance must return false");
        assertEquals(50L, from.balanceCents(), "source balance must remain unchanged");
        assertEquals(10L, to.balanceCents(), "destination balance must remain unchanged");
    }

    private static void transferSameAccountIsNoOp() {
        ConcurrencyDemos.Account account = new ConcurrencyDemos.Account(7L, 500L);
        boolean ok = ConcurrencyDemos.transferDeadlockFree(account, account, 100L);
        assertTrue(ok, "same-account transfer should succeed as a no-op");
        assertEquals(500L, account.balanceCents(), "balance must remain unchanged");
    }

    private static void transferRejectsNonPositiveAmount() {
        ConcurrencyDemos.Account from = new ConcurrencyDemos.Account(1L, 500L);
        ConcurrencyDemos.Account to = new ConcurrencyDemos.Account(2L, 500L);
        assertThrows(IllegalArgumentException.class,
                () -> ConcurrencyDemos.transferDeadlockFree(from, to, 0L));
    }

    private static void boundedLruCacheNeverExceedsMaxEntries() {
        MemoryAndCollectionsDemos.BoundedLruCache<Integer, String> cache =
                new MemoryAndCollectionsDemos.BoundedLruCache<>(32);
        for (int i = 0; i < 500; i++) {
            cache.put(i, "val-" + i);
        }
        assertEquals(32, cache.size(), "cache size must stay capped at maxEntries");
        assertEquals(Optional.empty(), cache.get(0), "oldest key should have been evicted");
        assertEquals(Optional.of("val-499"), cache.get(499), "newest key must remain present");
    }

    private static void boundedLruCacheEvictsLeastRecentlyAccessedKey() {
        MemoryAndCollectionsDemos.BoundedLruCache<String, Integer> cache =
                new MemoryAndCollectionsDemos.BoundedLruCache<>(2);
        cache.put("a", 1);
        cache.put("b", 2);
        // Touch "a" so "b" becomes least recently used.
        assertEquals(Optional.of(1), cache.get("a"), "a must be present");
        cache.put("c", 3);
        assertEquals(Optional.of(1), cache.get("a"), "recently accessed key a must survive");
        assertEquals(Optional.empty(), cache.get("b"), "least recently used key b must be evicted");
        assertEquals(Optional.of(3), cache.get("c"), "newly inserted key c must be present");
    }

    private static void boundedLruCacheRejectsNonPositiveCapacity() {
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryAndCollectionsDemos.BoundedLruCache<String, String>(0));
    }

    private static void atomicKeyLoaderInvokesLoaderOncePerKeyUnderContention() throws Exception {
        MemoryAndCollectionsDemos.AtomicKeyLoader<String, String> loader =
                new MemoryAndCollectionsDemos.AtomicKeyLoader<>();
        int callers = 40;
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>(callers);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await();
                    return loader.getOrLoad("hot-key", k -> "loaded:" + k);
                }));
            }
            gate.countDown();
            for (Future<String> f : futures) {
                assertEquals("loaded:hot-key", f.get(), "every caller must receive the loaded value");
            }
        }
        assertEquals(1, loader.loadInvocations(), "computeIfAbsent loader must execute exactly once");
        assertEquals(1, loader.size(), "cache must hold one entry");
    }

    private static void sealedLookupResultPatternMatchingCoversAllCases() {
        assertEquals("CACHE_HIT:ok",
                MemoryAndCollectionsDemos.describeResult(
                        new MemoryAndCollectionsDemos.LookupResult.Hit<>("ok", true)),
                "cache hit formatting");
        assertEquals("ORIGIN_HIT:ok",
                MemoryAndCollectionsDemos.describeResult(
                        new MemoryAndCollectionsDemos.LookupResult.Hit<>("ok", false)),
                "origin hit formatting");
        assertEquals("MISS:k1",
                MemoryAndCollectionsDemos.describeResult(
                        new MemoryAndCollectionsDemos.LookupResult.Miss<String>("k1")),
                "miss formatting");
        assertEquals("ERROR:k2:timeout",
                MemoryAndCollectionsDemos.describeResult(
                        new MemoryAndCollectionsDemos.LookupResult.Error<String>("k2", "timeout")),
                "error formatting");
    }

    private static void immutableOrderEventDefensivelyCopiesItems() {
        List<String> mutable = new ArrayList<>(List.of("sku-1", "sku-2"));
        MemoryAndCollectionsDemos.ImmutableOrderEvent event =
                new MemoryAndCollectionsDemos.ImmutableOrderEvent("ord-1", "tenant-a", mutable);
        mutable.add("sku-3");
        assertEquals(2, event.itemIds().size(), "mutating caller list must not affect record");
        assertThrows(UnsupportedOperationException.class, () -> event.itemIds().add("sku-4"));
    }

    private static void immutableOrderEventRejectsBlankOrEmptyInputs() {
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryAndCollectionsDemos.ImmutableOrderEvent(" ", "tenant-a", List.of("sku-1")));
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryAndCollectionsDemos.ImmutableOrderEvent("ord-1", "", List.of("sku-1")));
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryAndCollectionsDemos.ImmutableOrderEvent("ord-1", "tenant-a", List.of()));
    }

    private static void collidingComparableKeysPreserveLookupCorrectness() {
        // Insert enough colliding keys to exceed HashMap's treeify threshold (8) and min table capacity (64).
        Map<MemoryAndCollectionsDemos.CollidingComparableKey, Integer> map = new HashMap<>(128);
        for (int i = 0; i < 64; i++) {
            map.put(new MemoryAndCollectionsDemos.CollidingComparableKey(i), i * 10);
        }
        assertEquals(64, map.size(), "all 64 colliding keys must coexist");
        for (int i = 0; i < 64; i++) {
            assertEquals(i * 10, map.get(new MemoryAndCollectionsDemos.CollidingComparableKey(i)),
                    "lookup must return exact value for key " + i);
        }
    }

    @FunctionalInterface
    private interface TestCase {
        void execute() throws Exception;
    }

    private static void run(String name, TestCase test) {
        try {
            test.execute();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("[FAIL] " + name + " -> " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertThrows(Class<? extends Throwable> expectedType, TestCase action) {
        try {
            action.execute();
        } catch (Throwable t) {
            if (expectedType.isInstance(t)) {
                return;
            }
            throw new AssertionError("Expected " + expectedType.getSimpleName()
                    + " but got " + t.getClass().getSimpleName(), t);
        }
        throw new AssertionError("Expected " + expectedType.getSimpleName() + " to be thrown");
    }
}
