# 增强设计：Iteration 2

> 基线 commit：`caacfa8`　|　日期：2026-11-27　|　状态：**P0 + 亮点 A/B/C + IPv6 + OpenAPI 已实施**
>
> **实施状态（2026-11-27）**：P0 已完成（49 → 61，T1–T6 + 三个小修）；
> **亮点 A（任务取消）已完成**（61 → 74，含 `DELETE`、`CANCELLED` 状态机、协作式取消与端到端测试）；
> **亮点 C（目标安全策略）已完成**（74 → 88，含 `TargetPolicy`、CIDR、DNS 解析后过滤、`BLOCKED`）；
> **IPv6 字面量已完成**（88 → 131，裸/方括号/zone id，纯字符串解析）；
> **OpenAPI 契约已完成**（131 → 134，手写契约 + 路径/方法/枚举漂移测试）；
> **亮点 B（请求合并）已完成**（134 → 141，批内去重 + 跨请求 single-flight；TTL 缓存未做）；
> 剩余增强（并发舱壁、TTL 缓存、持久化等）为可选项。
>
> 关联文档：[README](../README.md)、[详细设计](DESIGN.md)、[项目约束](../CLAUDE.md)

本文基于当前仓库的现状评估，围绕三个方面展开：

1. 现在**已经有什么、缺什么**；
2. 哪些增强值得做，以及它们的**业务价值与实现风险**；
3. 每一项**具体怎么设计**（接口、状态机、竞态、配置、测试、风险、工时）。

本文记录迭代二的增强设计与实施状态；具体改动已在仓库中。所有增强均遵循「**不改变现有 API 默认行为**」的原则。

---

## 0. 结论摘要（TL;DR）

- 题目要求的功能**已全部实现**；本文列出的 P0 与增强项也已完成，当前 141 个测试。
- 本次优先实施的三件事（按业务价值与实现风险排序）：
  1. **异步任务取消** —— 补全异步语义，状态机与并发竞态最复杂；
  2. **请求合并（single-flight）** —— 重复目标只探测一次，验证并发与资源控制设计；
  3. **目标安全策略（CIDR + DNS rebinding 防护）** —— 补上当前最大的安全短板。
- 快速增强项：**IPv6 字面量**、**OpenAPI 契约 + 漂移测试**、**可观测性补全**。
- 明确**不建议**在本次交付中做：Redis/分布式、鉴权、持久化、UI、流式接口。
  这些对当前交付目标帮助有限，但会显著增加回归风险。
- 先做 **P0 工程收尾**（补失败分支测试 + 3 个小修），再动任何新功能。

---

## 1. 现状评估

### 1.1 已实现能力

| 能力 | 实现 | 证据 |
| --- | --- | --- |
| 同步批量探测 | `POST /api/v1/probes` | `ProbeController` |
| 异步任务 | `POST /tasks` + `GET /tasks/{id}` | `TaskController` / `TaskService` |
| 原生 TCP 探测 | `Socket.connect` + 错误分类 | `SocketTcpProber` |
| DNS 超时隔离 | 独立线程池 + `Future.get` | `SocketTcpProber` |
| 两级并发控制 | 批次信号量 + 全局线程池 | `ProbeBatchRunner` |
| 批次 deadline | `ABORTED` + `PARTIAL` | `ProbeBatchRunner` |
| 令牌桶限流 | 自研，按 Key/IP 分桶 | `TokenBucket` / `RateLimitInterceptor` |
| 内存 TTL 任务存储 | 定时清理 + 容量淘汰 | `InMemoryTaskStore` |
| 统一错误模型 | RFC 9457 + `code` + `traceId` | `GlobalExceptionHandler` |
| 可观测性 | MeterRegistry + Prometheus + MDC | `ProbeMetrics` / `TraceIdFilter` |
| 优雅停机 | Tomcat + 线程池 | `application.yml` / `ExecutorConfig` |
| 测试 / 文档 / 部署 | 49 测试、README、DESIGN、Docker、CI | 仓库 |

### 1.2 评分表

| 维度 | 评分 | 说明 |
| --- | --- | --- |
| 需求覆盖 | 5 / 5 | 题目中的硬性要求全部满足 |
| 正确性 / 健壮性 | 4 / 5 | 超时、容量、背压齐全；缺取消、缺目标策略 |
| 并发设计 | 4.5 / 5 | 信号量在提交侧、deadline、有界队列都是加分项 |
| 安全 | 2 / 5 | 输入校验和资源上限有，但**无鉴权、无 SSRF 防护** |
| 可观测性 | 4 / 5 | 指标/日志/traceId 完整；缺队列深度、拒绝计数、W3C trace 透传 |
| 测试 | 4 / 5 | 49 个测试覆盖主路径；**失败分支覆盖不足** |
| 文档 | 5 / 5 | README + DESIGN（含 ADR 与实现步骤） |
| 可运维性 | 3.5 / 5 | Docker/健康检查齐全；单实例内存存储 |
| 可扩展性 | 4 / 5 | `TcpProber`、`TaskStore` 接口已留好 |

> 上表是迭代二开始前的基线评估；完成情况见文首状态。

**结论**：足以交付；想拉开差距，应集中在**异步语义完整性**、**并发资源优化**、**安全边界**。

### 1.3 缺口与增强点

