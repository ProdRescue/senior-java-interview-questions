# 02. Concurrency, the Java Memory Model, and Virtual Threads

Ten Senior and Staff interview questions covering visibility, happens-before guarantees, lock contention, and Java 21 Virtual Threads. Runnable demonstrations and unit tests for these patterns live in [`ConcurrencyDemos.java`](../code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java) and [`JavaInterviewDemosTest.java`](../code/src/test/java/dev/prodrescue/java21/JavaInterviewDemosTest.java).

---

## Q11. Explain the Java Memory Model (JMM) and "happens-before" without hand-waving.

**Weak answer:**
"The JMM says threads have local caches, so you need `volatile` or `synchronized` to flush values to main memory."

**Senior answer:**
The JMM is a formal specification of which writes a read is legally allowed to observe in the presence of compiler reorderings, CPU store buffers, and cache hierarchies. A happens-before edge (`A -> B`) guarantees both visibility (effects of `A` are visible to `B`) and ordering (`A` is not reordered after `B`). Core happens-before rules include: program order within a single thread, monitor unlock happens-before a subsequent lock of the same monitor, a write to a `volatile` field happens-before every subsequent read of that same field, `Thread.start()` happens-before actions in the started thread, and thread termination happens-before `Thread.join()` returning. Happens-before is transitive.

**Staff answer:**
Thinking purely in terms of "flushing CPU caches" leads to bugs because JIT compiler optimizations (hoisting a non-volatile loop flag into a register so a worker thread loops forever) break unsynchronized code even on cache-coherent x86 hardware. Also remember what happens-before does *not* give you: `volatile` guarantees visibility and ordering (including piggybacking visibility of prior non-volatile writes before the volatile write), but it does not make compound read-modify-write operations like `count++` atomic. Furthermore, `final` fields have special freeze semantics in the JMM: if an object is safely constructed without leaking `this` from the constructor, other threads see the initialized `final` fields even without external synchronization.

**Interviewer follow-ups:**
1. Why is Double-Checked Locking broken in Java if the singleton field is not `volatile`? (Instruction reordering can publish a non-null reference to a partially constructed object before its constructor finishes.)
2. Does a `volatile` write make *earlier* non-volatile writes visible to another thread that reads that `volatile`? (Yes, by transitivity of program order + volatile happens-before.)

---

## Q12. Compare `volatile`, `AtomicLong`, `LongAdder`, and `VarHandle`. When do you pick each?

**Weak answer:**
"`volatile` is for flags, `AtomicLong` is thread-safe, and `LongAdder` is a newer version of `AtomicLong`."

**Senior answer:**
- `volatile`: guarantees visibility and ordering for single reads/writes. Use for status flags or publishing immutable object references.
- `AtomicLong`: uses hardware Compare-And-Swap (CAS) loops for atomic read-modify-write operations (`incrementAndGet`, `compareAndSet`). Great for low-to-moderate contention or when you need an exact atomic sequence number.
- `LongAdder`: spreads updates across an array of striped cells under contention so threads stop fighting over one cache line, then sums cells on `sum()`. See `StripedCounter` in [`ConcurrencyDemos.java`](../code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java).
- `VarHandle` (Java 9+): low-level, zero-allocation replacement for `sun.misc.Unsafe` field operations, offering finer memory ordering modes (`getOpaque`, `getAcquire` / `setRelease`, `getVolatile`) without wrapping a field in an `AtomicReference` object.

**Staff answer:**
Under heavy multi-core write contention (such as request metrics or rate-limiter counters), `AtomicLong` suffers severe cache-line bouncing (MESI invalidation storms) because every core invalidates the same 64-byte cache line on every CAS retry. `LongAdder` avoids that bottleneck by striping cells with `@Contended` padding to prevent false sharing, trading exact point-in-time read consistency (its `sum()` is not a linearizable snapshot during concurrent updates) and slightly higher memory for dramatically higher write throughput. Reach for `VarHandle` in library or high-frequency data-structure code when eliminating the extra object header of `Atomic*` wrappers or weakening memory barriers (acquire/release instead of full sequential consistency) measurably improves throughput.

