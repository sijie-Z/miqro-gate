# ADR-0031：多级 Agent 响应缓存 2.0、流式大正文通路与零正文缓存诊断

- 日期：2026-12-16
- 状态：**Accepted**（2026-12-16，所有者拍板采纳 D1/D2/D3/D5/D6/D7 推荐选项及 D4 亲和选路；D4 改体子项保留 Key 级显式 opt-in 默认 OFF；详见 §0 采纳条件）。
- 效力：**生效（分批次交付）**。Phase 1A 已在 [ADR-0009](0009-enable-response-cache.md) 边界内交付 L1/L2 热点分离与字节上限；Phase 1B–1E 按 §0 边界与开关逐批交付并可独立回滚。
- 关联：issue #1581；[ADR-0002](0002-transparent-proxy.md)（透明代理）、[ADR-0005](0005-no-redis-v1.md)（v1 不引 Redis 与 SPI 演进预留）、[ADR-0009](0009-enable-response-cache.md)（响应缓存双重 opt-in 基线）、[ADR-0021](0021-same-product-credential-failover.md)（同产品凭证回退）、[ADR-0022](0022-semantic-cache-evaluation.md)（语义缓存合规边界与三层口径）、[ADR-0023](0023-request-side-cache-breakpoint-injection.md)（Anthropic 断点注入例外）、[ADR-0024](0024-request-side-rectification-retry.md)（改体边界先例）、[ADR-0030](0030-gemini-inbound-protocol.md)（Gemini 入站）、`CLAUDE.md` §2/§3、`docs/security.md` §7.1。
- 触发事件：面向内部高强度 Coding Agents（Claude Code / Codex / Gemini CLI）与自研自主业务 Agent（MiqroForge Agent）的多轮长上下文与工具调用场景，以及未来商业化/多副本演进诉求，现有响应缓存与 256KB 全缓冲流水线存在结构性瓶颈，需逐项对齐产品红线与收益权衡。

---

## 0. 采纳条件（2026-12-16 所有者拍板）

1. **缓存继续默认关闭**：全局 `miqrokey.cache.enabled=false`、`miqrokey.gateway.coalescer.enabled=false` 与 Key 级 `cache_policy='DISABLED'` 保持默认不变；只有管理员或用户显式为 Key 选择 `POLICY_EXACT_WITH_TOOLS` 且部署开启缓存时才免除 `X-MiQroKey-Cacheable: 1` 头（客户端仍可用 `X-MiQroKey-Cacheable: 0` 强制绕过）。
2. **绝不串台、绝不缓存工具调用响应**：启用 `POLICY_EXACT_WITH_TOOLS` 或请求含 `tools/tool_choice` 时强制绕过 `semanticScope`，改用完整规范化 JSON（Full Canonical Context SHA-256）构键；仍需响应零 `tool_call` 输出（`!containsToolCall()`）且采样参数确定性（未设 `temperature` / `temperature=0` 或显式携带 `seed`）。
3. **零正文底线不变**：不记录 Prompt、代码、工具正文与模型回答；D3 缓存击穿诊断仅允许按开关保存 32 字节（4×8 字节）不可逆结构摘要哈希并在 `docs/security.md` §7.1 披露。
4. **`cache_entry` 保持常规持久化表**：为保护 `UsageStatsRepositoryImpl` 中 `cache_hit_event JOIN cache_entry` 的历史 `savedByGatewayCache` ROI 口径，禁止将其改为 `UNLOGGED TABLE`；项目驱逐使用设置 `expires_at = now()`（或兼容方式）而非删除历史统计所需关联记录。
5. **默认单机零中间件不动**：默认部署继续使用 Caffeine L1 + PostgreSQL L2 + PostgreSQL `LISTEN/NOTIFY` 跨副本 L1 失效广播，不强制引入 Redis；可选 Redis/Valkey L2 SPI 仅在企业集群显式配置 `miqrokey.cache.l2.provider=redis` 时生效。
6. **两路径流式大正文通路默认 opt-in 关闭且 fail-closed**：Path B（>256KB 直通上游、上限 16MB）通过配置开关控制，默认保持现行 `max-proxy-buffer=256KB` → `413` 行为；开启后自动跳过响应缓存与断点注入，且在首窗无法解析出合法 `model` 时必须 fail-closed 拒收，不得绕过模型授权检查。

---

## 1. 背景与代码实测瓶颈

