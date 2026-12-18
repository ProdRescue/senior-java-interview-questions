package dev.prodrescue.java21;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Runnable Java 21 concurrency demos referenced in topics/02-concurrency-and-virtual-threads.md.
 */
public final class ConcurrencyDemos {

    private ConcurrencyDemos() {
    }

    public record FanOutSummary(int completedTasks, int virtualThreadExecutions, long elapsedMillis) {
    }

    /**
     * Runs I/O-bound tasks on Java 21 virtual threads. Unlike a small fixed platform pool,
     * hundreds of concurrent blocking waits park cheaply without tying up OS threads.
     */
    public static FanOutSummary runVirtualThreadsFanOut(int taskCount, Duration simulatedWait)
            throws InterruptedException, ExecutionException {
        if (taskCount <= 0) {
            throw new IllegalArgumentException("taskCount must be positive");
        }
        Objects.requireNonNull(simulatedWait, "simulatedWait");

        long startNanos = System.nanoTime();
        AtomicInteger virtualCount = new AtomicInteger();
        List<Future<Integer>> futures = new ArrayList<>(taskCount);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < taskCount; i++) {
                final int id = i;
                futures.add(executor.submit(() -> {
                    if (Thread.currentThread().isVirtual()) {
                        virtualCount.incrementAndGet();
                    }
                    Thread.sleep(simulatedWait);
                    return id;
                }));
            }
            int completed = 0;
            for (Future<Integer> future : futures) {
                future.get();
                completed++;
            }
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new FanOutSummary(completed, virtualCount.get(), elapsedMillis);
        }
    }

    /**
     * Uses ReentrantLock instead of synchronized around blocking work so Java 21 virtual threads
     * can unmount from their carrier platform threads instead of pinning them.
     */
    public static final class NonPinningGuard {
        private final ReentrantLock lock = new ReentrantLock();
        private long guardedOperations = 0;

        public long executeGuarded(Callable<Long> work) throws Exception {
            Objects.requireNonNull(work, "work");
            lock.lock();
            try {
                long value = work.call();
                guardedOperations++;
                return value;
            } finally {
                lock.unlock();
            }
        }

        public long guardedOperations() {
            lock.lock();
            try {
                return guardedOperations;
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Thread-safe high-contention counter backed by LongAdder.
     * Under heavy write contention, striped cells avoid the CAS retry loop of a single AtomicLong.
     */
    public static final class StripedCounter {
        private final LongAdder adder = new LongAdder();

        public void increment() {
            adder.increment();
        }

        public long sum() {
            return adder.sum();
        }
    }

    /**
     * Deliberately unsynchronized counter used to contrast against atomic/locked counters.
     */
    public static final class UnsafeCounter {
        private int count = 0;

        public void increment() {
            count++;
        }

        public int value() {
            return count;
        }
    }

    /**
     * Account with an explicit ReentrantLock and canonical ID for deadlock-free lock ordering.
     */
    public static final class Account {
        private final long id;
        private final ReentrantLock lock = new ReentrantLock();
        private long balanceCents;

        public Account(long id, long initialBalanceCents) {
            if (initialBalanceCents < 0) {
                throw new IllegalArgumentException("initialBalanceCents cannot be negative");
            }
            this.id = id;
            this.balanceCents = initialBalanceCents;
        }

        public long id() {
            return id;
        }

        public long balanceCents() {
            lock.lock();
            try {
                return balanceCents;
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Transfers funds between two accounts without risking AB-BA deadlock by always acquiring
     * locks in ascending account ID order.
     */
    public static boolean transferDeadlockFree(Account from, Account to, long amountCents) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (amountCents <= 0) {
            throw new IllegalArgumentException("amountCents must be positive");
        }
        if (from.id == to.id) {
            return true;
        }

        Account first = from.id < to.id ? from : to;
        Account second = from.id < to.id ? to : from;

        first.lock.lock();
        try {
            second.lock.lock();
            try {
                if (from.balanceCents < amountCents) {
                    return false;
                }
                from.balanceCents -= amountCents;
                to.balanceCents += amountCents;
                return true;
            } finally {
                second.lock.unlock();
            }
        } finally {
            first.lock.unlock();
        }
    }

    /**
     * Runs opposing transfers across many threads simultaneously to verify lock ordering
     * completes cleanly and conserves total balance.
     */
    public static long runConcurrentTransfers(
            Account a, Account b, int workerPairs, int iterationsPerWorker, long amountCents)
            throws InterruptedException, ExecutionException {
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>(workerPairs * 2);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < workerPairs; i++) {
                futures.add(pool.submit(() -> {
                    awaitLatch(startGate);
                    for (int j = 0; j < iterationsPerWorker; j++) {
                        transferDeadlockFree(a, b, amountCents);
                    }
                }));
                futures.add(pool.submit(() -> {
                    awaitLatch(startGate);
                    for (int j = 0; j < iterationsPerWorker; j++) {
                        transferDeadlockFree(b, a, amountCents);
                    }
                }));
            }
            startGate.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }
        return a.balanceCents() + b.balanceCents();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for start gate", e);
        }
    }
}