**Interviewer follow-ups:**
1. Why should you never use `LongAdder` to generate unique monotonic IDs? (`sum()` is not atomic with `increment()`, so two callers can observe the same sum.)
2. What is false sharing, and how does `@jdk.internal.vm.annotation.Contended` mitigate it?

---

## Q13. How do Java 21 Virtual Threads work under the hood, and when do they *not* help?

**Weak answer:**
"Virtual threads are lightweight threads that make Java code run much faster."

**Senior answer:**
Virtual threads (JEP 444) are user-mode threads managed by the JVM rather than the OS kernel. They are multiplexed (M:N) onto a small pool of carrier platform threads (a FIFO `ForkJoinPool` sized by default to `Runtime.getRuntime().availableProcessors()`). When a virtual thread hits a JDK-aware blocking operation (socket I/O, `Thread.sleep`, `ReentrantLock`, `BlockingQueue`), the JVM unmounts its continuation (copying its stack frames to the Java heap) and frees the carrier thread to run another virtual thread. They dramatically increase *throughput* for high-concurrency blocking I/O workloads (demonstrated in `runVirtualThreadsFanOut` in [`ConcurrencyDemos.java`](../code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java)), not single-task latency.

**Staff answer:**
Virtual threads do not help CPU-bound workloads; running 10,000 CPU-heavy virtual threads on 8 cores only adds scheduling overhead without increasing compute capacity. Worse, they can *create* outages if you migrate blindly:
- **Downstream saturation:** Previously, a 200-thread Tomcat pool accidentally acted as a concurrency cap protecting your database or downstream API. With virtual threads, 10,000 concurrent requests can slam HikariCP or a downstream service simultaneously unless you enforce explicit concurrency limits with a `Semaphore` or bulkhead.
- **Carrier pinning** (see Q14).
- **Memory footprint of `ThreadLocal`** (see Q15).
Never pool virtual threads. Create one virtual thread per task (`Executors.newVirtualThreadPerTaskExecutor()`) and use semaphores to bound access to scarce resources.

