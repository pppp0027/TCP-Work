# TCP 连接探测服务

基于 **Java 17 + Spring Boot 3.5** 的 TCP 连通性探测服务。HTTP 接收单/批量目标，后台使用
**JDK 原生 Socket** 完成 TCP 三次握手，返回连通性、耗时和失败原因。
**不使用任何第三方探测组件**（无 ping/tcping 封装库）。

---

## 快速开始

### 方式一：Docker（推荐，零依赖）

```bash
git clone https://github.com/pppp0027/TCP-Work.git
cd TCP-Work

docker compose up --build -d
curl -s http://localhost:8080/healthz
./scripts/smoke-test.sh
```

停止：`docker compose down`

> 首次构建需要下载 Maven 依赖；网络较慢时重试，或配置 Docker 构建期的 Maven 镜像。

### 方式二：本地运行（JDK 17）

```bash
./mvnw spring-boot:run
# 另开终端
./scripts/smoke-test.sh
```

服务默认监听 `8080`。如需换端口，启动和 smoke 要一起改：
`SERVER_PORT=9090 ./mvnw spring-boot:run` + `OPEN_PORT=9090 ./scripts/smoke-test.sh`。
`smoke-test.sh` 仅依赖 `curl` + `python3`，覆盖健康检查、同步/批量/异步探测、任务取消和参数校验。

### 启动后验证

| 检查 | 命令 | 预期 |
| --- | --- | --- |
| 健康检查 | `curl -s localhost:8080/healthz` | `{"status":"UP",...}` |
| 全量 smoke | `./scripts/smoke-test.sh` | 健康、同步、批量、异步、取消、400 全部通过 |
| API 契约 | `curl -s -o /dev/null -w '%{http_code}' localhost:8080/openapi.yaml` | `200` |
| 全量测试 | `./mvnw test` | `Tests run: 141, Failures: 0` |

---

## 功能

- 同步 `POST /probes` 与异步 `POST /tasks` 两套接口，共用同一探测引擎
- 批量探测：单请求最多 200 个目标，结果顺序与输入一致
- 原生 TCP：握手耗时、DNS/连接分别计时，区分 `REFUSED / TIMEOUT / UNREACHABLE / DNS_* / BLOCKED`
- 任务取消：`DELETE /tasks/{id}`，协作式取消，未完成目标 `ABORTED`
- 目标策略：可选 `DENY`/`ALLOW` + CIDR，DNS 解析后按实际 IP 过滤，防 SSRF / DNS rebinding
- IPv6 字面量、批内去重、可选跨请求 single-flight
- 令牌桶限流、内存 TTL 任务存储、RFC 9457 错误模型、traceId
- Micrometer / Prometheus 指标、健康检查、OpenAPI 3 契约（`/openapi.yaml`）
- Docker / Compose / Makefile / CI，**141 个自动化测试**

---

## 项目结构

按**功能包**组织，每个包自带模型、实现和策略；`web` 只做 HTTP 适配，`common` 只保留真正共享的内核。

