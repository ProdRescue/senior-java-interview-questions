# 03. Collections, Streams, and Java 21 Performance

Ten Senior and Staff interview questions on collection internals, hash collisions, concurrency traps in `java.util.concurrent`, stream overhead, and Java 21 language features. Runnable code for these topics lives in [`MemoryAndCollectionsDemos.java`](../code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java).

---

## Q21. How does `ConcurrentHashMap` work in Java 8 through Java 21, and why is `computeIfAbsent` tricky?

**Weak answer:**
"`ConcurrentHashMap` splits the map into 16 segments with separate locks so threads don't block each other."

**Senior answer:**
Segment locking was removed in Java 8. Modern `ConcurrentHashMap` uses a single `Node[]` table with lock-free CAS for inserting into empty bins, `volatile` reads for lock-free `get()`, and fine-grained `synchronized` locking on the **head node of each individual bin** for updates to existing bins. Like `HashMap`, a colliding bin converts from a linked list to a balanced red-black tree (`TreeBin`) once its length reaches 8 and the table capacity is at least 64. For atomic per-key initialization, `computeIfAbsent` locks the target bin while running the mapping function (demonstrated in `AtomicKeyLoader` in [`MemoryAndCollectionsDemos.java`](../code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java)).

**Staff answer:**
Two production pitfalls catch even experienced engineers with `ConcurrentHashMap`:
1. **Blocking or recursive `computeIfAbsent`:** Because `computeIfAbsent` holds a `synchronized` lock on the bin head, putting a slow network call or database query inside the lambda blocks every other thread whose key hashes to the same bin (and in Java 21, pins virtual threads!). Even worse, if the mapping function recursively updates another key on the same `ConcurrentHashMap`, it throws `IllegalStateException: Recursive update` or deadlocks on colliding bins. For expensive async loading, store a `CompletableFuture` or use Caffeine's `AsyncLoadingCache`.
2. **Compound check-then-act outside atomic methods:** Doing `if (!map.containsKey(k)) map.put(k, v)` is not atomic. Use `putIfAbsent`, `compute`, or `merge`. And remember `size()` uses striped counters (`CounterCell`, like `LongAdder`) so it is an estimate under concurrent modification, not a global snapshot.

**Interviewer follow-ups:**
1. Why does `ConcurrentHashMap` forbid `null` keys and `null` values when `HashMap` allows them? (In concurrent code, `get(k) == null` would be ambiguous between "key absent" and "key mapped to null", because you cannot reliably follow up with `containsKey(k)` atomically.)
2. How does `ConcurrentHashMap` resize without blocking the entire map? (Cooperative resizing: threads encountering a `ForwardingNode` help transfer buckets from the old table to the new table.)

---

## Q22. Explain `HashMap` treeification, hash collisions, and HashDoS attacks.

**Weak answer:**
"`HashMap` has O(1) lookups using `hashCode()` and handles collisions with a linked list."

**Senior answer:**
`HashMap` hashes keys, spreads the high bits into the low bits (`h ^ (h >>> 16)`) to reduce collisions on power-of-two table sizes, and maps to bucket `(n - 1) & hash`. If multiple keys land in the same bucket, lookup degrades from O(1) to O(k). Since Java 8, when a single bucket reaches `TREEIFY_THRESHOLD = 8` AND total table capacity is at least `MIN_TREEIFY_CAPACITY = 64` (otherwise it resizes first), `HashMap` converts that bucket into a red-black tree, bounding worst-case lookup to O(log k) (see `CollidingComparableKey` in [`MemoryAndCollectionsDemos.java`](../code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java)).

**Staff answer:**
Treeification mitigates HashDoS (an attacker sending thousands of HTTP parameters or JSON keys crafted to produce the same `String.hashCode()`), *especially* when keys implement `Comparable` (like `String`, `Integer`, `UUID`). If your custom key class does *not* implement `Comparable`, `HashMap` falls back to `System.identityHashCode` tie-breaking, which still helps but loses deterministic ordering. Also watch for two classic bugs in production code:
- **Mutating a key after inserting it into a `HashMap`:** Its `hashCode()` changes, so `get(key)` looks in the wrong bucket and returns `null` while the orphaned entry leaks memory forever. Always use immutable keys (like Java 21 `record` types).
- **Forgetting initial capacity:** Inserting 100,000 entries into `new HashMap<>()` triggers repeated rehashing and array allocations; use `HashMap.newHashMap(expectedSize)` (introduced in Java 19+) so Java computes the right initial capacity factoring in the 0.75 load factor.

