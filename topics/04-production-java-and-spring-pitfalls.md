# 04. Production Java and Spring Boot Pitfalls

Ten Senior and Staff interview questions focused on real production failures in Java and Spring Boot services: connection pools, transaction proxies, Hibernate traps, graceful shutdown, timeouts, and observability.

---

## Q31. How do you size HikariCP, and why does increasing `maximumPoolSize` often make a database outage *worse*?

**Weak answer:**
"Set HikariCP `maximumPoolSize` to match the Tomcat thread pool (like 200) so requests never wait for a connection."

**Senior answer:**
A database has a finite number of CPU cores and I/O channels. Opening 200 active connections per app instance across 10 pods creates 2,000 concurrent DB sessions fighting over locks, context-switching on the DB server, and consuming megabytes of DB memory per connection (especially in PostgreSQL, which spawns one OS process per connection). HikariCP's well-known sizing heuristic starts small: roughly `(core_count * 2) + effective_spindle_count` at the database level, divided across application instances (often 10 to 30 connections per pod, tuned by load testing).

**Staff answer:**
When latency spikes, the worst reflex is cranking up `maximumPoolSize`: more concurrent queries increase DB lock contention and CPU thrashing, which slows every query down further, creating a positive feedback loop (metastable collapse). Instead, configure HikariCP defensively:
- Keep `maximumPoolSize` small and bounded across the whole fleet (verify `pods * maxPoolSize < DB max_connections` with headroom for migrations and admin access, or put PgBouncer in transaction-pooling mode in front of PostgreSQL).
- Set `connectionTimeout` short (for example, 2 to 5 seconds instead of the 30-second default) so callers fail fast rather than piling up threads for 30 seconds.
- Set `maxLifetime` slightly shorter than any DB/firewall/NAT idle timeout (for example, 25 to 30 minutes) to prevent stale-connection errors.
- Enable `leakDetectionThreshold` (for example, 10 to 30 seconds) in staging and cautiously in production to log the exact stack trace of code paths that check out a connection and never return it.

**Interviewer follow-ups:**
1. Why is `HikariPool-1 - Connection is not available, request timed out after 30000ms` usually a *symptom* rather than the root cause? (Either queries are slow/locked, connections are held across external HTTP calls inside `@Transactional`, or connections are leaked.)
2. What happens if you hold a `@Transactional` method open while calling an external REST API that takes 5 seconds? (You pin a precious DB connection for 5 seconds doing zero DB work, starving the pool.)

---

## Q32. Name four ways Spring's `@Transactional` silently fails to behave the way engineers expect.

**Weak answer:**
"If you forget `@EnableTransactionManagement` or put `@Transactional` on a private method, it won't work."

**Senior answer:**
Spring's default proxy-based AOP (`JDK Dynamic Proxy` or `CGLIB`) introduces four classic traps:
1. **Self-invocation:** Calling `this.methodB()` from `methodA()` inside the same bean bypasses the Spring proxy completely, so `@Transactional` (including `REQUIRES_NEW`) on `methodB()` is silently ignored.
2. **Checked exceptions do not roll back by default:** Spring rolls back automatically only on `RuntimeException` and `Error`. Throwing a checked exception (like `IOException`) commits the transaction unless you declare `rollbackFor = Exception.class`.
3. **Private / final methods:** CGLIB cannot override `final` or `private` methods, so annotations on them do not execute through the proxy.
4. **Swallowing exceptions inside the method:** Catching a `RuntimeException` inside a `@Transactional` method prevents the proxy from seeing it; or worse, if a nested `REQUIRED` method threw and marked the shared transaction `rollback-only`, catching it in the caller causes `UnexpectedRollbackException` at commit time.

**Staff answer:**
Beyond proxy mechanics, the biggest production outage caused by `@Transactional` is **transaction scope bloat**: wrapping an entire service orchestration method (which validates input, calls two external microservices over HTTP, publishes to Kafka, and writes to Postgres) inside one `@Transactional` method. That holds a HikariCP connection and DB row locks for the entire network round trip. Fix it by pushing transactional boundaries down to the smallest possible DB unit of work (or using `TransactionTemplate` for explicit programmatic boundaries), and use the **Transactional Outbox** pattern instead of calling Kafka/HTTP inside a DB transaction so you never suffer dual-write inconsistency.

