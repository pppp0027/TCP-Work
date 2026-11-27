# TCP 连接探测服务

基于 **Java 17 + Spring Boot 3.5** 的 TCP 连通性探测服务。对外提供 HTTP 接口接收探测任务，
后台使用 **JDK 原生 Socket** 完成 TCP 三次握手，返回连通性、耗时与失败原因。
**没有使用任何第三方探测组件**（无 ping/tcping 封装库），探测逻辑全部可见、可测。

- 同步接口：单目标 / 小批量，请求内直接返回结果
- 异步接口：大批量任务提交到后台执行，返回 `taskId`，轮询获取进度与结果
- 任务取消：`DELETE /api/v1/tasks/{id}`，协作式取消；未完成目标标记 `ABORTED`，任务进入 `CANCELLED`
- 目标安全策略：可选 `DENY`/`ALLOW` + CIDR；DNS 解析后按实际 IP 过滤，防 SSRF / DNS rebinding
- 请求合并：批内去重默认开启；跨请求 single-flight 可配置，重复目标只发一次连接
- 批量探测：一次最多 200 个目标（可配置），结果顺序与输入一致
- 限流：自研令牌桶，按 `X-API-Key` 或客户端 IP 限流，超限返回 `429 + Retry-After`
- 可观测：结构化日志 + traceId、Micrometer 指标、Prometheus 端点、健康检查
- API 契约：手写 OpenAPI 3，运行时 `/openapi.yaml`；契约漂移测试防止文档与接口脱节
- 工程化：Maven Wrapper、Docker 多阶段构建、Docker Compose、Makefile、CI、141 个自动化测试

详细设计、取舍与常见问题见 **[docs/DESIGN.md](docs/DESIGN.md)**；
后续迭代的增强设计（任务取消已实现；请求合并、目标策略待实现）见
**[docs/ENHANCEMENT-DESIGN.md](docs/ENHANCEMENT-DESIGN.md)**。

---

## 快速开始

### 方式一：Docker Compose（推荐）

```bash
docker compose up --build -d
curl -s http://localhost:8080/healthz
```

停止：

```bash
docker compose down
```

### 方式二：本地运行

前置条件：JDK 17（无需预装 Maven，仓库自带 Wrapper）。

```bash
./mvnw spring-boot:run
```

或者先打包再运行：

```bash
./mvnw -DskipTests package
java -jar target/tcp-probe-service.jar
```

服务默认监听 `8080`，可用 `SERVER_PORT` 覆盖。

### 一键验证

服务启动后，另开终端执行：

```bash
./scripts/smoke-test.sh
```

脚本会依次验证：健康检查、版本信息、同步探测、批量探测（成功 + 拒绝连接）、
异步任务提交与轮询、参数校验错误。脚本仅依赖 `curl` 和 `python3`。

---

## API

Base URL：`http://localhost:8080`