**Interviewer follow-ups:**
1. Why is `UNTREEIFY_THRESHOLD = 6` instead of 8? (Hysteresis: prevents thrashing back and forth between list and tree when keys are repeatedly inserted and removed around 8.)
2. Why does `HashMap` always use power-of-two capacities? (So index calculation is a single bitwise AND `(n - 1) & hash` instead of expensive integer modulo.)

---

## Q23. When does `CopyOnWriteArrayList` shine, and how does it take down services when misused?

**Weak answer:**
"`CopyOnWriteArrayList` is a thread-safe `ArrayList` you can use whenever multiple threads share a list."

**Senior answer:**
`CopyOnWriteArrayList` backs itself with a `volatile Object[]` array. Every mutation (`add`, `set`, `remove`) acquires an internal lock, allocates a brand-new copy of the entire array, writes the change, and swaps the volatile reference. Reads and iterators are completely lock-free and never throw `ConcurrentModificationException` because each iterator traverses the immutable snapshot array from the moment the iterator was created.

**Staff answer:**
`CopyOnWriteArrayList` is designed strictly for **tiny, rarely mutated, heavily read** collections (like event listener registries or feature-flag observer lists with 10 elements that change once an hour and are read 100,000 times a second). Using it for a medium-to-large list that mutates frequently (for example, adding 10,000 items in a loop) turns O(n) into O(n^2) memory allocation and copying, triggering brutal young-GC churn and lock contention on the single write lock. For concurrent collections with frequent writes, use `ConcurrentLinkedQueue`, `ConcurrentHashMap.newKeySet()`, or an explicitly guarded collection.

**Interviewer follow-ups:**
1. Can you call `iterator.remove()` on a `CopyOnWriteArrayList` iterator? (No, it throws `UnsupportedOperationException` because the iterator walks a read-only snapshot.)
2. Why is `Collections.synchronizedList(new ArrayList<>())` still unsafe during iteration? (You must manually synchronize on the list wrapper around the entire iteration loop.)

---

## Q24. Why is `parallelStream()` almost always the wrong choice inside a backend web service?

**Weak answer:**
"`parallelStream()` splits work across cores to make streams faster, so you should use it on big lists."

**Senior answer:**
By default, `parallelStream()` executes on `ForkJoinPool.commonPool()`, which is shared across the entire JVM (all web requests, `CompletableFuture` default stages, and other parallel streams). In a backend web server that is *already* handling concurrent requests across multiple cores, running `parallelStream()` inside a request handler steals CPU from other requests, adds fork/join splitting and merging overhead, and can completely starve the common pool if any operation inside the stream performs blocking I/O.

**Staff answer:**
Even in a standalone batch job, `parallelStream()` only wins when all four conditions hold: large dataset (typically tens of thousands+ elements), non-trivial CPU work per element, a cheaply splittable source (`ArrayList`, arrays, `IntStream.range` split in O(1); `LinkedList` or `Stream.iterate` split terribly and can run *slower* in parallel), and a stateless, associative reduction without shared mutable contention. In a latency-sensitive backend service, keep request-handling streams sequential; if a specific batch pipeline genuinely needs data parallelism, isolate it in a dedicated `ForkJoinPool` (or bounded executor) with explicit concurrency limits and benchmark with JMH before shipping.

**Interviewer follow-ups:**
1. Why is `IntStream.range(0, 1_000_000).parallel()` much faster to split than `LinkedList.parallelStream()`? (Arrays/ranges support O(1) midpoint splitting; `LinkedList` has to traverse linearly to find split points.)
2. What happens if you mutate a shared non-thread-safe `ArrayList` inside `parallelStream().forEach(...)`? (Race conditions, lost elements, or `ArrayIndexOutOfBoundsException`; use `.toList()` or `Collectors.toList()` instead.)