**Interviewer follow-ups:**
1. How do you fix self-invocation cleanly without injecting the bean into itself? (Extract the transactional method into a separate collaborating Spring bean, or use `TransactionTemplate`.)
2. What is the real danger of `Propagation.REQUIRES_NEW` under load? (One thread holds *two* simultaneous HikariCP connections; if all N threads in the pool each hold 1 connection and request a 2nd via `REQUIRES_NEW`, the entire connection pool deadlocks!)

---

## Q33. Explain the Hibernate N+1 query problem and why Spring Boot's Open-Session-in-View (OSIV) hides it until production.

**Weak answer:**
"N+1 happens when Hibernate runs one query for the parent list and N extra queries for child records. Fix it with `FetchType.EAGER`."

**Senior answer:**
N+1 occurs when loading N parent entities triggers 1 query for the parents and then N separate `SELECT` queries as you iterate over a `@OneToMany` / `@ManyToOne` lazy association. Switching to `FetchType.EAGER` is usually an anti-pattern because it forces joins on *every* query even when callers don't need the children and still runs N+1 for JPQL queries unless you use `JOIN FETCH`. The proper fixes are explicit `JOIN FETCH` queries, `@EntityGraph`, DTO projections (selecting only the columns needed), or `@BatchSize` for batching lazy loads.

**Staff answer:**
Spring Boot enables `spring.jpa.open-in-view=true` (OSIV) by default. OSIV keeps the Hibernate `EntityManager` (and potentially the underlying DB connection) open all the way through controller JSON serialization (Jackson). That creates two production disasters:
1. It silently hides lazy-loading N+1 queries inside Jackson serialization, firing hundreds of unexpected SQL queries *outside* your service transaction while rendering the HTTP response.
2. It extends DB connection hold times during slow client network writes or view rendering, exhausting HikariCP under load.
Always set `spring.jpa.open-in-view=false` in production services so any accidental lazy access outside a transaction fails loudly with `LazyInitializationException` in integration tests, and add a query-count assertion (for example, using `datasource-proxy`) in CI to catch N+1 regressions before merge.

