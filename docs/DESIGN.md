# 设计文档

本文记录 **为什么这样实现**：需求拆解、技术选型、核心流程、关键取舍、已知限制，
以及面试中可能被追问的问题与回答要点。

---

## 1. 需求理解

### 1.1 题目原文

> 开发一个 HTTP 接口服务，对外提供接口，接收探测任务，后台对指定目标做连通性探测，返回探测结果。
> 需支持批量探测及简单的限流，不要使用第三方封装好的探测组件。

### 1.2 需求拆解

| 需求 | 实现方式 |
| --- | --- |
| HTTP 接口接收探测任务 | `POST /api/v1/probes`（同步）、`POST /api/v1/tasks`（异步） |
| 后台探测 | 异步任务提交到 `probeTaskExecutor`，与 HTTP 线程解耦 |
| 返回探测结果 | 同步直接返回；异步返回 `taskId`，`GET /api/v1/tasks/{id}` 轮询 |
| 批量探测 | `targets[]`，单请求最多 200 个；批次内 16 并发；结果保持输入顺序 |
| 简单限流 | 自研令牌桶，按 API Key / IP 分桶，429 + `Retry-After` |
| 不使用第三方探测组件 | 仅用 `java.net.Socket` 完成 TCP 握手，异常分类自行实现 |
| 可启动、可验证 | Maven Wrapper、Docker Compose、smoke 脚本、README 逐步说明 |

### 1.3 隐含需求（工程完整性）

题目是开放式的，以下能力决定了服务是否“像个能上线的服务”：

1. **超时**：每个目标必须有 DNS 与连接预算，批次必须有总 deadline，否则线程会被拖死。
2. **并发上限与背压**：不能因为一个大批次或大量请求打满线程池。
3. **错误分类**：`REFUSED`（端口关闭）和 `TIMEOUT`（网络不通）对排查问题意义完全不同，
   不能只返回 `success: false`。
4. **输入校验**：主机名、端口、批量大小、timeout 都要有边界。
5. **过载行为**：线程池/队列饱和时应快速失败（503），而不是无限排队。
6. **可观测性**：日志带 traceId，指标可被 Prometheus 抓取，有健康检查。
7. **优雅停机**：滚动发布时不应中断进行中的探测。
8. **文档与测试**：别人能按文档复现，核心逻辑有自动化测试兜底。

### 1.4 明确不做的事（本期范围）

- 不做认证授权（`X-API-Key` 只作为限流维度），避免与“简单限流”混为一谈。
- 不做持久化，任务结果存内存并带 TTL。
- 不做 ICMP / HTTP 探测，只做 TCP 连接探测，但通过 `TcpProber` 接口预留扩展点。
- 不做分布式限流/分布式任务，单实例语义写清楚。

---

## 2. 技术选型

### 2.1 语言与框架

| 方案 | 优势 | 劣势 | 结论 |
| --- | --- | --- | --- |
| **Java 17 + Spring Boot 3.5** | 生态成熟；`java.net.Socket` 足够；JUC 线程池/信号量语义清晰；本机环境已就绪 | 启动比 Go 慢，镜像更大 | **采用** |
| Go 1.22 + 标准库 | 单二进制、镜像小、goroutine 模型贴合网络探测 | 本机未安装；与既有技术栈不一致 | 备选 |
| Python + FastAPI | 开发快 | GIL、异步细节易被追问，部署依赖多 | 不采用 |

选择 Java 的核心原因不是“语言更强”，而是：**探测逻辑用 JDK 原生 API 完全可写**，
而工程侧（配置、校验、拦截器、Actuator、测试）Spring Boot 能显著减少样板代码。
面试需要讲清实现细节，因此优先选择自己能完整解释的栈。

### 2.2 关键依赖

| 依赖 | 用途 | 说明 |
| --- | --- | --- |
| `spring-boot-starter-web` | HTTP + 内嵌 Tomcat | 标准 Web 栈 |
| `spring-boot-starter-validation` | Bean Validation | 请求参数校验 |
| `spring-boot-starter-actuator` | 健康检查、指标端点 | 运维基础 |
| `micrometer-registry-prometheus` | Prometheus 指标 | 可观测性 |
| `spring-boot-starter-test` | JUnit 5 / AssertJ / Mockito | 测试 |

**没有引入**：任何 ping/tcping 封装库、Bucket4j/Guava RateLimiter、Redis、数据库、Lombok。
探测、限流、存储逻辑都显式可见，方便面试逐行解释。

---

## 3. 总体架构

```mermaid
flowchart LR
    Client([HTTP Client]) --> Filter[TraceIdFilter]
    Filter --> RL[RateLimitInterceptor<br/>/api/**]
    RL --> API{API Layer}
    API -->|POST /api/v1/probes| PC[ProbeController]
    API -->|POST/GET /api/v1/tasks| TC[TaskController]
    PC --> Normalizer[ProbeRequestNormalizer]
    TC --> Normalizer
    Normalizer --> Runner[ProbeBatchRunner]
    TC --> TaskSvc[TaskService]
    TaskSvc --> Runner
    TaskSvc --> Store[(InMemoryTaskStore<br/>TTL + capacity)]
    Runner --> Permit[per-batch semaphore<br/>16 permits]
    Permit --> Pool[(probeExecutor<br/>128 threads)]
    Pool --> Prober[SocketTcpProber]
    Prober --> DNS[(dnsExecutor<br/>16 threads)]
    Prober -->|TCP handshake| Target[(target host:port)]
    Prober --> Metrics[(Micrometer)]
    Pool -.->|queue full| Reject[503 CAPACITY_EXCEEDED]
```