---

## Q25. How do Java 21 `record` types, `sealed` hierarchies, and pattern matching `switch` improve correctness and performance?

**Weak answer:**
"Records reduce boilerplate like getters and `equals()`, and sealed classes restrict inheritance."

**Senior answer:**
- A `record` is a shallowly immutable data carrier whose components are `private final` fields, with compiler-generated canonical constructor, accessors, `equals`, `hashCode`, and `toString`. Compact constructors let you enforce invariants and defensive copies (for example, `List.copyOf(itemIds)` in `ImmutableOrderEvent` in [`MemoryAndCollectionsDemos.java`](../code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java)).
- A `sealed interface` or class explicitly declares its permitted subtypes (`permits`), enabling **exhaustive pattern matching `switch`** in Java 21 (JEP 441) with zero `default` branch needed (see `LookupResult` and `describeResult` in [`MemoryAndCollectionsDemos.java`](../code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java)). If a teammate adds a new subtype later, the compiler flags every unhandled `switch` at compile time.

**Staff answer:**
Two details separate Staff usage from basic syntax knowledge:
1. **Shallow immutability trap:** A `record` containing a mutable `List`, `Map`, or `byte[]` is *not* deeply immutable unless you defensively copy in the compact constructor. Without `List.copyOf`, a caller can mutate the list after constructing the record and corrupt `HashMap` keys or cross-thread state.
2. **JVM optimization bonus:** Record fields are *trusted final fields* in HotSpot (unlike normal class `final` fields, which reflection can historically mutate, though reflection on record fields is blocked), allowing C2 JIT to constant-fold record components more aggressively. Combine sealed interfaces + records to replace fragile null-returning or exception-driven control flow with explicit algebraic result types.

**Interviewer follow-ups:**
1. Can a `record` extend a class or implement an interface? (It implicitly extends `java.lang.Record` so it cannot extend another class, but it can implement interfaces, including `sealed` interfaces.)
2. Why is avoiding a `default:` branch on a `sealed` type `switch` valuable? (A `default:` branch silently swallows newly added subtypes instead of failing the build.)

---

## Q26. Explain Compact Strings (Java 9+) and why `String.intern()` can hurt production latency.

**Weak answer:**
"Strings are immutable and stored in the String Pool; `intern()` saves memory by deduplicating strings."

**Senior answer:**
Since Java 9 (JEP 254), `String` stores its content in a `byte[]` plus a 1-byte `coder` field instead of a `char[]`. If every character fits in Latin-1 (ISO-8859-1), it uses 1 byte per character instead of 2, cutting string heap footprint nearly in half for typical ASCII/JSON/HTTP workloads; if any character requires UTF-16, it falls back to 2 bytes per character. `String.intern()` inserts or looks up a string in the JVM's global String Table (a fixed-bucket native hash table pointing to heap `String` objects).

**Staff answer:**
Do not call `String.intern()` on unbounded or high-cardinality user input (such as request IDs, emails, or JSON payloads). The JVM String Table is a global structure shared by all threads; heavy `intern()` calls create cross-thread contention, slow down GC reference/table scanning, and can degrade into long bucket chains if `-XX:StringTableSize` is undersized (though modern JDKs resize the String Table dynamically, lookup overhead and contention remain real). If you genuinely have low-cardinality repeated strings (like country codes, currency codes, or tenant slugs) causing heap pressure, deduplicate them with a bounded local `Map` or enable G1GC String Deduplication (`-XX:+UseStringDeduplication`), which deduplicates underlying `byte[]` arrays asynchronously in the background without touching application code.

**Interviewer follow-ups:**
1. How does `-XX:+UseStringDeduplication` differ from `String.intern()`? (It shares the backing `byte[]` array between distinct `String` objects rather than unifying object identity, so `==` is still `false` and it only runs on surviving strings after a few GC cycles.)
2. Why is `StringBuilder` unnecessary for a single-expression concatenation like `"a" + b + "c"` in Java 21? (Since Java 9, `javac` compiles string concatenation to `invokedynamic` via `StringConcatFactory`, which is faster and allocates less than naive `StringBuilder`, except inside loops where you should still use `StringBuilder` explicitly.)

