# 系统架构

## 1. 总体原则

系统采用“控制面与数据面分离、同一 Java 代码库交付”的架构。

```text
真实供应商 API / Coding Plan / Token Plan / Team Plan
                         ↑
                Inference Gateway
          鉴权替换 · 透明代理 · 用量采集
                         ↑
                     CC Switch
          配置切换 · 协议转换 · 模型映射
                         ↑
       Claude Code / Claude Desktop / Codex

管理员/普通用户 → Vue Portal → Control Plane API → PostgreSQL
                                    ↓
                          供应商状态与 Webhook
```

CC Switch 位于客户端配置与本地转换层。运行时，客户端可能读取 CC Switch 写入的配置后直接请求 Gateway，也可能先经过 CC Switch 的本地代理；Gateway 对这两种情况保持一致。

## 2. 为什么不在 Gateway 做协议转换

CC Switch 已支持 Anthropic Messages、OpenAI Chat Completions、OpenAI Responses 和 Gemini 等格式之间的本地转换，并针对 Claude Code、Claude Desktop 和 Codex 维护兼容逻辑。Gateway 再做一次跨协议转换会：

- 重复 CC Switch 已有能力；
- 增加工具调用、推理字段和 SSE 事件损坏风险；
- 影响供应商 Prompt Cache；
- 使供应商适配数量与测试矩阵急剧扩大。

因此 Gateway 只理解协议以完成鉴权、路径、模型校验和 usage 解析，不改写推理语义。