分层职责：

| 层 | 包 | 职责 |
| --- | --- | --- |
| Web | `web` | 路由、DTO、参数校验、异常到 HTTP 的映射 |
| Orchestration | `probe` / `task` | 批次编排、并发控制、任务生命周期 |
| Probe engine | `probe` | 单个目标的 TCP 探测与错误分类 |
| Rate limiting | `ratelimit` | 令牌桶、分桶、MVC 拦截器 |
| Infrastructure | `config` / `common` | 配置、线程池、traceId、通用错误模型 |

---

## 4. 核心模型

```java
record ProbeTarget(String host, int port)

record ProbeOptions(int timeoutMs, int dnsTimeoutMs)

record ProbeResult(
    String host, int port,
    ProbeStatus status, boolean reachable,
    String ip,
    double dnsMs, double connectMs, double totalMs,
    String message
)
```

`ProbeResult` 同时保留：

- `dnsMs`：域名解析耗时
- `connectMs`：TCP 握手耗时
- `totalMs`：该目标消耗的总预算

这样可以区分“DNS 慢”和“网络慢”，对排障很重要。

异步任务 `ProbeTask` 是可变对象：

- `AtomicReference<TaskStatus>`：状态迁移 `PENDING → RUNNING → COMPLETED/PARTIAL/FAILED/CANCELLED`
- `AtomicInteger completed`：轮询进度
- `volatile List<ProbeResult> results`：完成后一次性发布
- `volatile Instant startedAt/finishedAt`：生命周期时间戳

先写 `results` 再写 `status`，利用 volatile 的 happens-before 保证轮询方看到终态时结果一定可见。

---

## 5. 探测引擎

### 5.1 “连通”如何定义

探测 = 主动发起 TCP 三次握手：

```java
try (Socket socket = new Socket()) {
    socket.connect(new InetSocketAddress(address, port), attemptTimeoutMs);
}
```

`connect` 返回即 SYN → SYN/ACK → ACK 完成，`connectMs` 就是握手 RTT。
不发送应用层数据，不依赖目标协议，因此对 HTTP/MySQL/Redis 等都适用。

### 5.2 错误分类

| 触发 | status | 客户端应如何理解 |
| --- | --- | --- |
| `Socket.connect` 正常返回 | `SUCCESS` | 端口可连接 |
| `ConnectException` 且消息含 `refused` | `REFUSED` | 主机可达，端口未监听（RST） |
| `SocketTimeoutException` | `TIMEOUT` | 多半被防火墙 DROP 或网络不通 |
| `NoRouteToHostException` / `Network is unreachable` | `UNREACHABLE` | 路由不可达 |
| `SocketException` 含 `reset` | `RESET` | 连接被重置 |
| `UnknownHostException` | `DNS_FAILURE` | 域名解析失败 |
| DNS 解析超过预算 | `DNS_TIMEOUT` | 解析器慢/不可用 |
| 其他 `IOException` | `IO_ERROR` | 兜底 |
| 目标策略拒绝了所有解析地址 | `BLOCKED` | 未发送报文，需调整策略或目标 |
| 批次 deadline / 取消 / 中断 | `ABORTED` | 未得出结论，不代表目标不可达 |

> `ConnectException` 的 message 依赖 JDK 与操作系统。代码先按 message 关键字分类，
> 无法识别时归为 `IO_ERROR`，不会误报成功。这是务实的权衡，已在代码中注明。

### 5.3 DNS 超时

JDK 的 `InetAddress.getAllByName` **没有超时参数**，直接调用可能被系统解析器拖住。
处理方式：

1. 把解析任务提交到独立的 `dnsExecutor`（16 线程）；
2. 调用方 `future.get(dnsTimeoutMs, MILLISECONDS)`；
3. 超时后 `future.cancel(true)` 并返回 `DNS_TIMEOUT`。

局限：原生解析调用不响应中断，线程可能继续占用直到系统调用返回。由于：
- 线程池固定 16；
- 只有探测线程会提交解析任务，而探测线程总数上限 128；
- 每个探测线程最多等待 `dnsTimeoutMs`；

最坏情况下阻塞是有界的，不会无限增长。这一点在 README 的“已知限制”中写明。

### 5.4 多地址与总预算

一个域名可能解析出多个 A/AAAA 记录。代码：

1. 按 `getAllByName` 返回顺序逐个尝试；
2. 每个地址的 connect 超时 = `min(剩余预算, 配置超时)`;
3. 全部失败时返回**最后一个**尝试的状态与 IP。

`timeoutMs` 是单目标总预算（DNS + 所有连接尝试），而不是“每个 IP 各给一份”，
避免多 A 记录把总耗时放大。

### 5.5 计时口径

- 使用 `System.nanoTime()`，不受系统时钟调整影响；
- 耗时以毫秒返回，保留两位小数；
- `totalMs >= connectMs + dnsMs`（通常还有少量调度开销）。

### 5.6 IPv6 字面量

`HostValidator` 接受 hostname、IPv4 与 IPv6 字面量；IPv6 可以是裸形式、方括号形式或带
zone id（`fe80::1%eth0`）。