---

## Q27. `ArrayList` vs `LinkedList` vs `ArrayDeque`: why is `LinkedList` almost never the right answer?

**Weak answer:**
"Use `ArrayList` for random access and `LinkedList` when you do lots of insertions and deletions."

**Senior answer:**
In Big-O theory, `LinkedList` inserts/deletes at a known iterator position in O(1), while `ArrayList` shifts elements in O(n). In real hardware, `LinkedList` allocates a separate `Node` object per element (24+ bytes overhead per node plus pointer chasing across non-contiguous heap addresses), destroying CPU L1/L2 cache locality. `ArrayList` stores elements contiguously in an `Object[]` and shifts them with SIMD-accelerated `System.arraycopy`. For queues and stacks, `ArrayDeque` uses a contiguous circular array and beats `LinkedList` on both memory footprint and throughput.

**Staff answer:**
Even when you need a FIFO queue or LIFO stack, `LinkedList` is strictly inferior to `ArrayDeque` (and `Stack` is legacy synchronized debt from Java 1.0). The only rare niche where `LinkedList` can win is when you already hold a `ListIterator` to the middle of a huge list and repeatedly remove/insert at that exact cursor without random indexing, or when you must allow `null` elements in a `Deque` (which `ArrayDeque` forbids). Also note: `ArrayList` shrinks *never* automatically unless you call `trimToSize()`, so holding onto a long-lived `ArrayList` that once peaked at 1,000,000 elements retains an 8 MB backing array even if it now has 5 elements.

**Interviewer follow-ups:**
1. What is the growth factor of `ArrayList` when it resizes? (1.5x: `oldCapacity + (oldCapacity >> 1)`.)
2. Why is `ArrayDeque` preferred over `java.util.Stack`? (`Stack` extends `Vector`, synchronizing every single method call on the instance monitor.)

---

## Q28. Boxing, autoboxing, and primitive streams: where do hidden allocations come from?

**Weak answer:**
"Autoboxing converts `int` to `Integer`, which is convenient but slightly slower."

**Senior answer:**
Every time a primitive (`int`, `long`, `double`) is placed into a generic collection (`List<Integer>`, `Map<Long, Double>`) or a `Stream<Integer>`, the JVM allocates a 16-byte wrapper object (12-byte header + 4-byte payload, aligned to 16 bytes) unless it hits the small `Integer` cache (`-128` to `127`). In hot paths processing millions of numbers, autoboxing creates gigabytes of short-lived garbage, bloating Young GC frequency and hurting cache density. Use primitive streams (`IntStream`, `LongStream`, `DoubleStream`) or primitive arrays (`long[]`) on hot numeric paths.

**Staff answer:**
Watch for two subtle bugs alongside performance:
1. **Identity equality trap:** `Integer.valueOf(100) == Integer.valueOf(100)` is `true` because of `IntegerCache`, while `Integer.valueOf(200) == Integer.valueOf(200)` is `false`. Never compare boxed primitives with `==`.
2. **NullPointerException on unboxing:** Unboxing a `null` `Integer` (for example, from `map.get(key)` or a ternary expression `cond ? boxedInt : 0`) throws `NullPointerException`.
For ultra-high-throughput services (trading, ad-tech, telemetry) with millions of primitive keys, consider primitive-specialized collections (Eclipse Collections, Agrona, or fastutil) rather than `HashMap<Long, Long>`, which uses roughly 5x to 8x more memory than a primitive open-addressed hash table.

**Interviewer follow-ups:**
1. Can you change the upper bound of `IntegerCache`? (Yes, via `-XX:AutoBoxCacheMax=<size>`, though relying on it for correctness is a bug.)
2. Why does `Optional<Integer>` add even more allocation overhead than `OptionalInt`? (Double indirection: the `Optional` wrapper plus the boxed `Integer`.)

---

## Q29. How do you benchmark Java code accurately without getting fooled by the JIT compiler?