```text
tcp-probe-service/
├── src/main/java/io/github/tcpprobe/
│   ├── TcpProbeApplication.java
│   ├── common/                      # 真正共享的最小内核
│   │   ├── error/                   # ErrorCode / BusinessException
│   │   └── concurrent/              # CancellationToken
│   ├── config/                      # 基础设施装配：线程池、Clock、配置属性
│   ├── probe/                       # TCP 探测功能包
│   │   ├── ProbeBatchRunner.java    # 应用服务：批量编排/并发/deadline/取消
│   │   ├── model/                   # Target/Options/Result/Status/Key（纯数据）
│   │   ├── engine/                  # TcpProber + Socket 实现 + single-flight
│   │   ├── policy/                  # CIDR / TargetPolicy + 策略配置
│   │   └── metrics/                 # Micrometer 指标
│   ├── task/                        # 异步任务功能包
│   │   ├── TaskService.java
│   │   ├── ProbeTask.java / TaskStatus.java / CancelDisposition.java
│   │   ├── TaskMetrics.java
│   │   ├── TaskStore.java           # 存储接口（领域定义）
│   │   └── store/                   # InMemoryTaskStore（实现依赖倒置）
│   ├── ratelimit/                   # 令牌桶 + 注册表 + MVC 拦截器
│   └── web/                         # HTTP 适配层
│       ├── controller/              # Probe / Task / System Controller
│       ├── dto/                     # 请求/响应 DTO
│       ├── error/                   # GlobalExceptionHandler
│       ├── filter/                  # TraceIdFilter
│       ├── validation/              # HostValidator / Ipv6Literal / @ValidHost
│       ├── ProbeRequestNormalizer.java
│       └── WebConfig.java           # 注册限流拦截器
├── src/main/resources/
│   ├── application.yml
│   └── static/openapi.yaml          # OpenAPI 3 契约（运行时 /openapi.yaml）
├── src/test/java/                   # 与主代码同构
├── docs/DESIGN.md                   # 详细设计、ADR、实现步骤
├── docs/ENHANCEMENT-DESIGN.md       # 迭代设计记录
├── CLAUDE.md                        # 工程约束（后续开发者/AI）
├── scripts/smoke-test.sh
├── Dockerfile / docker-compose.yml / Makefile
└── pom.xml
```

**依赖方向（单向，无循环）**

```text
web ──▶ probe / task / ratelimit
task ──▶ probe
task.store ──▶ task          # 接口在 task，实现依赖倒置
probe / task / ratelimit ──▶ common / config
common / config ──▶ 无功能依赖
```

设计规则：

- 功能包自带 `model / engine / policy`，领域类不散落到 `common`；
- `web` 只做协议适配，不写探测逻辑；
- `config` 只做装配，不承载业务；
- `common` 只保留真正的共享错误和并发原语；
- 存储接口定义在领域包，内存实现放 `store` 子包，替换 Redis 不影响上层。

---

## API