参考：[CC Switch Claude Desktop 第三方供应商与本地路由](https://github.com/farion1231/cc-switch/blob/main/docs/user-manual/zh/2-providers/2.6-claude-desktop.md)。

## 3. 代码库建议结构

```text
miqro-key-gateway/
├── backend/
│   ├── pom.xml
│   ├── domain/                 # 纯领域模型和服务接口
│   ├── provider-spi/           # 供应商、协议、余额、模型目录 SPI（纯 Java + reactor-core，无 Spring/Jackson）
│   ├── provider-adapters/      # 签名目录加载与校验、编译期适配器注册、各供应商实现
│   ├── gateway-app/            # WebFlux 推理数据面
│   ├── control-plane-app/      # 管理、门户、导出、告警 API
│   ├── persistence-postgres/   # JPA/JDBC、Flyway、分区管理
│   ├── route-snapshot/         # 版本化只读路由快照（当前实现）
│   ├── queue-spi/              # 有界用量写入队列 SPI（当前实现）
│   ├── cache-spi/              # 响应缓存 SPI + L1/L2 实现（默认关闭）
│   └── test-support/           # Mock Provider 与契约测试工具
├── frontend/                   # Vue 3 + TypeScript
├── deploy/                     # Docker Compose、反向代理、备份
└── docs/
```

建议使用 Maven 多模块。`domain`、`route-snapshot`、`queue-spi`、`cache-spi` 和 `provider-spi` 不依赖 Spring，防止业务模型被框架绑定。

**当前实现的模块边界（G2.1/G2.2/G2.4）**：

- `provider-spi`：`com.miqroera.miqrokey.spi`——`ProviderProductAdapter` 契约及其值对象（`ProtocolFamily`、`ProviderProductDefinition`、`RouteContext`/`TargetRequest`、`CredentialMaterial`/`CredentialInjection`、`ProviderClient`、`UsageObserver`/`UsageObservation`、`PlanSnapshot`、`AdapterCapabilities`、`AdapterRegistry`）。核心 Gateway 只依赖此 SPI，禁止出现 `if (vendor == ...)` 分支。
- `provider-adapters`：`com.miqroera.miqrokey.adapters`——内置签名目录（Ed25519 校验 + 严格 schema 校验 + classpath 加载，`catalog/` 子包）与编译期适配器注册表（`registry/BuiltInAdapterRegistry`，重复 `adapterId` 启动失败）。目录是纯数据：任何未知字段（含代码类名字段）被 schema 拒绝，适配器解析只按 `adapterId` 走注册表，远程目录不可能加载代码。具体供应商适配器在 G3.x 加入 `providers/` 子包。

- `route-snapshot`：版本化只读快照——Gateway 在启动、定时刷新（默认 30s，失败保留 last-good）和 `miqrokey_route_refresh` NOTIFY 事件（见 §4.1）时把 Virtual Key 摘要（含 `grant_id`）、Key×项目绑定（ADR-0018：一把 Key 可绑多个项目，每行自带 `grant_id`；按 (Key, 标签) 索引）、Key 模型（`virtual_key_models`）、Grant 模型（`project_provider_grant_models`，仅 ACTIVE grant）、上游模型（`model_catalog`，仅 ACTIVE 行）、产品代码（`provider_products.product_code`）、项目标签、上游凭证密文（含 `EncryptedSecret` 密文与 keyVersion，永不含明文）加载为不可变快照；热路径零数据库访问，只做内存查询 + AES-256-GCM 解密。凭证解密后内存用完即清零。
- `queue-spi`：有界用量写入队列契约 + 内存实现（容量默认 10000）。Gateway 观察器只产生不可变事件（含幂等键 `provider_request_id`），专用调度器批量写 PostgreSQL；队列满不静默丢弃，写失败保留重试，`INSERT ... ON CONFLICT DO NOTHING` 防双计。
- `cache-spi`：`ResponseCache` 契约 + `NoOpResponseCache`。L1（Caffeine 风格内存）与 L2（PostgreSQL `cache_entry`）实现已存在但总开关默认关闭（ADR-0008）；只缓存 `cache_policy=ENABLED` 的 Key 且满足资格条件的响应，SSE 通过 `SseReplayEngine` 按字节重放。

## 4. 运行组件

### 4.1 Inference Gateway

职责：

- 从常见鉴权头中解析 Virtual Key。
- 查询 Virtual Key 的固定路由快照。
- 校验 Key 状态、项目成员关系、供应商产品和模型授权。
- 删除入站 Virtual Key，按供应商预设注入真实凭证。
- 重写必要的 Base URL 前缀，但不改变推理请求体语义。
- 透明转发普通响应与 SSE 流。
- 传播取消、超时和关键协议头。
- 从响应或 SSE 尾部提取 usage。
- 写入不可变用量事件。
- 提供按 Virtual Key 过滤的 `/v1/models`。

Gateway 使用 Spring WebFlux 与 Reactor Netty，热路径禁止阻塞式数据库和网络调用。凭证与路由配置以版本化只读快照加载；变更后由控制面发布刷新事件。

**刷新事件（G2.2 实现）**：控制面与 Gateway 是两个独立进程，共享同一 PostgreSQL。控制面的 Virtual Key 与凭证变更服务在事务提交后（AFTER_COMMIT，回滚绝不发布）执行 `pg_notify`；Gateway 运行一个专用连接（`DriverManager`，不在 Hikari 池内）的 `LISTEN miqrokey_route_refresh` 守护线程，收到通知立即重载快照——无需等待 30s 定时刷新。通道名 `miqrokey_route_refresh` 是双方约定契约（配置项 `miqrokey.gateway.route-snapshot.notify-channel`）。快照持有加密密文，热路径只做内存查询 + AES-256-GCM 解密，解密后内存用完即清零。通知丢失由 30s 定时刷新自愈（保留 last-good 快照）。

**`/v1/models` 四路交集（G2.3 实现）**：列表端点对 Key 返回「目录 × 上游模型 × Grant × Key 快照」的交集，四路输入均来自同一版本路由快照：目录是已签名 provider catalog（classpath，Ed25519 校验；Key 绑定产品的 `product_code` 不在目录中 → 空列表）；上游模型是 `model_catalog` 的 ACTIVE 行；Grant 是**请求标签所解析绑定**的 ACTIVE grant 的 `project_provider_grant_models`（ADR-0018：多项目 Key 各项目各自收窄）；Key 快照是 `virtual_key_models`。交集外的模型不出现（未授权不泄漏）。代理热路径的请求级模型预校验只按 Key 快照判断（G2.2 行为不变）。

**上游模型生产者（G2.3 实现）**：`ModelCatalogService`（控制面）只把**成功**的官方 API 抓取结果写入 `model_catalog`——事务内替换该产品全部行，提交后（AFTER_COMMIT）发布 route-refresh NOTIFY；任何抓取失败都保留上次成功目录（"上游失败可回退最后成功目录"）。适配器从 G3.x 起注册（`refreshProduct(adapter, client)` 接缝已就绪）；在此之前 `model_catalog` 为空，严格交集的结果是空列表——这是刻意的行为，不是缺陷。

### 4.2 Control Plane API

职责：

- 本地账号、登录会话和两级权限。
- 团队、项目、成员和项目授权。
- 供应商产品、Plan、真实凭证和模型目录。
- Virtual Key 创建、轮换、吊销。
- 统计查询、异步导出、手动删除。
- Webhook、告警规则、余额和 Plan 周期快照。
- 管理员审计日志。
- 签名供应商目录更新。

Control Plane 使用 Spring MVC + Spring JDBC。响应式网络模型只用于 Gateway；控制面不引入 R2DBC。两者共享领域模块但作为独立应用运行。

### 4.3 Vue Portal

同一前端根据角色展示管理员或普通用户页面。门户不承担任何密钥加密逻辑，所有敏感操作由后端完成。

### 4.4 PostgreSQL

PostgreSQL 是唯一首版状态存储：

- 账号、项目、授权和凭证元数据；
- 加密后的真实凭证；
- Virtual Key 摘要；
- 用量流水和统计；
- 告警状态、定时任务锁、导出任务；
- 审计日志。

不部署 Redis（ADR-0005）。响应缓存经 `cache-spi` 实现（L1 内存 + L2 PostgreSQL），默认关闭（ADR-0009），不影响核心模型。

## 5. 请求时序

```text
Client/CC Switch        Gateway                PostgreSQL snapshot    PostgreSQL usage      Upstream
       |                   |                         |                    |                    |
       | request + VK      |                         |                    |                    |
       |------------------>| parse/verify VK         |                    |                    |
       |                   | resolve fixed route     |                    |                    |
       |                   | replace auth            |                    |                    |
       |                   |---- IN_FLIGHT (有界队列)------------------->|                    |
       |                   |------------------------------------------->|
       |                   |                         |                    |     SSE/response   |
       |<------------------|<-------------------------------------------|--------------------|
       |                   | parse usage without content logging        |                    |
       |                   |---- finalize 记录 + usage event（批量）---->|                    |
```

用量事件写入失败不能无提示丢失。首版采用本地有界缓冲加数据库批量写入；缓冲达到上限时 Gateway 应发送高优先级告警，并可切换为同步写入以保护审计完整性。

**请求生命周期记录（G2.4 实现）**：每个到达上游的请求在发出前发布 `RequestStartedEvent`（`request_usage_records` 的 `IN_FLIGHT` 行），并在**任何**终态信号（完成、上游错误、超时、客户端取消）上恰好 finalize 一次（`RequestCompletedEvent`）。状态映射：上游返回状态码 → `SUCCEEDED` / `UPSTREAM_REJECTED`；客户端取消优先于已观测状态 → `CLIENT_CANCELLED`；超时未出首字节 → `TIMEOUT_BEFORE_FIRST_BYTE`（已出首字节 → `STREAM_INTERRUPTED`）；其余连接失败 → `UPSTREAM_UNAVAILABLE`。鉴权失败与缓存命中不打开记录。usage 从 SSE 事件或非流式 JSON 正文（仅提取计数，正文不保留）解析；SUCCEEDED 且无 usage 时 `usage_missing=true` 显式标记，绝不静默当作零。

**批量写入（G2.4 实现）**：`queue-spi` 提供有界阻塞队列（默认容量 10000）、阈值/定时 flush（100 条或 5s）、专用有界 writer 执行器（`miqrokey.gateway.queue.writer-threads`，默认 4，`Schedulers.newBoundedElastic`）——flush 永不占用共享调度线程，数据库变慢不影响 route-snapshot 刷新节奏；in-flight 互斥防止 flush 重叠堆积。写失败把整批**按序重入队**并记 `warn`（幂等写入保证重试不双计），队列饱和 drop 时按高优先级 `warn` 计数——都不静默。指标经 Micrometer 暴露为无标签 gauge：`miqrokey.usage.queue.queued/published.total/persisted.total/dropped.total/flush.count/flush.last.duration.seconds`，供 `/actuator/prometheus` 抓取与告警。**饱和应急（F35 实现「可切换为同步写入」）**：`miqrokey.gateway.queue.saturation-mode` 默认 `DROP`（热路径绝不等待）；置 `WRITE_THROUGH` 时饱和事件改为经 writer 执行器单条幂等直写并在发布线程**有界等待**（`...write-through-timeout`，默认 5s）——完整性优先、短暂停滞可接受，JDBC 仍只在 writer 执行器执行，超时/失败照旧计数丢弃（发布线程永不无限阻塞）。

**幂等写入（G2.4 实现）**：`usage_event` 用**不带仲裁目标**的 `ON CONFLICT DO NOTHING`——两个唯一键都表达「同一逻辑事实已存在」（`id` 相同 = 同一事件被重放；`(tenant_id, provider_request_id)` 部分索引相同 = 同一上游请求已记账），不能只把后者写成仲裁目标：`provider_request_id` 为空的行（合并路径）根本不受该部分索引仲裁，重放只能撞主键并硬报错（#887 修复），`cache_hit_event` 用 `(tenant_id, cache_key, level, occurred_at)`；生命周期记录 start 为 `ON CONFLICT (started_at, gateway_request_id) DO NOTHING`，completion 为带 `WHERE request_status = 'IN_FLIGHT'` 的 guarded upsert——重试 flush 绝不双计、绝不重写已 finalized 记录，start 行丢失时 completion 独立插入终态行。

## 6. 超时与重试

- 建立上游连接：10 秒（`ChannelOption.CONNECT_TIMEOUT_MILLIS`）。
- 等待首个响应字节：120 秒（reactor-netty `HttpClient.responseTimeout()` 语义：等待响应头；超时表现为连接错误，**永不重试**）。
- 流式响应空闲超时：5 分钟（对观测到的 body 应用 `Flux.timeout`，每个 chunk 重置）。
- 整体硬截止：默认 10 分钟，自第一次尝试起计时且不随重试重置（`Mono.timeout` 包住重试外层）。
- 客户端断开时立即取消上游请求。
- **首字节前最多重试一次**：仅当失败是连接阶段错误（`WebClientRequestException` 且非任何超时）且尚未收到首个响应字节时才重试；真实凭证只在第一次尝试前解析一次，重试复用同一凭证。重试次数（`retry_count`）随请求生命周期记录持久化。**该窗口以首字节为界，不以「请求体是否已送达上游」为界**：请求体按 chunked 直通，上游完全可能读完整个请求体之后才断开连接，此时上述判定仍会重发——非幂等请求存在被上游重复执行/重复计费的窗口，而网关侧只记一条生命周期记录（`retry_count=1`），不会因此记两条用量。把门禁收紧到「请求体已下发即不重试」属于产品决策变更，需新增 ADR（#1387）。
- 流式响应一旦开始（首字节已出），禁止重试。
- 禁止跨供应商或跨真实凭证故障切换。
- **慢客户端内存有界**：响应体按 chunk 直通（streaming），`maxProxyBuffer`（256KB）只限制 usage 解析与缓存收集缓冲；超出时放弃收集（`usage_missing=true`）而绝不聚合整个响应。

## 7. 缓存策略

响应缓存默认关闭（ADR-0009 双重 opt-in，另需网关总开关），语义缓存不启用。Gateway 必须原样保留供应商 Prompt Cache 所依赖的：

- 请求体顺序和内容；
- `cache_control` 等协议字段；
- Anthropic beta 头；
- Responses API 的缓存与会话字段；
- 上游返回的 cache read/write Token。

（ADR-0023 的显式例外：`cacheInjectionPolicy=BREAKPOINTS` 的 Key 在 `POST /v1/messages` 上由网关**只新增** `cache_control` 断点，最多 4 个；默认 `OFF` 时上述「原样保留」完全不变。）

精确缓存已通过 `GatewayResponseCache`/`cache-spi` 实现（L1/L2，默认关闭，ADR-0009）。Claude Code、Claude Desktop、Codex 和工具调用默认禁用 Gateway 响应缓存。

## 8. 可扩展接口

```java
public interface ProviderProductAdapter {
    CredentialInjector credentialInjector();
    PathPolicy pathPolicy();
    ModelCatalogProvider modelCatalogProvider();
    UsageParser usageParser();
    PlanStatusProvider planStatusProvider();
    CredentialValidator credentialValidator();
}

public interface GatewayResponseCache {
    CacheLookupResult lookup(CacheKey key);
    void store(CacheKey key, CacheableResponse response);
}
```

接口表达职责即可，具体签名在实现阶段通过 ADR 固化。

## 10. 近期数据面增补（2026-09-07 核对，细节以 api-contract/ADR 为准）

- **MCP 调用代理（F01，V25/V28-V30）**：gateway `McpProxyController`——
  `POST /mcpservers/{serviceName}/mcp`，消费者 Bearer 摘要鉴权（route snapshot）→ 两级 ACL
  （McpAccessPolicy：服务级 + tools/call 工具级）→ 上游 JSON-RPC 原样流转发；F12/F13 韧性
  （首字节前重试 + 熔断 503）同管线；F15 元数据日志（V29）。另提供入站 SSE 双端点（#356，I11）：
  `GET /mcpservers/{name}/sse`（单节点内存会话，endpoint 事件 + 保活）+ `POST …/message`（202 后同一流水线
  分发、结果以 message/error 事件回流）。MCP 属网关应用内，协议转换仍属
  CC Switch 边界。
- **开放管理面（ADR-0015，V32）**：control-plane 过滤链次序——SessionFilter(-100) →
  AdminApiKeyAuthFilter(-95，`/api/v1/admin-api/**`，机器 Bearer 或 SYSTEM_ADMIN 会话)
  → RoleInterceptor（`/api/v1/admin/**` deny-by-default 不变）。
- **内容留痕旁路（ADR-0014，V31，默认关）**：网关密文信封侧信道 → Kafka producer →
  消费端持久化（参考实现见 docs/retention-consumer.md）；明文只在抽取与加密之间短暂存在。
- **导出/删除任务 GC（F06）**：`@Scheduled` 回收过窗导出产物与过期删除请求；EXECUTED 与审计永久保留。

## 9. 技术栈

- Java 21。
- Spring Boot 3.x。
- Spring WebFlux / Reactor Netty。
- Spring Security。
- PostgreSQL 与 Flyway。
- Vue 3、TypeScript、Vite。
- Testcontainers、WireMock 或自研 Reactor Mock Provider。
- Micrometer Prometheus。
- Docker Compose。

精确依赖版本在创建代码骨架时锁定，并由 Dependabot/Renovate 类工具提出升级 PR，禁止运行时自动拉取最新版依赖。