校验由 `Ipv6Literal` 完成，**纯字符串解析，不触发 DNS**：

- 去掉可选的 `[..]`；
- 只允许一个 `%zone`，zone 由字母数字和 `._-` 组成；
- 支持 `::` 压缩；压缩时组数必须 `< 8`，不压缩时必须恰好 8 组；
- 支持最后 32 位的 IPv4 内嵌（`::ffff:192.0.2.1`），且只能出现在地址末尾；
- 每组为 1–4 位十六进制。

`ProbeRequestNormalizer` 在构造 `ProbeTarget` 前去掉方括号，探测层只处理裸字面量。
zone id 的实际可达性取决于本机接口，语法通过不代表链路可用。

### 5.7 请求合并（single-flight）

两层优化：

**批内去重**（`probe.dedupe-batch=true`，默认开）：同一批次内相同 `(host, port, timeout)`
只探测一次，结果按索引复制回每个输入位置；listener 会按输入数量展开，任务进度仍以输入
目标计数。key 对 hostname 做小写与去尾点归一化；IPv6 保留原样（zone id 大小写敏感）。

**跨请求 single-flight**（`probe.single-flight-enabled=false`，默认关）：
`SingleFlightProber` 装饰真实探测器，使用 leader-follower：

1. 第一个调用者通过 `putIfAbsent` 成为 leader，在自己的线程同步执行探测；
2. 其余相同 key 的调用者成为 follower，等待 leader 的 `CompletableFuture`；
3. leader 完成后立即移除 key；follower 有界等待 `timeoutMs + 500ms`；
4. leader 异常 → follower 得到 `IO_ERROR`；follower 超时 → `ABORTED`。

**为什么不在 leader 里再次 submit 到探测线程池**：如果所有 worker 都在等待排在自己
后面的任务，会线程饥饿甚至死锁。leader 必须在自己线程完成真实探测。

**代价**：follower 等待时会占用一个探测线程，因此合并节省的是出站连接，不是线程；
只合并**在途**探测，不做结果缓存（可选 TTL 缓存未实现）。

配置：`probe.dedupe-batch`、`probe.single-flight-enabled`。
指标：`probe_deduped_total`、`probe_coalesced_total`、`probe_singleflight_active`。

---

## 6. 并发模型与背压

### 6.1 三个线程池

| Bean | 线程数 | 队列 | 用途 |
| --- | --- | --- | --- |
| `probeExecutor` | 128（固定） | 1000（有界） | 真正执行 socket 连接 |
| `probeTaskExecutor` | 4（固定） | 200（有界） | 执行异步任务批次 |
| `dnsExecutor` | 16（固定） | 无界（提交量受探测线程数约束） | 隔离阻塞式 DNS 解析 |

三者都是 IO 密集型任务，线程数按“并发阻塞调用”而不是 CPU 核数配置。
128 个线程的栈内存是虚拟地址空间，实际 RSS 远小于 `128 × 1MB`。

### 6.2 两级并发控制

```text
HTTP/Task 线程
   │
   ├─ 信号量（每批次 16 个 permit）  ← 防止单个大批次独占线程池
   │
   └─ probeExecutor（128 线程，有界队列） ← 防止全进程过载
```

提交逻辑（`ProbeBatchRunner`）：

1. 在**调用线程**上 `permits.tryAcquire(remainingMs)`；
2. 拿到 permit 才 `CompletableFuture.supplyAsync(..., probeExecutor)`；
3. 探测任务在 `finally` 中释放 permit。

把信号量放在提交侧而不是任务内部，避免“任务占用线程等 permit”造成的线程饥饿。
调用线程阻塞等待 permit 是刻意的背压：批次再大，在途任务也不超过 16 个。

### 6.3 批次 deadline

整个批次共享一个 deadline（默认 30s）：

- 提交阶段：`tryAcquire` 超时就停止提交，剩余目标标记 `ABORTED`；
- 等待阶段：每个 future 用“剩余预算”作为 `get` 超时；已完成的 future 会立即返回；
- 超时/取消的目标标记为 `ABORTED`，任务状态变为 `PARTIAL`。

容量估算（默认值）：

```text
单批次最坏耗时 ≈ ceil(200 / 16) × 2000ms ≈ 25s  < 30s deadline
```

若调用方把 `timeoutMs` 调到 10s，200 个目标最坏需要 125s，deadline 会在 30s 截断并返回
`PARTIAL` + 若干 `ABORTED`。这是有意的：**宁可在确定的时间内返回部分结果，也不无限占用资源。**

### 6.4 过载行为

探测线程池使用 `AbortPolicy`。队列满时：

- 同步请求 → `503 CAPACITY_EXCEEDED`；
- 异步任务 → 任务 `FAILED`，错误信息说明线程池饱和。

选择快速失败而不是 `CallerRunsPolicy` 的原因：后者会让 HTTP 线程亲自执行探测，
把 Tomcat 线程池也拖入长时间阻塞，故障会扩散。503 让调用方退避重试，系统保持可控。

### 6.5 优雅停机

- `server.shutdown=graceful`：停止接收新请求，等待进行中的 HTTP 请求完成（20s）；
- `ThreadPoolTaskExecutor` 设置 `waitForTasksToCompleteOnShutdown(true)` + 20s 超时；
- 异步任务在停机时可能来不及完成，客户端会看到任务不再推进；这是内存存储方案的已知限制。