对当前 `develop` 数据面（`ProxyController`、`McpProxyController`、`CacheEligibility`、`CacheKeyFactory`、`CacheBreakpointInjector`、`CaffeineCacheProvider`）与账本查询（`UsageStatsRepositoryImpl`）的走查显示，存在以下七个明确瓶颈（其中基础 L1/L2 热点分离已在 [ADR-0009](0009-enable-response-cache.md) 边界内通过 Phase 1A 修复）：

| 编号 | 代码事实 / 坐标 | 实际瓶颈 |
|---|---|---|
| B1 | `CacheEligibility.java:29-33` | 硬编码要求 `X-MiQroKey-Cacheable: 1` **且** `!hasToolFields`。第三方 Coding Agent 与 MiqroForge 既不会注入私有头，也普遍携带 `tools` 定义，导致现有精确响应缓存触发率为 0%。 |
| B2 | `ProxyController.java`（`RequestCoalescer` 触发条件） | `RequestCoalescer` 仅在 `cacheKey != null` 时介入，与完整响应落盘绑定，无法独立抑制瞬时并发扇出或重试风暴。 |
| B3 | `CacheKeyFactory.java:42-50`、`semanticScope` | 对 Chat/Messages 默认按 `system + 最后一条 user 消息` 构键并丢弃中间历史；一旦对含 `tools` 或多轮 Agent 会话放开缓存，相同尾句（例如 `"继续"`）极易引发跨上下文错配回放。 |
| B4 | `application.yml:66`、`ProxyController.java`（`bufferBody`） | `maxProxyBuffer = 256KB` + `DataBufferUtils.join` 全量内存拼包；100k+ token 代码仓上下文或大图多模态请求易直接触达 `413 payload_too_large`。 |
| B5 | `CacheBreakpointInjector.java`、`ProxyController.java` | 上游 Prompt Cache 仅覆盖 Anthropic 消息断点，未覆盖 OpenAI `prompt_cache_key` 会话亲和、多凭证池前向粘性路由及 `cache_read` 失效率排查；当业务团队发现命中率低时，因本系统**不存正文**，当前无法定位“为什么击穿上游 Prompt Cache”。 |
| B6 | `McpProxyController.java:155-186` | `tools/list` 与明确幂等/只读的 `tools/call` 无网关层短 TTL 缓存；MiqroForge 高频调相同只读元数据/检索工具只能穿透到下游 MCP Server。 |
| B7 | `CacheConfig.java`、`PostgresCacheProvider.java` | 单机 PostgreSQL 覆盖了零中间件诉求，但在多副本商业化高并发场景下，跨副本缺少共享低延迟 L2（如 Redis/Valkey）与 L1 失效广播机制；同时**实测核实 `cache_entry` 不可随意转为 PG `UNLOGGED TABLE`**——`UsageStatsRepositoryImpl` 将 `cache_hit_event` 与 `cache_entry` 关联读取 `meta_json` 以核算历史 `savedByGatewayCache` ROI，若 `cache_entry` 在异常重启后被 PG 清空，将破坏历史财务报表数据。 |

---

## 2. 待拍板决策项（D1–D7）

下列七项彼此可分批采纳；**均不默认开启**，且继续坚守 `CLAUDE.md` §2「不保存 prompt/代码/工具正文与模型回答」「不跨供应商自动路由」「不强制引入重中间件」的底线。

### D1. Agent 精确缓存免请求头 + 确定性含工具请求策略

- **选项 A（维持现状）**：保留 `X-MiQroKey-Cacheable: 1` 与 `!hasToolFields`，工具调用请求永不进响应缓存。
- **选项 B（推荐，Key 级显式策略）**：在 `virtual_keys` 上将单一 `DISABLED/ENABLED` 扩展为枚举策略（`DISABLED` 默认 / `HEADER_OPT_IN` 兼容现行 / `POLICY_EXACT_WITH_TOOLS`），需新 ADR 放行对 Key 级免请求头及特定含 `tools` 请求的缓存：
  1. **仍保持默认关闭**：仅管理员或用户在 Key 级显式选择 `POLICY_EXACT_WITH_TOOLS` 时免除 `X-MiQroKey-Cacheable: 1` 头；客户端仍可用 `X-MiQroKey-Cacheable: 0` 强制绕过。
  2. **防串台铁律（必须重写 `CacheKeyFactory` 分流）**：一旦请求含 `tools` 或启用 `POLICY_EXACT_WITH_TOOLS`，**禁止使用 `semanticScope`（末条 user 消息摘要）**，必须使用**完整规范化 JSON（Full Canonical Context SHA-256）**构键，杜绝多轮 Agent 串台回放。
  3. **副作用隔离**：仅缓存响应中**不含任何工具调用输出（`!collector.containsToolCall()`，既无 `tool_use` / `tool_calls` / `functionCall`）**且 `temperature` 未配置或等于 `0`（或显式 `seed` 一致）的 2xx 终态响应（典型适用于 MiqroForge 中的结构化分类、代码评审结论、文本摘要节点）。
