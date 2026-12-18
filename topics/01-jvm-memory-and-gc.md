# 01. JVM Memory, Allocation, and Garbage Collection

Ten Senior and Staff interview questions on how HotSpot actually allocates memory, runs safepoints, and collects garbage in Java 21. Each question contrasts a weak answer against Senior and Staff depth and lists the follow-ups interviewers use to test whether you have debugged real heap and GC incidents.

---

## Q1. G1GC vs ZGC vs Generational ZGC in Java 21: how do you pick?

**Weak answer:**
"ZGC has shorter pauses than G1GC, so we should always enable ZGC in production for better performance."

**Senior answer:**
G1GC is the default in Java 21 and targets a balance between throughput and predictable pause times (default `-XX:MaxGCPauseMillis=200`). It is generational and region-based, performing stop-the-world (STW) evacuation pauses for young and mixed collections. ZGC does concurrent marking and concurrent relocation using colored pointers and load barriers, keeping STW pauses sub-millisecond regardless of heap size. Java 21 introduced Generational ZGC (`-XX:+UseZGC -XX:+ZGenerational`), which separates young and old objects so ZGC no longer burns excess CPU and heap headroom scanning short-lived allocations.

**Staff answer:**
Choosing a collector is a latency vs throughput vs memory-headroom trade-off. Non-generational ZGC often needed 2x to 3x the live-set size to avoid allocation stalls under high allocation rates; Generational ZGC narrows that gap substantially, but load barriers still cost measurable CPU (often 5% to 15% throughput overhead on allocation-heavy workloads). Use G1GC when p99 pause targets of 20 to 100 ms are acceptable and you want maximum throughput per core or tight container memory budgets. Move to Generational ZGC when p99.9 latency budgets are under 10 ms, heaps are large (tens of gigabytes), and you have measured GC pauses as the actual tail-latency contributor via `-Xlog:gc*` and JFR rather than guessing.

**Interviewer follow-ups:**
1. What happens in ZGC when application threads allocate faster than the GC can reclaim memory? (Allocation stall: mutator threads block until the cycle frees pages.)
2. Why did G1GC hit a Full GC even though total heap usage was only 70%? (Evacuation failure / to-space exhausted, often driven by humongous allocations or premature promotion.)
3. Which exact GC logs or JFR events would you inspect before switching collectors?

---

## Q2. What is a humongous allocation in G1GC, and how does it cause production outages?

**Weak answer:**
"It is a very large object that takes up a lot of memory and triggers a garbage collection."

**Senior answer:**
In G1GC, the heap is divided into equal-sized regions (1 MB to 32 MB, chosen ergonomically from heap size unless set with `-XX:G1HeapRegionSize`). Any object larger than 50% of a single region is classified as humongous and allocated directly in contiguous Old Generation regions, bypassing Eden and TLABs. Because it needs contiguous regions and lives in Old Gen, frequent humongous allocations fragment the heap and trigger premature concurrent marking cycles or Full GCs.

**Staff answer:**
Humongous allocations are a classic hidden killer in services that serialize large JSON payloads, buffer whole HTTP responses in `byte[]`, or resize big `ArrayList` / `ByteArrayOutputStream` instances. Even if the object is short-lived, a 2.1 MB `byte[]` on a 4 MB region heap consumes an entire 4 MB region (wasting almost half of it as internal fragmentation). While G1GC can reclaim some humongous objects during young pauses (eager reclamation), that only works if there are no incoming references from remembered sets. The fix is usually two-fold: eliminate the oversized allocation by streaming payloads or pooling fixed chunks, and if large buffers are genuinely unavoidable, increase `-XX:G1HeapRegionSize` (power of two, up to 32 MB) so common buffers drop below the 50% threshold.

**Interviewer follow-ups:**
1. How do you spot humongous allocations in Java 21 GC logs? (Look for `Humongous regions` in `-Xlog:gc+heap=info` and `G1 Humongous Allocation` causes.)
2. Why does a `ByteArrayOutputStream` that grows to 3 MB trigger multiple humongous allocations? (Array doubling copies into progressively larger contiguous arrays.)

---

## Q3. Your Java container is OOMKilled by Kubernetes (exit code 137), yet the JVM heap was only 60% full. What happened?

**Weak answer:**
"There must be a memory leak in the heap or Kubernetes has a bug reporting memory usage."

**Senior answer:**
The JVM heap (`-Xmx`) is only one slice of the process's resident set size (RSS). The Linux kernel OOM killer terminates the container when total cgroup memory (heap + Metaspace + thread stacks + direct byte buffers + JIT code cache + GC internal structures + JNI/native libraries) exceeds the container memory limit. A common culprit is setting `-Xmx` to 85% or 90% of the container limit, leaving no room for off-heap memory.