| 项 | 类型 | 现状 | 影响 | 优先级 |
| --- | --- | --- | --- | --- |
| 任务取消 | 缺口 | 无 `CANCELLED`、无取消接口 | 异步任务提交后无法止损 | **P1** |
| 目标网段策略 | 缺口 | 任意目标都可探测 | SSRF / 内网探测风险 | **P1** |
| 重复目标 | 优化 | 每个目标独立探测 | 重复请求放大出站连接 | P1 |
| IPv6 字面量 | 缺口 | 校验层只接受 hostname/IPv4 | 常见目标被 400 拒绝 | P1 |
| OpenAPI | 缺口 | 只有 Markdown 文档 | 契约不可机器校验 | P2 |
| 客户端并发舱壁 | 优化 | 只有请求速率限流 | 单客户端可占满全局池 | P2 |
| 失败分支测试 | 缺口 | deadline/503/API Key 未覆盖 | 关键行为缺少自动化证据 | **P0** |
| 队列深度/拒绝指标 | 优化 | 只有探测结果指标 | 饱和不可观测 | P2 |
| 持久化 | 缺口 | 重启丢任务 | 单实例语义已文档化 | P3 |
| 鉴权 | 缺口 | 无 | 生产必需，但题目未要求 | P3 |
| 分布式 | 缺口 | 单机 | 超出本题范围 | P3 |

### 1.4 设计关注点（边界与风险）

1. **任务取消**：PENDING/RUNNING 的语义，以及正在执行的 socket 的延迟边界。
2. **重复探测**：批内去重与跨请求合并的收益、代价和默认策略。
3. **目标安全**：SSRF、DNS rebinding 与 CIDR 策略的默认值。
4. **IPv6**：字面量校验、方括号/zone id，以及校验阶段不触发 DNS 的约束。
5. **过载**：有界队列、快速失败和可观测指标。
6. **限流**：单机语义与多实例演进。
7. **存储**：内存 TTL 的边界与替换方案。

本文第 4–7 节给出新增增强的设计；过载、限流与存储沿用现有设计（见 [DESIGN.md](DESIGN.md)）。

### 1.5 不做什么（避免过度设计）

| 不做 | 原因 |
| --- | --- |
| Redis / 分布式任务队列 | 本题是单实例交付；引入外部依赖会破坏「clone 即跑」 |
| 数据库持久化 | 收益低、回归风险高；已有 `TaskStore` 接口作为演进点 |
| 完整鉴权体系 | 题目未要求；`X-API-Key` 已作为限流维度，文档已注明边界 |
| Web UI / 可视化大屏 | 与「探测服务」核心无关 |
| 流式探测接口 | 并发与背压复杂度高，3 天内风险大于收益 |

---

## 2. 迭代原则

1. **默认行为不变**：新能力默认关闭或仅新增字段/接口；不修改现有响应语义。
2. **先测试后行为**：P0 的失败分支测试必须先在当前代码上跑通（或跑红），再改实现。
3. **每个亮点必须有失败模式**：写清楚超时、取消、饱和、竞态时会发生什么。
4. **不引入探测库**；新增运行时依赖必须给出 ADR（`docs/DESIGN.md` §13）。
5. **可降级**：每个增强都有配置开关，出问题能一键回到当前行为。
6. **可观测**：新增能力必须配指标或日志，否则不算完成。

---

## 3. P0：工程收尾设计（先做，约 2–3 小时）

### 3.1 失败分支测试矩阵

当前 49 个测试覆盖了主路径，但以下分支没有自动化证据。建议按表中顺序补齐：

| # | 测试 | 构造方式 | 断言 |
| --- | --- | --- | --- |
| T1 | 批次 deadline 截断 | `ProbeProperties(..., batchDeadlineMs=100)`；假 prober sleep 300ms；4 目标 | 返回 4 个 `ABORTED`；耗时 < 1s；并发测试池可关闭 |
| T2 | `PARTIAL` 判定 | 直接构造 `ProbeTask.complete([success, aborted])` | `status == PARTIAL`，`completed == 2` |
| T3 | 线程池饱和 → 503 | mock `Executor` 抛 `TaskRejectedException` 构造 `TaskService` | 抛 `BusinessException(CAPACITY_EXCEEDED)`；store 中无孤儿任务 |
| T4 | API Key 分桶隔离 | 容量 3 的测试上下文；Key-A 连发 4 次，Key-B 发 1 次 | Key-A 第 4 次 429；Key-B 200 |
| T5 | 畸形 JSON | `POST /api/v1/probes` body `{"targets":[` | 400，`code=INVALID_ARGUMENT`，`application/problem+json` |
| T6 | timeout 下限 | `timeoutMs=99` | 400，`errors.timeoutMs` 存在 |
| T7 | 取消（实现取消后） | 慢 prober + 取消令牌 | 任务 `CANCELLED`；未完成结果 `ABORTED` |
| T8 | 策略阻断（实现策略后） | mock DNS 返回 `127.0.0.1`，开启 deny | 结果 `BLOCKED`，未发起 connect |

测试文件落点：

- `src/test/java/io/github/tcpprobe/probe/ProbeBatchRunnerTest.java`（T1）
- `src/test/java/io/github/tcpprobe/task/ProbeTaskTest.java`（T2，新建）
- `src/test/java/io/github/tcpprobe/task/TaskServiceTest.java`（T3，新建）
- `src/test/java/io/github/tcpprobe/web/RateLimitIntegrationTest.java`（T4）
- `src/test/java/io/github/tcpprobe/web/ProbeApiIntegrationTest.java`（T5/T6）

### 3.2 三个小修

#### 3.2.1 线程池重复初始化

`ExecutorConfig.buildExecutor()` 末尾调用了 `executor.initialize()`，而 `ThreadPoolTaskExecutor`
作为 Spring Bean 还会走 `afterPropertiesSet()`，会再建一次底层线程池。当前没有线程泄漏
（core 线程是懒创建的），但属于多余操作。