- **红线影响**：修订 [ADR-0009](0009-enable-response-cache.md)「必须携带客户端请求头」及「body 含 tools 一律不缓存」两项约束（放宽前提是 Full Canonical Key + 响应零 `tool_call` 输出 + 默认仍关闭）。

### D2. 解耦单飞并发合并（Single-Flight `RequestCoalescer`）

- **选项 A（维持现状）**：`RequestCoalescer` 继续依赖 `cacheable == true` 与 `cacheKey != null`。
- **选项 B（推荐）**：当 `miqrokey.gateway.coalescer.enabled=true` 时，为开启合并策略的 Key 独立计算请求瞬时去重指纹（完整请求 bytes SHA-256 + 协议族 + 凭证/Binding 作用域），在 inflight 飞行窗口（默认 2s）内合并重复并发请求（如 MiqroForge 子任务并发 fan-out 或客户端瞬时网络抖动重发），并在响应头标记 `X-MiQroKey-Cache: coalesced`；合并结果只在内存中流转给等待者，**不落库、不改动长期响应缓存资格**，对含非幂等工具定义且无确定性策略的请求仍按开关控制。
- **红线影响**：不保存正文，不改变默认关闭状态（`MIQROKEY_GATEWAY_COALESCER_ENABLED=false`）。

### D3. 零正文四段前缀哈希与缓存击穿诊断仪（Zero-Content Cache-Bust Profiler）

- **背景与合规基线（`docs/security.md` §7.1 派生数据口径）**：本系统**绝不**将请求文本送出网关或持久化明文来排查缓存低命中率，而是用纯摘要指纹定位击穿根因。
- **方案设计（选项 B 推荐 vs 选项 A 不做）**：
  - 在网关内存中（或协同端侧 `miqro-context`）仅对请求 JSON 顶级结构段计算**定长 8 字节（16 hex chars）截断 SHA-256 指纹**：
    - `tools_hash`（工具定义数组字节摘要）
    - `system_hash`（system / instructions 块摘要）
    - `prefix_hash`（去掉最后一条消息后的历史对话前缀摘要）
    - `params_hash`（关键采样参数与模型参数摘要）
  - 仅在用户显式启用或全局配置开启诊断指标时随 `usage_event`（或独立轻量元数据列）记录这 4 段不可逆短哈希（共 32 字节/请求，**零明文、零可逆还原风险**）。
  - 控制面在同一 `session_id` 相邻两轮间对比哈希跳变与时间间隔，即可零正文归因并展示：`TOOLS_MUTATED` / `SYSTEM_PROMPT_DYNAMIC` / `HISTORY_REWRITTEN` / `TTL_EXPIRED` / `CREDENTIAL_SWITCHED`。
  - **严格按 `docs/security.md` §7.1 第 2 条披露**：在配置文档与 UI 明确告知该功能只保存 32 字节不可逆结构摘要哈希，默认可配置开关（默认 OFF）。
- **选项 C（明确否决）**：保留脱敏后 Prompt 片段用于 diff 对比——直接违反 `CLAUDE.md` §2 红线，不采纳。

### D4. 跨供应商 Prompt Cache 亲和与断点编排

- **现状**：仅 Anthropic `/v1/messages` 支持 [ADR-0023](0023-request-side-cache-breakpoint-injection.md) opt-in 断点注入。
- **方案评估（均严格 Key 级 opt-in、默认 OFF）**：
  1. **OpenAI / 兼容系 `prompt_cache_key` 派生与亲和（D4-a）**：若 Key 开启相应策略且调用方未自带 `prompt_cache_key`，是否在转发拷贝中由 `(tenantId, keyId, sessionId)` HMAC 派生注入固定长度不透明 `prompt_cache_key`？
     - 涉及修改 `/v1/chat/completions` 或 `/v1/responses` 请求体（类似 ADR-0023 对 `/v1/messages` 的例外），**必须由所有者确认是否扩展 ADR-0023 的例外范围**（仍遵守：只增不删、不改 `messages`/`tools` 正文、配置变更写审计）。
     - 若仅做**多凭证池亲和选路**（不改请求体，参考 [ADR-0021](0021-same-product-credential-failover.md) 未来凭证池实现，按 `sessionId`/`system+tools` 哈希一致性粘在同一 `ACTIVE` 凭证或自建 vLLM/SGLang 后端），则完全符合透明代理边界，零改体风险。
  2. **Anthropic 字符串型 `system` 适配与 1h 扩展 TTL（D4-b）**：[ADR-0023](0023-request-side-cache-breakpoint-injection.md) 允许优化“仅补标不改内容”，是否允许把字符串 `"system": "..."` 在断点注入时转为单元素内容块（仅限 `BREAKPOINTS` Key 显式启用），以及开放 Key 级 `5m / 1h` ephemeral TTL 选项？需所有者明确裁定。