**Weak answer:**
"Record `System.nanoTime()` before and after a loop of 10,000 iterations and average the result."

**Senior answer:**
Naive `System.nanoTime()` loops are almost always wrong in Java because:
- **Warmup:** HotSpot starts in the interpreter, tiers up to C1, then compiles hot paths in C2; measuring cold runs measures compilation, not steady-state performance.
- **Dead Code Elimination (DCE):** If the result of your computation is not consumed, C2 deletes the entire loop and reports 0 ns.
- **Constant folding & loop unrolling:** Fixed inputs allow C2 to compute the answer once at compile time.
Use **JMH (Java Microbenchmark Harness)** with warmup iterations, forked JVMs, `@State` inputs, and return values or `Blackhole.consume()` to defeat DCE.

**Staff answer:**
Even with JMH, two traps remain:
1. **Profile pollution:** Benchmarking two implementations of an interface inside the same JVM fork can turn a monomorphic call site into a bimorphic/megamorphic one, distorting inlining compared to production. Always fork (`@Fork(value = 2)`) and isolate benchmarks.
2. **Microbenchmarking the wrong bottleneck:** Saving 40 nanoseconds on a JSON helper means nothing if your service spends 18 milliseconds waiting on a PostgreSQL lock or N+1 query. Always start with production profiling (async-profiler or JFR CPU + allocation flame graphs) to prove a method is actually a top contributor before optimizing or microbenchmarking it.

**Interviewer follow-ups:**
1. What does `-prof gc` in JMH tell you? (Exact allocation rate in bytes/op and GC pause counts, which often matter more than raw ops/sec.)
2. Why should you prefer `System.nanoTime()` over `System.currentTimeMillis()` for measuring elapsed duration in production? (`currentTimeMillis` is wall-clock time and can jump backward on NTP adjustments; `nanoTime` is monotonic.)

---

## Q30. What are the subtle gotchas with `equals()`, `hashCode()`, and `Comparable` / `Comparator` in collections?

**Weak answer:**
"If you override `equals()`, you must also override `hashCode()`."

**Senior answer:**
The contract requires: if `a.equals(b)` is `true`, then `a.hashCode() == b.hashCode()` must hold (the reverse is not required). Violating this breaks `HashMap` and `HashSet` lookups. Less widely remembered is the `Comparable` / `TreeSet` / `TreeMap` contract: `TreeSet` and `TreeMap` determine key equality using `compareTo() == 0`, *not* `equals()`. If `compareTo` returns `0` for two distinct objects (for example, comparing `BigDecimal("1.0")` and `BigDecimal("1.00")`), `TreeSet` treats them as duplicates while `HashSet` keeps both.

**Staff answer:**
Three production bugs stem directly from `Comparable` and `Comparator` mistakes:
1. **Integer overflow in subtraction comparators:** Writing `(a, b) -> a.id - b.id` overflows when comparing negative and positive `int` values, violating transitivity and causing `TimSort` to throw `IllegalArgumentException: Comparison method violates its general contract!`. Always use `Integer.compare(a.id, b.id)` or `Comparator.comparingInt(...)`.
2. **`compareTo` returning 0 for non-equal domain entities** (for example, sorting users by `score` only and putting them in a `TreeSet`): users with the same score silently overwrite each other. Always add a unique tie-breaker (`.thenComparing(User::id)`).
3. **JPA/Hibernate entity `equals()` using auto-generated `@Id`:** Before `persist()`, `id` is `null`; after `persist()`, `id` gets assigned, changing `hashCode()` while the entity is already inside a `Set`. Either use a stable business key / pre-generated UUID or follow the constant-`hashCode` JPA entity pattern carefully.

**Interviewer follow-ups:**
1. Why does `TimSort` throw `Comparison method violates its general contract` only on larger arrays (32+ elements)? (For small arrays, `TimSort` uses binary insertion sort which does not trigger the merge invariant check.)
2. What happens if `Comparator` does not handle `null` keys? (Wrap with `Comparator.nullsLast(...)` or `Comparator.nullsFirst(...)`.)