**修改**：删除 `executor.initialize()`，把生命周期交给 Spring。

#### 3.2.2 4xx 错误日志带堆栈

`GlobalExceptionHandler.handleUnexpected` 对 `ErrorResponse`（404/405/415）统一
`log.atWarn().setCause(ex)`，会把 404 的堆栈打出来，污染日志。

**修改**：

```java
if (status.is4xxClientError()) {
    log.debug("request rejected with {}: {}", status.value(), ex.getMessage());
} else {
    log.error("request failed with {}", status.value(), ex);
}
```

#### 3.2.3 纯数字点分主机名

`HostValidator` 目前把 `1.2.3`、`999.999.999`、`1.2.3.4.5` 当作合法 hostname 放行，
但它们几乎一定是用户写错的 IP。

**修改**：在 IPv4 分支之后增加一条规则：

```java
if (host.matches("[0-9.]+")) {
    return false; // 纯数字点分但不是合法 IPv4，按错误 IP 拒绝
}
```

同时更新 `HostValidatorTest`：把 `1.2.3` 从合法用例移到非法用例，
新增 `999.999.999`、`1.2.3.4.5`、`12345`。

#### 3.2.4（可选）配置一致性校验

在 `ApplicationRunner` 中增加启动校验，配置矛盾时**直接启动失败**而不是运行期报错：

- `probe.defaultTimeoutMs <= probe.maxTimeoutMs`
- `probe.batchParallelism <= probe.globalMaxConcurrency`
- `probe.batchDeadlineMs >= probe.maxTimeoutMs`（否则大批次必然被截断）

### 3.3 验收标准

- `./mvnw test` 全绿，测试数从 49 增至 **61**（已达成）；
- README 的测试表与数量同步更新；
- `./scripts/smoke-test.sh` 通过；
- 提交后从远程 clone 再跑一遍（防止漏提交）。

---

## 4. 亮点 A：异步任务取消（已实现）

### 4.1 动机

当前异步任务一旦提交就无法止损：客户端取消、上游超时、用户关闭页面后，后台仍会跑完整个批次。
补上取消能力后，异步接口才具备完整的生命周期语义，也能讲清楚**状态机与竞态**。

### 4.2 现状与问题

- `TaskStatus` 只有 `PENDING / RUNNING / COMPLETED / PARTIAL / FAILED`，没有取消终态。
- `ProbeBatchRunner.run()` 的 `CompletableFuture` 列表是方法局部变量，`TaskService` 拿不到，无法取消。
- `CompletableFuture.cancel(true)` **不会中断**已经在执行的 `Socket.connect`（它只会让 future 进入
  cancelled 状态，底层任务继续跑）。这一点必须设计时明确，不能假装取消是即时的。

### 4.3 方案：协作式取消（cooperative cancellation）

#### 4.3.1 状态机

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> CANCELLED : DELETE（CAS）
    PENDING --> RUNNING : worker 开始执行
    RUNNING --> CANCELLED : worker 观察到取消令牌
    RUNNING --> COMPLETED : 所有目标有最终结果
    RUNNING --> PARTIAL : 批次 deadline 截断
    RUNNING --> FAILED : 任务级错误
    COMPLETED --> [*]
    PARTIAL --> [*]
    CANCELLED --> [*]
    FAILED --> [*]
```

**状态所有权规则（关键）**：

- `PENDING`：任何线程都可以 `CAS(PENDING → CANCELLED)`；已排队的 runnable 启动后发现状态已是终态，直接返回。
- `RUNNING`：**只有 worker 线程**能把状态迁移到终态；`cancel` 只设置取消令牌，不直接改状态。
  这样可以避免 `cancel` 与 `complete` 的写竞争。
- 终态不可变；重复取消是幂等的。

#### 4.3.2 取消令牌

```java
public final class CancellationToken {
    private final AtomicBoolean cancelled = new AtomicBoolean();