**Interviewer follow-ups:**
1. Where does a parked virtual thread's stack live? (In the Java heap as chunk objects, resized dynamically.)
2. Why is pooling virtual threads an anti-pattern? (They are cheap to create and meant to represent a single task's lifecycle; pooling leaks thread-local state and defeats the model.)

---

## Q14. What is virtual thread carrier pinning in Java 21, and how do you detect and fix it?

**Weak answer:**
"Pinning happens when a virtual thread gets stuck on a CPU core."

**Senior answer:**
In Java 21, a virtual thread is pinned to its carrier platform thread in two cases: when it executes code inside a `synchronized` block or method, or when it calls a native method / Foreign Function Interface (FFI) frame. While pinned, if the virtual thread blocks on I/O or lock contention, it cannot unmount, so it occupies the carrier platform thread for the entire wait. If enough virtual threads pin simultaneously, all carrier threads stall and the service freezes even though CPU usage is near 0%.

**Staff answer:**
Pinning is only dangerous when it wraps a *long or frequent blocking operation* (network calls, JDBC queries, waiting on a lock held across I/O); short, in-memory `synchronized` blocks that do not block are generally fine. To detect pinning in Java 21:
- Enable `-Djdk.tracePinnedThreads=full` (or `short`) in staging or load tests, or better yet in production, monitor the JFR event `jdk.VirtualThreadPinned` (which fires when a pinned wait exceeds a threshold, default 20 ms).
- Replace `synchronized` around blocking I/O or long waits with `java.util.concurrent.locks.ReentrantLock` (as shown in `NonPinningGuard` in [`ConcurrencyDemos.java`](../code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java)).
- Audit third-party libraries (older JDBC drivers, logging appenders, HTTP clients) that use `synchronized` internally around socket reads/writes, and upgrade to virtual-thread-friendly versions. (Note: later JDKs via JEP 491 address `synchronized` pinning, but Java 21 LTS teams must still guard against it.)

**Interviewer follow-ups:**
1. Why is `jdk.VirtualThreadPinned` in JFR safer for production than `-Djdk.tracePinnedThreads=full`? (`tracePinnedThreads` prints stack traces to stdout synchronously and can itself contend on `System.out`'s synchronized lock.)
2. Does `Object.wait()` inside `synchronized` pin in Java 21? (Yes.)

---

## Q15. Why is `ThreadLocal` dangerous with both platform thread pools and Virtual Threads?

**Weak answer:**
"`ThreadLocal` can leak memory if you forget to call `remove()`."

**Senior answer:**
With pooled platform threads (Tomcat, ForkJoinPool, custom executors), threads live for the lifetime of the JVM. Because each `Thread` holds a `ThreadLocalMap` whose entries keep strong references to the *value* (even though keys are weak references), forgetting `remove()` causes two distinct failures: memory leaks (retained request context or large objects) and cross-request data corruption (Request B reads Request A's tenant ID or security context). With Virtual Threads, there is a second problem: if you use `ThreadLocal` to cache expensive objects (like `SimpleDateFormat` or 1 MB buffers) across 50,000 virtual threads, you allocate 50,000 copies and blow up the heap.

**Staff answer:**
In Java 21, audit every `ThreadLocal` usage into two buckets:
1. **Context propagation** (trace IDs, tenant IDs, auth principals): always bind and clean up inside `try / finally`, and evaluate `ScopedValue` (preview in Java 21, finalized in later releases) which provides immutable, lexically scoped context inheritance without manual cleanup or mutable leaks.
2. **Object pooling / caching** (formatters, byte buffers): do *not* use `ThreadLocal` with virtual threads. Either replace with stateless thread-safe alternatives (`DateTimeFormatter` instead of `SimpleDateFormat`), or use a bounded shared pool if allocation cost is actually proven by profiling.
Also remember that `InheritableThreadLocal` copies parent values on child thread creation, which becomes expensive and error-prone when fanning out thousands of virtual threads.

**Interviewer follow-ups:**
1. Why does `ThreadLocalMap` use `WeakReference` for the key instead of the value? (So that if the `ThreadLocal` instance itself is no longer referenced, the key can be collected, though the value remains until the map cleans stale slots.)
2. How does `ScopedValue` improve on `ThreadLocal` for structured fan-out? (Immutable binding, bounded lifetime, and O(1) sharing with child virtual threads without copying.)

---

## Q16. How do you prevent deadlocks in Java, and how do you diagnose one in a live service?

**Weak answer:**
"Avoid nested locks, and if it deadlocks, restart the server."

**Senior answer:**
A deadlock requires all four Coffman conditions: mutual exclusion, hold and wait, no preemption, and circular wait. The most practical way to break circular wait in Java is **strict global lock ordering**: whenever a code path needs multiple locks (such as transferring money between two accounts), always acquire them in a canonical order (for example, ascending account ID, as implemented in `transferDeadlockFree` in [`ConcurrencyDemos.java`](../code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java)). Alternatively, use `ReentrantLock.tryLock(timeout, unit)` with backoff to avoid waiting indefinitely.

**Staff answer:**
Lock-ordering deadlocks are easy to spot, but production Java services more often hit **thread-pool starvation deadlocks** (a task running inside a fixed pool submits a subtask to the *same* pool and blocks on `future.get()`, filling every worker with waiting parents so no child can ever run). For live diagnosis before restarting:
1. Run `jcmd <pid> Thread.print` (or `jcmd <pid> Thread.dump_to_file -format=json` for virtual threads, which `jstack` does not list completely).
2. JVM thread dumps explicitly report Java-level monitor and `ReentrantLock` deadlocks at the bottom, showing the exact cycle of threads and lock IDs.
3. For pool starvation, look for all pool threads parked in `FutureTask.get` or `CompletableFuture.join` with an empty runnable queue or non-empty work queue.
Fix pool starvation by separating parent and child executors, composing asynchronously with `CompletableFuture.thenCompose`, or moving blocking coordination to virtual threads.

**Interviewer follow-ups:**
1. What if two objects have the same `System.identityHashCode` when ordering locks by hash? (Add a global tie-breaker lock so the rare hash collision remains deadlock-free.)
2. Why does `jstack` miss parked virtual threads in Java 21? (Virtual threads are not OS threads; use `jcmd <pid> Thread.dump_to_file` to inspect them.)

---

## Q17. `ReentrantLock` vs `synchronized`: when does `ReentrantLock` genuinely win?

**Weak answer:**
"`ReentrantLock` is faster than `synchronized` and has more features."

**Senior answer:**
In modern HotSpot, uncontended `synchronized` and `ReentrantLock` have very similar performance. Choose `ReentrantLock` when you specifically need one of its capabilities:
- Interruptible lock acquisition (`lockInterruptibly()`) so threads can respond to cancellation/shutdown.
- Timed acquisition (`tryLock(timeout, unit)`) for deadlock avoidance or fail-fast load shedding.
- Multiple `Condition` queues per lock (for example, separate `notEmpty` and `notFull` waiters in a bounded queue).
- Optional fairness (`new ReentrantLock(true)`) to prevent starvation under heavy contention.
- Avoiding Java 21 virtual thread carrier pinning when the critical section contains blocking operations.

**Staff answer:**
Two subtleties separate Senior from Staff here. First, `new ReentrantLock(true)` (fair mode) can slash throughput dramatically because it forces a context switch to the next queued thread instead of letting a hot running thread "barge" into the lock; only enable fairness when tail-latency starvation is measured and unacceptable. Second, `synchronized` is safer by default because the JVM guarantees unlock on any exit path, whereas `ReentrantLock` requires strict `lock(); try { ... } finally { unlock(); }` discipline (calling `lock()` *outside* the `try` block so a failure to acquire does not trigger an `IllegalMonitorStateException` in `finally`).

**Interviewer follow-ups:**
1. When would you use `StampedLock` over `ReentrantReadWriteLock`? (Read-heavy workloads where optimistic reads (`tryOptimisticRead()`) avoid write-to-cache-line contention on the reader count; note `StampedLock` is not reentrant.)
2. What happened to biased locking in Java 21? (Deprecated in Java 15 and disabled by default because modern atomic instructions and lock contention patterns made its revocation safepoint cost outweigh the benefit.)

---

## Q18. What is `CompletableFuture`'s hidden trap with `ForkJoinPool.commonPool()`?

**Weak answer:**
"`CompletableFuture.supplyAsync` runs work in the background so your main thread doesn't block."

**Senior answer:**
Calling `CompletableFuture.supplyAsync(supplier)` without an explicit `Executor` submits work to `ForkJoinPool.commonPool()`, which is sized to `availableProcessors() - 1` and designed for short, CPU-bound tasks. If you run blocking HTTP calls, JDBC queries, or `Thread.sleep` inside `commonPool`, you starve every other feature in the JVM that shares it, including parallel streams and other `CompletableFuture` chains.

**Staff answer:**
The trap goes one level deeper: even if you pass a custom executor to `supplyAsync(fn, ioExecutor)`, chaining `.thenApply(nextFn)` (without `Async`) runs `nextFn` either on the completing thread *or* on the calling thread if the future already completed. Meanwhile, `.thenApplyAsync(nextFn)` without an executor silently falls back to `ForkJoinPool.commonPool()`. In production services:
- Always pass an explicit, named, bounded executor (or a virtual-thread executor for blocking I/O) to every `*Async` stage.
- Always attach timeouts (`.orTimeout(duration)` or `.completeOnTimeout(...)`) so a hung downstream call does not leak pending futures forever.
- Handle exceptions explicitly with `.handle` or `.exceptionally`, remembering that `CompletionException` wraps the underlying cause.

**Interviewer follow-ups:**
1. What is the difference between `thenApply` and `thenCompose`? (`thenApply` maps a value `T -> U`; `thenCompose` flattens a nested `T -> CompletableFuture<U>`, like `flatMap`.)
2. What happens if `CompletableFuture.allOf(f1, f2, f3)` sees `f1` fail immediately while `f2` takes 30 seconds? (`allOf` still waits for all futures to complete before completing exceptionally; if you want fail-fast cancellation, you need structured concurrency or explicit cancellation wiring.)

---

## Q19. How does Java 21 Structured Concurrency (`StructuredTaskScope`) fix thread leaks and orphan tasks?

**Weak answer:**
"It makes writing multithreaded code cleaner by using try-with-resources."

**Senior answer:**
With unstructured `ExecutorService` fan-out, if you submit tasks A and B to build a response and task A fails after 5 ms while task B takes 10 seconds, task B keeps running as an orphan, burning CPU, DB connections, and memory even though nobody will ever read its result. `StructuredTaskScope` (preview in Java 21, JEP 453) ties child virtual thread lifetimes to a lexical `try-with-resources` block: `ShutdownOnFailure` cancels sibling tasks as soon as any subtask fails, and `ShutdownOnSuccess` cancels remaining tasks as soon as the first succeeds.

**Staff answer:**
Structured concurrency is not just syntactic sugar; it enforces three operational invariants:
1. **Bounded lifetime:** Control cannot leave the `try` block until all child tasks have completed or been cancelled and joined, eliminating fire-and-forget thread leaks.
2. **Error propagation and cancellation propagation:** Cancelling the parent thread interrupts all active subtasks automatically, which only works properly if your subtasks actually respect `InterruptedException` and close blocking I/O channels on interrupt.
3. **Observability:** Thread dumps (`jcmd <pid> Thread.dump_to_file -format=json`) display the parent-child tree hierarchy of tasks, making it immediately obvious which request owns which blocked virtual threads.
If you cannot enable `--enable-preview` in production on Java 21 LTS, mirror the same discipline manually: always cancel remaining `Future`s in a `finally` block and enforce deadlines.

**Interviewer follow-ups:**
1. What happens if a subtask inside `StructuredTaskScope` swallows `InterruptedException` without restoring interrupt status? (Cancellation stalls and `scope.close()` blocks until the subtask finishes.)
2. Why does `StructuredTaskScope` pair naturally with virtual threads rather than fixed platform pools? (Each subtask gets its own lightweight thread with clear parent ownership and no pool-starvation deadlock.)

---

## Q20. Explain `ThreadPoolExecutor` queue sizing, rejection policies, and why `Executors.newFixedThreadPool` can OOM your service.

**Weak answer:**
"`newFixedThreadPool` limits the number of threads so it protects your server from running out of memory."

**Senior answer:**
`Executors.newFixedThreadPool(n)` uses an *unbounded* `LinkedBlockingQueue` (capacity `Integer.MAX_VALUE`). If downstream latency spikes and tasks arrive faster than `n` threads can finish them, the queue grows without bound, causing request latency to skyrocket into minutes and eventually crashing the JVM with `OutOfMemoryError`. Similarly, `Executors.newCachedThreadPool()` has a synchronous queue and unbounded max threads (`Integer.MAX_VALUE`), which can spawn thousands of platform threads and exhaust OS memory or thread limits.

**Staff answer:**
In production, construct `ThreadPoolExecutor` explicitly with:
- Named threads (via a custom `ThreadFactory`) so thread dumps and metrics identify the pool instantly.
- A **bounded** queue sized to absorb brief bursts without turning into a multi-minute latency buffer (remember Little's Law: if queue depth is 10,000 and throughput is 100 req/s, the tail task waits 100 seconds before even starting).
- An intentional `RejectedExecutionHandler`: `AbortPolicy` (fail fast with HTTP 429/503 and increment a rejection metric) is usually safer than `CallerRunsPolicy` when the caller is an event-loop or HTTP acceptor thread (blocking a Netty I/O thread via `CallerRunsPolicy` stalls the entire event loop).
- Also know the classic `ThreadPoolExecutor` quirk: it only scales threads above `corePoolSize` toward `maximumPoolSize` *after* the work queue is completely full.

**Interviewer follow-ups:**
1. If you configure `corePoolSize=4`, `maximumPoolSize=32`, and `ArrayBlockingQueue(1000)`, when will thread #5 be created? (Only after 1,000 tasks are sitting in the queue.)
2. Which metrics should every custom thread pool export? (Active threads, queue depth, task wait time in queue, task execution time, and rejected task count.)