**Interviewer follow-ups:**
1. What happens when you combine `JOIN FETCH` on a `@OneToMany` collection with Spring Data `Pageable` pagination? (Hibernate logs `HHH90003004: firstResult/maxResults specified with collection fetch`, loads *all* rows into JVM memory, and paginates in-memory, risking OOM. Fix with a two-step query: paginate IDs first, then fetch entities by ID.)
2. Why are read-only DTO projections faster than loading managed JPA entities? (They skip Hibernate's persistence context dirty-checking snapshots, cutting heap allocation and CPU.)

---

## Q34. How do you implement zero-downtime graceful shutdown in a Spring Boot + Kubernetes service?

**Weak answer:**
"Set `server.shutdown=graceful` in `application.yml` so Kubernetes waits for requests to finish."

**Senior answer:**
Setting `server.shutdown=graceful` and `spring.lifecycle.timeout-per-shutdown-phase=30s` tells Spring Boot to stop accepting new requests on `SIGTERM` and wait for in-flight HTTP requests to complete before closing pools and exiting. However, in Kubernetes, `SIGTERM` is sent to the pod *in parallel* with updating kube-proxy/Ingress endpoints, so new traffic can still arrive for several seconds *after* `SIGTERM` hits the JVM.

**Staff answer:**
Zero-downtime deploys require coordinating Kubernetes, the load balancer, and the JVM shutdown sequence:
1. Add a `preStop` lifecycle hook (for example, `sleep 5` or `sleep 10`) in the Kubernetes Deployment spec so the pod stops receiving new traffic from Service/Ingress endpoints *before* the JVM receives `SIGTERM`.
2. Ensure `terminationGracePeriodSeconds` (for example, 45s to 60s) is strictly greater than `preStop sleep + spring.lifecycle.timeout-per-shutdown-phase + cleanup buffer`.
3. Enable Spring Boot readiness/liveness probes (`management.endpoint.health.probes.enabled=true`) so Kubernetes immediately flips readiness to `OUT_OF_SERVICE` while keeping liveness green during drain.
4. Close background consumers cleanly in order: stop Kafka/SQS listeners and scheduled jobs first, finish in-flight messages and commit offsets, flush metrics/traces, and close HikariCP last so in-flight requests do not fail with "pool is closed".

**Interviewer follow-ups:**
1. Why should a Kubernetes liveness probe *not* check downstream dependencies like PostgreSQL or Redis? (If Postgres blips for 10 seconds, liveness fails on every pod simultaneously, causing Kubernetes to restart the entire fleet and turning a brief blip into a thundering-herd outage.)
2. What happens if your Docker `ENTRYPOINT` uses shell form (`ENTRYPOINT java -jar app.jar`) instead of exec form (`ENTRYPOINT ["java", "-jar", "app.jar"]`)? (`/bin/sh` runs as PID 1 and does not forward `SIGTERM` to the Java process, so graceful shutdown never runs and Kubernetes SIGKILLs the pod after the grace period.)

---

## Q35. Why do missing timeouts cause cascading outages in Java microservices, and which exact timeouts must you configure?

**Weak answer:**
"Always set an HTTP timeout on your REST client so slow services don't hang."

**Senior answer:**
A single "timeout" is not enough. Every outbound network client (HTTP, gRPC, JDBC, Redis) has distinct failure phases:
- **Connection timeout:** Max time to complete TCP handshake + TLS negotiation (typically 1 to 3 seconds).
- **Read / Socket / Response timeout:** Max time waiting for data after connecting (sized to the downstream's p99 + margin, not 60 seconds).
- **Connection pool acquisition timeout:** Max time waiting for a free connection from the HTTP or DB pool.
- **Overall call deadline:** Total budget including retries, so 3 retries x 5s read timeout doesn't silently turn into a 15-second hang.

**Staff answer:**
Many Java HTTP clients and JDBC drivers ship with **infinite (0) or dangerously long defaults** for socket read timeouts. When a downstream service suffers a gray failure (accepts TCP connections but never sends bytes back), threads pile up on the caller until the caller's Tomcat thread pool is 100% exhausted, cascading the outage upstream to completely unrelated endpoints. Pair strict timeouts with:
- **Bulkheads** (separate connection/thread pools or semaphores per downstream dependency so one dying dependency cannot starve calls to healthy ones).
- **Circuit breakers** (Resilience4j) to fail fast when a downstream is clearly unhealthy.
- **Bounded retries with exponential backoff + full jitter**, and retry *only* idempotent operations (never blindly retry a non-idempotent payment POST without an idempotency key).

**Interviewer follow-ups:**
1. Why is jitter mandatory on retry backoff? (Without jitter, all clients that failed together retry at the exact same millisecond, hammering the recovering service in synchronized waves.)
2. What is the difference between a TCP `connectTimeout` and a `readTimeout` when a downstream pod is silently dropping packets due to a firewall/network partition? (For a new connection, `connectTimeout` fires; for an already-pooled keep-alive connection, `readTimeout` fires.)

---

## Q36. How do you debug a sudden 100% CPU spike in a production Java 21 service?

**Weak answer:**
"Check the application logs and restart the pod if CPU stays at 100%."

**Senior answer:**
Logs rarely show a CPU spin loop or GC thrash. Connect to the affected instance (or capture diagnostics before terminating it) and run:
1. `top -H -p <pid>` to identify which exact OS thread IDs (TIDs) are burning CPU.
2. Convert the top TIDs to hexadecimal (`printf '%x
' <tid>`) and match them against `nid=0x...` in `jcmd <pid> Thread.print` (take 3 dumps 5 seconds apart to confirm the thread is stuck in the same hot path).
3. Check GC activity (`jstat -gcutil <pid> 1000 5`) to rule out GC thrashing (where GC threads burn 100% CPU trying to reclaim a full Old Gen).

**Staff answer:**
Thread dumps only catch a point-in-time snapshot and suffer from safepoint bias. In Java 21 production environments, the gold standard is continuous low-overhead profiling with **Java Flight Recorder (JFR)** (`jcmd <pid> JFR.start duration=60s filename=/tmp/cpu.jfr settings=profile`) or **async-profiler** (which uses `perf_events` / `AsyncGetCallTrace` without safepoint bias and generates CPU + allocation flame graphs with <2% overhead). Common root causes of sudden 100% CPU in Java services:
- Catastrophic regex backtracking (`Pattern` on untrusted user input).
- GC thrashing at heap exhaustion (Old Gen at 99.9%).
- Unbounded spin loops or tight retry loops without backoff.
- Infinite recursion or graph cycles in serialization/business logic.
Always capture the JFR/flame graph from one affected pod *before* rolling or restarting so the incident does not repeat tomorrow.

**Interviewer follow-ups:**
1. What is safepoint bias in Java profilers? (Profilers that sample threads only at safepoints misattribute CPU time to safepoint polls rather than the actual hot loop instructions.)
2. How can you tell from `top -H` whether CPU is being burned by application threads vs GC threads vs JIT compiler threads? (Cross-reference the hex TID with `jcmd <pid> Thread.print` thread names like `GC Thread#0`, `C2 CompilerThread0`, or `http-nio-8080-exec-12`.)

---

## Q37. Explain Spring Bean scopes, singleton thread safety, and the subtle bug of injecting a request/prototype bean into a singleton.

**Weak answer:**
"Spring beans are singletons by default, so you should make them stateless."

**Senior answer:**
Because Spring creates one instance of a `@Service` or `@Controller` shared across all concurrent HTTP threads, storing mutable per-request state in an instance field (like `private User currentUser;` or a non-thread-safe `SimpleDateFormat`) causes silent cross-request data corruption under concurrency. Furthermore, if you inject a `@Scope("prototype")` bean directly into a singleton bean via constructor injection, Spring resolves it *once* when constructing the singleton, so that "prototype" effectively becomes a singleton for the life of the app.

**Staff answer:**
To actually get a fresh prototype or request-scoped bean inside a singleton, you must either inject `ObjectProvider<MyPrototype>` (and call `getObject()` per use), use `@Lookup`, or configure a scoped proxy (`ScopedProxyMode.TARGET_CLASS`), knowing that a scoped proxy adds proxy invocation overhead on every method call. For request context (tenant ID, correlation ID), avoid request-scoped beans in hot paths and pass explicit immutable context parameters or structured `ScopedValue` / cleaned `ThreadLocal` context instead. Also verify thread safety of shared libraries injected into singletons: Jackson `ObjectMapper` is thread-safe *after* configuration (never mutate its config per request), whereas `SimpleDateFormat` and `Calendar` are not thread-safe.

**Interviewer follow-ups:**
1. Is `java.time.format.DateTimeFormatter` thread-safe? (Yes, it is immutable and safe to share as a `static final` constant.)
2. Why is constructor injection preferred over `@Autowired` field injection in production Spring code? (Enables `final` immutable dependencies, makes hidden coupling obvious when constructor args grow, fails fast on circular dependencies, and allows plain unit tests without spinning up a Spring context.)

---

## Q38. What causes Spring Boot startup time to bloat, and how do you speed up cold starts in autoscaling environments?

**Weak answer:**
"Spring Boot is slow because of reflection, so you should rewrite it in GraalVM Native Image."

**Senior answer:**
Startup latency usually comes from broad classpath component scanning, auto-configuration evaluating hundreds of conditions, Hibernate entity scanning and schema validation, eager initialization of unused beans, and cold JIT compilation (C1/C2 compiling hot paths only after traffic arrives). Before jumping to Native Image (which has reflection/proxy constraints and lower peak throughput on some workloads), apply low-risk JVM and Spring Boot optimizations: narrow `@ComponentScan`, disable unused auto-configurations, enable `spring.main.lazy-initialization=true` only where safe (be careful: lazy init shifts startup latency onto the first user request!), and use **AppCDS (Application Class Data Sharing)** + **Spring Boot AOT** in Java 21.

**Staff answer:**
Measure startup phases first with Spring Boot's `ApplicationStartup` (`BufferingApplicationStartup` + `/actuator/startup`) so you optimize the actual slow beans (often a blocking network call inside `@PostConstruct` or an oversized Flyway/Hibernate scan). In Java 21, **CDS (Class Data Sharing)** with Spring Boot 3.3+ (`-XX:ArchiveClassesAtExit` / `-XX:SharedArchiveFile`) cuts startup time and Metaspace RSS noticeably with zero compatibility risk. For strict sub-second scale-to-zero requirements, evaluate **CRaC (Coordinated Restore at Checkpoint)** or **GraalVM Native Image**, while recognizing that Native Image uses SerialGC by default (Community Edition) and lacks full JFR/runtime agent parity compared to HotSpot. Also remember: never let a freshly started pod take 100% production traffic while completely cold if p99 latency is tight; warm critical endpoints via a Kubernetes `startupProbe` or traffic ramp-up.

**Interviewer follow-ups:**
1. Why is `spring.main.lazy-initialization=true` risky in production? (Misconfigured beans fail at runtime during a live request instead of failing fast during deployment, and the first user pays the initialization latency.)
2. What is the difference between a Kubernetes `startupProbe` and `readinessProbe`? (`startupProbe` protects slow-starting containers from being killed by `livenessProbe` during boot; `readinessProbe` controls whether the pod receives Service traffic.)

---

## Q39. How do you prevent classloader leaks and native memory leaks in long-running Java services?

**Weak answer:**
"Don't create custom classloaders and always close your files."

**Senior answer:**
Even without writing custom classloaders, native and off-heap leaks happen frequently in backend Java services through:
- Unclosed `InputStream`, `OutputStream`, `ZipFile`, `Inflater`/`Deflater` (native zlib memory), or JDBC `Connection`/`Statement`/`ResultSet` objects. Always use `try-with-resources`.
- Unreleased Netty `ByteBuf` instances (reference-counted off-heap buffers; forgetting `ReferenceCountUtil.release()` leaks direct memory until `OutOfMemoryError: Direct buffer memory`).
- Dynamic code generation libraries creating classes in child classloaders without caching.

**Staff answer:**
Build guardrails into CI and staging so native leaks never reach production unnoticed:
- Enable Netty's `-Dio.netty.leakDetection.level=PARANOID` in integration tests (never `PARANOID` in production due to CPU overhead; use `SIMPLE` in production).
- Track container RSS vs JVM Heap Committed + Metaspace + Direct Buffer Pool (`BufferPoolMXBean`) in Grafana. When RSS climbs steadily while Heap + Metaspace stay flat, you have a native/direct leak.
- Run `-XX:NativeMemoryTracking=summary` in staging soak tests and diff with `jcmd <pid> VM.native_memory summary.diff` after a 1-hour load test; if `Internal`, `Other`, or `Arena Chunk` grows monotonically, inspect JNI / compression / Netty / glibc arenas with `jemalloc` profiling or `async-profiler -e nativemem`.

**Interviewer follow-ups:**
1. Why can `java.util.zip.GZIPInputStream` or `Inflater` leak native memory even when Java heap usage looks normal? (They hold native `z_stream` pointers; if `close()` / `end()` is not called, native memory isn't freed until GC processes the `Cleaner`/finalizer, which may not trigger if the Java heap isn't under pressure.)
2. How do you inspect direct buffer usage via JMX/Micrometer? (`jvm_buffer_memory_used_bytes{id="direct"}` from `ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)`.)

---

## Q40. Structured logging, MDC, and observability: how do you keep trace context intact across async threads and Virtual Threads?

**Weak answer:**
"Put the request ID in SLF4J `MDC.put("requestId", id)` in a servlet filter so every log line includes it."

**Senior answer:**
SLF4J `MDC` is backed by a `ThreadLocal`. That works automatically for synchronous servlet requests on a single thread, *as long as* you call `MDC.clear()` in a `finally` block so pooled Tomcat threads don't leak one request's ID into the next. The moment you hand work off to a `CompletableFuture`, `@Async` executor, or Virtual Thread, the child thread starts with an empty `MDC`, breaking distributed log correlation right where you need it most.

**Staff answer:**
Propagate context explicitly using Micrometer Context Propagation / OpenTelemetry Java instrumentation (or a custom `TaskDecorator` on Spring's `ThreadPoolTaskExecutor` that captures `MDC.getCopyOfContextMap()` on submission and restores + clears it in `finally` on execution). For Java 21 Virtual Threads, watch out for `MDC`'s `ThreadLocal` overhead if you spawn tens of thousands of tiny virtual threads per second, and migrate toward structured immutable propagation (`ScopedValue` when available, or explicit trace context objects). Finally, make sure logging itself does not become a latency bottleneck:
- Use structured JSON logging (Logstash Logback Encoder) with low-cardinality fields for metrics and high-cardinality IDs (`traceId`, `orderId`) in logs/traces.
- Guard against synchronous console logging contention in containers (Logback's `ConsoleAppender` uses a lock on `System.out`, which pins Java 21 virtual threads under heavy log volume; wrap with `AsyncAppender` configured with `neverBlock=true` and a discard threshold so slow stdout never stalls request threads).

**Interviewer follow-ups:**
1. Why can `AsyncAppender` with `neverBlock=false` (the default when queue fills) still stall your application? (When the async log queue reaches capacity, producer request threads block waiting for space, turning a slow log collector into a full service outage.)
2. Why should you never put `userId` or `orderId` as a Prometheus/Micrometer metric tag? (Unbounded label cardinality explodes time-series memory in both the JVM and Prometheus.)