### D5. 两路径自适应流式大正文通路（突破 256KB 缓冲墙）

- **选项 A（仅调大 `MIQROKEY_MAX_PROXY_BUFFER_BYTES`）**：例如一律调大到 `16MB`。并发下每个请求完整复制并构建 Jackson `JsonNode` 树，极易造成堆内存剧烈抖动（拒绝推荐）。
- **选项 B（推荐，双路径自适应数据面）**：
  - **Path A（Fast-Inspect Buffered Path，请求体 ≤ 阈值如 `256KB`/`512KB`）**：保持现有完整缓冲行为——全量检查模型授权、支持响应缓存、`CacheBreakpointInjector` 与 `ContextLimitGuard`。
  - **Path B（Zero-Copy Streaming Passthrough Path，阈值 `< body <=` 全局最大保护上限如 `16MB`）**：
    - 在首个窗口（如前 64KB，或用 Jackson 非阻塞 `ByteArrayFeeder` 流式前缀扫描）提取顶层 `model`、`stream`（及 Gemini 路径模型），完成模型白名单校验后，立即以原始 `Flux<DataBuffer>` **零拷贝流式转发给上游**；
    - Path B 自动跳过需要完整请求体的网关响应缓存写/读与断点改写（并在可观测计数器记入一次 streaming bypass），响应侧照常通过 `SseUsageObserver` 尾窗提取 Token 用量与耗时，**不破坏计费账本完整性**。
    - `ContextLimitGuard` 对流式直通请求按实测累计字节/码点护栏拦截或在首块后配合流式上限断流（具体边界需在实施前定死）。
- **风险与约束**：若请求的 `"model"` 字段被客户端放在 10MB JSON 最末尾而非前缀，Path B 无法在发出前做模型白名单校验——实施时必须明确定义策略：首窗口未解析出 `"model"` 时 fail-closed 返回 `400/413`（或要求客户端遵循标准先放 `model` 字段）。

### D6. 只读 MCP 工具结果与 `tools/list` 网关缓存

- **选项 A（不做）**：所有 MCP 请求直接透传（现行 [McpProxyController.java](../../backend/gateway-app/src/main/java/com/miqroera/miqrokey/gateway/proxy/McpProxyController.java) 行为）。
- **选项 B（推荐，显式只读白名单 + 默认关）**：
  - **静态/短周期目录缓存**：支持对 `tools/list` 按 `(tenantId, mcpServiceId, sessionScope)` 开启短 TTL 内存缓存（默认 OFF）。
  - **幂等只读工具缓存**：仅在控制面 `mcp_tools` 表中由**管理员显式标注** `cacheable_read_only = true` 且 `cache_ttl_seconds > 0` 的工具上生效；以 `(tenantId, serviceId, toolName, canonicalParamsSha256)` 为键，复用脱敏字节重放引擎并返回响应头标识；命中计入独立 MCP 节省指标，**绝不持久化工具参数原文或结果明文到日志/审计**。
- **安全边界**：默认全部工具关闭缓存；含写副作用、权限强依赖于实时动态状态或含用户上下文的 `tools/call` 严禁配置缓存。

### D7. 可选分布式 L2 SPI 扩展（Redis / Valkey）+ `cache_entry` 存储约定