---

## 7. 同步与异步 API

### 7.1 为什么两个都做

题目说“后台探测、返回结果”，纯同步不完全贴合“后台”；纯异步又让单目标探测变得繁琐。
因此：

- `POST /api/v1/probes`：适合少量目标、写脚本、即时验证；
- `POST /api/v1/tasks` + 轮询：适合大批量、长时间任务，HTTP 连接不会被长时间占用。

两者共用 `ProbeBatchRunner`，行为（并发、deadline、结果顺序）完全一致。

### 7.2 异步时序

```mermaid
sequenceDiagram
    participant C as Client
    participant TC as TaskController
    participant TS as TaskService
    participant W as probeTaskExecutor
    participant BR as ProbeBatchRunner
    participant P as probeExecutor
    participant S as TaskStore

    C->>TC: POST /api/v1/tasks
    TC->>TS: submit(targets, timeout)
    TS->>W: execute(run)
    TS->>S: save(task)
    TC-->>C: 202 + Location + {taskId, status}
    W->>BR: run(batch, deadline, progressListener)
    BR->>P: supplyAsync(probe) ≤ 16 in flight
    P-->>BR: ProbeResult
    BR-->>W: ordered results
    W->>S: task.complete(results)
    loop until terminal
        C->>TC: GET /api/v1/tasks/{id}
        TC->>S: find(id)
        TC-->>C: {status, completed, results}
    end
```

任务可能在 `202` 响应返回前就开始执行，所以提交响应里的 `status` 可能是 `RUNNING` 而不是
`PENDING`。这是正常现象，客户端应以任务实际状态为准。

### 7.3 为什么用 ProblemDetail 而不是统一 envelope

常见做法是 `{code, message, data}` 三层包装。本项目选择：

- 成功：直接返回资源（`BatchProbeResponse` / `TaskView`）；
- 失败：RFC 9457 `application/problem+json`，扩展 `code`、`traceId`、`path`、`timestamp`。

理由：

1. 标准格式，客户端/网关/监控工具可直接理解；
2. HTTP 状态码本身承载语义，不需要在 200 里再套业务码；
3. Spring 6 原生支持 `ProblemDetail`，代码更少；
4. 未来接入 OpenAPI 时描述更自然。

代价是前端需要区分成功与失败的两种结构，但对 HTTP API 来说这是常规做法。

### 7.4 状态码约定

| 场景 | HTTP |
| --- | --- |
| 同步探测完成（即使目标全部失败） | `200` |
| 异步任务已受理 | `202` |
| 取消 RUNNING 任务（已受理） | `202` |
| 取消 PENDING / 终态任务 | `200` |
| 参数不合法 | `400` |
| 任务不存在/过期 | `404` |
| 限流 | `429` + `Retry-After` |
| 线程池/队列饱和 | `503` |
| 未预期异常 | `500` |

**探测失败不是 HTTP 失败**：目标拒绝连接仍然是 `200`，因为探测任务本身成功执行了。

### 7.5 任务取消

异步任务支持协作式取消：`DELETE /api/v1/tasks/{id}`。

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> CANCELLED : DELETE（CAS）
    PENDING --> RUNNING : worker 开始
    RUNNING --> CANCELLED : worker 观察令牌
    RUNNING --> COMPLETED
    RUNNING --> PARTIAL
    RUNNING --> FAILED
    COMPLETED --> [*]
    PARTIAL --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

状态所有权规则：

- `PENDING`：取消线程可以 CAS 到 `CANCELLED`；已排队的 runnable 启动后
  `markRunning` 失败并直接退出，不会发起探测。
- `RUNNING`：取消只设置 `CancellationToken`；**只有 worker** 发布终态，
  避免 cancel/complete 写竞争。
- 终态：不可变；重复取消幂等。

取消延迟：

| 场景 | 行为 | 延迟 |
| --- | --- | --- |
| `PENDING` | 立即 CAS | 0 |
| `RUNNING`，等待结果 | 100ms 分片检查令牌 | ≤100ms |
| 阻塞在 `Socket.connect` | future 被取消，socket 等自身超时 | ≤`timeoutMs`（上限 10s） |

已完成的目标保留真实结果；未完成目标标记 `ABORTED("cancelled by client")`；任务终态为
`CANCELLED`（优先于 `PARTIAL`）。不主动关闭正在连接的 socket：`CompletableFuture`
不暴露底层资源，且后续若启用请求合并，强杀会波及其他等待同一探测结果的请求。

### 7.6 OpenAPI 契约

手写 `src/main/resources/static/openapi.yaml`，Spring Boot 自动暴露为 `/openapi.yaml`；
不引入 springdoc，避免新增运行时依赖。

`OpenApiContractTest` 用 `RequestMappingHandlerMapping` 收集所有 `/api/**` 的
`path + method`，与契约做双向比对：

- 新增 Controller 映射但没写文档 → 测试失败；
- 契约里残留已删除的路径 → 测试失败；
- `ProbeStatus`、`TaskStatus`、`ErrorCode` 的每个枚举值必须出现在契约中；
- 校验 `/openapi.yaml` 可由静态资源端点访问。

它不替代完整的 OpenAPI Schema 校验（不引入额外校验器），但足以防止最常见的“接口改了文档没改”。