**Staff answer:**
Treat container OOMKill as a native memory investigation, not a heap dump exercise. Start by checking `-XX:NativeMemoryTracking=summary` (and `jcmd <pid> VM.native_memory summary.diff` in staging or a canary pod) alongside cgroup memory stats (`memory.current`, `memory.stat` for anon vs file page cache). Typical root causes in Java 21 services:
- Unbounded `ByteBuffer.allocateDirect` (Netty, gRPC, NIO) without capping `-XX:MaxDirectMemorySize`.
- Thread explosion: 1,500 platform threads at 1 MB stack each reserves significant virtual and committed stack memory.
- Metaspace growth from dynamic proxy or classloader leaks (missing `-XX:MaxMetaspaceSize`).
- glibc `malloc` arena fragmentation under high native allocation concurrency (sometimes mitigated by tuning `MALLOC_ARENA_MAX=2` or switching to jemalloc after profiling).
- Size `-Xmx` to roughly 50% to 70% of the container limit depending on direct buffer and Metaspace footprint, and verify with `-XX:+PrintFlagsFinal` that the JVM reads container limits correctly (`UseContainerSupport`).

**Interviewer follow-ups:**
1. Why doesn't `-XX:+HeapDumpOnOutOfMemoryError` produce a file when Kubernetes sends SIGKILL (137)? (Because the kernel killed the process; the JVM never threw `OutOfMemoryError`.)
2. How does `-XX:MaxRAMPercentage` behave differently from setting `-Xmx` explicitly?

---

## Q4. Explain TLABs (Thread-Local Allocation Buffers) and why object allocation in Java is fast.

**Weak answer:**
"Java uses a garbage collector so allocating objects with `new` is fast because it puts them in Eden."

**Senior answer:**
If every thread allocated from a shared Eden pointer, every `new` would require an atomic CAS or lock, creating massive contention. Instead, each thread receives a private slice of Eden called a TLAB. Allocating inside a TLAB is a single pointer bump (compare remaining space, add object size, zero memory), costing only a handful of CPU instructions with zero cross-thread synchronization. Synchronization only happens when a thread exhausts its TLAB and requests a new one from Eden.

**Staff answer:**
TLAB sizing is adaptive (`-XX:+ResizeTLAB` is on by default): HotSpot tracks each thread's allocation rate and grows or shrinks its TLAB to keep refill overhead low without wasting Eden space at the end of a young GC. When an allocation is too large for the remaining TLAB space, HotSpot decides based on `TLABWasteLimitPercent` whether to allocate directly in shared Eden (slow path) or retire the current TLAB and grab a fresh one. In JFR, `jdk.ObjectAllocationInNewTLAB` and `jdk.ObjectAllocationOutsideTLAB` are your primary signals for finding hot allocation paths; high `OutsideTLAB` events often indicate oversized arrays or poorly tuned allocation patterns causing Eden contention.

**Interviewer follow-ups:**
1. What happens to the unused space at the end of a retired TLAB? (HotSpot fills it with a dummy filler object so heap walks remain parseable.)
2. Can Escape Analysis eliminate even a TLAB allocation? (Yes, via scalar replacement.)

---

## Q5. What is Escape Analysis and Scalar Replacement, and when does it fail to kick in?

**Weak answer:**
"Escape Analysis lets the JVM put objects on the stack instead of the heap."

**Senior answer:**
HotSpot's C2 JIT compiler analyzes whether an allocated object's reference can be observed outside the allocating method or thread (NoEscape, ArgEscape, GlobalEscape). For NoEscape objects, C2 does not literally allocate a full object header on the stack; it performs scalar replacement, exploding the object's fields into local variables (registers or stack slots) and eliminating the heap allocation and object header altogether. It can also eliminate locks (`-XX:+EliminateLocks`) on non-escaping monitors.

**Staff answer:**
Scalar replacement is fragile and depends heavily on inlining. If a method is too large to inline (exceeding `FreqInlineSize` / `MaxInlineSize`), or if a call site is megamorphic (3+ concrete implementations), C2 cannot prove the reference does not escape and falls back to heap allocation. Passing an object into a `Optional`, a lambda that captures and escapes, or storing it into an array or field breaks NoEscape. Even conditional branches that merge an object reference with an escaping reference can defeat scalar replacement. Never assume C2 eliminated an allocation in a hot loop; verify with JMH (`-prof gc`) or JFR allocation profiling.