> 当前版本不内置身份认证。`X-API-Key` 仅作为限流维度的键；生产环境应在网关层做鉴权。
>
> 机器可读契约见 [`/openapi.yaml`](http://localhost:8080/openapi.yaml)（源文件
> `src/main/resources/static/openapi.yaml`）。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/v1/probes` | 同步探测，返回完整结果 |
| `POST` | `/api/v1/tasks` | 异步探测，`202` 返回 `taskId` 与 `Location` |
| `GET` | `/api/v1/tasks/{id}` | 查询任务状态、进度与结果 |
| `DELETE` | `/api/v1/tasks/{id}` | 取消任务；`PENDING`/终态返回 `200`，`RUNNING` 返回 `202` |
| `GET` | `/healthz` | 存活检查（不参与限流） |
| `GET` | `/readyz` | 就绪检查（不参与限流） |
| `GET` | `/api/v1/version` | 版本与构建信息 |
| `GET` | `/actuator/health` | Spring Boot 健康检查 |
| `GET` | `/actuator/prometheus` | Prometheus 指标 |

### 请求体（同步与异步共用）

```json
{
  "targets": [
    {"host": "127.0.0.1", "port": 8080},
    {"host": "example.com", "port": 443}
  ],
  "timeoutMs": 2000
}
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `targets[].host` | 是 | 主机名（RFC 1123）或 IPv4/IPv6 字面量；IPv6 可写裸形式或 `[..]`，支持 `%zone` |
| `targets[].port` | 是 | `1 - 65535` |
| `timeoutMs` | 否 | 单个目标的**总预算**（DNS + 连接），`100 - 10000`，默认 `2000` |

约束：`targets` 非空，数量不超过 `probe.max-batch-size`（默认 200）。

### 同步探测

```bash
curl -sS -X POST http://localhost:8080/api/v1/probes \
  -H 'Content-Type: application/json' \
  -d '{"targets":[{"host":"127.0.0.1","port":8080},{"host":"127.0.0.1","port":1}]}'
```

```json
{
  "total": 2,
  "success": 1,
  "failed": 1,
  "aborted": 0,
  "elapsedMs": 4,
  "results": [
    {
      "host": "127.0.0.1", "port": 8080, "status": "SUCCESS", "reachable": true,
      "ip": "127.0.0.1", "dnsMs": 0.48, "connectMs": 0.2, "totalMs": 0.69
    },
    {
      "host": "127.0.0.1", "port": 1, "status": "REFUSED", "reachable": false,
      "ip": "127.0.0.1", "dnsMs": 0.4, "connectMs": 3.68, "totalMs": 4.08,
      "message": "Connection refused"
    }
  ]
}
```

### 异步探测

提交：

```bash
curl -i -X POST http://localhost:8080/api/v1/tasks \
  -H 'Content-Type: application/json' \
  -d '{"targets":[{"host":"127.0.0.1","port":8080}]}'
```

```http
HTTP/1.1 202 Accepted
Location: /api/v1/tasks/cc64de10-f3e8-4872-bc55-3939960a6690
Content-Type: application/json

{
  "taskId": "cc64de10-f3e8-4872-bc55-3939960a6690",
  "status": "RUNNING",
  "cancelRequested": false,
  "total": 1,
  "completed": 0,
  "timeoutMs": 2000,
  "createdAt": "2026-11-27T08:54:12.733770944Z",
  "startedAt": "2026-11-27T08:54:12.734710321Z",
  "results": [],
  "pollUrl": "/api/v1/tasks/cc64de10-f3e8-4872-bc55-3939960a6690"
}
```

> 提交后任务可能立刻进入 `RUNNING`，也可能仍是 `PENDING`（worker 队列繁忙时）。

轮询：

```bash
curl -sS http://localhost:8080/api/v1/tasks/<taskId>
```

任务终态：`COMPLETED`（全部目标有最终结果）、`PARTIAL`（批次 deadline 截断，部分目标
`ABORTED`）、`FAILED`（任务级失败，如线程池饱和）、`CANCELLED`（客户端取消）。
运行中 `results` 为空数组，`completed` 会随结果产生而递增。

取消任务：

```bash
curl -i -X DELETE http://localhost:8080/api/v1/tasks/<taskId>
```

| 场景 | HTTP | 行为 |
| --- | --- | --- |
| `PENDING` | `200` | 立即转为 `CANCELLED` |
| `RUNNING` | `202` | 设置取消令牌；worker 在下一个 100ms 检查点停止 |
| 已终态 | `200` | 幂等返回当前状态 |
| 不存在 | `404` | `TASK_NOT_FOUND` |

取消是**协作式**的：已经阻塞在 `Socket.connect` 的探测会运行到自身超时（最长
`timeoutMs`），任务状态先变为 `CANCELLED`；已完成的目标保留真实结果，未完成目标标记
`ABORTED` 且 `message` 为 `cancelled by client`。

### 探测状态

| status | 含义 |
| --- | --- |
| `SUCCESS` | TCP 三次握手完成，目标端口可连接 |
| `REFUSED` | 收到 RST：主机可达，但端口未监听（或被防火墙 reject） |
| `TIMEOUT` | 连接或总预算超时（常见于防火墙 DROP、网络不通） |
| `UNREACHABLE` | 无路由 / 网络不可达 |
| `RESET` | 连接被重置 |
| `DNS_FAILURE` | 域名解析失败（NXDOMAIN、SERVFAIL 等） |
| `DNS_TIMEOUT` | 域名解析超出预算 |
| `IO_ERROR` | 其他 I/O 错误 |
| `BLOCKED` | 目标策略拒绝了所有解析地址，未发送任何报文 |
| `ABORTED` | 批次 deadline、取消或中断导致未完成 |

### 目标安全策略（可选）

默认 `OFF`，保证本地 smoke 可以探测 `127.0.0.1`。开启 `DENY` 后内置拒绝列表立即生效：

```bash
PROBE_TARGET_POLICY_MODE=DENY ./mvnw spring-boot:run
```

```bash
curl -sS -X POST http://localhost:8080/api/v1/probes \
  -H 'Content-Type: application/json' \
  -d '{"targets":[{"host":"127.0.0.1","port":8080}]}'
# => status: BLOCKED, connectMs: 0
```

- 策略在 **DNS 解析之后、`connect` 之前** 按实际 `InetAddress` 判断；
- 全部地址被拒 → `BLOCKED`，不发起连接；部分被拒 → 只探测允许的地址；
- 连接使用已校验的地址，不存在 DNS rebinding 窗口；
- 内置列表覆盖回环、私网、CGNAT、链路本地、组播、保留段与常见 IPv6 本地段；
- 自定义列表通过 YAML 或 `SPRING_APPLICATION_JSON` 覆盖，非法 CIDR 会导致启动失败。

### 请求合并（single-flight）

**批内去重**（默认开启）：同一请求内完全相同的 `(host, port)` 只实际探测一次，
结果复制到每个输入位置并保持顺序；`probe_deduped_total` 记录被跳过的探测数。

**跨请求 single-flight**（默认关闭）：

```bash
PROBE_SINGLE_FLIGHT_ENABLED=true ./mvnw spring-boot:run
```

- 并发的相同 `(host, port, timeoutMs)` 探测只有一个 **leader** 真正发起连接，
  其余 **follower** 等待同一结果；
- leader 在自己的线程同步执行，**不会**把真实探测再次提交到同一线程池（避免线程饥饿/死锁）；
- follower 有界等待（`timeoutMs + 500ms`），超时返回 `ABORTED`，不会永久悬挂；
- leader 失败时 follower 得到 `IO_ERROR`；
- 合并节省的是**出站连接**，不是线程：等待中的 follower 会占用一个探测线程；
- 只合并**在途**探测，不缓存结果；短 TTL 缓存未实现。

指标：`probe_coalesced_total`、`probe_singleflight_active`。

### 错误响应（RFC 9457 Problem Details）

```http
HTTP/1.1 429 Too Many Requests
Content-Type: application/problem+json
Retry-After: 1
```

```json
{
  "type": "about:blank",
  "title": "RATE_LIMITED",
  "status": 429,
  "detail": "request rate limit exceeded",
  "instance": "/api/v1/probes",
  "code": "RATE_LIMITED",
  "traceId": "b381f4d6-f893-40a9-9462-72b195931bd6",
  "path": "/api/v1/probes",
  "timestamp": "2026-11-27T08:54:12.807129351Z",
  "retryAfterSeconds": 1
}
```

| code | HTTP | 触发场景 |
| --- | --- | --- |
| `INVALID_ARGUMENT` | 400 | 参数校验失败、批量超过上限、timeout 越界 |
| `TASK_NOT_FOUND` | 404 | 任务 ID 不存在或已过期 |
| `RATE_LIMITED` | 429 | 令牌桶为空，响应带 `Retry-After` |
| `CAPACITY_EXCEEDED` | 503 | 探测线程池或任务队列饱和，应退避重试 |
| `INTERNAL_ERROR` | 500 | 未预期异常（不泄露堆栈） |

校验失败时额外返回 `errors` 字段，例如 `{"targets":"targets must not be empty"}`。

### 限流响应头

| Header | 说明 |
| --- | --- |
| `X-RateLimit-Limit` | 桶容量 |
| `X-RateLimit-Remaining` | 当前剩余令牌 |
| `Retry-After` | 仅 429 时返回，单位秒 |

快速演示限流（服务需以低容量启动）：

```bash
RATELIMIT_CAPACITY=2 RATELIMIT_REFILL_TOKENS=1 RATELIMIT_REFILL_PERIOD=PT1S \
  ./mvnw spring-boot:run

# 另开终端
for i in $(seq 1 5); do
  curl -s -o /dev/null -w '%{http_code}\n' -X POST http://localhost:8080/api/v1/probes \
    -H 'Content-Type: application/json' \
    -d '{"targets":[{"host":"127.0.0.1","port":8080}]}'
done
```

---

## 配置

所有配置都可通过环境变量覆盖（`application.yml` 中已声明 `${ENV:default}`）：

| 配置项 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `server.port` | `SERVER_PORT` | `8080` | HTTP 端口 |
| `probe.default-timeout-ms` | `PROBE_DEFAULT_TIMEOUT_MS` | `2000` | 默认单目标预算 |
| `probe.max-timeout-ms` | `PROBE_MAX_TIMEOUT_MS` | `10000` | 允许的最大预算 |
| `probe.dns-timeout-ms` | `PROBE_DNS_TIMEOUT_MS` | `2000` | DNS 解析上限 |
| `probe.max-batch-size` | `PROBE_MAX_BATCH_SIZE` | `200` | 单请求最大目标数 |
| `probe.batch-parallelism` | `PROBE_BATCH_PARALLELISM` | `16` | 单批次并发上限 |
| `probe.global-max-concurrency` | `PROBE_GLOBAL_MAX_CONCURRENCY` | `128` | 进程级探测线程数 |
| `probe.queue-capacity` | `PROBE_QUEUE_CAPACITY` | `1000` | 探测线程池队列长度 |
| `probe.batch-deadline-ms` | `PROBE_BATCH_DEADLINE_MS` | `30000` | 单批次总 deadline |
| `probe.dedupe-batch` | `PROBE_DEDUPE_BATCH` | `true` | 批内相同目标只探测一次 |
| `probe.single-flight-enabled` | `PROBE_SINGLE_FLIGHT_ENABLED` | `false` | 跨请求合并同一目标的在途探测 |
| `probe.target-policy.mode` | `PROBE_TARGET_POLICY_MODE` | `OFF` | `OFF` / `DENY` / `ALLOW` |
| `probe.target-policy.deny-cidrs` | YAML / `SPRING_APPLICATION_JSON` | 内置私网列表 | `DENY` 模式使用的 CIDR 列表 |
| `probe.target-policy.allow-cidrs` | YAML / `SPRING_APPLICATION_JSON` | 空 | `ALLOW` 模式使用的 CIDR 列表 |
| `task.ttl` | `TASK_TTL` | `PT15M` | 终态任务保留时长 |
| `task.max-tasks` | `TASK_MAX_TASKS` | `10000` | 内存任务上限 |
| `task.worker-threads` | `TASK_WORKER_THREADS` | `4` | 异步任务 worker 数 |
| `task.queue-capacity` | `TASK_QUEUE_CAPACITY` | `200` | 异步任务队列长度 |
| `ratelimit.enabled` | `RATELIMIT_ENABLED` | `true` | 是否启用限流 |
| `ratelimit.capacity` | `RATELIMIT_CAPACITY` | `20` | 桶容量（突发） |
| `ratelimit.refill-tokens` | `RATELIMIT_REFILL_TOKENS` | `10` | 每周期补充令牌数 |
| `ratelimit.refill-period` | `RATELIMIT_REFILL_PERIOD` | `PT1S` | 补充周期（ISO-8601） |
| `ratelimit.max-keys` | `RATELIMIT_MAX_KEYS` | `10000` | 限流键上限（LRU 淘汰） |
| `ratelimit.trust-forwarded-for` | `RATELIMIT_TRUST_FORWARDED_FOR` | `false` | 是否信任 XFF 作为客户端 IP |

---

## 设计要点

1. **只用 JDK Socket**：`Socket.connect(addr, timeoutMs)` 完成三次握手，`connectMs` 即握手耗时；
   按异常类型/消息区分 `REFUSED / TIMEOUT / UNREACHABLE / RESET / DNS_*`。
2. **DNS 超时隔离**：JVM 的 `InetAddress.getAllByName` 没有超时参数，解析放到独立线程池，
   用 `Future.get(dnsTimeout)` 限时；超时任务 `cancel(true)`，并单独返回 `DNS_TIMEOUT`。
3. **两级并发控制**：批次内信号量限制单请求并行度（默认 16），进程级定长线程池限制全局并发（默认 128）。
   一个 200 目标的大批次不会占满整个池。
4. **批次 deadline**：整个批次共享一个 deadline（默认 30s）。超过后未完成的目标标记为 `ABORTED`，
   HTTP 线程和任务 worker 不会被永久占用。
5. **同步/异步共用同一引擎**：`ProbeBatchRunner` 不关心调用方，同步接口直接调用；
   异步接口由 `TaskService` 在线程池中调用。
6. **过载快速失败**：线程池使用有界队列 + `AbortPolicy`，饱和时立即返回 `503 CAPACITY_EXCEEDED`，
   而不是排队到超时。
7. **自研令牌桶限流**：`capacity` 突发 + 匀速补充，按 `X-API-Key` 或 IP 分桶，
   桶集合用 access-order `LinkedHashMap` 做 LRU 容量上限；返回标准 `Retry-After`。
8. **任务存储带 TTL**：`ConcurrentHashMap` + 定时清理 + 容量上限；通过 `TaskStore` 接口隔离，
   后续可替换 Redis/Postgres。
9. **错误模型**：RFC 9457 `ProblemDetail`，附稳定 `code` 和 `traceId`；4xx 保留 Spring 语义，5xx 不泄露堆栈。
10. **可观测性**：每个请求生成/透传 `X-Request-Id`，写入 MDC 与访问日志；
    Micrometer 固定基数指标（`probe_requests_total{status}`、`probe_duration_seconds`、`probe_inflight`）。
11. **优雅停机**：`server.shutdown=graceful` + 线程池 `waitForTasksToCompleteOnShutdown`。
12. **可替换的探测实现**：`TcpProber` 接口是探测层与编排层的 seam，可扩展 ICMP/HTTP 探测而不改 API。

---

## 项目结构

```text
tcp-probe-service/
├── src/main/java/io/github/tcpprobe/
│   ├── common/          # 错误码、业务异常、traceId 过滤器、主机名校验
│   ├── config/          # 配置属性、线程池、Web 配置
│   ├── probe/           # TcpProber 接口、Socket 实现、批量执行器、指标
│   ├── task/            # 异步任务、TTL 存储、任务服务
│   ├── ratelimit/       # 令牌桶、桶注册表、MVC 拦截器
│   └── web/             # Controller、DTO、全局异常处理、请求归一化
├── src/main/resources/
│   ├── application.yml
│   └── static/openapi.yaml  # OpenAPI 3 契约（运行时 /openapi.yaml）
├── src/test/java/       # 单元测试 + 端到端集成测试
├── docs/DESIGN.md       # 详细设计、决策记录、设计问答
├── CLAUDE.md            # 后续开发的工程约束（分层/并发/测试/文档）
├── scripts/smoke-test.sh
├── Dockerfile
├── docker-compose.yml
├── Makefile
└── pom.xml
```

---

## 测试

```bash
./mvnw test
```

当前共 **141** 个测试，全部通过：

| 测试类 | 数量 | 覆盖内容 |
| --- | --- | --- |
| `HostValidatorTest` | 43 | 主机名/IPv4/IPv6/方括号/zone id/边界与非法字符 |
| `Ipv6LiteralTest` | 27 | 压缩形式、内嵌 IPv4、zone id、组数与非法字符 |
| `ProbeRequestNormalizerTest` | 2 | IPv6 方括号归一化、timeout 解析 |
| `TokenBucketTest` | 5 | 令牌消耗、补充、容量上限、Retry-After（注入时钟，无 sleep） |
| `SocketTcpProberTest` | 7 | 成功/拒绝/DNS 失败、策略拦截、多地址过滤、IPv6 回环、指标 |
| `CidrTest` | 6 | IPv4/IPv6 CIDR、前缀边界、host bits 掩码、mapped IPv6 |
| `TargetPolicyTest` | 5 | OFF/DENY/ALLOW、混合地址过滤、非法 CIDR |
| `ProbeBatchRunnerTest` | 8 | 顺序、并行度、进度、deadline、饱和 503、取消、批内去重 |
| `SingleFlightProberTest` | 5 | 并发合并、不同预算不合并、失败传播、关闭直通、key 归一化 |
| `InMemoryTaskStoreTest` | 3 | TTL 清理、运行中任务保留、容量淘汰 |
| `ProbeTaskTest` | 7 | `COMPLETED` / `PARTIAL` / `FAILED` / `CANCELLED` 状态机与竞态 |
| `TaskServiceTest` | 6 | 提交饱和、正常完成、取消 PENDING/RUNNING/终态、任务不存在 |
| `ProbeApiIntegrationTest` | 10 | 真实 HTTP：同步/异步/校验/畸形 JSON/404/DELETE 幂等 |
| `RateLimitIntegrationTest` | 2 | 429、`Retry-After`、API Key 分桶隔离、限流不影响 `/healthz` |
| `TaskCancellationIntegrationTest` | 1 | 慢探测下 `DELETE` → `202` → 轮询到 `CANCELLED` + `ABORTED` |
| `TargetPolicyIntegrationTest` | 1 | `DENY` 配置下回环目标返回 `BLOCKED` |
| `OpenApiContractTest` | 3 | 每个 `/api` 映射都有文档、枚举/错误码一致、`/openapi.yaml` 可访问 |

测试不依赖外网：连接类用例使用本地 `ServerSocket`，DNS 用例 mock 解析器
（本机 WSL 的 DNS 会把 `.invalid` 通配解析，真实 DNS 失败无法稳定复现）。

---

## 已知限制与后续演进

- **单实例内存存储**：任务随进程重启丢失，限流按单实例计数。多实例部署需替换为 Redis。
- **IPv6 zone id**：支持 `fe80::1%eth0` 这类字面量，但实际可达性取决于本机接口与路由；
  语法校验通过不代表链路可用。
- **single-flight 默认关闭**：开启后 follower 会占用一个探测线程等待 leader；
  只合并在途探测，不缓存结果（TTL 缓存未实现）。
- **DNS 解析线程不可中断**：`cancel(true)` 后原生 resolver 仍可能占住线程；线程池固定 16 且队列有界，
  影响可控，文档已标注。
- **取消是协作式的**：`DELETE` 后任务会在 ~100ms 内进入 `CANCELLED`，但已经阻塞在 `Socket.connect`
  的探测要等自身超时才释放线程（最长 `timeoutMs`，上限 10s）；未完成目标标记 `ABORTED`。
- **目标策略默认 OFF**：为保证本地 smoke 可以探测 `127.0.0.1`，默认不拦截内网；生产应设置
  `PROBE_TARGET_POLICY_MODE=DENY`（内置私网/回环/链路本地拒绝列表）或 `ALLOW`，并叠加认证。
- **无鉴权**：`X-API-Key` 目前只是限流维度，不是认证凭证。
- **无持久化/审计**：探测结果仅保留在内存中，过期即删；需要审计时接入数据库或对象存储。
- **限流为单机维度**：`trust-forwarded-for` 默认关闭，避免客户端伪造 IP 绕过限流；在可信代理后需显式开启。

演进路线：Redis 任务存储与分布式限流 → OpenAPI/Swagger 文档 → API Key 鉴权 → ICMP/HTTP 探测器 →
OpenTelemetry 链路追踪 → 目标网段策略（CIDR 白名单）。