---

## 8. 限流设计

### 8.1 算法：令牌桶

- 桶容量 `capacity`（默认 20）：允许的突发量；
- 每 `refillPeriod` 补充 `refillTokens`（默认 10 个/秒）：长期速率；
- 每个请求消耗 1 个令牌，令牌不足返回 429。

选择令牌桶而不是固定窗口：

- 固定窗口在窗口边界可能出现 2 倍突发；
- 令牌桶能同时表达“平均速率”和“突发容量”，实现也足够简单。

`TokenBucket` 用 `synchronized` 保证单桶并发安全，时钟通过 `LongSupplier` 注入，
测试可以在不 sleep 的情况下验证补充逻辑。

### 8.2 分桶键

1. 有 `X-API-Key` → `key:<value>`（截断到 128 字符）；
2. 否则 → `ip:<remoteAddr>`；
3. 仅当 `ratelimit.trust-forwarded-for=true` 时才读取 `X-Forwarded-For` 第一跳。

默认不信任 XFF：否则客户端可以随便伪造 IP 绕过限流。部署在可信反向代理后时再开启。

### 8.3 内存边界

桶集合使用 **access-order `LinkedHashMap`** 并在 `removeEldestEntry` 中限制
`ratelimit.max-keys`（默认 10k）。超过上限时淘汰最久未使用的键，无需定时清理线程。

### 8.4 已知局限

- 单实例内存计数，多实例部署需 Redis + Lua 或网关限流；
- 同一个 NAT 后的多个用户共享一个 IP 桶；
- 限流只覆盖 `/api/**`，`/healthz`、`/actuator` 不限流（避免健康检查被误伤）。

---

## 9. 任务存储

`TaskStore` 是接口，当前实现 `InMemoryTaskStore`：

```text
ConcurrentHashMap<String, ProbeTask>
+ @Scheduled(fixedDelay=30s) purgeExpired(now)
+ 容量超限时淘汰最老的已完成任务
```

保留规则：

| 条件 | 行为 |
| --- | --- |
| 已终态（含 `CANCELLED`）且 `finishedAt < now - ttl` | 删除 |
| 未完成且 `createdAt < now - 4*ttl` | 视为遗留任务删除并告警 |
| `size > maxTasks` | 优先淘汰最老的已完成任务；运行中任务不淘汰 |

O(n log n) 的淘汰只在容量触顶时发生，是对“零外部依赖”的明确取舍。
替换 Redis 时只需实现 `TaskStore`，检索与 TTL 交给 Redis。

---

## 10. 可观测性

### 10.1 日志

`TraceIdFilter`：

- 接受客户端 `X-Request-Id`（仅当匹配 `[A-Za-z0-9._-]{8,64}`），否则生成 UUID；
- 写入 MDC，日志 pattern 输出 `[traceId]`；
- 响应回写 `X-Request-Id`；
- 每个请求记录一行访问日志：方法、路径、状态码、耗时。

### 10.2 指标

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `probe_requests_total` | Counter | `status` | 各状态探测数量 |
| `probe_duration_seconds` | Timer | `status` | 探测耗时分布 |
| `probe_inflight` | Gauge | - | 当前执行中的探测数 |
| `probe_deduped_total` | Counter | - | 批内去重跳过的探测数 |
| `probe_coalesced_total` | Counter | - | 加入在途探测的 follower 数 |
| `probe_singleflight_active` | Gauge | - | 当前 leader 探测数 |
| `task_cancel_requests_total` | Counter | - | 取消请求数 |
| `task_cancelled_total` | Counter | - | 进入 `CANCELLED` 的任务数 |
| `task_cancel_latency_seconds` | Timer | - | 从取消请求到 `CANCELLED` 的耗时 |

标签基数固定为 10 个状态值，预注册 Counter/Timer，避免每次探测查表。
Actuator 暴露 `health,info,metrics,prometheus`。

### 10.3 健康检查

- `/healthz`：进程存活；
- `/readyz`：就绪（当前与服务存活等价）；
- `/actuator/health`：标准健康端点，K8s 可用 `/actuator/health/readiness`。

---

## 11. 安全考量

| 风险 | 当前措施 | 生产建议 |
| --- | --- | --- |
| 非法输入 / 注入 | 主机名正则 + 端口范围 + 批量上限；不使用 shell | 保持 |
| 资源耗尽 | 超时、批量上限、线程池有界、批次 deadline、限流 | 配合网关限流 |
| SSRF / 内网探测 | 可选 `TargetPolicy`：DNS 解析后按实际 IP 过滤，内置私网拒绝列表；默认 `OFF` | 生产开启 `DENY`/`ALLOW`，并叠加认证 |
| 未授权访问 | 无认证 | API Key / mTLS / OAuth2 |
| 错误信息泄露 | 500 不返回堆栈；`server.error.include-*: never` | 保持 |
| 伪造客户端 IP | XFF 默认不信任 | 仅在可信代理后开启 |
| 大请求体 | Tomcat 默认上限 + 批量校验 | 网关限制 body 大小 |

---

## 12. 测试策略