**Interviewer follow-ups:**
1. Why can adding a single third implementation of an interface suddenly increase GC allocation rate? (The call site shifts from bimorphic to megamorphic, preventing inlining and breaking escape analysis.)
2. Does Escape Analysis work in C1 (tiered level 1 to 3) or only in C2? (Only C2.)

---

## Q6. What are JVM safepoints and time-to-safepoint (TTSP) pauses?

**Weak answer:**
"Safepoints are when the garbage collector stops the world to clean up memory."

**Senior answer:**
A safepoint is a point in execution where a thread's state (registers, stack maps, object references) is fully known to the JVM so runtime operations can safely inspect or modify the heap. Safepoints are triggered not only by GC pauses, but also by JIT deoptimization, thread dumps, heap dumps, and class redefinition. Threads check a safepoint poll page at method exits and non-counted loop back-edges.

**Staff answer:**
Time-to-safepoint (TTSP) is the delay between the VM thread requesting a global safepoint and the last mutator thread reaching its poll. A single stalled thread freezes every other thread that already parked at the safepoint. Classic TTSP culprits:
- Long counted `int` loops without safepoint polls (HotSpot historically omitted polls on counted `int` loops; loop strip mining mitigates this in modern JDKs, but huge `System.arraycopy` or JNI calls still block).
- Memory-mapped file (`MappedByteBuffer`) page faults stalling inside the kernel while the thread is marked in-Java rather than in-native.
- Disk I/O stalls on the same host causing page-in delays during safepoint poll checks.
Modern HotSpot also uses Thread-Local Handshakes (JEP 312) to pause individual threads (for example, for stack walking or lock inspection) without forcing a global stop-the-world safepoint. Enable `-Xlog:safepoint=info` to separate TTSP (`Reaching safepoint`) from actual VM operation time.

**Interviewer follow-ups:**
1. How can a thread running native JNI code not block a safepoint? (Its state is `_thread_in_native`, so the VM considers it already at a safepoint until it tries to transition back to Java.)
2. What is the difference between a global safepoint and a thread-local handshake?

---

## Q7. How do you distinguish a real heap memory leak from high allocation rate or undersized heap?

**Weak answer:**
"Take a heap dump and see which class uses the most memory."

**Senior answer:**
Look at live-set memory after Full GC or Old Gen occupancy after concurrent marking cycles over time. A high allocation rate creates a steep sawtooth pattern in Young Gen, but post-GC Old Gen usage returns to a flat baseline. A real memory leak shows a monotonically rising post-GC Old Gen floor until the JVM spends most of its CPU in GC (`GC overhead limit exceeded`) or throws `OutOfMemoryError: Java heap space`.

**Staff answer:**
Taking a heap dump on a 32 GB production heap can freeze the service for tens of seconds, so escalate in stages:
1. Check GC logs (`-Xlog:gc*`) or Prometheus JVM metrics (`jvm_memory_used_bytes{area="heap"}` post-GC floor and `jvm_gc_pause_seconds`).
2. Attach JFR (`jcmd <pid> JFR.start settings=profile`) or inspect the live class histogram (`jcmd <pid> GC.class_histogram`) on one canary instance before pulling a full heap dump.
3. If you take a heap dump, drain traffic from that pod first (remove from readiness probe) so the STW dump pause does not drop customer requests.
4. In Eclipse MAT, check the Dominator Tree (retained heap, not shallow heap) and trace "Path to GC Roots (excluding weak/soft/phantom references)". Common culprits are unbounded caches (see `BoundedLruCache` in [`MemoryAndCollectionsDemos.java`](../code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java)), static collections, uncleaned `ThreadLocal` values in pooled threads, and listener/callback registries that never unregister.

**Interviewer follow-ups:**
1. What is the difference between shallow heap and retained heap?
2. Why might `jmap -histo:live` itself cause a latency spike in production? (The `:live` flag forces a Full STW GC.)

---

## Q8. Explain Metaspace leaks vs Heap leaks. How do classes get unloaded?

**Weak answer:**
"Metaspace replaced PermGen in Java 8 and grows automatically so you do not get OutOfMemoryError anymore."

**Senior answer:**
Metaspace stores class metadata (method bytecode, constant pools, field descriptors) in native memory rather than the Java heap. Because it defaults to unbounded growth up to available OS memory, an uncapped Metaspace leak will trigger a Linux OOMKill before the JVM throws `OutOfMemoryError: Metaspace`. A class is eligible for unloading only when all three conditions hold: no live instances of the class exist, no live references to its `java.lang.Class` object exist, and its defining `ClassLoader` itself is unreachable.