Base URL：`http://localhost:8080`。机器可读契约：[`/openapi.yaml`](http://localhost:8080/openapi.yaml)。

> 当前版本不内置身份认证；`X-API-Key` 仅作为限流维度的键。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/v1/probes` | 同步探测，返回完整结果 |
| `POST` | `/api/v1/tasks` | 异步探测，`202` 返回 `taskId` 与 `Location` |
| `GET` | `/api/v1/tasks/{id}` | 查询任务状态、进度与结果 |
| `DELETE` | `/api/v1/tasks/{id}` | 取消任务；`PENDING`/终态 `200`，`RUNNING` `202` |
| `GET` | `/healthz` | 存活检查（不参与限流） |
| `GET` | `/readyz` | 就绪检查（不参与限流） |
| `GET` | `/api/v1/version` | 版本与构建信息 |
| `GET` | `/actuator/prometheus` | Prometheus 指标 |

### 请求体（同步/异步共用）

```json
{
  "targets": [
    {"host": "127.0.0.1", "port": 8080},
    {"host": "[::1]", "port": 8080}
  ],
  "timeoutMs": 2000
}
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `targets[].host` | 是 | hostname 或 IPv4/IPv6 字面量；IPv6 可写裸形式或 `[..]`，支持 `%zone` |
| `targets[].port` | 是 | `1 - 65535` |
| `timeoutMs` | 否 | 单目标总预算（DNS + 连接），`100 - 10000`，默认 `2000` |

约束：`targets` 非空，数量不超过 `probe.max-batch-size`（默认 200）。

### 同步探测

```bash
curl -sS -X POST http://localhost:8080/api/v1/probes \
  -H 'Content-Type: application/json' \
  -d '{"targets":[{"host":"127.0.0.1","port":8080},{"host":"127.0.0.1","port":1}]}'
```

```json
{
  "total": 2, "success": 1, "failed": 1, "aborted": 0, "elapsedMs": 4,
  "results": [
    {"host": "127.0.0.1", "port": 8080, "status": "SUCCESS", "reachable": true,
     "ip": "127.0.0.1", "dnsMs": 0.5, "connectMs": 0.2, "totalMs": 0.7},
    {"host": "127.0.0.1", "port": 1, "status": "REFUSED", "reachable": false,
     "ip": "127.0.0.1", "dnsMs": 0.4, "connectMs": 3.7, "totalMs": 4.1,
     "message": "Connection refused"}
  ]
}
```

### 异步探测与取消

```bash
# 提交，返回 202 + Location
curl -i -X POST http://localhost:8080/api/v1/tasks \
  -H 'Content-Type: application/json' \
  -d '{"targets":[{"host":"127.0.0.1","port":8080}]}'

# 轮询
curl -s http://localhost:8080/api/v1/tasks/<taskId>

# 取消
curl -i -X DELETE http://localhost:8080/api/v1/tasks/<taskId>
```

任务终态：`COMPLETED`（全部有结果）、`PARTIAL`（deadline 截断）、`FAILED`（任务级失败）、
`CANCELLED`（客户端取消）。取消是协作式的：任务约 100ms 内进入 `CANCELLED`，已阻塞的 socket
等自身超时；未完成目标标记 `ABORTED`。

### 探测状态

| status | 含义 |
| --- | --- |
| `SUCCESS` | TCP 三次握手完成 |
| `REFUSED` | 收到 RST：主机可达，端口未监听 |
| `TIMEOUT` | 连接或总预算超时 |
| `UNREACHABLE` | 无路由 / 网络不可达 |
| `RESET` | 连接被重置 |
| `DNS_FAILURE` | 域名解析失败 |
| `DNS_TIMEOUT` | 域名解析超出预算 |
| `IO_ERROR` | 其他 I/O 错误 |
| `BLOCKED` | 目标策略拒绝了所有解析地址，未发报文 |
| `ABORTED` | deadline、取消或中断导致未完成 |

> 客户端应容忍未知状态值：新增 `ProbeStatus` / `TaskStatus` 对穷举 `switch` 是破坏性变更。

### 错误响应（RFC 9457）

```http
HTTP/1.1 429 Too Many Requests
Content-Type: application/problem+json
Retry-After: 1

{"type":"about:blank","title":"RATE_LIMITED","status":429,"code":"RATE_LIMITED",
 "traceId":"...","path":"/api/v1/probes","timestamp":"...","retryAfterSeconds":1}
```

| code | HTTP | 触发场景 |
| --- | --- | --- |
| `INVALID_ARGUMENT` | 400 | 参数校验失败、批量超限、timeout 越界 |
| `TASK_NOT_FOUND` | 404 | 任务不存在或已过期 |
| `RATE_LIMITED` | 429 | 令牌桶为空，带 `Retry-After` |
| `CAPACITY_EXCEEDED` | 503 | 探测线程池或任务队列饱和 |
| `INTERNAL_ERROR` | 500 | 未预期异常（不泄露堆栈） |

---

## 配置

所有配置均可用环境变量覆盖（`application.yml` 已声明 `${ENV:default}`）：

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
| `probe.single-flight-enabled` | `PROBE_SINGLE_FLIGHT_ENABLED` | `false` | 跨请求合并在途探测 |
| `probe.target-policy.mode` | `PROBE_TARGET_POLICY_MODE` | `OFF` | `OFF` / `DENY` / `ALLOW` |
| `probe.target-policy.deny-cidrs` | YAML / JSON | 内置私网列表 | `DENY` 模式的 CIDR |
| `probe.target-policy.allow-cidrs` | YAML / JSON | 空 | `ALLOW` 模式的 CIDR |
| `task.ttl` | `TASK_TTL` | `PT15M` | 终态任务保留时长 |
| `task.max-tasks` | `TASK_MAX_TASKS` | `10000` | 内存任务上限 |
| `task.worker-threads` | `TASK_WORKER_THREADS` | `4` | 异步任务 worker 数 |
| `task.queue-capacity` | `TASK_QUEUE_CAPACITY` | `200` | 异步任务队列长度 |
| `ratelimit.enabled` | `RATELIMIT_ENABLED` | `true` | 是否启用限流 |
| `ratelimit.capacity` | `RATELIMIT_CAPACITY` | `20` | 桶容量（突发） |
| `ratelimit.refill-tokens` | `RATELIMIT_REFILL_TOKENS` | `10` | 每周期补充令牌数 |
| `ratelimit.refill-period` | `RATELIMIT_REFILL_PERIOD` | `PT1S` | 补充周期（ISO-8601） |
| `ratelimit.max-keys` | `RATELIMIT_MAX_KEYS` | `10000` | 限流键上限（LRU） |
| `ratelimit.trust-forwarded-for` | `RATELIMIT_TRUST_FORWARDED_FOR` | `false` | 是否信任 XFF |

生产建议：设置 `PROBE_TARGET_POLICY_MODE=DENY` 开启内置私网/回环/链路本地拒绝列表。

---

## 测试

```bash
./mvnw test
```

**141 个测试，全部通过**：

| 类别 | 覆盖 |
| --- | --- |
| 单元/组件 | 主机名/IPv6、CIDR/目标策略、令牌桶、任务状态机、批量编排、single-flight、内存存储 |
| 端到端 | 同步/异步/取消/目标策略/限流/OpenAPI 契约 |
| 约束 | 不依赖外网；本地 `ServerSocket`；DNS 用 mock；时钟注入 |

测试明细与取舍见 [docs/DESIGN.md §12](docs/DESIGN.md)。

---

## 设计要点

- **只用 JDK Socket**：`Socket.connect(addr, timeout)` 完成三次握手，按异常区分失败原因；
- **DNS 超时隔离**：`getAllByName` 放到独立线程池，用 `Future.get` 限时；
- **两级并发 + deadline**：批次信号量 + 全局线程池，超时目标 `ABORTED`；
- **过载快速失败**：有界队列 + `AbortPolicy`，饱和返回 `503`；
- **取消是协作式的**：状态所有权规则 + 100ms 分片检查，不强行中断 socket；
- **目标策略**：DNS 解析后按 `InetAddress` 过滤，消除 rebinding 窗口；
- **single-flight**：leader-follower，真实探测不二次提交到同一线程池；默认关闭；
- **内存任务存储 + TTL**、**自研令牌桶**、**ProblemDetail + traceId**、**固定基数指标**。

详细设计、ADR 和实现步骤见 [docs/DESIGN.md](docs/DESIGN.md)。

---

## 已知限制

- 单实例内存存储：重启丢任务，限流按单实例计数；多实例需 Redis。
- 目标策略默认 `OFF`（保留本地验证）；生产应开启 `DENY`/`ALLOW` 并叠加认证。
- 取消是协作式的：已阻塞的 socket 最长等 `timeoutMs` 才释放线程。
- single-flight 默认关闭；follower 等待会占用探测线程，且不缓存结果。
- IPv6 zone id 的实际可达性取决于本机接口与路由。
- 无鉴权、无持久化/审计；`X-API-Key` 只是限流维度。

---

## 文档

| 文档 | 内容 |
| --- | --- |
| [docs/DESIGN.md](docs/DESIGN.md) | 需求拆解、架构、并发模型、ADR、实现步骤 |
| [docs/ENHANCEMENT-DESIGN.md](docs/ENHANCEMENT-DESIGN.md) | 迭代二增强设计记录 |
| [CLAUDE.md](CLAUDE.md) | 后续开发的分层/并发/测试/文档约束 |
| `/openapi.yaml` | 运行时 OpenAPI 3 契约 |