| 层次 | 测试 | 说明 |
| --- | --- | --- |
| 纯单元 | `HostValidatorTest` | 主机名/IPv4/IPv6/方括号/zone id 与边界，43 个用例 |
| 纯单元 | `Ipv6LiteralTest` | 压缩形式、内嵌 IPv4、zone id、组数与非法字符 |
| 纯单元 | `ProbeRequestNormalizerTest` | IPv6 方括号归一化、timeout 解析 |
| 纯单元 | `TokenBucketTest` | 注入时钟，无 sleep，覆盖突发/补充/上限/Retry-After |
| 纯单元 | `InMemoryTaskStoreTest` | 固定时钟验证 TTL、遗留任务、容量淘汰 |
| 纯单元 | `ProbeTaskTest` | `COMPLETED` / `PARTIAL` / `FAILED` / `CANCELLED` 状态机与状态所有权 |
| 纯单元 | `CidrTest` | IPv4/IPv6 CIDR、前缀边界、host bits 掩码、mapped IPv6 |
| 纯单元 | `TargetPolicyTest` | `OFF`/`DENY`/`ALLOW`、混合地址过滤、非法 CIDR |
| 组件 | `SocketTcpProberTest` | 成功/拒绝；mock DNS 验证 `DNS_FAILURE`/`DNS_TIMEOUT`；策略拦截、多地址过滤、IPv6 回环 |
| 组件 | `ProbeBatchRunnerTest` | 顺序、并发上限、进度、deadline、饱和 503、取消、批内去重 |
| 组件 | `SingleFlightProberTest` | 并发合并、不同预算不合并、失败传播、关闭直通、key 归一化 |
| 组件 | `TaskServiceTest` | 提交饱和 → `503`、正常完成、取消 PENDING/RUNNING/终态、任务不存在 |
| 端到端 | `ProbeApiIntegrationTest` | 随机端口启动完整应用，真实 HTTP 验证同步/异步/校验/畸形 JSON/404/DELETE 幂等 |
| 端到端 | `RateLimitIntegrationTest` | 低容量配置下验证 429、`Retry-After`、API Key 分桶隔离、健康端点不受影响 |
| 端到端 | `TaskCancellationIntegrationTest` | 慢探测下 `DELETE` → `202` → 轮询到 `CANCELLED` + `ABORTED` |
| 端到端 | `TargetPolicyIntegrationTest` | `DENY` 配置下回环目标返回 `BLOCKED`，且不发起连接 |
| 契约 | `OpenApiContractTest` | `/api/**` 映射与 `openapi.yaml` 双向一致、枚举/错误码覆盖、静态资源可访问 |

设计取舍：

- **不依赖外网**：连接测试全部指向本地回环地址；
- **DNS 失败用 mock**：本机 WSL 的 DNS 会把 `.invalid` 通配解析到 `198.18.0.14`，
  真实 DNS 失败无法稳定复现，因此对解析器做 mock，验证的是错误映射逻辑；
- 时间等待只出现在并发交叠、异步轮询、取消分片与 single-flight 聚合测试中
  （10ms / 20ms / 25ms / 50ms，以及 deadline 用例的 300ms、取消用例的 500ms–1s 慢探测器）；
  限流和 TTL 测试均通过注入时钟完成。

运行：

```bash
./mvnw test     # 141 tests
```

---

## 13. 关键决策记录（ADR 摘要）

### ADR-001 使用 Java 17 + Spring Boot 3.5
- **背景**：需要 HTTP、校验、线程池、指标、测试，且要能在面试中解释清楚。
- **决策**：采用 Java 17 + Spring Boot 3.5，探测只用 JDK API。
- **代价**：镜像比 Go 大，启动约 1s；换来成熟的工程生态。

### ADR-002 同步 + 异步双接口
- **背景**：题目要求“后台探测”，但单目标探测需要简单的调用方式。
- **决策**：提供同步批量接口与异步任务接口，共用执行引擎。
- **代价**：多一个 Controller 和任务存储；换来更完整的需求覆盖。

### ADR-003 只用 JDK Socket，不引入探测库
- **背景**：题目明确禁止第三方封装探测组件。
- **决策**：`Socket.connect` + 自主异常分类。
- **代价**：需要自己处理多地址、DNS 超时、错误映射；这些正是可以讲清楚的实现细节。

### ADR-004 内存任务存储 + TTL
- **背景**：3 天周期，优先核心稳定与零依赖启动。
- **决策**：`ConcurrentHashMap` + 定时清理 + 容量淘汰，接口 `TaskStore` 预留替换点。
- **代价**：重启丢任务、不能多实例共享；换来 `docker run` 即用。

### ADR-005 RFC 9457 Problem Details
- **背景**：需要统一错误格式。
- **决策**：成功返回资源本体，失败返回 `application/problem+json`，扩展稳定 `code`。
- **代价**：客户端需区分两种结构；换来标准与更少的包装代码。

### ADR-006 自研令牌桶
- **背景**：需要“简单限流”，引入 Bucket4j/Guava 会掩盖实现细节。
- **决策**：约 80 行 `TokenBucket`，注入时钟便于测试，LRU 限制桶数量。
- **代价**：单机语义；换来完全可控、可解释。

### ADR-007 固定线程池 + 有界队列 + AbortPolicy
- **背景**：探测是阻塞 IO，必须限制并发；过载时要有确定行为。
- **决策**：饱和立即 503，而不是 `CallerRunsPolicy` 或无限队列。
- **代价**：高压下拒绝请求；换来故障不扩散、延迟可控。