- **选项 A（保持仅 PostgreSQL + Caffeine）**：遵守 [ADR-0005](0005-no-redis-v1.md) 零中间件部署哲学。
- **选项 B（推荐，插拔式 `GatewayResponseCache` SPI，保持默认关）**：
  - **单机/Standard 默认形态不动**：仍以 Caffeine L1 + PostgreSQL L2 为默认实现（零新增必需部署件）。
  - **多副本共享失效**：优先利用项目已有的 PostgreSQL `LISTEN/NOTIFY` 通道（复用 `RouteSnapshotRefreshListener` 同源模式）传播按项目驱逐事件，使多副本仅靠 PG 即可保持 L1 一致性。
  - **企业可选 L2 SPI**：在 `cache-spi` 中通过条件配置（如 `miqrokey.cache.l2.provider=postgres|redis`，默认 `postgres`）开放可选 `RedisCacheProvider`（或 Valkey 兼容实现），用于高并发商业化集群扩展（如许可证扫描许可下引入 Lettuce，仍在 Boot BOM 内且宽松协议）。
  - **重要数据模型纠正（`cache_entry` 保留 Logged Table）**：前期架构分析曾建议将 `cache_entry` 改为 `UNLOGGED TABLE`；但代码复核确认 [UsageStatsRepositoryImpl.java](../../backend/persistence-postgres/src/main/java/com/miqroera/miqrokey/persistence/repository/UsageStatsRepositoryImpl.java) 将 `cache_hit_event` 与 `cache_entry` 关联读取 `meta_json` 中的 `usage` 来计算成本报表页的 `savedByGatewayCache` 节省金额，且 `cache_entry` 存在外键依赖。若设为 `UNLOGGED`，PG 异常重启会自动截断 `cache_entry` 并导致历史省钱数据归零。因此**决定保持 `cache_entry` 为常规持久化表**；后续如要彻底脱耦 WAL 放大，必须先将原始 `usage` 冗余写入 `cache_hit_event` 或迁往 Redis L2 后，再另行评估迁移。

---

## 3. 决策汇总与拍板清单

请项目所有者针对以下问题逐条裁定（同意 / 拒绝 / 暂缓）：

| 编号 | 议题 | 推荐取舍 | 拍板需确认的关键问题 |
|---|---|---|---|
| **D1** | Agent 精确缓存免 Header + 确定性 `tools` 请求 | 采纳选项 B（`POLICY_EXACT_WITH_TOOLS` Key 级枚举，默认 `DISABLED`） | 是否允许该类 Key 免 `X-MiQroKey-Cacheable: 1` 且在响应零 `tool_call` 时基于完整规范 JSON 键缓存？ |
| **D2** | 解耦 `RequestCoalescer` | 采纳选项 B | 是否批准 Single-Flight 并发合并脱离完整缓存资格独立配置（默认仍关）？ |
| **D3** | 零正文 4 段哈希缓存击穿诊断 | 采纳选项 B（32 字节截断 SHA-256 + `security.md` §7.1 披露） | 是否批准按 Key/全局开关持久化这 4 段不可逆结构指纹用于 Cache-Bust UI 诊断？ |
| **D4** | 跨供应商 KV 亲和与断点扩展 | 亲和选路必做；OpenAI `prompt_cache_key` / Anthropic 字符串 `system` 待裁定 | 是否允许将 ADR-0023「只补标」例外扩大到 OpenAI `prompt_cache_key` 与字符串 `system` 块转换（仍默认 OFF）？ |
| **D5** | 两路径自适应流式大正文通路 | 采纳选项 B | Path B（>256KB 直通上游并跳过缓存/断点）在首窗未见 `model` 时按 fail-closed 拒收，是否批准实施上限（如 16MB）？ |
| **D6** | 只读 MCP 工具缓存 | 采纳选项 B（默认全关，管理员按工具显式标记 TTL） | 是否批准在 `mcp_tools` 增加管理员显式只读缓存配置？ |
| **D7** | 跨副本失效 + 可选 Redis L2 SPI | 采纳选项 B（默认 PG 零中间件不动，PG NOTIFY 同步 L1 失效 + Redis SPI 可选） | 是否同意在不改动默认单机零中间件前提下，规划可选 Redis L2 SPI 与 PG `NOTIFY` L1 失效广播？ |

---

## 4. 拍板后分批演进与回滚开关

- **Phase 1A**（PR #1580）：在 ADR-0009 边界内完成 `getL1` 无阻塞快路径、`CacheIoScheduler` 隔离、字节权重 Caffeine L1 与项目索引驱逐。
- **Phase 1B**：交付 D1（`V88` + `POLICY_EXACT_WITH_TOOLS` + Full Canonical Key 防串台）、D2（解耦 `RequestCoalescer`）与 D7a（PostgreSQL `LISTEN/NOTIFY` 跨副本 L1 失效 + 保留历史 ROI 的 `expires_at = now()` L2 失效），保留独立开关与 `DISABLED` 默认态可瞬时回滚。
- **Phase 1C–1E**：依次交付 D5（opt-in Path B >256KB 流式大正文直通）、D3（32 字节 4 段不可逆摘要 Cache-Bust 诊断，同步披露 `docs/security.md` §7.1）、D4/D6 与 D7b（可选 Redis/Valkey L2 SPI），每批均附完整 Flyway 规划、契约测试与 OpenAPI/文档同步。