    public boolean cancel() {
        return cancelled.compareAndSet(false, true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }
}
```

`ProbeTask` 持有令牌；`TaskService.cancel(id)` 调用 `token.cancel()`。

#### 4.3.3 Runner 改造

`ProbeBatchRunner.run(targets, timeoutMs, listener, token)`：

1. 提交循环每轮检查 `token.isCancelled()`，已取消则停止提交；
2. 等待结果时**分片等待**（例如每 100ms 一次），每片检查令牌；
3. 取消后：
   - 对未完成的 future 调用 `cancel(true)`（只停止等待，不保证中断底层 socket）；
   - 未完成目标标记 `ABORTED("cancelled by client")`；
   - 已完成的探测保留真实结果；
4. worker 返回后调用 `task.complete(results, now)`，由 `complete` 统一判定终态。

```java
// 等待阶段的核心逻辑（示意）
while (true) {
    if (token.isCancelled()) {
        future.cancel(true);
        return ProbeResult.aborted(target, "cancelled by client");
    }
    try {
        return future.get(Math.min(remainingMs, 100), TimeUnit.MILLISECONDS);
    } catch (TimeoutException slice) {
        // 不是批次 deadline，只是分片超时；继续循环检查取消
    }
}
```

分片等待的代价是每 100ms 一次唤醒；相比「取消要等到 2 秒 probe 结束」，这个开销可以接受。

#### 4.3.4 取消的延迟与边界

| 场景 | 行为 | 最坏延迟 |
| --- | --- | --- |
| 任务还在 `PENDING` | 立即 CAS 为 `CANCELLED` | 0 |
| 任务 `RUNNING`，正在等待结果 | 下次分片检查时返回（≤100ms） | ~100ms |
| 底层 `Socket.connect` 正在阻塞 | future 被取消，但 socket 继续到自身超时 | 最长 `timeoutMs`（≤10s） |
| 任务已完成 | 幂等返回当前终态，不做任何变更 | 0 |

> **设计取舍**：v1 不主动 `close()` 正在连接的 socket。原因：
> 1. `CompletableFuture` 不暴露底层 socket；
> 2. 如果后续启用跨请求合并（第 5 节），关闭 socket 会影响其他等待同一结果的请求；
> 3. 每个探测自身有超时，后台线程不会永久占用。
>
> 若确实需要毫秒级取消，可在 v2 引入 `ProbeCancellationContext`，让 `SocketTcpProber`
> 注册当前 socket，取消时 `close()` 触发 `SocketException`。但这会与 single-flight 的共享语义冲突，
> 需要引用计数，复杂度显著上升。

#### 4.3.5 任务完成判定

`ProbeTask.complete(results, now)`：

```java
this.results = List.copyOf(results);
this.completed.set(results.size());
this.finishedAt = now;
if (cancelRequested.get()) {
    this.status.set(TaskStatus.CANCELLED);
} else if (results.stream().anyMatch(r -> r.status() == ProbeStatus.ABORTED)) {
    this.status.set(TaskStatus.PARTIAL);
} else {
    this.status.set(TaskStatus.COMPLETED);
}
```

`CANCELLED` 优先于 `PARTIAL`：取消是调用方主动行为，比 deadline 截断更重要。

### 4.4 API 契约

```http
DELETE /api/v1/tasks/{id}
```

| 场景 | HTTP | Body |
| --- | --- | --- |
| `PENDING`，立即取消 | `200` | `TaskView`，`status=CANCELLED` |
| `RUNNING`，已受理取消 | `202` | `TaskView`，`status=RUNNING`，`cancelRequested=true` |
| 已是终态 | `200` | 原 `TaskView`（幂等） |
| 不存在/已过期 | `404` | ProblemDetail `TASK_NOT_FOUND` |

`TaskView` 新增字段：

```json
{
  "taskId": "...",
  "status": "RUNNING",
  "cancelRequested": true,
  "completed": 3,
  "total": 10,
  "...": "..."
}
```

向后兼容：新增字段不影响现有客户端。

### 4.5 指标与日志

- `task_cancelled_total`（Counter）：取消请求数；
- `task_cancel_latency_seconds`（Timer）：从 `DELETE` 到任务进入 `CANCELLED` 的耗时；
- 日志：`task {} cancellation requested` / `task {} cancelled after {} completed results`。

### 4.6 代码落点

| 文件 | 改动 |
| --- | --- |
| `task/TaskStatus.java` | 新增 `CANCELLED` |
| `task/ProbeTask.java` | 新增 `CancellationToken`、`cancelRequested` 快照、`complete` 判定 |
| `task/TaskService.java` | 新增 `cancel(id)`；`run` 传入令牌 |
| `task/TaskController.java`（实际在 `web`） | 新增 `@DeleteMapping("/{id}")` |
| `probe/ProbeBatchRunner.java` | `run` 重载 + 分片等待 + 取消检查 |
| `web/dto/TaskView.java` | 新增 `cancelRequested` |
| `web/GlobalExceptionHandler.java` | 无需改动（复用 `TASK_NOT_FOUND`） |
| `README.md` / `docs/DESIGN.md` | API、状态机、限制 |

### 4.7 测试

- `DELETE` 一个 `PENDING` 任务 → 200 `CANCELLED`；
- 慢 prober 下 `DELETE` 一个 `RUNNING` 任务 → 202，随后轮询到 `CANCELLED`，未完成结果是 `ABORTED`；
- 重复 `DELETE` 终态任务 → 200，状态不变；
- `DELETE` 不存在任务 → 404；
- 取消与完成竞态：用 `CountDownLatch` 卡在 `complete` 前调用取消，断言最终状态一致（要么 COMPLETED，要么 CANCELLED，不能两者都出现）。

### 4.8 工作量与风险

- 工作量：**0.5 天**（含测试与文档）；
- 风险：中等。主要风险是状态竞态与「取消不即时」的认知偏差；用「状态所有权规则 + 分片等待」控制。
- 降级：`task.cancel-enabled=false` 时不暴露 `DELETE`（返回 404/405），行为回到当前。

---

## 5. 亮点 B：请求合并（single-flight）与可选短 TTL 缓存（已实现；TTL 缓存未做）

### 5.1 动机

批量探测与轮询场景下，同一 `host:port` 经常被多个请求、甚至同一批次重复提交。
当前实现会对每个目标独立发起 TCP 连接，造成出站连接放大。
请求合并能在**不改变探测语义**的前提下减少重复工作，是很好的并发设计素材。

### 5.2 第一层：批内去重（低风险，建议先做）

同一请求内完全相同的 `(host, port)` 只探测一次，再把结果按位置映射回去。

```text
输入: [A, B, A, C, A]
唯一: [A, B, C]  → 3 次探测
输出: [A', B', A', C', A']  （顺序与输入一致）
```

- 语义安全：同一批次内时间差极小，结果可以复用；
- 实现：`LinkedHashMap<ProbeKey, Integer>` 记录首次出现位置，探测后按索引回填；
- 配置：`probe.dedupe-batch=true`（默认开启，纯优化，不改变可观测结果）；
- 指标：`probe_deduped_total`。

这一层没有跨请求的时序问题，建议**优先实现**。

### 5.3 第二层：跨请求 single-flight（亮点）

多个并发请求探测同一目标时，只有一个「leader」真正发起探测，其余请求等待同一结果。

#### 5.3.1 为什么不能简单地把探测再 submit 到线程池

如果 leader 已经在 `probeExecutor` 线程上，再把真正的探测 `supplyAsync` 回同一个线程池，
在池满时会出现「所有线程都在等自己提交的任务」的**线程饥饿/死锁**。
因此采用 **leader-follower**：leader 在当前线程同步执行探测，follower 只等待 future。

```java
public ProbeResult probe(ProbeTarget target, ProbeOptions options) {
    ProbeKey key = ProbeKey.of(target, options); // host 归一化 + port + timeoutMs
    CompletableFuture<ProbeResult> mine = new CompletableFuture<>();

    CompletableFuture<ProbeResult> existing = flights.putIfAbsent(key, mine);
    if (existing != null) {
        return awaitJoined(existing, options); // follower
    }

    try {
        ProbeResult result = delegate.probe(target, options); // leader 在本线程执行
        mine.complete(result);
        return result;
    } catch (RuntimeException e) {
        mine.completeExceptionally(e);
        throw e;
    } finally {
        flights.remove(key, mine); // best-effort，允许极小的重复窗口
    }
}
```

#### 5.3.2 关键设计点

- **Key 归一化**：`host.toLowerCase(Locale.ROOT)`、去掉末尾 `.`；包含 `timeoutMs`
  （不同预算的结果不可互换）。
- **Follower 必须有上限等待**：`existing.get(remainingBudget)`；超时后返回 `ABORTED`，
  不能无限等待 leader。
- **Leader 异常**：`completeExceptionally`，follower 映射为 `IO_ERROR`，不能卡死。
- **移除时机**：leader 完成后立即 `remove(key, mine)`；新请求从这一刻起发起新探测。
  存在极小的「已完成但还没移除」窗口，最坏情况是多一次探测，可接受。
- **取消交互**：某个任务取消时，follower 停止等待，但**不会**取消共享探测；
  leader 的探测也会继续完成，避免影响其他等待者。这是 v1 不做主动 socket close 的另一个原因。
- **线程成本**：follower 会占用一个 probe 线程阻塞等待。合并节省的是**出站连接**，
  不是线程；线程总量仍由 128 的池上限约束。这一点在文档中明确说明。

#### 5.3.3 状态示意图

```mermaid
sequenceDiagram
    participant A as 请求 A（leader）
    participant B as 请求 B（follower）
    participant SF as SingleFlightProber
    participant P as SocketTcpProber

    A->>SF: probe(key)
    SF->>SF: putIfAbsent(key, future) = null（成为 leader）
    A->>P: probe()（当前线程同步执行）
    B->>SF: probe(key)
    SF-->>B: 已存在的 future（follower）
    P-->>A: ProbeResult
    A->>SF: future.complete(result); remove(key)
    SF-->>B: 同一份 ProbeResult
```

### 5.4 可选：短 TTL 结果缓存（未实现）

> **默认关闭**。探测结果是时间敏感的，缓存会改变语义，必须显式开启并写清 TTL。

- Key：`host|port|timeoutMs`；
- 只缓存 `SUCCESS`（握手成功最稳定；`REFUSED/TIMEOUT` 可能是瞬时状态，缓存风险高）；
- TTL：`probe.cache-ttl`，默认 `0`，上限建议 `1000ms`；
- 容量：`probe.cache-max-entries`，LRU 淘汰（复用 `LinkedHashMap` 思路）；
- 指标：`probe_cache_hits_total` / `probe_cache_misses_total`；
- 语义：命中时 `message` 追加 `cached`，或在结果中增加 `cached: true` 字段（新增字段，向后兼容）。

**取舍**：TTL 越长，命中率越高，但「端口刚刚关闭」被掩盖的时间也越长。默认关闭是最稳妥的选择。

### 5.5 配置

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `probe.dedupe-batch` | `true` | 批内去重 |
| `probe.single-flight-enabled` | `false` | 跨请求合并 |
| `probe.cache-ttl` | `0` | 结果缓存 TTL，`0` 表示关闭 |
| `probe.cache-max-entries` | `10000` | 缓存容量 |

### 5.6 代码落点

| 文件 | 改动 |
| --- | --- |
| `probe/ProbeKey.java` | 新建，key 归一化 |
| `probe/SingleFlightProber.java` | 新建，装饰 `TcpProber` |
| `probe/ProbeCache.java` | 新建（可选） |
| `probe/ProbeBatchRunner.java` | 批内去重 |
| `config/ProbeProperties.java` | 新增配置项 |
| `ProbeMetrics` / `application.yml` | 指标与配置 |

### 5.7 测试

- 两个并发请求同一目标 → 假 prober 只被调用 1 次，两个结果相等；
- 不同 port / 不同 timeout → 调用 2 次；
- leader 抛异常 → follower 得到 `IO_ERROR`，不悬挂；
- follower 超时 → 返回 `ABORTED`，leader 正常完成；
- 批内 `[A, B, A]` → 探测 2 次，输出 3 条且顺序正确；
- 取消一个 follower → 不影响 leader 与另一个 follower。

### 5.8 工作量与风险

- 工作量：批内去重 **0.2 天**；跨请求 single-flight **0.3 天**；缓存 **0.2 天**；
- 风险：中等。最大风险是死锁与 follower 无界等待；用 leader-follower + 有界等待规避。
- 降级：默认关闭 single-flight / cache，只保留批内去重。

---

## 6. 亮点 C：目标安全策略（SSRF / DNS rebinding）（已实现）

### 6.1 威胁模型

服务接受任意 `host:port`，攻击者可以让服务探测：

- 云厂商元数据地址 `169.254.169.254`；
- 内网管理端口 `10.0.0.0/8`、`192.168.0.0/16`、`127.0.0.1`；
- 通过 DNS rebinding：域名解析到公网 IP 通过校验，再解析到内网 IP 发起连接。

**只在字符串层面校验 hostname 是不够的**，必须在**解析之后、连接之前**按实际 IP 过滤。

### 6.2 方案：解析后按 IP 过滤

```mermaid
flowchart LR
    H[host] --> R[DNS resolve]
    R --> A[InetAddress 列表]
    A --> P{TargetPolicy}
    P -->|allowed| S[Socket.connect]
    P -->|全部被拒| B[ProbeStatus.BLOCKED]
```

#### 6.2.1 模式

| 模式 | 行为 | 用途 |
| --- | --- | --- |
| `OFF` | 不检查（当前行为） | 本地开发、测试、演示 |
| `DENY` | 命中 deny 列表的地址被过滤 | 生产默认推荐 |
| `ALLOW` | 只允许命中 allow 列表的地址 | 高安全场景 |

配置示例：

```yaml
probe:
  target-policy:
    mode: ${PROBE_TARGET_POLICY_MODE:OFF}
    deny-cidrs:
      - 0.0.0.0/8
      - 10.0.0.0/8
      - 100.64.0.0/10
      - 127.0.0.0/8
      - 169.254.0.0/16
      - 172.16.0.0/12
      - 192.168.0.0/16
      - 224.0.0.0/4
      - 240.0.0.0/4
```

> **默认必须是 `OFF`**：当前 smoke 测试和本地验证都依赖 `127.0.0.1`，默认开启会破坏「clone 即跑」。
> 生产通过环境变量开启，并在 README 的安全章节写清楚。

#### 6.2.2 CIDR 解析

- IPv4：4 字节 → `int`，按前缀做掩码比较；
- IPv6：16 字节逐字节比较（可复用同一接口）；
- **IPv4-mapped IPv6 归一化**：`::ffff:127.0.0.1` 必须按 IPv4 判断，否则可绕过 deny 列表；
- 启动时解析配置，非法 CIDR **直接启动失败**（fail fast）。

```java
record Cidr(byte[] network, int prefixLength) {
    boolean contains(InetAddress address) {
        byte[] candidate = normalize(address); // mapped IPv6 → IPv4
        // 比较前 prefixLength 位
    }
}
```

#### 6.2.3 多地址处理

- 逐个检查解析结果，**过滤掉被拒绝的地址**；
- 只要还有一个允许的地址，就继续探测；
- 全部被拒绝 → `BLOCKED`，不发起任何连接；
- 这样既防住了「一个域名同时解析到公网和内网」的绕过，也保留了多 A 记录的可用性。

#### 6.2.4 为什么没有 TOCTOU

`Socket.connect(new InetSocketAddress(validatedAddress, port), timeout)` 使用的是**已经校验过的
`InetAddress` 对象**，不会再次解析，因此不存在「校验时公网、连接时内网」的 DNS rebinding 窗口。

### 6.3 新状态 `BLOCKED`

```java
BLOCKED  // 目标策略拒绝了所有解析地址；未发送任何报文
```

- 按目标返回，请求本身仍是 `200`（与 `REFUSED` 一致：探测任务成功执行，只是目标被策略拦截）；
- `BatchProbeResponse.failed` 统计包含 `BLOCKED`；
- README 状态表、`ProbeStatus` 枚举、指标标签同步更新。

> 注意：新增枚举值对「穷举 switch」的客户端是破坏性变更。README 需要明确提示
> 「客户端应容忍未知状态」。这是本次迭代唯一的向后兼容风险点。

### 6.4 代码落点

| 文件 | 改动 |
| --- | --- |
| `probe/TargetPolicy.java` | 新建，模式 + CIDR 匹配 |
| `probe/Cidr.java` | 新建，IPv4/IPv6 CIDR |
| `probe/SocketTcpProber.java` | 解析后过滤地址；全部拒绝返回 `BLOCKED` |
| `probe/ProbeStatus.java` | 新增 `BLOCKED` |
| `config/ProbeProperties.java` 或新建 `TargetPolicyProperties` | 配置绑定 + 启动校验 |
| `application.yml` / README / DESIGN | 配置、安全说明 |

### 6.5 测试

- CIDR 解析：合法/非法前缀、边界地址、网络地址与广播地址；
- deny：`127.0.0.1`、`10.1.2.3`、`169.254.169.254` → `BLOCKED`；
- allow：只有列表内地址放行；
- mapped IPv6：`::ffff:127.0.0.1` 被识别为回环；
- 多地址：mock DNS 返回 `[8.8.8.8, 127.0.0.1]`，deny 时只探测 `8.8.8.8`；
- rebinding：mock DNS 返回内网地址，断言 `Socket.connect` 从未被调用（用假 connector 或 spy）。

### 6.6 工作量与风险

- 工作量：**0.5 天**；
- 风险：低-中。CIDR 匹配与 mapped IPv6 是主要坑；用表驱动测试覆盖。
- 降级：`mode=OFF` 即回到当前行为。

---

## 7. 快速增强（合计约 0.5–1 天）

### 7.1 IPv6 字面量（已实现）

**目标**：`::1`、`2001:db8::1`、`[::1]`、`fe80::1%eth0` 能通过校验并探测。

**实现**：不依赖 DNS 的纯字符串解析器 `Ipv6Literal`：

1. 去掉可选方括号；
2. 分离 `%zone`（只允许字母数字和 `.` `_` `-`，非空）；
3. 处理内嵌 IPv4（最后一段含 `.`，先用现有 IPv4 校验）；
4. 按 `::` 拆分，最多出现一次；各组 1–4 位十六进制；
5. 无 `::` 时必须恰好 8 组；有 `::` 时组数必须 < 8。

**改动**：

- `HostValidator` 增加 IPv6 分支（返回布尔值）；
- `ProbeRequestNormalizer` 去掉方括号后再构造 `ProbeTarget`；
- README 更新「IPv6 字面量不支持」的限制说明。

**测试**：合法/非法表驱动用例（`::1`、`2001:db8::1`、`::ffff:192.0.2.1`、`fe80::1%eth0`；
非法 `:::`、`1::2::3`、`2001:db8::g`、9 组地址）；探测 `::1` 本地回环成功。

### 7.2 OpenAPI 契约 + 漂移测试（已实现）

**目标**：API 文档可机器校验，避免 README 与实际实现漂移。

- 手写 `src/main/resources/static/openapi.yaml`，Spring Boot 自动暴露为 `/openapi.yaml`；
- 不引入 springdoc（避免新增运行时依赖）；如果确实需要 UI，可加一个静态 HTML 从 CDN 加载 Swagger UI，
  但需接受外部资源依赖，默认不做；
- 新增 `OpenApiContractTest`：
  1. 注入 `RequestMappingHandlerMapping`，收集所有 `path + method`；
  2. 用 SnakeYAML（Spring Boot 已传递依赖）解析 spec；
  3. 断言 `/api/**` 的每个映射都在 spec 中，spec 中不存在已删除的路径；
  4. 对错误码、`ProbeStatus` 枚举做抽样断言（防止枚举与文档脱节）。

**收益**：评审时可以直接打开 `/openapi.yaml`；CI 能发现「加了接口没写文档」。

### 7.3 `traceparent` 透传（0.1 天）

- 接受 W3C `traceparent: 00-<32hex>-<16hex>-<2hex>`；
- 若合法，MDC 的 `traceId` 使用其中的 trace-id，并回写 `traceparent`；
- 非法/缺失时回退到当前 `X-Request-Id` 逻辑；
- 不引入 OpenTelemetry SDK，保持零依赖。

### 7.4 指标补全（0.1 天）

| 指标 | 类型 | 来源 |
| --- | --- | --- |
| `probe_queue_depth` | Gauge | `ThreadPoolTaskExecutor.getThreadPoolExecutor().getQueue().size()` |
| `probe_rejected_total{reason}` | Counter | `RejectedExecutionHandler` 包装 |
| `ratelimit_rejected_total{scope}` | Counter | 拦截器 |
| `task_active` | Gauge | 任务存储统计 |
| `probe_deduped_total` / `probe_cache_hits_total` | Counter | 第 5 节 |

**原则**：标签基数固定，不把客户端 IP / API Key 放进标签。

### 7.5 客户端并发舱壁（0.5 天，时间允许再做）

当前限流只控制请求速率，单客户端仍可用多个请求占满 128 个探测线程。

**方案**：

- 新增 `ClientQuotaRegistry`（LRU + `Semaphore`），按与限流相同的 Key 分桶；
- 每次执行批次前申请 `min(batchParallelism, targets.size())` 个许可，`tryAcquire` 失败立即拒绝；
- 异步任务在 worker 真正开始执行时申请，排队阶段不占许可；
- 新错误码 `CLIENT_QUOTA_EXCEEDED(429)` + `Retry-After: 1`；
- 与限流的区别要在文档中写清：**限流 = 请求速率；舱壁 = 并发探测数**。

**风险**：需要把「客户端身份」传入 `ProbeBatchRunner`，会牵动 Controller → Service → Runner 的签名，
属于中等重构。时间不够时不做。

---

## 8. 可选增强（P3，明确不在本次范围）

| 增强 | 设计要点 | 工时 | 为什么不建议现在做 |
| --- | --- | --- | --- |
| SQLite 持久化 | `spring-boot-starter-jdbc` + `sqlite-jdbc`；WAL；单写连接；`schema.sql`；启动把 `RUNNING` 标记为 `FAILED`；`TaskStore` 新实现；`task.store=memory\|sqlite` | 0.5–1d | 收益低、回归面大，单实例内存已满足题目 |
| 重试策略 | `retries 0–2`，只重试 `TIMEOUT/IO_ERROR/RESET`；指数退避 + jitter；共享总预算；结果带 `attempts` | 0.3d | 会掩盖瞬时故障，且增加 API 复杂度 |
| 流式结果 | `POST /probes/stream`，NDJSON；完成即推送；有界队列做背压；客户端断连取消批次 | 0.5d | 并发/背压复杂，HTTP 线程占用高，风险大于收益 |
| API Key 鉴权 | 配置哈希后的 Key；`X-API-Key` 或 Bearer；常量时间比较；限流 Key 使用认证主体 | 0.5d | 题目未要求，且需要密钥管理设计 |
| 分布式 | Redis TaskStore + Lua 令牌桶 + 队列消费 | 1d+ | 超出单实例交付范围 |
| ICMP / HTTP 探测 | 实现新的 `TcpProber` 同层接口（`Prober`），按 target 类型路由 | 0.5d | 与本题「TCP」定位无关 |

---

## 9. 实施顺序与里程碑（按 2026-11-30 截止）

> 下表是实施前的排期；实际完成情况见文首状态。

| 时间 | 内容 | 产出 |
| --- | --- | --- |
| D1 晚（2–3h） | P0：T1–T6 + 3 个小修 | 55+ 测试全绿，提交并 push |
| D2 上午 | 亮点 A：任务取消（含 T7） | `DELETE /tasks/{id}`，测试与文档 |
| D2 下午 | 亮点 C：目标策略（含 T8）+ IPv6 | `BLOCKED`、CIDR、IPv6 校验 |
| D3 上午 | 亮点 B：批内去重 → single-flight | 合并逻辑与指标 |
| D3 下午 | OpenAPI + 指标补全 + 回归 | 契约测试、smoke、Docker 复验 |
| 缓冲 | 只做修 bug 和文档，不加新功能 | 可交付版本 |

**取舍建议**：

- 如果只剩半天：只做 P0 + **任务取消**（业务价值最高）；
- 如果剩一天：P0 + **任务取消 + 目标策略**；
- 如果剩一天半：再加上 **批内去重 + IPv6 + OpenAPI**；
- `single-flight` 与舱壁属于「锦上添花」，没把握就不要上，避免引入并发 bug。

---

## 10. 兼容性、回归与验收

### 10.1 API 变更清单

| 变更 | 类型 | 兼容性 | 处理 |
| --- | --- | --- | --- |
| `TaskStatus.CANCELLED` | 新增枚举值 | 对穷举 switch 不兼容 | README 提示「容忍未知状态」 |
| `ProbeStatus.BLOCKED` | 新增枚举值 | 同上 | 同上 |
| `DELETE /api/v1/tasks/{id}` | 新增接口 | 兼容 | 文档 |
| `TaskView.cancelRequested` | 新增字段 | 兼容 | 默认 `false` |
| `CLIENT_QUOTA_EXCEEDED` | 新增错误码 | 兼容 | 文档 |
| `cached` 字段（如启用缓存） | 新增字段 | 兼容 | 默认关闭 |

### 10.2 回归重点

- 同步/异步 happy path 不变；
- 默认配置下 smoke 脚本行为不变；
- 关闭所有新开关时，行为与 `caacfa8` 完全一致；
- 新增枚举值不会让现有测试失败（`ProbeMetrics` 预注册会自动多两个指标）；
- 线程池信号量、deadline 逻辑不受取消改造影响（用 T1 回归）。

### 10.3 迭代 2 完成定义（DoD）

- [ ] P0 的 T1–T6 全绿；
- [ ] 至少完成「任务取消」，且 T7 通过；
- [ ] 如实现目标策略，T8 通过，且默认 `OFF` 时 smoke 不变；
- [ ] 如实现 IPv6，`::1` 探测成功；
- [ ] `./mvnw test` 全绿，README 测试数同步；
- [ ] `./scripts/smoke-test.sh` 通过；
- [ ] Docker 构建 + 容器 smoke 通过；
- [ ] README / DESIGN / CLAUDE.md §12 同步更新；
- [ ] 从远程 clone 复验一次。

---

## 11. 实现与验证要点

### 任务取消

- **设计意图**：异步任务需要可止损，同时不能破坏正在执行的探测或共享探测。
- **实现方式**：状态所有权规则（`RUNNING` 只由 worker 迁移）+ `CancellationToken` +
  100ms 分片等待；已完成目标保留结果，未完成目标标记 `ABORTED`，任务终态 `CANCELLED`。
- **边界与验证**：取消延迟被单目标超时约束（≤10s）；`ProbeTaskTest`、`TaskServiceTest`、
  `ProbeBatchRunnerTest`、`TaskCancellationIntegrationTest` 覆盖 PENDING/RUNNING/终态与竞态。

### 请求合并

- **设计意图**：减少重复目标带来的出站连接放大。
- **实现方式**：批内按 `(host, port, timeout)` 去重；跨请求用 leader-follower single-flight，
  leader 在当前线程执行，follower 有界等待同一 future；不二次 submit，避免线程池饥饿。
- **边界与验证**：合并节省连接而非线程；跨请求合并默认关闭，避免改变时序语义；
  `ProbeBatchRunnerTest`、`SingleFlightProberTest` 覆盖去重、合并、失败传播与关闭直通。

### 目标策略

- **设计意图**：限制服务可探测的地址范围，降低 SSRF 与 DNS rebinding 风险。
- **实现方式**：DNS 解析后、`connect` 前按实际 `InetAddress` 做 CIDR 过滤；使用已校验地址
  发起连接，消除 rebinding 窗口；全部被拒返回 `BLOCKED`。
- **边界与验证**：默认 `OFF` 保留本地验证体验，生产通过环境变量开启 `DENY`；
  `CidrTest`、`TargetPolicyTest`、`TargetPolicyIntegrationTest` 覆盖解析、过滤与端到端。

### 设计约束

- 限流按 `X-API-Key`/IP 分桶，避免单客户端影响全局；单机计数，多实例需 Redis 或网关。
- 线程池饱和返回 `503` 而不是排队，避免延迟放大并占住 HTTP 线程。
- 任务存储保持单实例内存 + TTL；`TaskStore` 接口为 Redis/SQLite 预留替换点。
- 新增枚举值对穷举 switch 的客户端是破坏性变更，文档明确要求容忍未知值。
