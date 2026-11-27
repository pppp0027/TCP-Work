# CLAUDE.md — 项目开发约束

> 面向后续开发者与 AI 助手的项目级约定。改代码前先读本文件；如果确实需要突破某条约束，
> 先修改本文件并写明理由，再改代码。
>
> 项目背景、API、完整设计见 `README.md` 与 `docs/DESIGN.md`；
> 后续增强的详细设计见 `docs/ENHANCEMENT-DESIGN.md`。

## 1. 项目定位与优先级

- 作业交付项目：HTTP 接收 TCP 探测任务，后台执行，返回连通性结果。
- 交付目标：**核心稳定、代码可逐行解释、文档完整**；实现细节需要可解释、可验证。
- 优先级：**正确性 > 可解释性 > 测试 > 文档 > 新功能**。
- 部署形态：单进程、单实例、内存存储；默认配置下 `docker compose up` 必须可用。

## 2. 硬性约束（不要违反）

- 语言/框架：**Java 17 + Spring Boot 3.5.x**；构建统一使用仓库自带 `./mvnw`。
- 探测实现：**只允许使用 JDK `java.net.Socket`**。禁止引入任何 ping/tcping/Socket 封装库。
- 禁止新增：Lombok、Bucket4j、Guava RateLimiter、Caffeine、Redis/数据库客户端。
  如确需新增运行时依赖，先说明收益、替代方案与运维成本。
- 默认配置**不允许依赖外部服务**（数据库、缓存、消息队列）。
- **探测失败不是 HTTP 失败**：目标不可达仍返回 `200` + `ProbeResult`；
  HTTP 4xx/5xx 只表示请求/服务本身出了问题。
- 探测地址必须经过 `TargetPolicy`；默认 `OFF`，生产开启 `DENY`/`ALLOW`；
  禁止绕过策略直接 `connect`。
- IPv6 字面量校验必须纯字符串解析（`Ipv6Literal`），**禁止在校验阶段触发 DNS**。
- 所有阻塞调用必须有：**超时、并发上限、队列上限、饱和行为**，缺一不可。
- 禁止提交 `target/`、IDE 配置、密钥、Token、个人环境路径。

## 3. 分层与依赖方向

```text
web ──▶ probe / task / ratelimit
task ──▶ probe
task.store ──▶ task          # 接口在 task，实现依赖倒置
probe / task / ratelimit ──▶ common / config
common / config ──▶ 无功能依赖
```

- `web`：controller / dto / error / filter / validation + 请求归一化；**不写探测逻辑**。
- `probe`：`model`（纯数据）、`engine`（TcpProber 及实现）、`policy`（CIDR/目标策略）、
  `metrics`，以及应用服务 `ProbeBatchRunner`；**不感知 HTTP**。
- `task`：任务生命周期 + `TaskStore` 接口；`store` 子包放内存实现（接口在领域包）。
- `ratelimit`：令牌桶、注册表、拦截器；不放业务逻辑。
- `config`：只做线程池、Clock、配置属性装配；不承载业务。
- `common`：只放共享错误（`common/error`）与并发原语（`common/concurrent`）。
- 扩展点优先走接口：`TcpProber`（`probe/engine`）、`TaskStore`（`task`），
  不要在 Controller 里堆 if/else；禁止新增反向依赖。

## 4. 编码约定

- 统一**构造器注入**，禁止字段 `@Autowired`。
- DTO / 不可变结果优先用 `record`；异步可变状态用 `Atomic*` / `volatile`，并注释可见性保证。
- 业务失败抛 `BusinessException(ErrorCode, message)`；
  探测结果（成功/拒绝/超时）用 `ProbeResult` 表达，**不要用异常控制正常流程**。