### ADR-008 批次 deadline 与 `ABORTED`
- **背景**：批量探测的最坏耗时随目标数增长。
- **决策**：每批次共享 deadline，超时目标标记 `ABORTED`，任务状态 `PARTIAL`。
- **代价**：调用方可能拿到部分结果；换来 HTTP/任务线程有确定的上限。

### ADR-009 任务取消采用协作式
- **背景**：异步任务提交后需要可止损；`CompletableFuture.cancel(true)` 不会中断正在执行的 socket。
- **决策**：`CancellationToken` + 100ms 分片检查；`PENDING` 直接 CAS 到 `CANCELLED`，
  `RUNNING` 只设置令牌，由 worker 发布终态。
- **代价**：取消延迟最长 `timeoutMs`；换来无竞态的状态机，并与共享探测/请求合并兼容。

### ADR-010 目标策略在 DNS 解析后按 IP 过滤
- **背景**：服务可探测任意目标，存在 SSRF 与 DNS rebinding 风险；只校验 hostname 字符串不够。
- **决策**：`TargetPolicy` 在解析地址之后、`connect` 之前按 CIDR 过滤；默认 `OFF` 保留本地验证，
  `DENY` 模式内置私网/回环/链路本地/组播列表；全部地址被拒返回 `BLOCKED`。
- **代价**：默认不拦截内网，生产必须显式开启；换来默认体验与安全边界的平衡。

### ADR-011 手写 OpenAPI 契约 + 漂移测试
- **背景**：需要机器可读、可校验的 API 文档，但不想为 springdoc 增加运行时依赖。
- **决策**：手写 `static/openapi.yaml`；用 SnakeYAML + `RequestMappingHandlerMapping`
  做路径/方法/枚举的契约测试。
- **代价**：spec 需手工维护；换来零运行时依赖，且 CI 能发现接口与文档脱节。

### ADR-012 请求合并采用 leader-follower
- **背景**：重复目标会放大出站连接；把真实探测二次提交到同一线程池可能线程饥饿。
- **决策**：批内去重默认开启；跨请求 single-flight 默认关闭，leader 在调用线程同步探测，
  follower 有界等待同一 future。
- **代价**：follower 占用一个探测线程；换来减少重复连接且没有死锁风险。

---

## 14. 设计问答（面试准备）

**Q1：为什么用 TCP 连接而不是 ping/ICMP？**
题目要求 TCP 探测。ICMP 需要 root/RAW socket，很多云环境禁用，而且 ICMP 通不代表端口可用。
TCP 握手成功直接说明“目标端口可连接”，对服务可用性更有意义。`TcpProber` 接口可以扩展 ICMP 实现。

**Q2：connect 成功就代表服务正常吗？**
不代表。它只证明网络路径可达且端口在监听，不证明应用层协议正常（例如进程假死但仍 accept）。
所以状态定义是“TCP 连通性”，不是“业务健康”。需要应用层探测时应增加 HTTP/自定义协议探测器。

**Q3：`REFUSED` 和 `TIMEOUT` 有什么区别？**
`REFUSED` 收到 RST，说明主机可达但端口没监听（或防火墙 reject）；`TIMEOUT` 没有任何响应，
通常是防火墙 DROP、路由黑洞或网络不通。前者更像“服务没起”，后者更像“网络问题”。

**Q4：DNS 解析没有超时参数，你怎么处理？**
把 `getAllByName` 提交到独立线程池，用 `Future.get(dnsTimeout)` 限时。超时后 `cancel(true)`，
但原生解析可能不响应中断，所以线程池固定 16、且提交量受探测线程数约束，保证阻塞有界。

**Q5：为什么用两个并发限制（信号量 + 线程池）？**
线程池限制全局资源；信号量限制单个批次的在途任务，避免一个 200 目标请求占满 128 个线程。
信号量在提交侧获取，防止任务占着线程等许可导致线程饥饿。

**Q6：批次 deadline 到了，正在执行的探测怎么办？**
标记为 `ABORTED` 并取消 Future。`CompletableFuture.cancel` 不会强制中断正在执行的 socket 调用，
但每个 socket 自身有 connect 超时，所以底层调用会在有限时间内结束并释放 permit。
客户端拿到的是“未得出结论”，而不是“不可达”。

**Q7：为什么池满时返回 503 而不是排队？**
探测是外部依赖型操作，排队只会把延迟放大到超时，并占住 HTTP 线程。
快速失败让调用方退避重试，同时保护服务自身。`AbortPolicy` 是刻意选择。

**Q8：限流为什么按 IP/API Key，而不是全局？**
全局桶会让一个客户端打满后影响所有用户。按客户端分桶更公平。单机内存计数是明确的局限，
多实例需要 Redis 或网关限流。

**Q9：为什么不信任 X-Forwarded-For？**
XFF 可以被客户端伪造。默认使用 TCP 连接的 `remoteAddr`；只有部署在可信代理后，
显式开启 `ratelimit.trust-forwarded-for` 才读取 XFF。

**Q10：任务存储为什么用 TTL？会不会删掉正在运行的任务？**
已完成任务保留 15 分钟供轮询；运行中任务只有在创建超过 `4 × ttl` 时才视为遗留任务清理。
正常批次有 30s deadline，不会被误删。

**Q11：结果顺序如何保证？**
提交时按输入顺序保存 `CompletableFuture` 列表，收集时按索引 `get`，因此输出顺序与输入一致，
即使完成顺序不同。