**Staff answer:**
Because unloading happens at the `ClassLoader` granularity, a single leaked reference to one class or thread context classloader pins every class loaded by that loader. Typical causes in backend Java services include dynamic proxy generation per request (misconfigured Jackson/JAXB/Groovy/Nashorn/Spring Expression caches), OSGi or plugin hot-reloading, and JDBC drivers registered in `DriverManager` from a child classloader. Always set `-XX:MaxMetaspaceSize` to fail fast with a clear JVM error instead of letting the kernel silently OOMKill the container, and monitor `jvm_classes_loaded_classes` alongside `Metaspace` committed bytes.

**Interviewer follow-ups:**
1. Where do static fields and interned strings live in Java 21: Heap or Metaspace? (Heap; they moved out of PermGen in Java 7/8.)
2. How do you find which classloader is leaking? (`jcmd <pid> VM.classloaders` and Eclipse MAT's Duplicate Classes / ClassLoader Explorer.)

---

## Q9. Soft, Weak, and Phantom references: when would you actually use each in production?

**Weak answer:**
"Weak references are collected immediately and Soft references stay around longer for caches."

**Senior answer:**
- `WeakReference`: does not prevent GC; cleared at the next GC cycle once no strong references remain. Useful for canonicalizing maps or associating metadata with objects without pinning their lifecycle (for example, `WeakHashMap` keyed by `Class` or thread).
- `SoftReference`: cleared by the GC only under memory pressure (controlled by `-XX:SoftRefLRUPolicyMSPerMB`).
- `PhantomReference`: `get()` always returns `null`; it is enqueued on a `ReferenceQueue` after the object is finalized/unreachable so you can run deterministic off-heap cleanup (this is how Java's `java.lang.ref.Cleaner` works).

**Staff answer:**
Avoid `SoftReference` for production caches. Under memory pressure, the GC clears soft references abruptly and unpredictably, often causing a cache stampede right when the system is already struggling, and soft references add reference-processing pause overhead during GC. Use an explicit size- and time-bounded cache like Caffeine (or a bounded LRU structure such as `BoundedLruCache` in [`MemoryAndCollectionsDemos.java`](../code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java)) so eviction is deterministic and observable. Never use `finalize()` (deprecated for removal): use `try-with-resources` (`AutoCloseable`) as the primary cleanup path and `Cleaner` (backed by `PhantomReference`) only as a safety net for native resources.

**Interviewer follow-ups:**
1. Why can `WeakHashMap` still leak memory if the value strongly references the key? (The strong reference from the value back to the key keeps the key reachable, defeating the weak key.)
2. How does `ReferenceQueue` processing show up in GC logs? (`Ref Proc` sub-phase during pauses.)

---

## Q10. How does compressed OOPs work, and what happens when your heap crosses 32 GB?

**Weak answer:**
"Compressed OOPs makes pointers smaller to save memory, and it stops working above 32 GB."

**Senior answer:**
On 64-bit JVMs, object references would normally take 8 bytes each, inflating heap usage and hurting CPU cache density. Because HotSpot aligns objects on 8-byte boundaries by default, the lowest 3 bits of every object address are zero. Compressed OOPs (`-XX:+UseCompressedOops`, enabled by default) stores 32-bit shifted offsets, addressing up to `2^32 * 8 bytes = 32 GB` of heap. Crossing 32 GB disables compressed OOPs and doubles every object reference to 8 bytes.

**Staff answer:**
Because reference size doubles the moment compressed OOPs turns off, a 33 GB heap often holds *fewer* live objects than a 31 GB heap and suffers worse L1/L2/L3 cache hit rates. In practice, the cutoff is slightly below 32 GB (commonly around 31 GB, depending on zero-based encoding and OS virtual address layout; check with `-XX:+PrintFlagsFinal` or `-Xlog:gc+heap+coops=info`). You should never size a heap in the "dead zone" between ~32 GB and ~48 GB: either stay under ~31 GB (often scaling horizontally with more pods) or jump high enough that the extra headroom outweighs the 64-bit pointer cost. Increasing `ObjectAlignmentInBytes=16` can extend compressed OOPs to 64 GB, but it increases per-object alignment padding and rarely beats horizontal scaling.

**Interviewer follow-ups:**
1. What is the difference between zero-based compressed OOPs and non-zero-based compressed OOPs? (Zero-based avoids adding a heap base register on every dereference, saving instructions.)
2. What about Compressed Class Pointers (`-XX:+UseCompressedClassPointers`)? (They remain enabled even when compressed OOPs is disabled, keeping the 4-byte klass pointer in the object header.)