- 不吞异常：要么转换为业务错误，要么记录日志并明确继续/终止。
- 对外返回的集合必须不可变（`List.copyOf` / `List.of`）。
- 日志用 SLF4J；不打印完整请求体、密钥或大对象；请求日志自动带 MDC `traceId`。
- 不使用 `System.out.println`。
- 格式：UTF-8、LF、4 空格缩进（YAML 为 2 空格），行宽尽量 ≤ 120。
- 注释解释 **why**，不复述代码；关键并发/超时/错误分类处必须有注释。

## 5. 并发与资源规则

| 资源 | 规则 |
| --- | --- |
| `probeExecutor` | 固定 128 线程，有界队列 1000，`AbortPolicy`；饱和 → `503 CAPACITY_EXCEEDED` |
| `probeTaskExecutor` | 固定 4 线程，有界队列 200；饱和 → 任务 `FAILED` / 提交 `503` |
| `dnsExecutor` | 固定 16 线程；DNS 解析必须 `Future.get(dnsTimeout)` |
| 单批次并行度 | `probe.batch-parallelism`（默认 16），信号量必须在**提交侧**获取 |
| 单批次 deadline | `probe.batch-deadline-ms`（默认 30s），超时标记 `ABORTED` |

- **禁止**在任务内部阻塞等待 permit（会导致线程饥饿）。
- **取消**：`RUNNING → 终态` 只能由 worker 发布；`cancel` 只设置 `CancellationToken`；
  等待结果必须 100ms 分片检查令牌，禁止一次 `Future.get(整个 deadline)`。
- **请求合并**：single-flight 必须 leader-follower，leader 在调用线程同步执行；
  禁止把真实探测二次提交到同一探测线程池（会线程饥饿）。默认关闭，批内去重默认开启。
- **禁止**使用无界队列、无限等待、`CompletableFuture` 默认 ForkJoinPool。
- 异步统一走显式线程池；不要使用 `@Async` 隐藏线程配置。
- 新增阻塞点必须写明：线程池、队列上限、超时、饱和行为。
- 停机：`server.shutdown=graceful` + 线程池 `waitForTasksToCompleteOnShutdown`，总上限 20s。

## 6. API 约定

- 成功：直接返回资源 JSON（无 `{code,message,data}` 包装）。
- 失败：RFC 9457 `application/problem+json`，包含 `code`、`traceId`、`path`、`timestamp`；
  5xx 不返回堆栈。
- 错误码保持稳定，只增不改：
  `INVALID_ARGUMENT(400)`、`TASK_NOT_FOUND(404)`、`RATE_LIMITED(429)`、
  `CAPACITY_EXCEEDED(503)`、`INTERNAL_ERROR(500)`。
- 异步：`202 + Location`，终态 `COMPLETED / PARTIAL / FAILED / CANCELLED`；
  `ABORTED` 结果意味着批次 deadline 截断或客户端取消，不代表目标不可达。
- 取消：`DELETE /api/v1/tasks/{id}`；`PENDING`/终态 → `200`，`RUNNING` → `202`；
  未完成目标 `ABORTED`，任务终态 `CANCELLED`。
- `ProbeStatus` 是公开契约：新增状态必须同步 README 表格与指标标签。
  `BLOCKED` 表示目标策略拦截、未发送任何报文。
- 时间戳统一 ISO-8601 UTC；耗时单位毫秒，保留两位小数。
- 请求中的 `host` 支持 hostname、IPv4、IPv6 字面量；IPv6 方括号在归一化阶段去掉。
- 破坏性 API 变更必须同时更新 README 与 `docs/DESIGN.md`。

## 7. 配置约定

- 所有可调参数用 `@ConfigurationProperties` + `record` + `@DefaultValue` + 校验注解。
- `application.yml` 使用 `${ENV_VAR:default}` 暴露环境变量，并同步更新 README 配置表。
- 禁止硬编码端口、超时、批量上限；常量只用于协议级硬边界
  （端口 `1..65535`、`timeoutMs >= 100`、协议批量 `<= 500`）。