**Q12：一个任务的结果什么时候算 `COMPLETED`、什么时候算 `PARTIAL`？**
所有目标都有最终结论（SUCCESS 或 REFUSED/TIMEOUT 等）→ `COMPLETED`；
只要有目标因批次 deadline 被标记 `ABORTED` → `PARTIAL`；
任务级异常（线程池饱和、内部错误）→ `FAILED`；
客户端取消 → `CANCELLED`（优先于 `PARTIAL`）。

**Q13：如何优雅停机？**
Tomcat 停止接收新请求并等待进行中的请求；线程池 `waitForTasksToCompleteOnShutdown` 等待任务；
总等待上限 20s。异步任务若未完成，重启后会丢失（内存存储的已知限制）。

**Q14：为什么不用统一 `{code, message, data}` 返回？**
成功返回资源本体、失败返回 RFC 9457，HTTP 语义清晰，Spring 原生支持。
代价是两种结构，但对 HTTP API 是标准做法，也便于 OpenAPI 描述。

**Q15：如果要做分布式部署，需要改什么？**
1. `TaskStore` 换 Redis（任务 + TTL）；
2. 限流换 Redis + Lua 或放到网关；
3. `/readyz` 增加依赖检查；
4. 任务执行改为队列消费（如 Redis Stream/Kafka），避免多实例重复执行。

**Q16：任务取消是怎么实现的？为什么不是强杀 socket？**
`DELETE` 只设置 `CancellationToken`；`PENDING` 直接 CAS 到 `CANCELLED`，`RUNNING` 由 worker
在 100ms 分片检查点观察到后停止提交/等待，未完成目标标记 `ABORTED`。强杀 socket 需要持有
底层连接，且会与共享探测（single-flight）冲突；协作式取消的延迟被单目标超时约束，仍然有界。

**Q17：SSRF / DNS rebinding 怎么防？**
在 DNS 解析之后、`connect` 之前，用 `TargetPolicy` 对实际 `InetAddress` 做 CIDR 过滤；
被拒地址不会进入连接循环。因为连接使用的是已校验的同一个 `InetAddress`，没有二次解析，
所以不存在“校验时公网、连接时内网”的窗口。默认 `OFF`，生产开启 `DENY` 或 `ALLOW`。

**Q18：IPv6 字面量怎么校验，为什么不会触发 DNS？**
`Ipv6Literal` 是纯字符串解析器：处理 `::` 压缩、内嵌 IPv4、zone id，按组数判断合法性；
不调用 `InetAddress.getByName`，所以非法输入不会变成一次 DNS 查询。方括号在
`ProbeRequestNormalizer` 里去掉，探测阶段只处理裸字面量。

**Q19：为什么不用 springdoc 生成 OpenAPI？**
避免新增运行时依赖和启动期扫描；手写契约更可控，也能体现 API 设计意图。
`OpenApiContractTest` 用 MVC 的映射表与契约做双向比对，足以在 CI 中发现“加了接口没写文档”
或“删了接口没删文档”，同时校验状态枚举和错误码是否同步。

**Q20：single-flight 为什么默认关闭？合并会带来什么代价？**
它把同一目标的“每个请求各发一次连接”变成“共享一次连接”，属于可观测的行为变化；
follower 在等待期间占用探测线程，节省的是连接数而不是线程数。默认关闭、按需开启更稳妥。
批内去重不受此影响，默认开启。

---

## 15. 已知限制

1. 任务与限流状态都在单进程内存中，重启丢失、无法多实例共享。
2. IPv6 zone id（`fe80::1%eth0`）的可达性取决于本机接口与路由，语法校验不代表链路可用。
3. DNS 原生解析不可中断，极端情况下会占用 `dnsExecutor` 线程直到系统调用返回。
4. 无认证；目标策略默认 `OFF`（保留本地验证），生产应开启 `DENY`/`ALLOW` 并在网关叠加认证。
5. `/actuator` 未鉴权，生产应限制访问来源。
6. 限流是单机、按 IP/Key 的粗粒度控制，不是分布式配额。
7. 异步任务在进程停机时可能中断，且没有重试/恢复机制。
8. 取消是协作式的：任务状态约 100ms 内变为 `CANCELLED`，但已阻塞的 socket 要等自身超时
   才释放线程（最长 `timeoutMs`，上限 10s）。
9. OpenAPI 契约测试校验路径、方法、枚举与错误码，不做完整的 JSON Schema 校验；
   完整校验需要额外的校验器依赖。
10. single-flight 默认关闭；开启后 follower 占用探测线程等待，且只合并在途探测，
    不缓存结果（短 TTL 缓存未实现）。

## 16. 演进路线

```text
短期（1 周）
  ├─ OpenAPI 3 文档 + Swagger UI
  ├─ API Key 鉴权中间件
  └─ 目标 CIDR 白名单/黑名单

中期（1 个月）
  ├─ Redis TaskStore + 分布式令牌桶
  ├─ 任务取消接口 DELETE /tasks/{id}
  └─ ICMP / HTTP 探测器（TcpProber 扩展）

长期
  ├─ 任务队列化（Redis Stream/Kafka）+ 多实例 worker
  ├─ OpenTelemetry 链路追踪
  └─ 结果持久化与历史查询（Postgres/ClickHouse）
```
