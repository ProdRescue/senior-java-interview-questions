# Senior Java Interview Questions (Java 21+)

A field-tested interview handbook for Senior and Staff Java backend engineers. Built around the follow-up questions that actually decide backend offers: JVM memory and GC pauses, Java Memory Model guarantees, Java 21 Virtual Threads and carrier pinning, concurrent collections, and real Spring Boot production pitfalls.

Every question follows the same format:
1. **Weak answer:** what sounds right on the surface and gets candidates down-leveled.
2. **Senior answer:** accurate JVM/Java 21 mechanics and concrete production reasoning.
3. **Staff answer:** trade-offs, profiling/observability signals (JFR, GC logs, thread dumps), and systemic fixes.
4. **Interviewer follow-ups:** the second and third questions interviewers ask once you get the first answer right.

## Quick Navigation

| Module | Questions | Focus Areas | Runnable Code |
| --- | --- | --- | --- |
| [01. JVM Memory, Allocation, and GC](topics/01-jvm-memory-and-gc.md) | Q1 to Q10 | G1GC vs Generational ZGC, humongous allocations, Kubernetes OOMKill (137), TLABs, Escape Analysis, safepoints, heap vs Metaspace leaks, references, compressed OOPs | [`MemoryAndCollectionsDemos.java`](code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java) |
| [02. Concurrency, JMM, and Virtual Threads](topics/02-concurrency-and-virtual-threads.md) | Q11 to Q20 | Happens-before, `volatile` vs `AtomicLong` vs `LongAdder` vs `VarHandle`, Virtual Threads, `synchronized` carrier pinning vs `ReentrantLock`, `ThreadLocal` hazards, deadlocks, `CompletableFuture`, `StructuredTaskScope`, `ThreadPoolExecutor` | [`ConcurrencyDemos.java`](code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java) |
| [03. Collections, Streams, and Performance](topics/03-collections-streams-and-performance.md) | Q21 to Q30 | `ConcurrentHashMap` bin locking and `computeIfAbsent`, `HashMap` treeification and HashDoS, `CopyOnWriteArrayList`, `parallelStream` pitfalls, Java 21 `record` and `sealed` pattern matching, Compact Strings and `intern()`, `ArrayDeque`, autoboxing, JMH benchmarking, `Comparable` contracts | [`MemoryAndCollectionsDemos.java`](code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java) |
| [04. Production Java and Spring Boot Pitfalls](topics/04-production-java-and-spring-pitfalls.md) | Q31 to Q40 | HikariCP sizing and leak detection, `@Transactional` proxy traps, Hibernate N+1 and OSIV, zero-downtime Kubernetes graceful shutdown, client timeouts and bulkheads, 100% CPU triage with JFR/async-profiler, bean scopes, startup tuning, native memory leaks, MDC across async and Virtual Threads | Production triage checklists |

## Java 21 Architecture Mental Model

### Virtual Thread Unmounting vs Carrier Pinning (Java 21)

```mermaid
flowchart LR
    VT[Virtual Thread Task] --> CHECK{Blocking call inside synchronized or native?}
    CHECK -->|No: ReentrantLock / JDK I/O| UNMOUNT[Unmount continuation to Java Heap]
    UNMOUNT --> CARRIER_FREE[Carrier Platform Thread runs other Virtual Threads]
    CHECK -->|Yes: synchronized monitor / JNI| PINNED[Virtual Thread Pinned to Carrier Thread]
    PINNED --> STALL[Carrier Thread blocked until lock/I/O finishes]
    STALL --> JFR[Detect via JFR: jdk.VirtualThreadPinned]
```

### JVM Process Memory Layout Inside a Linux Container

```mermaid
flowchart TB
    RSS[Container Memory Limit / Linux cgroup RSS]
    RSS --> HEAP[Java Heap: -Xmx<br/>Eden + TLABs / Survivor / Old Gen / Humongous]
    RSS --> OFFHEAP[Off-Heap & Native Memory]
    OFFHEAP --> META[Metaspace: -XX:MaxMetaspaceSize<br/>Class Metadata]
    OFFHEAP --> DIRECT[Direct ByteBuffers: -XX:MaxDirectMemorySize<br/>Netty / NIO / gRPC]
    OFFHEAP --> STACKS[Platform Thread Stacks: -Xss<br/>Virtual Thread stacks live in Heap]
    OFFHEAP --> CODE[JIT Code Cache + GC Structures + glibc Arenas]
```