- 新增配置必须有安全默认值，保证零配置可启动。
- 目标策略默认 `OFF`；CIDR 列表在启动时解析，非法值直接启动失败。
- 请求合并：批内去重默认开启；跨请求 single-flight 默认关闭。

## 8. 测试约定

- 测试必须**离线可跑**：不依赖外网；连接类用例使用本地 `ServerSocket`（回环地址）。
- DNS 失败用例必须 **mock `dnsExecutor`**：本机 WSL 的 DNS 会把 `.invalid` 通配解析，
  真实失败无法稳定复现。
- 时间相关逻辑注入 `Clock` / `LongSupplier`；**禁止 `Thread.sleep`**，
  仅并发交叠测试允许极小 sleep（当前为 25ms）。
- 新功能至少覆盖：成功路径、参数校验失败、超时/饱和分支。
- 集成测试用真实 HTTP：`@SpringBootTest(webEnvironment = RANDOM_PORT)`。
- 修改行为后运行 `./mvnw test`，并更新 README 的测试数量与表格。
- 测试类命名 `*Test`（Surefire 默认识别）。

## 9. 文档约定

- 启动方式、API、配置变更 → 更新 `README.md`。
- API 变更必须同步 `src/main/resources/static/openapi.yaml`；`OpenApiContractTest`
  会让路径/方法/枚举的漂移构建失败。
- 架构、并发、限流、存储、错误模型变更 → 更新 `docs/DESIGN.md`，
  并在 ADR 区补充「背景 / 决策 / 代价」。
- 新的限制与取舍必须写入「已知限制」，不要隐藏。
- 本文件的约束变化需要单独提交并说明原因。

## 10. 常用命令

```bash
./mvnw test                  # 运行全部测试（当前 141 个）
./mvnw spring-boot:run       # 本地启动 :8080
./scripts/smoke-test.sh      # 端到端验证（服务需已启动）
docker compose up --build -d # 容器方式启动
docker compose down
```

## 11. 完成定义（DoD）

- [ ] `./mvnw test` 全绿
- [ ] `./scripts/smoke-test.sh` 通过（健康检查、同步、异步、400）
- [ ] 新增/修改配置已写入 README 配置表
- [ ] 架构性变更已更新 `docs/DESIGN.md`
- [ ] API 变更已同步 `openapi.yaml`（`OpenApiContractTest` 通过）
- [ ] 没有引入第 2 节禁止的依赖
- [ ] 错误路径返回 ProblemDetail，且不泄露堆栈
- [ ] 新增阻塞逻辑已说明超时、容量与饱和行为

## 12. 当前待办（截至 2026-11-27）

- ✅ **P0（已完成）**：失败分支测试（deadline → `PARTIAL/ABORTED`、线程池饱和 → `503`、
  API Key 分桶、畸形 JSON、timeout 下限）与三个小修（线程池重复初始化、4xx 堆栈日志、
  纯数字点分主机名）。测试 49 → 61。
- ✅ **P1-A（已完成）**：任务取消（`CANCELLED` 状态、`DELETE /tasks/{id}`、协作式 100ms
  分片、`task_*` 指标、端到端测试）。测试 61 → 74。
- ✅ **P1-C（已完成）**：目标安全策略（`TargetPolicy`、CIDR、DNS 解析后过滤、`BLOCKED`）。
  测试 74 → 88。
- ✅ **P1-D（已完成）**：IPv6 字面量（裸/方括号/zone id，纯字符串解析）。测试 88 → 131。
- ✅ **P1-E（已完成）**：OpenAPI 3 契约 + 漂移测试（路径/方法/枚举/错误码）。测试 131 → 134。
- ✅ **P1-B（已完成）**：请求合并（批内去重 + 跨请求 single-flight，leader-follower）。
  测试 134 → 141。
- **P1（可选）**：客户端并发舱壁；短 TTL 结果缓存。
- **P2**：API Key 鉴权；SQLite/Redis 持久化；分布式限流与任务队列；ICMP/HTTP 探测器。