## Runnable Java 21 Code Labs and Tests

The `code/` directory contains standalone Java 21 demonstrations with zero external build tools or network dependencies, compiled strictly with `javac --release 21 -Xlint:all -Werror`.

What is tested:
- **[`ConcurrencyDemos.java`](code/src/main/java/dev/prodrescue/java21/ConcurrencyDemos.java):** Virtual thread I/O fan-out, `ReentrantLock` non-pinning guard, `LongAdder` striped counter under contention, and deadlock-free account transfers via canonical lock ordering.
- **[`MemoryAndCollectionsDemos.java`](code/src/main/java/dev/prodrescue/java21/MemoryAndCollectionsDemos.java):** Thread-safe `BoundedLruCache` preventing unbounded map leaks, `ConcurrentHashMap.computeIfAbsent` single-invocation atomicity, Java 21 `sealed interface` + `record` exhaustive pattern matching, defensive copying in compact constructors, and `HashMap` colliding `Comparable` keys.
- **[`JavaInterviewDemosTest.java`](code/src/test/java/dev/prodrescue/java21/JavaInterviewDemosTest.java):** 17 deterministic assertions verifying concurrency safety, virtual thread execution, balance conservation, bounded eviction, and immutability.

### Run Locally (Requires JDK 21+)

```bash
./run-tests.sh
```

Expected output ends with:

```text
Test summary: 17 passed, 0 failed, 17 total
```

## Go Deeper

This repository covers 40 high-signal Senior and Staff Java 21 questions with runnable proofs. If you want the complete interview prep systems, full question banks, and production incident runbooks built by ProdRescue:

- **[Senior Java Backend Interview Playbook: Pass the Backend Rounds That Decide the Offer](https://devrimozcay.gumroad.com/l/xrfke?utm_source=github&utm_medium=readme&utm_campaign=senior-java-interview-questions):** The complete Java backend interview system with 186 questions, 10 backend system designs, and 24 runnable labs.
- **[Senior Java Interview Prep: Win the Follow Ups on the JVM, GC and Concurrency](https://devrimozcay.gumroad.com/l/zymgrl?utm_source=github&utm_medium=readme&utm_campaign=senior-java-interview-questions):** Focused deep dive on the JVM internals, GC tuning, and concurrency follow-up rounds that separate Senior from mid-level offers.
- **[Senior Backend Engineer Playbook for Java: Review, Decide and Debug Like the Senior on the Team](https://devrimozcay.gumroad.com/l/decision-map?utm_source=github&utm_medium=readme&utm_campaign=senior-java-interview-questions):** Practical decision frameworks for Java code reviews, architecture trade-offs, and debugging under pressure.
- **[Production Incident Bundle for Backend Engineers: Run Every Outage From a Plan, Not a Guess](https://devrimozcay.gumroad.com/l/epxiu?utm_source=github&utm_medium=readme&utm_campaign=senior-java-interview-questions):** Complete production incident triage runbooks, cross-service RCA workflows, and postmortem templates for on-call backend engineers.
- **[Senior Backend Engineer Complete Library](https://devrimozcay.gumroad.com/l/eejrsm?utm_source=github&utm_medium=readme&utm_campaign=senior-java-interview-questions):** The full ProdRescue system covering interviews, production outages, and Senior-to-Staff career progression in one place.

More writing on production Java, JVM internals, and backend engineering:
- **Medium:** [Devrim Ozcay | Founder, ProdRescue](https://medium.com/@devrimozcay)
- **Substack:** [The Engineering Insider | ProdRescue](https://devrimozcay1.substack.com/)

## Contributing

Found a subtle JVM edge case, a better follow-up question, or a bug in one of the Java 21 demos? Read [CONTRIBUTING.md](CONTRIBUTING.md) and open a pull request or issue.

## License

MIT License. See [LICENSE](LICENSE).
