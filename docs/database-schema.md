# 数据库 Schema 规格

## 1. 约定

- PostgreSQL 16+。
- UUID 由应用生成。
- 时间使用 `timestamptz` 和 UTC。
- 金额使用 `numeric(24, 10)`。
- Token/请求计数使用 `bigint`，未知为 NULL。
- 枚举首版使用受 CHECK 约束的 `varchar`，便于迁移；不使用 PostgreSQL enum。
- 所有可变聚合根包含 `version bigint not null default 0`。
- 所有租户表包含 `tenant_id uuid not null`。
- Secret 密文、nonce、摘要使用 `bytea`。

V1 migration 可以创建首批核心表；后续 Goal 只能追加 migration。

## 2. 租户、账号和组织

### `tenants`

| 列 | 类型 | 约束 |
|---|---|---|
| id | uuid | PK |
| code | varchar(64) | UNIQUE NOT NULL |
| name | varchar(200) | NOT NULL |
| status | varchar(32) | ACTIVE/DISABLED |
| created_at/updated_at | timestamptz | NOT NULL |

首版 seed 一个固定租户。

### `users`

关键列：`id`、`tenant_id`、`username`、`display_name`、`password_hash`、`role`、`status`、`must_change_password`、`failed_login_count`、`locked_until`、`last_login_at`、`version`、时间列。

约束/索引：

- `unique (tenant_id, lower(username))` 通过函数唯一索引。
- role 仅 `SYSTEM_ADMIN|USER`。
- status 仅 `ACTIVE|DISABLED|LOCKED`。
- password_hash 永不返回 API。

### `user_sessions` (V2)

| 列 | 类型 | 约束 |
|---|---|---|
| id | uuid | PK |
| tenant_id | uuid | NOT NULL FK→tenants(id) |
| user_id | uuid | NOT NULL FK→users(tenant_id, id) |
| token_digest | bytea | NOT NULL UNIQUE (SHA-256 of session token) |
| csrf_digest | bytea | NOT NULL (SHA-256 of CSRF secret) |
| created_at | timestamptz | NOT NULL |
| last_seen_at | timestamptz | NOT NULL |
| expires_at | timestamptz | NOT NULL |
| revoked_at | timestamptz | NULLABLE |

保存随机 session token 的 SHA-256 摘要和 CSRF secret 的 SHA-256 摘要，不保存明文 token。索引：`token_digest` (UNIQUE, 热路径查询)、`user_id`、`expires_at`（partial, 清理过期会话）、`(user_id, id)`（partial, 批量撤销）。

### `teams` / `team_memberships`

团队仅组织人员。`team_memberships` 唯一 `(team_id, user_id)`，删除团队不得级联删除用量快照中的团队名称。

### `projects` / `project_memberships`

`projects` 包含 `code`、`name`、`description`、`cost_center`、`status`、`version`。

唯一：`(tenant_id, code)`。`project_memberships` 唯一 `(project_id, user_id)`。

## 3. 供应商目录

### `providers`

`slug`、`display_name`、`official_site_url`、`documentation_url`、`catalog_version`、`status`、`version`。`slug` 全局唯一。

### `provider_products`

关键列：

- `provider_id`, `product_code`, `display_name`
- `billing_mode`, `plan_scope`
- `credential_topology`, `quota_topology`
- `supported_wire_protocols jsonb`
- `base_url_templates jsonb`
- `auth_scheme jsonb`
- `model_catalog_strategy`, `plan_status_strategy`, `balance_authority`
- `implementation_status`: DRAFT/DOCUMENTED/IMPLEMENTED/VERIFIED/DEGRADED/DISABLED
- `catalog_version`, `version`
- **官方探测结果（V43，#346，I4）**：`model_catalog_probe_status varchar(16)`（`SUCCEEDED|FAILED`）、`model_catalog_probe_error varchar(500)`、`model_catalog_model_count integer`、`model_catalog_probed_at timestamptz`。**四列全部可空**。管理端 probe 端点（抓官方 `/models`）把**最后一次**结果记在产品行上——失败探测因此紧挨着"上次成功目录"可见；`model_catalog` 行本身**仍只写成功**，失败探测永不触碰它们。
- **双轨信任目录（V89，ADR-0032）**：`trust_tier varchar(32) NOT NULL DEFAULT 'OFFICIAL_SIGNED'`（`OFFICIAL_SIGNED | TENANT_CUSTOM`）、`tenant_id uuid REFERENCES tenants(id)`（`OFFICIAL_SIGNED` 必为 `NULL`，`TENANT_CUSTOM` 必非空）、`status varchar(32) NOT NULL DEFAULT 'ACTIVE'`（`ACTIVE | DISABLED`）。`CHECK` 约束强制 `TENANT_CUSTOM` 的 `product_code` 以 `custom:` 开头；`CatalogSeedService` 仅管理 `trust_tier = 'OFFICIAL_SIGNED'` 行，永不覆盖自定义条目。

唯一 `(provider_id, product_code)`（自定义产品归入每租户独立 `custom-<tenantId>` 供应商 slug 下，互不冲突）。JSONB 由版本化 JSON Schema 校验后入库。

### `catalog_releases`

`version`、`payload_sha256`、`signature`、`signing_key_id`、`source`、`status`、`imported_at`。只保存已验证的纯数据目录。

### `model_catalog_entries`

`provider_product_id`、`model_id`、`display_name`、`capabilities jsonb`、`context_tokens`、`max_output_tokens`、`active_from/to`、`catalog_version`。

唯一 `(provider_product_id, model_id, catalog_version)`；查询当前模型有组合索引。

### `model_price_entries`

`provider_product_id`、`model_id`、`currency`、各 Token 单价、`unit_tokens`、`effective_from/to`、`catalog_version`。价格不可覆盖历史版本。

### `model_catalog` (V7/V34，当前实现)

目录级模型注册表：`provider_product_id`、`model_id`、`display_name`、`context_window`、`max_output_tokens`、`status`（`ACTIVE|DISABLED|DEPRECATED`）、`version`，**V34 增 `source`（`OFFICIAL|MANUAL`，默认 OFFICIAL）**。唯一 `(provider_product_id, model_id)`。
- 消费方：网关按产品读取 ACTIVE 模型做 `/v1/models` 交集（route-snapshot `loadUpstreamModels`）；官方抓取仅写成功（失败保留上次成功目录）。
- **F18（V34）**：`OFFICIAL` 行由官方抓取全权管理（抓取刷新只删/写 OFFICIAL，遇同名模型 ID 用 `ON CONFLICT DO NOTHING` 保留 MANUAL 行）；`MANUAL` 行为管理员人工兜底录入（探测失败回退入口），可单独删除，官方刷新永不覆盖。

### `model_access` (V7，未消费——历史保留)

租户/项目级模型放行规则：`project_id`、`model_id`、`status`（`ACTIVE|DISABLED`）、`created_by`、`version`。唯一 `(tenant_id, project_id, model_id)`。V7 已建表，当前无应用代码消费；Virtual Key 的实际模型权限由 Grant 模型与 Key 快照求交集决定。

## 4. Subscription、席位和凭证

### `upstream_subscriptions`

关键列：

- `provider_product_id`, `name`, `external_account_ref`
- `billing_mode`, `plan_scope`, `status`
- `subscription_price`, `currency`
- `period_start`, `period_end`, `renewal_at`
- `quota_total`, `quota_unit`
- `last_status_sync_at`, `status_source`
- `version`, 时间列

### `plan_seats`

`upstream_subscription_id`、`external_seat_ref`、`assigned_user_id nullable`、`display_name`、`seat_status`、额度和周期字段、`version`。

唯一 `(upstream_subscription_id, external_seat_ref)`，但无外部 ID 的 Seat 使用应用 UUID。

### `upstream_credentials`

逻辑凭证槽位：`subscription_id`、`seat_id nullable`、`credential_name`、`secret_fingerprint`、`status`、`active_version_id nullable`、验证时间/错误、`version`。

不保存明文或当前密文本体。

### `upstream_credential_versions`

不可变凭证版本：

- `credential_id`
- `encrypted_secret`, `nonce`, `encryption_key_version`
- `secret_fingerprint`
- `status`: PENDING_VALIDATION/ACTIVE/DRAINING/RETIRED/INVALID
- `valid_from`, `retired_at`, `created_at`

同一 credential 最多一个 ACTIVE，由事务和部分唯一索引保证。

## 5. 项目授权与 Virtual Key

### `project_provider_grants`

`project_id`、`provider_product_id`、`upstream_credential_id`、`status`、`version`、创建信息。

唯一 `(project_id, provider_product_id, upstream_credential_id)`。

### `project_provider_grant_models`

`grant_id`、`model_id`，主键 `(grant_id, model_id)`。精确、区分大小写。

### `virtual_keys`

关键列：

- `public_key_id varchar(64)` UNIQUE
- `secret_digest bytea`
- `display_prefix`, `last_four`
- `user_id`, `project_id`, `grant_id`, `upstream_credential_id`
- `purpose`, `name`, `status`
- `created_at`, `last_used_at`, `revoked_at`
- `expires_at timestamptz nullable`（**V81**）：可选硬到期，`NULL` = 永不过期（V81 之前的全部存量行）。**不是状态值**——"已过期"由该时间戳与当前时钟求值得出，因此没有定时任务去写 status，也不存在快照与表对"是否过期"各执一词的窗口。边界含端点：`now >= expires_at` 即过期。网关在 HMAC 校验**之后**才判定（否则伪造者能借响应差异探知某把 Key 是否存在），返回 401 `virtual_key_expired`，无 `Retry-After`。创建后不可修改，延期靠轮换。
- `cache_injection_policy varchar(16) NOT NULL DEFAULT 'OFF'`（**V87** ADR-0023 / **V92** ADR-0031 D4）：请求侧 prompt 缓存编排开关，取值 `OFF|BREAKPOINTS|BREAKPOINTS_1H|OPENAI_CACHE_KEY|FULL_1H`；默认 `OFF` 时转发字节不变。`BREAKPOINTS` 在 `POST /v1/messages` 追加最多 4 个 5m `cache_control` 断点；`BREAKPOINTS_1H` 使用 `ttl:"1h"` 并支持非空字符串 `system` 的字节保留式单块包裹；`OPENAI_CACHE_KEY` 在 `/v1/chat/completions` 与 `/v1/responses` 缺省时注入基于 `(tenantId, keyId, sessionId)` 派生的不透明 `prompt_cache_key`；`FULL_1H` 组合后两者。开关变更写 `admin_audit_events`（`VIRTUAL_KEY_CACHE_INJECTION_CHANGE`）并发布路由快照刷新。
- `replaced_by_key_id nullable`
- `version`

不包含明文 Key。`secret_digest` 不得进入审计 diff。

### `virtual_key_models`

Key 创建时的授权快照，主键 `(virtual_key_id, model_id)`。实际可用模型仍需与当前 Grant 求交集。

### `projects.project_tag` / `virtual_keys.cache_policy` (V4)

- `projects.project_tag varchar(64) nullable`：路由标签，唯一 `(tenant_id, project_tag)`（部分索引，非 NULL 才唯一）。格式 `^[A-Za-z0-9_-]{1,64}$`。标签明文嵌入 Key 后缀（`mqk_live_<id>_<secret>.<projectTag>`）用于路由；鉴权权威是 `key_project_binding`。**ADR-0018**：创建项目未填标签时自动生成（code 的 slug，冲突退 `proj-<uuid>`）；V53 回填存量 NULL；标签**被任一绑定引用后不可修改**（服务层 409 `PROJECT_TAG_IN_USE`）。
- `virtual_keys.cache_policy varchar(32) NOT NULL DEFAULT 'DISABLED'`，取值 `DISABLED|ENABLED|POLICY_EXACT_WITH_TOOLS`（**V88 / ADR-0031 D1** 扩展）：显式开启才可能参与响应缓存（缓存子系统默认关闭，ADR-0009）。`POLICY_EXACT_WITH_TOOLS` 免 `X-MiQroKey-Cacheable: 1` 头（仍尊重 `X-MiQroKey-Cacheable: 0` 跳过）、允许请求体含 `tools` 与确定性采样参数、强制按完整规范化 JSON 构键且响应含工具调用时仍不缓存。

### `key_project_binding` (V4)

Key × 项目绑定（标签路由的鉴权权威），与 `virtual_keys.project_id` 分离，便于绑定状态演化而不重写 Key 行。**ADR-0018：一把 Key 可绑多个项目**（唯一约束为 `(virtual_key_id, project_id)` 对，V4 起即支持多行），网关按 `(密钥, 标签)` 命中一行：

- `virtual_key_id`、`project_id`、`grant_id`（**V53 新增**：该绑定自己的授权——凭证/产品/授权模型的来源；回填自 `virtual_keys.grant_id`，存量语义不变）、`status`（`ACTIVE|DISABLED`）、`version`、时间戳
- 复合 FK 到 `virtual_keys(tenant_id, id)` 和 `projects(tenant_id, id)`（防跨租户）；**复合 FK `(grant_id, project_id, tenant_id)` → `project_provider_grants(id, project_id, tenant_id)`**（数据库层保证绑定与授权的项目/租户一致，不再只靠装载器 JOIN 兜底）
- 成员移出项目 / Key 轮换的行为见 ADR-0018 D4/D7（轮换复制全部绑定；成员移除禁用该项目的绑定行，无剩余绑定的 Key 置 REVOKED）
- 唯一 `(virtual_key_id, project_id)`；`project_id`、`tenant_id` 索引

### `model_approval` (V4 + V22 + V73)

为 Key 追加模型的审批工作流（接线于模型申请审批 Goal；`reviewed_by IS NULL` = 白名单自动批准）：

- `virtual_key_id`、`model_id`、`requested_by`、`status`（`PENDING|APPROVED|REJECTED`）、`reviewed_by`、`reason varchar(500)`（V22 新增，申请理由）、`review_note varchar(500)`（审核意见）、`version`（乐观锁，PENDING → 终态唯一一次）
- 复合 FK 到 Key 和 `users(tenant_id, id)`；`virtual_key_id`、`status`、`tenant_id` 索引
- **同 Key 同模型至多一条 PENDING（V73）**：部分唯一索引 `uq_model_approval_pending (virtual_key_id, model_id) WHERE status = 'PENDING'`。服务层那句 `409 DUPLICATE_PENDING`（`ModelApprovalService.submit`）是**先 SELECT 后 INSERT**，READ COMMITTED 下并发双方都能通过检查（#1305）；索引是结构保证，服务把 `DuplicateKeyException` 翻译成**同一个** 409，顺序与并发两条路径返回一致。只约束 PENDING：终态行不参与，「申请 → 驳回 → 再申请」不受影响。V73 先收敛存量重复 PENDING 再建索引（避免 #1249 那种建索引失败卡死启动）
- **审批生效**：`APPROVED` 行的 `model_id` 写入 `virtual_key_models`（申请 Key）+ `project_provider_grant_models`（如缺失）并触发路由快照即时刷新——两表分别对应网关放行的 Key 层与 Grant 层

## 6. 请求与用量

### `usage_event` (V6，当前实现)

当前分级的追加型用量事实表（`request_usage_records` 的完整分区表为后续增量，见下）。Gateway 批量写（有界队列，默认容量 10000 / 每 5s 或 100 条 flush），`provider_request_id` 在 tenant 内唯一 → `INSERT ... ON CONFLICT DO NOTHING` 幂等，重试 flush 不双计。

关键列：

- `tenant_id`、`virtual_key_id`、`project_id`、`provider_product_id`、`credential_id`、`model_id`
- `provider_request_id`、`gateway_request_id`（必填）
- `cache_level`（`UPSTREAM|COALESCED|L1_HIT|L2_HIT`，默认 `UPSTREAM`）
- 六类 Token 列（`input/output/cache_creation_input/cache_read/prompt/completion/total/reasoning`），**可为 NULL**：缓存命中无 usage
- `server_tool_calls bigint`（**V82**，可空）：上游报告的服务端工具调用总次数——Anthropic `usage.server_tool_use` 中**所有数值字段之和**（V83 起已按 `web_search_requests` / `web_fetch_requests` 分别落列，本列继续作为总和/完整性见证；非数值字段忽略）。**未上报 = NULL，不是 0**：「上游没报告这个计数」与「报告了 0 次」是两个不同的事实。**ADR-0028 第 2b 轮起参与定价判定**：它与已命名种类之差（残差）见证本版本不认识的工具种类，残差 > 0 时该行至少 `PARTIAL`，但残差本身永远不计价。
- `web_search_calls bigint` / `web_fetch_calls bigint`（**V83**，可空）：同一 `usage.server_tool_use` 对象中**按种类**的两个计数（`web_search_requests` / `web_fetch_requests`），逐字段判空——对象存在但只报告其中一种时，另一种是 **NULL 而不是 0**。与 `server_tool_calls` 的关系是「分种类之和 ≤ 总和」，差额见证尚未识别的工具种类（ADR-0028 D4）。**第 2b 轮起参与状态与成本**：任一计数 > 0 即参与判定，无对应按次价时该行至少 `PARTIAL`，绝不按 0 计（D5/D8）。
- `latency_ms`、`upstream_status_code`、`cache_key bytea`
- `is_complete boolean`、`usage_missing boolean`
  - `usage_missing` 为真时，六类 Token 列**保持 NULL**（不是 0）——「上游没告诉我们用了多少」与「用了 0」是两个不同的事实，写成 0 会让未知读成免费（§6.2 的既有纪律）。
  - ⚠️ **`usage_missing` 一个布尔混装三种情况**（#1522，2026-11-22 owner 拍板「当前版本接受混装，仅文档登记」）：
    ① 上游确实没返回 usage（如 OpenAI Chat 流式未带 `stream_options.include_usage`）；
    ② 网关主动放弃收集（响应体超过收集上限）；
    ③ 上游给了但解析失败（字段形状不符）。
    **读这一列时不能假定只有情况①**。反过来更要注意：观察上限截断、后帧零值覆盖这类「错误的非空」bucket **不会**置此列，所以只看 `usage_missing` 无法发现那类错账。
    拆分需要新增可观测面（列或指标），已登记为独立待办。
- `client_ip varchar(45)`（V52，#605：调用方地址——传输层对端，或可信代理名单下 `X-Forwarded-For` 最右非可信跳；可为 NULL）
- `client_ip` 之后的 **CAA 归属列（V54，#633；V72 增候选基数）**，全部可空、存量行 NULL：
  - `session_id varchar(64)`（Agent 会话标识，源自 `X-Claude-Code-Session-Id`，超长/畸形即丢弃）
  - `activity_id uuid`（请求上下文解析器生成的本次活动标识）
  - `claimed_project_id uuid`（Agent **声明**的项目——未经授权校验，仅审计，与裁决列分开）
  - `resolution_status varchar(32)`（服务端裁决：`RESOLVED_HEADER|RESOLVED_SUFFIX|SOLE_BINDING|POLICY_ROUTED|UNATTRIBUTED|AMBIGUOUS`）
  - `resolution_candidates smallint`（**V72，#1139**：解析当时该 key 的 ACTIVE 绑定数——候选基数。`1`=无候选可挑（后缀恰好命中 / 唯一绑定兜底），`>1`=后缀在多个候选间真的做了选择；V72 之前的行 NULL=未知，消费方不得推测。**只记计数**，不含任何绑定明细）
  - `claim_source varchar(32)`（`prompt_url|tool_path|bash_cwd|system_cwd|git_remote|suffix|none`，白名单外丢弃）、`claim_confidence varchar(16)`（`HIGH|MEDIUM|LOW|NONE`，白名单外丢弃）
  - `claim_status varchar(16)`（**V78，#1426**：客户端对自己上下文的**裁定结论** `RESOLVED|AMBIGUOUS|UNATTRIBUTED`，白名单外丢弃。让 `POLICY_ROUTED` 行可分辨「证据打架」（AMBIGUOUS）与「完全无线索」（UNATTRIBUTED）——外评 Q4 要求两类未归属桶可分别计数；与 `claim_source`/`claim_confidence` 同族声明头，`NULL`=未发送该头或行早于 V78）
- **价格基座列（V64，#710 / F21-A）**，全部可空：
  - `price_input` / `price_output` / `price_cache_read` / `price_cache_creation numeric(24,10)`——**该事件发生时实际生效的单价**（每百万 token，与 `price_snapshot.unit_price` 同量纲）
  - `price_web_search_call` / `price_web_fetch_call numeric(24,10)`（**V83**，可空）——按次维度（`PER_CALL`）的冻结单价，与次数列配对。**NULL = 没有价格事实；0 = 管理员确认免费（V84 修订，ADR-0028）**。两者必须可区分：`0` 是已定价维度，成本贡献 0，行可以为 `COMPLETE`，`base_cost_amount` 可以是 0；无价目行则维度未定价，行至少 `PARTIAL`，金额保持 NULL。**第 2b 轮起由回填盖章并参与成本/状态判定**：参与规则与 token 维度相同（计数非 NULL 且非 0）；金额为 `calls × 单价`，**不除以 100 万**（ADR-0028 D8）
  - `price_currency varchar(3)`、`price_effective_from timestamptz`（所采用价目行的生效时刻，**不是**事件时刻）、`price_source varchar(32)`（`MANUAL|OFFICIAL|ESTIMATED`）。**第 2b 轮起 `price_currency` 由显式校验得出**：参与计价且已定价的维度若出现两个及以上不同非空币种，该行标 `UNAVAILABLE`，所有价格列与币种保持 NULL（不做汇率换算，ADR-0028 D6）
  - `price_status varchar(16)`：`NULL`=尚未评估 ｜ `COMPLETE`=参与维度全部有价 ｜ `PARTIAL`=部分维度有价 ｜ `UNAVAILABLE`=已评估但事件发生时无可查价格（或参与维度混币种）
  - **它是派生列，不是事实**：判据只看"该行**用到**的维度里哪些有冻结价"，因此可由 `price_*` + token 列唯一重算——**标签可纠正，价格与金额不可改写**（#777）。
    判据本身会演进（#765 就改过一次），而盖章通道只往前看，故旧章会留在行上；回填端点的重算趟 + 定时通道（`miqrokey.usage-price-reconcile.enabled`）负责把它拉回现行判据。
    **查这一列前先确认重算跑过**——陈旧标签不含判据版本，读起来与新鲜标签无法区分
  - **`UNAVAILABLE` 不等于单价 0**：查不到价格时价格列保持 NULL。"价格未知"与"免费"是不同的审计事实，静默写 0 会低估历史支出
  - 取值口径：`price_snapshot` 中 `effective_from <= 本行 occurred_at` 的最新一行（同 `effective_from` 由 `id DESC` 做确定性 tie-break）；**阶梯档位（V79/#1498）**：若价目行带 `tier_from_tokens`/`tier_to_tokens`，还须其档位覆盖本行累计量（见 `price_snapshot` 一节）；无档位覆盖且无平坦价时该维度保持 NULL，按判据落到 `UNAVAILABLE`。回填按 `occurred_at`，**不是按回填时刻**。动机：成本原先是查询时按**当前**价目现算的，所以改一次价目，历史报表金额跟着变
  - **读取方**：汇总/计费/配额水位（`UsageStatsAggregator` 链路）读冻结基座；**明细行也读同一个表达式**（同 `PriceSnapshotSql.frozenOrAsOf`，经 `RowPriceBasis` 随行带出，不再自查价目表）——两处口径一致是**被断言的**，不是约定：一次改价若只动其中一处即为缺陷（`PriceBasisCostStabilityIntegrationTest`）
  - **仍未切换**：成本分摊 `cost_allocations` 用"分配时刻最新快照"（`CostAllocationService`）；网关写事件时**不写任何价格列**，四列与 `base_cost_amount` 都由控制面回填通道盖章——即"冻结"落在事后回填而非写入时刻。两者都要口径决策，见 #710 待办
  - `base_cost_amount numeric(24,10)`（V66，可空）——事件时刻依据当时价目算出的**基础成本**，与 `price_currency` 配对。**NOW 就冻**的理由：`单价 × 数量` 只在费率平坦时成立，引入阶梯价/免费额度后不成立（AWS CUR 因此同时给出 rate 与 line-item cost）。`COMPLETE` 时有值（可为 0，即确实免费）；`PARTIAL` 时只含已定价维度；`UNAVAILABLE` 时 **NULL——不是 0**
  - 不变式：**一旦有值即不再改写**（"可空"是暂态，不是可变）。V66 之前盖章的历史行金额为 NULL，而盖章通道只选 `price_status IS NULL`，永不重选它们——由回填端点的**补写通道**（#771）从该行已冻结的 `price_*` 列派生填入；它不查价目、不改 `price_status`
  - **读取方**：`UsageStatsAggregator` 链路同时给出 `pricingStatus` 与 `unpriced.*`：已知金额与未计价用量**分开披露**，`pricingStatus != COMPLETE` 时已知金额**不是总额**。口径见 usage-accounting §6
- `occurred_at`、`created_at`

部分唯一索引 `(tenant_id, provider_request_id) WHERE provider_request_id IS NOT NULL`；`virtual_key_id`、`project_id`、`cache_level`、`occurred_at` 索引。

**V62（#729）增 `idx_usage_event_virtual_key_occurred (virtual_key_id, occurred_at DESC)`**——给管理端"最后使用时间"聚合（`LEFT JOIN (SELECT virtual_key_id, MAX(occurred_at) … GROUP BY virtual_key_id)`）用。V6 的单列 `idx_usage_event_virtual_key_id` 答不了 per-key MAX，`idx_usage_event_occurred_at` 是全局排序而非每 Key，二者都会退化成对这张**永久保留表**的全扫；复合索引使其变成 index-only 反向扫描。**查询与 schema 都没改，只是计划自己变好了。**

**V86（会话维度）增 `idx_usage_event_session (tenant_id, session_id, occurred_at)`**——给按客户端会话（`session_id`，源自 `X-Claude-Code-Session-Id`，V54）聚合的读路径用：查询按 `tenant_id` + `occurred_at` 窗口过滤后按会话归组，单列 `tenant_id` 索引覆盖不了时间窗口与分组键。`session_id` 可空（客户端未发送该头的行保持 NULL），B-tree 同样为 NULL 行建项，所以「无会话标识」组与具名会话组一样能被索引支撑。**只加索引，不改表结构。**

**V90（ADR-0031 D3 零正文缓存击穿诊断）增 4 个可空 `bytea` 指纹列与局部索引**——`tools_hash`、`system_hash`、`prefix_hash`、`params_hash`，每列带 `CHECK (octet_length(...) = 8)`（共 32 字节/请求，不可逆截断 SHA-256；默认关闭时全部为 `NULL`），另建 `idx_usage_event_cache_bust_session (tenant_id, session_id, occurred_at, id) WHERE session_id IS NOT NULL AND params_hash IS NOT NULL`。详见 `docs/security.md` §7.1。

**V87（ADR-0023）给 `virtual_keys` 增 `cache_injection_policy varchar(16) NOT NULL DEFAULT 'OFF' CHECK (cache_injection_policy IN ('OFF','BREAKPOINTS'))`**——按 Key 的请求侧断点注入开关。**只加列，不改 V1–V86；存量行默认 `OFF`，行为零变化。**

正文（prompt、代码、工具、回答）永不写入。

### `usage_adjustments` (V63，#709 / F20)

**追加型用量调整台账**——对账确认差异后修正用量，**绝不覆盖 `usage_event` 原始事实**（审计可信的前提）。它把"用量"拆成四层，这是本表最要紧的语义约定：

| 层 | 含义 | 谁读 |
|---|---|---|
| `usage_event` | 原始观察事实（observed），永不 UPDATE / DELETE | 全部 |
| `usage_adjustments` | 追加型修正（本表） | 财务 / 报告口径 |
| AdjustedUsage = observed + Σ调整 | 明细、汇总、计费、导出 | **不含配额** |
| 配额判定 | 仍只读 `usage_event` | 财务更正不得追溯改写运行时控制的历史结果——否则一笔补录会让已超额的 Key 被重新判成未超额 |

关键列：

- `usage_event_id`——修正指向的原始事实。外键 `ON DELETE CASCADE`：`usage_event` 可被 `UsageDeletionService` 按窗口硬删（带确认令牌 + 审计），底层事实被有意抹去时其修正随之失效
- `adjustment_type`（`USAGE|COST`，默认 `USAGE`）——**token 增减与金额增减是互斥语义**，表级 CHECK 不允许一笔同时改两者（否则审计时说不清"在修正用量还是修正金额"）
- 四个 token 增减列（`input/output/cache_read/cache_creation`，**可负**）
- 预留列 `amount_delta numeric(24,10)` + `currency_code`——**COST 维度表结构已备但不开放写入**，避免以后为纯价格差异 / 汇率 / 折扣 / 阶梯价再改一次表
- `reason`（必填）、`reason_code`
- `reconciliation_row_id`——溯源到对账发现。**刻意不建外键**：对账报告按窗口幂等替换，硬外键会挡住替换
- `reversal_of_id`——纠错靠**反向行**，不设可变 `status`；服务层禁止"反向的反向"（`ADJUSTMENT_ALREADY_REVERSED`），**V70** 另加数据库级部分唯一索引 `uq_usage_adjustments_reversal_of` `(tenant_id, reversal_of_id) WHERE reversal_of_id IS NOT NULL`——绕过服务层直接写账本的路径也不会让同一笔原始行被冲销两次（否则净额会高过观测值）。升级前检查与冲突处置见 operations-runbook §9b
- `created_by`、`created_at`（录入时间）。事件发生时间取被引用行的 `occurred_at`，故无需 `effective_at`；**入账期间**属财务政策问题，本期不落列
- `idempotency_key`——可空自然键，部分唯一索引 `(tenant_id, idempotency_key) WHERE idempotency_key IS NOT NULL`，重试不双记

服务层规则：净额不得为负，配合 `pg_advisory_xact_lock`（按 `usage_event_id` 串行化）执行，避免两个并发提交各自看到健康净额却共同越界。正文永不写入。

**外键支撑索引（V69）**：`idx_usage_adjustments_usage_event_fk (usage_event_id)` 与 `idx_usage_adjustments_reversal_of_fk (reversal_of_id)`，两个单列非唯一索引。
由头是 V63 声明的两个外键（`usage_event_id → usage_event ON DELETE CASCADE`、`reversal_of_id → usage_adjustments ON DELETE RESTRICT`）——**外键的检查查询只有引用列上的单一等值谓词**。此前 `usage_event_id` 只是复合索引 `idx_usage_adjustments_usage_event (tenant_id, usage_event_id)` 的第二列，`reversal_of_id` 则完全无索引，删除路径因此顺序扫描。PG17 实测（10 万 `usage_event` / 5 千 `usage_adjustments`）：两个 FK trigger 分别耗时 9486 ms / 276 ms，整条语句 10028 ms，**94.6% 在第一个 FK trigger 上**；该路径是 `UsageDeletionService.confirm` 一个 `@Transactional`，由 `POST /api/v1/admin/usage-deletions/{id}/confirm` 同步触达（#987）。
**复合索引刻意保留**——它答的是租户范围读取，新单列索引答不了，两者不冗余（与 #864 那对**真重复**的索引相反）。代价是每次 insert 多维护两个单列 b-tree。

**唯一部分索引（V70）**：`uq_usage_adjustments_reversal_of (tenant_id, reversal_of_id) WHERE reversal_of_id IS NOT NULL`——**每笔原始调整至多一个冲销行**。
理由：冲销行把指向行的 deltas 取负，读路径按 `observed + SUM(全部 deltas)` 算（V63）。第二笔冲销会"减掉一个已经不在的修正"，净额反而**高于**观测事实（例：observed 500 + 修正 -200，冲销一次回 500，再冲销变 700），且这个错数字会流进明细/汇总/导出/计费。`UsageAdjustmentService` 已在 per-event advisory lock 下以 `ADJUSTMENT_ALREADY_REVERSED`（400）拒绝第二次；本索引是**结构性保证**——绕过 service 直接写台账的路径也无法破坏读数。
> ⚠️ **部署注意（这条比一般迁移的注意事项更重，见 #1249）**：若库中已存在"一笔原始调整有两个冲销"，该语句会以 `could not create unique index ... is duplicated` 失败——**但后果不止"中止迁移批次"**：
>
> 1. **PostgreSQL 的事务性 DDL 把「迁移执行 + 迁移表插入」一起回滚**，失败**在 `flyway_schema_history` 里不留任何记录**（连 `success=false` 的行都没有）。
> 2. 于是 `flyway repair` 报 *"No failed migration detected"*（**空转**），控制面此后**每次启动都停在同一个地方**，没有任何自动或文档化的出路——只能人工改数据、或人工 `DROP INDEX`。
> 3. 与同批次的 **V69 对比**：V69 用 `IF NOT EXISTS` 且注释明写 *Idempotent on purpose*；**V70 不是幂等的**。所以还有第二条可达路径——运维若照 V69 注释里的建议**带外** `CREATE UNIQUE INDEX CONCURRENTLY` 建过同名索引，V70 同样会失败。
>
> **两条路径都 100% 必现。** 路径 A 是否发生取决于库里有没有重复冲销行——**#999 之前 `UsageAdjustmentService.reversalOf()` 没有任何"已被冲销"检查**，所以 V63–V69 期间**可以通过公开 API 产生**重复冲销行，不是人为构造才有的状态。
>
> ⚠️ **V70 文件里那段前置查重 SQL 只存在于 `.sql` 注释中**——全仓 `grep -rn "uq_usage_adjustments_reversal_of"` 除 V70 本身外零命中，发布检查单和运维手册里都没有它。**"发布前由业主决策"这条要求目前没有可执行入口。**
>
> 查重语句：`SELECT tenant_id, reversal_of_id, count(*) FROM usage_adjustments WHERE reversal_of_id IS NOT NULL GROUP BY 1,2 HAVING count(*) > 1`

**当前范围**：schema + 追加/查询接口（`POST|GET /api/v1/admin/usage-adjustments`，仅 SYSTEM_ADMIN）**已交付，且净额已实际生效**——明细行读 `observed + Σ调整`（`UsageStatsRepositoryImpl` 走 net 列），导出带 `adjusted` 标记与 `net*` 列（`UsageRecordPage`；任务级 `adjustment_level` 见 V67）。
> ⚠️ 本段此前写「调整目前可记录、可查看，但还不改变任何上报数字」——**该陈述已过期**，与 `UsageRecordPage`（net 列 + `adjusted`）及 `UsageStatsRepositoryImpl` 的净额读取不符。
>
> **仍未接入的是对账的"含调整"维度**（engines 侧），不是净额本身。

### `cache_hit_event` (V6)

缓存命中计数（L1/L2 命中不写 `usage_event`，在此去重计数）：`cache_key`、`virtual_key_id`、`project_id`、`provider_product_id`、`level`（`L1_HIT|L2_HIT`）、`occurred_at`、`gateway_request_id`。唯一 `(tenant_id, cache_key, level, occurred_at)`——同一秒内同一 cache_key 只记一次。

### `unattributed_policy` (V57，#647)

CAA 未归属策略（Spec v1.1 §7.3，每租户至多一行）：`tenant_id`（PK）、`project_id`（未归属桶项目，复合 FK → projects；该系统项目 `projects.system=true`）、`credential_id`（复合 FK → upstream_credentials）、`provider_product_id`（FK → provider_products）、`model_scope jsonb`（空数组 = 产品上游目录全部 ACTIVE 模型）、`updated_by`、`updated_at`。V57 同时给 `projects` 增 `system boolean NOT NULL DEFAULT false`（系统项目不可被建 Key 选择）。

### `project_repositories` (V56，#639)

CAA Project Registry（Spec v1.1 §7.4）：`id`、`tenant_id`、`project_id`（复合 FK → `projects(tenant_id, id)`）、`repo_key`（规范化小写 `host/owner/repo`，varchar(200)）、`created_by`、时间戳；唯一 `(tenant_id, repo_key)`（租户内一个仓库只能属于一个项目）、索引 `(project_id)`。Agent 经网关 `GET /v1/context-registry` 消费（按 Key 绑定项目过滤）。

### `request_context_evidence` (V55，#633)

CAA 逐请求上下文证据审计（append-only）：`id`、`tenant_id`、`request_id`（gateway request id）、`source`（`prompt_url|tool_path|bash_cwd|system_cwd|git_remote|header|suffix`）、`value`（规范化证据值：repo key/绝对路径/tag）、`confidence`、`scope`（`turn|session`，默认 `turn`）、`observed_at`（默认 `now()`）。索引 `(tenant_id, request_id)`、`(observed_at DESC)`。与 `usage_event` 的归属列互为佐证：usage 行回答"记到谁头上"，本表回答"凭什么这么记"。声明内容永不构成授权（Spec v1.1 §4）。

**写入方（`V55` 建表时缺、#629 补齐）**：网关用量写入器 `PostgresUsageEventWriter` 与 `usage_event` 同批同事务写入；行 `id` = 该笔 usage 事件的 `id`，插入为 `ON CONFLICT (id) DO NOTHING`——本表主键即幂等键，同批重放不产生重复证据行，两表可按 `id` join。该幂等只覆盖本表：`usage_event` 的冲突目标自 #887 起改为**不带 target** 的 `ON CONFLICT DO NOTHING`（#887 之前只指定部分唯一索引 `(tenant_id, provider_request_id) WHERE provider_request_id IS NOT NULL`，而 `provider_request_id` 为空的事件（合并路径）不受该索引仲裁，重放会撞 `usage_event_pkey`——V55 当时的这条既有边界已由 #887 修复，两表的幂等语义现在一致）。只对使用了外部选择器的裁定写行：`RESOLVED_HEADER` → `source='header'`、`value=` 客户端声明的 project id；`RESOLVED_SUFFIX` → `source='suffix'`、`value=` Key 中呈现的 tag。`SOLE_BINDING`/`POLICY_ROUTED` 未使用任何外部线索（`source` 值域无诚实取值），其解释即 `usage_event.resolution_status`，故不写行。`scope`/`observed_at` 保持默认（网关观察不到客户端侧作用域）。**读取方（查询 API）尚未交付**。注：`V55__request_context_evidence.sql` 头部注释写"网关在 Context 解析时写入"，实际写入时机是随用量落库（同批同事务）；迁移已冻结不改，以本节与实际实现为准。

### `request_usage_records` (V8，当前实现子集)

按 `started_at` 月度 range partition（V8 建 DEFAULT partition）。生命周期记录：到达上游的请求在开始时插入为 `IN_FLIGHT`，结束（含客户端取消、上游故障、超时）时**只允许 finalize 一次**——Guard 语义为 `ON CONFLICT (started_at, gateway_request_id) DO UPDATE ... WHERE request_status = 'IN_FLIGHT'`，retried flush 绝不重写已 finalized 记录、绝不双计；start 行丢失时 completion 事件自带完整 start 快照，独立插入终态行。

**G2.4 已实现列**：

- `id uuid`、`gateway_request_id`、`upstream_request_id`
- `tenant_id`（唯一 FK → `tenants`，`ON DELETE RESTRICT`）、`user_id`、`project_id`
- `virtual_key_id`、`provider_id`、`provider_product_id`、`credential_id`
- `model_id`、`wire_protocol`（`ANTHROPIC_MESSAGES|OPENAI_RESPONSES|OPENAI_CHAT_COMPLETIONS|OPENAI_COMPATIBLE`）
- `started_at`、`first_byte_at`、`completed_at`、`duration_ms`、`time_to_first_byte_ms`
- `http_status`、`request_status`（`IN_FLIGHT|SUCCEEDED|UPSTREAM_REJECTED|CLIENT_CANCELLED|UPSTREAM_UNAVAILABLE|TIMEOUT_BEFORE_FIRST_BYTE|STREAM_INTERRUPTED`）
- `streaming`、`client_cancelled`、`partial_response`、`retry_count`
- 六类 Token（`input/output/cache_creation_input/cache_read/prompt/completion/total/reasoning`，可为 NULL）
- `server_tool_calls bigint`（**V82**，可空）：与 `usage_event.server_tool_calls` 同口径——上游 `usage.server_tool_use` 各数值字段之和；**未上报 = NULL（不是 0）**，只观察、不参与计价
- `web_search_calls bigint` / `web_fetch_calls bigint`（**V83**，可空）：与 `usage_event` 同名同口径的按种类计数；逐字段判空（未报告的种类是 NULL，不是 0）。分区表 `ADD COLUMN` 自动传播到现有分区
- `usage_missing`（SUCCEEDED 但上游未返回 usage 时显式标记）
- `finalized_at`

主键含分区键：`primary key (started_at, id)`；幂等键唯一 `(started_at, gateway_request_id)`。常用索引：`(tenant_id, started_at desc)`、`(virtual_key_id, started_at desc)` 等。

**`(tenant_id, gateway_request_id)` 索引的增删史（V61 → V65 → V68）**——三个迁移都只动这一个形状，值得记一笔：

| 迁移 | 动作 | 说明 |
|---|---|---|
| **V61**（#705） | **建** `idx_request_usage_records_gateway_request (tenant_id, gateway_request_id)` | 模型调用时间线按 `(tenant_id, gateway_request_id)` 解析单次调用——**与写入方的幂等键同一个三元组**。没有匹配索引时规划器退化成对**每个分区**顺序扫描。文件头记了 demo 实例上的 `EXPLAIN` 证据：`Seq Scan on request_usage_records_default`；并指出 ~4.6k 行时扫描只要 0.03 ms，**所以一切都"看起来正常"，代价要等表长大才显形** |
| **V65**（#758） | **建** `idx_request_usage_records_tenant_gateway_request` | 同一形状，为 usage-stats 读路径 join `usage_event` × 本表。理由：既有唯一键是 `(started_at, gateway_request_id)`，**答不了不知道精确 `started_at` 的查询** |
| **V68** | **删** V65 那个 | 它是 V61 索引的**逐字节重复**（同表、同列同序、都非唯一、都无谓词；在干净 PostgreSQL 17.6 全量迁移后用 `pg_index` 核过 `indrelid/indkey/indisunique/indpred` 完全一致）。**保留 V61 那个**——它更早、注释里带完整理由、也是 #705 讨论中引用的名字。用 `IF EXISTS` 保持幂等（"只在其中一个迁移落过库的实例不能在这里失败"） |

> **为什么删得动**：本表是**写热路径**（每转发一个请求一行 `IN_FLIGHT` + 一次 finalizing UPDATE）。finalizing 的 guarded upsert 因 `WHERE` 触及 `request_status`（已由 `idx_request_usage_records_status` 覆盖）**无法 HOT-prune**，所以表上**每个**索引都要在每次写入时维护；又因按 `started_at` RANGE 分区，父表索引会传播到每个分区（当前只有 `request_usage_records_default`）。删掉一个重复索引是直接的写放大收益。
>
> ⚠️ **V65 的索引在当前 schema 里已不存在**——只有在 V65–V68 之间短暂存在过。查索引别照抄中间态。

V61、V69 两处的 `CREATE INDEX` **都没用 `CONCURRENTLY`**，文件里给了理由：Flyway 在事务内跑，`CONCURRENTLY` 不可用；裸 `CREATE INDEX` 取 SHARE 锁会阻塞写入，但当前各环境表小、可接受，将来大表应改为 out-of-band 建索引。

**延后列（后续 Goal）**：`team_id`、`subscription_id`、相关名称/指纹快照、`error_category`、每类 token authority、`provider_usage_json jsonb`、成本列、`plan_window_ref`、`usage_integrity`。

> **2026-09-18 收敛（#710 评审）**：原清单混了三类性质不同的东西，本轮**只落逐事件价格快照**（见上方 V64 价格基座列）。
> - **已落**：价格快照——但**不引入** `price_catalog_version` / `price_snapshot_json`：现无「版本化价目目录」实体，凭空加版本号是假装它存在；改为存**实际采用的单价**（4 个数值列 + 元数据），SQL 可直接 `token × unit_price`，无需 JSON 抽取
> - **不加**：成本列——与 #709 调整层冲突，最终模型是 `raw tokens` + `immutable price snapshot` + `adjustments` → **historical cost = derived**
> - **不加**：`error_category`——可由 `upstream_status_code` + `usage_missing` 派生；物化后口径一变历史列整体失真
> - **延后**：`team_id` / `subscription_id` / `plan_window_ref` / 名称快照——网关写入时**拿不到**这些值（在控制面 Key/凭证/订阅后面），且"先加列再回填"会把**延迟归属**伪装成**冻结归属**（9/1 的事件在 9/20 回填出 9/20 的团队）。前置是先定义「事件时刻归属」语义
> - **单独合规立项**：`provider_usage_json`——现状是**刻意不保留**上游 usage 原文，存它=改既定的数据保留边界

正文、完整 Header 和 Secret 不得存在（G2.4 起写入路径不含任何正文内容）。

### `quota_snapshots` (V9，G4.2 实现)

追加式历史表：`subscription_id`、`seat_id nullable`、`credential_id nullable`、`window_type`（`PERIOD|ROLLING_5H|WEEKLY|MONTHLY|UNKNOWN`）、总/已用/剩余（`numeric(24,10)`）、`unit`（`POINTS|TOKENS|REQUESTS|CURRENCY|UNKNOWN`）、`shared_pool`、`source`（`OFFICIAL_API|LOCAL_ESTIMATE|UNAVAILABLE`，对应 provider-adapter-contract §6 权威级别）、`provider_status_json`（脱敏预留，绝不存 Secret）、`synced_at`、`error_message`。读取按 `(tenant_id, subscription_id, synced_at DESC)` 与 `(tenant_id, credential_id, synced_at DESC)` 索引；最新视图用 `DISTINCT ON (seat_id, credential_id)` 每作用域取最新一行。写入路径：`QuotaSnapshotService.refresh`（管理端触发）——按 ACTIVE 凭证逐个经适配器 `fetchPlanStatus`（解密 → 凭证作用域 `ProviderClient` → OFFICIAL_API/UNAVAILABLE 行），订阅带 `quota_total` + `period_start` 时另写 LOCAL_ESTIMATE 行（本地 usage 输入+输出 token 相对周期起点估算）。

### `webhook_endpoints` (V12，G4.5 实现)

URL（创建时经控制面 SSRF 门控：默认仅公网 https，`MIQROKEY_CONTROL_PROVIDER_CLIENT_ALLOWED_CIDRS` 可扩展）、HMAC 签名 Secret（AES-GCM 加密，AAD 绑定 tenant + endpoint）、启停、超时、version。Secret 明文永不返回。V74 起另有唯一约束 `uq_webhook_endpoints_tenant_id (tenant_id, id)`——`id` 已是主键，该约束不改变合法数据，只为给 `alert_rules` 的复合外键提供被引用列的唯一定位（见下）。

### `alert_rules` / `alert_events` / `webhook_delivery_attempts` (V12/V15/V24，G4.5/G8.3/配额告警实现)

规则：`type`（`USAGE_MISSING_RATE|UPSTREAM_ERROR_RATE|BALANCE_UNAVAILABLE|USAGE_SURGE|BUDGET_THRESHOLD|QUOTA_THRESHOLD|MODEL_APPROVAL_SUBMITTED|MODEL_APPROVAL_APPROVED|MODEL_APPROVAL_REJECTED|ADMIN_API_KEY_EXPIRING|CONSUMER_KEY_EXPIRING|USAGE_QUEUE_SATURATION|UPSTREAM_RATE_LIMITED|KEY_REQUEST_RATE`，**共 14 个**；V15/V24/V27/V36/V39/V60/**V71** 扩展 CHECK 约束）、`threshold`、`dedupe_minutes`、`enabled`、可选 `webhook_endpoint_id`（null = 仅记录事件；**V74 起外键是复合的** `(tenant_id, webhook_endpoint_id) → webhook_endpoints (tenant_id, id)`、`ON DELETE SET NULL (webhook_endpoint_id)`——引用必须指向**规则自己租户**的端点，跨租户引用在数据库层不可写；删除端点只清 `webhook_endpoint_id` 而不动 `tenant_id`，列清单形式要求 PostgreSQL 15+。V74 迁移会把存量跨租户引用一次性清空并 `version + 1`，被清空引用的规则不再投递 Webhook（事件仍照常记录），需人工重新指向本租户端点）、`scope_json jsonb`（`BUDGET_THRESHOLD` 必填：`{"projectId": "…"}`；`QUOTA_THRESHOLD` 必填：`{"quotaRuleId": "…"}`）。事件：`dedupe_key`（type + 小时桶；`BUDGET_THRESHOLD` 为 type + 月份；`QUOTA_THRESHOLD` 为 type + 配额重置窗口起点 epoch；审批通知型为 type + approvalId）唯一约束 `(tenant_id, rule_id, dedupe_key)` 实现去重；`value` 为指标实际值（审批通知型恒为 1 = 一次发生）；`payload_json` 存事件明细（审批通知型 = 通知字段原样，重试投递时随信封带出），不含正文/密钥。投递表：事件 × 端点 × 尝试次数唯一；`next_retry_at` 指数退避（2^attempt × 1min，最多 3 次）、`http_status`、脱敏错误。**重试外发前必须在数据库上抢占**（#1383，多副本前提）：发送前一句条件更新 `UPDATE webhook_delivery_attempts SET next_retry_at = now() + 租约 WHERE … AND attempt = 待发次数 AND next_retry_at <= now()`，租约 = 端点 `timeout_ms` + 60s（`CLAIM_SLACK_MS`），`UPDATE` 只可能影响一行——两个副本的扫描同时命中同一行时只有抢占成功的那一个真的发 POST，另一个跳过。因此 `next_retry_at` 在投递期间兼作**租约到期时刻**，而投递表本身同时是「已投递次数」的账本；抢占者中途崩溃时租约自然过期，下一个扫描按**同一个 attempt 号**重发（崩溃只代价一个退避周期的延迟，不消耗 `MAX_ATTEMPTS` 的次数）。`recordAttempt` 的 upsert 会覆盖同一 `(event_id, endpoint_id, attempt)` 行，故重复外发在投递表上看不出行数增长，只能靠接收端计数或 `next_retry_at` 的推后指纹识别。评估调度：`@Scheduled` 固定延迟（`miqrokey.alerts.evaluation-interval-ms` 默认 5min）；指标基于滚动 1 小时、**按规则自身 `tenant_id` 过滤**（V60 起四条周期指标 SQL 显式带 `tenant_id = :tenantId`：事实表都带租户列，规则不得读别的租户的行；单租户部署每个事实行都属同一 seed 租户，语义与旧「单租户全局聚合」一致）；`BUDGET_THRESHOLD` 由 `AlertEvaluator` 复用 `AdminBudgetService` 水位（当月分摊成本/预算 × 100），`QUOTA_THRESHOLD` 复用 `AdminQuotaRuleService` 水位（当前窗口用量/限额 × 100；规则 DISABLED 不评估）。**投递/重试/退避原语抽取为 `AlertEventDispatcher`**（G4.5 机制），周期型由 `AlertEvaluator` 经它投递；`MODEL_APPROVAL_*` 事件型不评估、由审批工作流（`ModelApprovalService` 迁移瞬间）直接触发。

**V71（#706，ADR-0026 选项 D）新增两个速率信号类型**，由控制面 `AlertEvaluator` 评估：

- `UPSTREAM_RATE_LIMITED`——滚动 1 小时内**上游返回的 429 计数**
- `KEY_REQUEST_RATE`——滚动 1 小时内**单 Key 请求峰值**（按 `virtual_key_id` 分组取最高 `COUNT(*)`，fired event 的 `payload_json` 带该 Key 的 id 与 name）

> **为什么另开类型而不是复用 `UPSTREAM_ERROR_RATE`**：后者把 429 与 5xx 混在一起，但**"上游在限流我们"和"上游坏了"是两类事故，应对方式不同**。
> **为什么网关侧零改动**：这两个信号**不新增任何请求路径上的工作**，也不依赖外部状态。
> ⚠️ **网关自己因配额拒绝的 429 不计入 `UPSTREAM_RATE_LIMITED`**——那些请求根本没到上游、不带上游状态码。别把它和 `QUOTA_THRESHOLD` 的 429 混为一谈。

### `gateway_queue_signal` (V60，F07/#245)

网关用量队列的**丢弃事实**表（只追加，不含正文/密钥）：`tenant_id`（NOT NULL，FK `tenants`）、`occurred_at`、`dropped bigint`（本次上报窗口丢失的事件条数，`CHECK (dropped > 0)`——零丢弃不可表示，健康网关不写行）、`queued_high_water`（**进程生命周期内**单调不减的队列长度高水位，只在丢弃路径上采样、不随窗口重置，可空——同一进程后续每一行都携带同一个值，读单行不能还原「本窗口峰值」）、`capacity`、`saturation_mode`（`DROP|WRITE_THROUGH`，可空）、`created_at`。索引 `(tenant_id, occurred_at DESC)`。

写入方是 Gateway（`queue-spi` 的 `PostgresQueueSignalWriter`）：`PostgresUsageEventBus` 在慢路径定时任务里用 CAS 认领「自上次上报以来新增的丢弃数」，交给既有有界 writer 调度器写一行；写失败/调度被拒时归还 delta 下轮重试——同一批丢失最终**恰好上报一次**。`WRITE_THROUGH` 模式不丢事件（写穿失败回退为计数丢弃，仍会记一行）。热路径 `offer()` 只自增计数、零 JDBC。

承载租户固定为迁移播种的 seed 租户（`code='default'`，V1）——队列是全进程唯一的，信号因此是**平台级**事实；规则侧照常按 `tenant_id` 过滤，故只有 seed 租户的规则能评估到它（其他租户聚合到零行，`COALESCE(SUM(dropped), 0)` 恒为 `0`；评估为「`value >= threshold` 才触发」，故正阈值下恒不触发，也读不到他租户的数字；`threshold <= 0` 不受校验，会每个去重窗口以 `value = 0` 触发一次）。评估：`USAGE_QUEUE_SATURATION` 取近 1 小时 `SUM(dropped)`（条数，非比例）。

### `reconciliation_reports` / `reconciliation_rows` (V42，F19 端点层)

对账报告（#334）：`reconciliation_reports` 每次导入一行——`provider_code`/`currency`/`window_from`/`window_to`/
`status(PENDING|RUNNING|SUCCEEDED|FAILED)`/`upload_sha256`/`upload_bytes`/汇总列（`total_rows`/`matched`/
`partial_buckets`/`unmatched_provider`/`unmatched_local`/`line_error_count`/`amount_diff`）/`error_message`；
`(tenant_id, provider_code, window_from, window_to, upload_sha256)` 索引支撑幂等重传。
`reconciliation_rows` 明细——`report_id`（CASCADE）/`row_no`（UNIQUE per report）/`verdict(四态)`/`matched_by`/
`provider_row_ref`/`local_ref`/`detail jsonb`。**不写 usage_event、不存上传内容**（仅摘要+大小）。
`detail` 的键集因判决而异：账单行含 `modelId/amount/currency/occurredAt/status`，**匹配行另含
`localAmount`（本地 `base_cost_amount` 的十进制字符串，未定价为 null）与 `amountCheck`
（`OK|OUT_OF_TOLERANCE|UNCOMPARABLE`，#715 金额容差）**；PARTIAL 行含 `bucketKey/providerCount/localCount`，
UNMATCHED_LOCAL 行含 `occurredAt/modelId`。jsonb 加键无需 migration；超容差计数**不落库**
（`amountMismatch` 只在引擎的 `Report` 内），故 `reconciliation_reports` 没有对应列。

### `export_tasks` (V11，G4.4 实现)

异步导出任务：`format`（`CSV|JSONL`）、窗口、`status`（`PENDING|RUNNING|SUCCEEDED|FAILED|EXPIRED`）、`sha256`（gzip 产物哈希）、`row_count`/`byte_count`、`file_bytes`（gzip 产物本体，24h 过期）、`error_message`（脱敏）。产物只含计数与元数据列（时间/模型/缓存层级/token/延迟/状态码/request ID/Key/项目/产品/凭证 ID），绝不包含 prompt、代码、Secret 或 Virtual Key 明文。

**两级"这个导出能不能拿去对账"声明——刻意分成两个正交的轴**（都是任务级、都可空，值含义同 `NULL` = 历史任务与空窗口，"没什么可声明的"）：

| 列 | 迁移 | 取值 | 答的问题 |
|---|---|---|---|
| `reconcile_level varchar(32)` | **V41**（#330，F23 首片） | `PROVIDER_ID_BACKED` / `PARTIAL` / `LOCAL_ONLY` | **能不能按 provider request ID 对上**——每行都带 ID=全带、都没有=全不带、混合=部分 |
| `adjustment_level varchar(32)` | **V67**（#716，F23R 第二片） | `NONE` / `PRESENT` | **手里的数字要不要读 net 列**——至少一行带修正=PRESENT |

两列都带**未命名 inline CHECK**、都可空、都无索引、都无默认值。

> **为什么不用一个枚举**：那样需要为每种组合造一个值（`PROVIDER_ID_BACKED_AND_ADJUSTED`、…），**读起来两边都不像**。
> **为什么记在任务级而不是行级**：这正是消费方**在读文件之前**（或只看任务列表时）想知道的——"这批数字到底要不要看 net 列"。行级的 `adjusted` 标记仍在每行上（见 `UsageRecordPage`）。
> `reconcile_level` 的文件头另注明：净额/含调整的等级**随 F20 调整机制一起到位**，本列只承载基础词表（后来的 V67 正是那条路）。
> `PRESENT` 时：消费方读 per-row `adjusted` 与 `net*` 列，**observed 列仍是网关原始计数**；`NONE` 时 net 列只是重复 observed。

### `usage_deletions` (V11，G4.4 实现)

双确认删除请求：窗口、`preview_count`、`confirm_token_hash`（一次性确认 token 的 SHA-256，明文只在创建响应出现一次）、`status`（`PENDING_CONFIRMATION|CONFIRMED|EXECUTED|EXPIRED`）、`deleted_count`、`expires_at`（确认窗口 1h）。执行时物理删除 `usage_event` 窗口行并写 `USAGE_DELETE` 审计事件（审计链本身永不删除）。

### `cost_allocations` (V10，G4.3 实现)

按 Subscription 周期、项目对象记录：`fixed_cost`（Plan 订阅价按窗口时长占订阅周期的份额折算，毫秒精度、不截断到整天；订阅无账期或 PAYG 时为 0）、`usage_cost`（本地 usage × 最新价格快照，每百万 token 单价）、`weight_tokens`（权重 Token = 输入+输出）、`allocated_amount`（= usage + fixed 份额）、`currency`、`algorithm_version`（当前 `1`；唯一键含版本，重跑同版本幂等覆盖、新算法另起历史行）、`generated_at`。唯一 `(subscription_id, period_start, period_end, target_type, target_id, algorithm_version)`。写入路径：`CostAllocationService.allocate`（管理端触发）——固定成本按 Token 权重在项目间分摊（无用量不产出行）；PAYG 订阅无固定成本。价格取**分配时刻**的最新快照。注意这与按量成本的口径不同——后者自 #710 F21-A 起读行内冻结价格（见 §6）。分摊改读冻结基座会牵动"同版本重跑覆盖历史"的语义，属独立决策，尚未切换。

### `cache_entry` (V5，当前实现)

PostgreSQL 响应缓存（L2），默认关闭（缓存子系统显式启用且 Key `cache_policy` 为 `ENABLED` 或 V88 `POLICY_EXACT_WITH_TOOLS` 才参与）：

- `cache_key bytea`（归一化请求的 SHA-256）、`virtual_key_id`、`project_id`、`provider_product_id`、`model_id`
- `provider_request_id`、`status_code`、`content_type`、`response_headers jsonb`、`body bytea`（原始字节，SSE 按字节重放）
- `meta_json jsonb`、`hit_count_l1`、`hit_count_l2`、`expires_at`、时间戳
- 唯一 `(tenant_id, cache_key)`；`project_id`、`expires_at`、`tenant_id` 索引
- **保持常规持久化表 + 到期即失效（ADR-0031 §0/D7）**：按项目失效时只执行 `UPDATE cache_entry SET expires_at = now()`（不删除行），确保 `UsageStatsRepositoryImpl` 中 `cache_hit_event JOIN cache_entry` 读取 `meta_json` 的历史 `savedByGatewayCache` 成本节省核算完整不丢。

### `api_consumers` (V13/V14，ADR-0010/0011)

外部系统 API 消费者：`name`、`key_digest bytea`（SHA-256，仅哈希）、`key_prefix varchar(8)`、`status`（`ACTIVE|DISABLED`）。唯一 `(tenant_id, name)`；`key_digest` 索引用于认证查找。

V14（ADR-0011）新增 JWT 验签公钥：`jwt_public_key_pem text`（RSA SubjectPublicKeyInfo，公钥非机密）、`jwt_key_fingerprint varchar(16)`（SHA-256 前 8 字节 hex，展示）、`jwt_key_set_at timestamptz`。三列同设同清（`ApiConsumer` 构造校验同 null）。

V37（#316）新增通道能力作用域：`capabilities jsonb`（NULL = 全量；JSON 数组取值 `billing:read`/`mcp:call`，
值域与去重在应用层校验，镜像 V35 admin key scope 先例）。快照加载器（`JdbcRouteSnapshotLoader`）随行读取供网关判定。

V39（#322）新增 `expires_at timestamptz`（NULL = 永不过期）：到期后在认证查询（`findByKeyDigest`/
`findByName` 的 `expires_at > now()` 条件）与网关快照判定（`ConsumerRecord.expiredAt(clock)`）双面静默拒绝；
alert_rules 类型 CHECK 同步扩展 `CONSUMER_KEY_EXPIRING`（V36 同款模式）。

### `price_snapshot` (V5，当前实现；V79 增阶梯档位；V83 增计价单位与维度改名；V84 只改 `unit_price` 注释)

价格快照，**不租户隔离**（价格属于全局产品目录）：`provider_product_id`、`model_id`、`price_dimension`（**V83** 由 `token_type` 改名；取值 `INPUT|OUTPUT|CACHE_READ|CACHE_CREATION|WEB_SEARCH_CALL|WEB_FETCH_CALL`）、`price_unit`（**V83**，`PER_MILLION_TOKENS|PER_CALL`，默认 `PER_MILLION_TOKENS`）、`currency`（默认 CNY）、`unit_price numeric(24,10)`、`effective_from`、`source`（`MANUAL|OFFICIAL|ESTIMATED`）、`created_by`。查询索引 `(provider_product_id, model_id, price_dimension, effective_from DESC, tier_from_tokens)`——列重命名时 PostgreSQL 自动更新索引定义。控制面用量汇总按此计算成本；无快照的模型成本记 0。

**V83（ADR-0028）单位与约束**：`price_unit` 是 `unit_price` 的量纲——`PER_MILLION_TOKENS` = 每 1,000,000 token 的价格，`PER_CALL` = 每次调用的价格。CHECK 清单：

- `ck_price_snapshot_price_unit`：单位只允许上述两值；
- `ck_price_snapshot_dimension`：维度六值；
- `ck_price_snapshot_unit_matches_dimension`：token 四维只能 `PER_MILLION_TOKENS`，两个 `*_CALL` 维度只能 `PER_CALL`；
- `ck_price_snapshot_per_call_flat`：`PER_CALL` 行不得带档位（档位按 token 累计量选档，对次数无定义）；
- `ck_price_snapshot_wildcard_implies_per_call` / `ck_price_snapshot_per_call_implies_wildcard`：本期按次价只能是产品级通配行（`model_id='*'` ⇔ `PER_CALL`）；
- `ck_price_snapshot_per_call_manual`：`PER_CALL` 行的 `source` 只能是 `MANUAL`（同步与估算都没有按次报价事实）。

迁移前审计：存量 `model_id='*'` 行会被检测并**中止迁移**（不静默改变其含义）。存量行读出 `price_unit = PER_MILLION_TOKENS`，四个 token 维度语义零变化。按次费率由管理员手工录入，代码与文档不硬编码任何金额。

**V84（ADR-0028 修订）显式免费**：`unit_price` **允许为 `0`**，含义是「管理员确认这一项不收费」——这是价格事实，不是缺失值。没有价格事实仍由「没有生效价目行」表达（读取时 `NULL`），**绝不用 0 代表未知**。因此 0 价维度在状态判定中已定价、成本贡献 0、行可以为 `COMPLETE`、`base_cost_amount` 可为 0；无价目行的维度未定价，行至少 `PARTIAL`，金额保持 NULL。负数仍被管理 API 拒绝（`400`）。V84 迁移**只更新列注释**（`price_snapshot.unit_price` 与 `usage_event.price_web_search_call` / `price_web_fetch_call`），不改任何 CHECK、不改数据；现有约束本来就不要求 `unit_price > 0`。

**V79（#1299/#1498）阶梯档位**：`tier_from_tokens bigint`（下界，含）/ `tier_to_tokens bigint`（上界，不含；NULL = 无上界），均可空，两列都 NULL = **平坦价**（存量形态，行为零变化）。CHECK `ck_price_snapshot_tier_range`：下界存在时 `>= 0`，上界存在时 `> 下界`。**档位只由控制面写入路径录入**（`POST /api/v1/admin/prices`，服务层校验「只给上界」拒绝）；官方同步端点不写档位。取价由回填服务按**事件时刻的累计量**选档（`UsagePriceBackfillService`），档位不重叠需写入路径保证（区间 `EXCLUDE` 需 btree_gist，尚未启用）。

### `budget` / `model_budget` (V7)

月度预算（仅告警，永不阻断）：`project_id`、`period_month`（`YYYY-MM`）、`amount numeric(24,10)`、`currency`、`alert_threshold_pct`、`status`（`ACTIVE|PAUSED`）、`version`。`budget` 唯一 `(tenant_id, project_id, period_month)`；`model_budget` 额外含 `model_id`，唯一 `(tenant_id, project_id, model_id, period_month)`。`budget` 已消费（预算管理 + `BUDGET_THRESHOLD` 告警水位）；`model_budget` 建表未消费（按模型粒度的预算为后续 Goal）。

### `quota_rules` (V23，用量配额；V58/V59 扩维)

用量配额计划（roadmap「配额管理」）：`scope_type`（`USER|PROJECT|VIRTUAL_KEY`，VIRTUAL_KEY 为 V85/ADR-0029 增，`scope_id` 即 `virtual_keys.id`）、`scope_id`、`metric`（`TOKENS|REQUESTS|COST`，COST 为 V58/#683 增）、`period`（`DAILY|WEEKLY|MONTHLY|YEARLY`，YEARLY 为 V58/#683 增）、`action`（`ALERT|REJECT`，默认 `ALERT`，V59/#684：REJECT 规则超限后由网关拒绝该 scope 的请求，ADR-0020）、`limit_value bigint`（>0；COST 口径为整数 CNY）、`warn_percent`（1–99，默认 80）、`status`（`ACTIVE|DISABLED`）、`created_by`、`version`。唯一 `(tenant_id, scope_type, scope_id, metric, period)`（同 scope 同维同周期仅一条，重复 PUT 原地编辑）。表只存计划；**当前窗口水位在读取时由 usage 事件计算**（UTC 窗口；TOKENS=全部 token 口径，REQUESTS=上游请求数，COST=价格快照估算的上游实付；YEARLY 水位不受公开 API 93 天窗口上限约束），`(tenant_id, scope_type, scope_id, status)` 索引。ALERT 规则永不阻断；REJECT 的超限判定见 `quota_enforcement`。V85 只扩作用域枚举，不改列、唯一键或索引；Key 级规则的水位按该 Key 在所有绑定项目上的用量求和（ADR-0029 D6）。

### `quota_enforcement` (V59，#684，配额软着陆判定集；V76/#1316 增记录读数)

配额软着陆的**判定集**（ADR-0020）：每个当前判定为「超限」的 ACTIVE REJECT 规则一行——`rule_id`（PK）、`tenant_id`（FK → tenants，CASCADE）、`scope_type`（`USER|PROJECT|VIRTUAL_KEY`）、`scope_id`、`metric`、`period`（存档用，便于运维看清"被什么卡的"）、`window_end`（该判定所在窗口的结束时刻，喂 429 的 `Retry-After`；同一 scope 被多条规则拦时取**最晚**——ADR-0029 D2 修正 V59 的 earliest，只影响 429 的 `Retry-After`、不改变谁被拦）、`blocked_at`（这一段连续 block 的起点）、`observed_used numeric(24, 10)`（V76/#1316：定下这条判定时看到的用量读数，可空＝V76 之前的旧行）。控制面 `QuotaEnforcementService` 每轮（默认 60s）重算：遍历 ACTIVE REJECT 规则 → 经共享 `QuotaWatermarks` 计算当期水位 → EXCEEDED 者入围；**判定集（rule_id + window_end + blocked_at 三元组）变化才整体替换并 `pg_notify` 路由刷新**，不变时只就地刷新 `observed_used`（不广播，网关快照不动）。评估器跳过不满足可路由条件（属主 ACTIVE、Key 未过期、且为 ACTIVE 或宽限期内 ROTATING）的 Key 作用域，其已有判定行随本轮整体替换被清除并触发路由刷新（ADR-0029 D7）；规则本身保留、仍可查询。网关热路径只读快照里的 `quotaBlockedUsers`/`quotaBlockedProjects`/`quotaBlockedKeys`，**不查此表**；加载器按 USER/PROJECT/VIRTUAL_KEY 三分派，未知 `scope_type` 告警并跳过，绝不默认当成项目。`(scope_type, scope_id)` 索引。

**判定粘在窗口里**（#1316）：水位是从 `usage_event` 现算的，而用量行会被保留策略物理删掉，所以「实时水位掉到限额以下」**不是**恢复路径——`window_end` 与 `blocked_at` 跨轮结转，只有 ①窗口滚过去（`window_end` 已过）②管理员把限额提到 `observed_used` 之上 ③规则被停用/删除，这三条能解掉 block（ADR-0020 §4）；例外是 V76 之前写下、之后一直没被观察到「仍超限」的旧行——它们没有读数，仍按升级前的 `updated_at` 比较，保存一次即解除，第一次「仍超限」的评估轮补上读数后并入上句口径（升级残留，窗口滚过去即归零）。因此本表**不是可以随便清空的派生数据**：清空会丢掉结转的判定，下一轮只能按当时的实时水位重建，而那时若用量已被删掉，block 就不会再出现。反过来，对**仍超限**的规则清空无害——下一轮会重新写入。

### `quota_default_template` (V26，默认配额模板；V58 扩维)

全局默认配额策略（腾讯 doc 135489，`AdminQuotaDefaultTemplateService`）：**每租户一行**（`tenant_id` PK）——`enabled`、`metric`（`TOKENS|REQUESTS|COST`）、`period`（`DAILY|WEEKLY|MONTHLY|YEARLY`）、`limit_value bigint`（>0）、`updated_by`（`(tenant_id, updated_by)` 引用 users）、`version`。行仅在管理员首次配置定义后存在（GET 未配置 = 空态视图）。**创建时快照复制**：启用状态下 `AdminOrgService.createUser` 同事务内按模板复制一条 `quota_rules` 行（USER 作用域、warn 80、ACTIVE、insert-if-absent）——改模板不惊动存量、停用不删已分配、手动规则优先。启用开关独立于定义（enable/disable 端点只翻 `enabled`）。

### `skills` / `skill_access` (V16，P2.2 SkillHub)

`skills`：技能目录条目——`name varchar(64)`（kebab-case，= SKILL.md frontmatter name）、`description`、`version`（语义化）、`author`、`license`、`tags text[]`、`examples text[]`（V44，≤10 条 × ≤512 字符上传校验）、`content_zip bytea`（校验后的技能包）、`content_sha256`、`content_bytes`、`status`（`ACTIVE|ARCHIVED`）、`created_by`。唯一 `(tenant_id, name)`。**I14**：本行始终镜像当前激活修订（`skill_revisions`），目录/下载读取不变。

**`skill_revisions`（V49，I14 版本管理）**：每技能若干不可变包快照——`skill_id`（FK CASCADE）、`revision bigint`（≥1，`UNIQUE(skill_id, revision)`）、`version`、`description`/`author`/`license`/`tags`/`examples`（发布时从 frontmatter 固化，回滚免解包）、`content_zip`/`content_sha256`/`content_bytes`、`created_by`、`created_at`、`activated_at`。部分唯一索引 `uq_skill_active_revision` 保证**每技能至多一个激活修订**；历史永不裁剪；回滚=幂等移动激活指针（不产生新版本号）。迁移把存量技能回填为 r1（激活）。

`skill_access`：下载授权——`skill_id`（ON DELETE CASCADE）、`scope_type`（`TEAM|PROJECT`）、`scope_id`；唯一 `(skill_id, scope_type, scope_id)`。无行 = 公开技能。

### `agents` (V17，P3.1)

管理智能体：`name`、`description`、`upstream_credential_id`（出口绑定凭证，产品由凭证派生）、`status`（`ACTIVE|DISABLED`）、`created_by`。唯一 `(tenant_id, name)`；`(tenant_id, upstream_credential_id)` 索引（用量聚合路径）。

### `services` (V18，P3.2)

V40（#326）新增运行时治理列（镜像 mcp_services V20）：`health_status`（`UNKNOWN|HEALTHY|UNHEALTHY`，默认 UNKNOWN）、
`health_checked_at`、连续失败/成功计数、`check_interval_seconds`（30）/`check_timeout_seconds`（5）/`fail_threshold`（3）/
`recover_threshold`（1）/`check_path`（`/health`）。纯加列+默认值，存量行 UNKNOWN 不受影响。

内部服务注册表：`name`、`kind`（`HTTP|MCP|OTHER`）、`description`、`base_url`（https、无 userinfo/query/fragment）、`status`（`ACTIVE|DISABLED`）、`created_by`。唯一 `(tenant_id, name)`。

### `config_entries` (V19，P3.3)

全局配置中心：`group_name`、`key`、`value text`、`description`、`updated_by`（乐观 `version`）。唯一 `(tenant_id, group_name, key)`。仅非机密配置（机密走 env/加密凭证）。

### `mcp_services` (V20，P3.4)

V38（#320）新增上游后端鉴权：`backend_auth_mode`（`VISITOR|API_KEY`，默认 VISITOR）、密文三列
（`backend_secret_ciphertext bytea` / `backend_secret_nonce bytea` / `backend_secret_key_version varchar(32)`）与
`backend_secret_updated_at timestamptz`；约束 `ck_mcp_services_backend_secret` 保证 API_KEY ⇔ 密文三列非空。
密钥复用 `KeyEncryptionProvider`（AES-GCM，AAD 绑定 tenant+service），写后不可读。

V48（#373，I20）新增上游请求预算 `upstream_timeout_ms integer`（1000–600000，默认 60000；腾讯 raw 03「超时时间」）：
数据面每次上游尝试的超时随路由快照下发；预算耗尽 → 504 `mcp_upstream_timeout`（`mcp_access_log` UPSTREAM_FAILURE/504）；
熔断慢阈值跨字段校验的基准（见 `mcp_resilience_policy`）。

V50（#387）新增健康探测方式 `check_mode varchar(24)`（`HEALTH_PATH`（默认，行为不变）| `JSONRPC_INITIALIZE`）：
JSON-RPC 模式 POST `endpoint` 的 `initialize` 信封探活（2xx 且响应体含 `"jsonrpc"`；API_KEY 后端注入解密 Bearer，
fail-closed）——标准 MCP 服务无 HTTP 健康路径时的协议原生探测。

MCP Server 管理：`name`、`description`、`endpoint`（https）、`transport`（`STREAMABLE_HTTP|SSE`）、`status`（`ONLINE|OFFLINE`，手动切换，健康检查不覆盖）、`health_status`（`UNKNOWN|HEALTHY|UNHEALTHY`）、`health_checked_at`、`consecutive_failures/successes`、检查配置（`check_interval_seconds`/`check_timeout_seconds`/`fail_threshold`/`recover_threshold`/`check_path`）。唯一 `(tenant_id, name)`；`(tenant_id, health_status)` 索引（探活列表）。

### `mcp_tools` (V21，P3.5)

MCP Tools 管理：`tool_name`（AI Agent 调用唯一标识，snake_case）、`description`、`method`（`GET|POST|PUT|DELETE|PATCH`）、`path`（以 `/` 开头）、`status`（`ENABLED|DISABLED`）、绑定 `mcp_service_id`（ON DELETE CASCADE）。唯一 `(tenant_id, mcp_service_id, tool_name)`；`mcp_service_id` 索引。**V91（ADR-0031 D6）**增 `cacheable_read_only boolean NOT NULL DEFAULT false` 与 `cache_ttl_seconds integer NOT NULL DEFAULT 0`（CHECK `0..86400`，且开启 `cacheable_read_only` 时必须 `> 0`），用于管理员显式标注幂等只读工具的网关内存短 TTL 缓存资格。

### `mcp_service_access` / `mcp_access_grants` (V25，MCP 两级访问控制)

腾讯 doc 134890 语义：`mcp_service_access` 每服务一行——`mode`（`NONE|ALLOW|DENY`，缺行 = NONE）、唯一 `mcp_service_id`（ON DELETE CASCADE）；`mcp_access_grants` 名单行——`service_access_id`（CASCADE）、`tool_id`（可空：NULL=服务级名单，非 NULL=该工具覆盖）、`consumer_id`（引用 `api_consumers`，CASCADE）、`mode`（`ALLOW|DENY`）。唯一 `(service_access_id, tool_id, consumer_id)`——注意该约束**管不到服务级名单**：那里的 `tool_id` 是 NULL，而 PostgreSQL 认为 NULL 之间互不相等，所以同一个消费者能在服务级名单里重复落行（#1339）。V75 补了部分唯一索引 `uq_mcp_access_grant_server_list (service_access_id, consumer_id) WHERE tool_id IS NULL` 守住这一半，并在建索引前把存量重复行收敛各留一条；服务层 `AdminMcpAccessService.replaceGrants` 同步按 `LinkedHashSet` 去重。模式约束由 API 层保证：服务名单仅 ALLOW/DENY 模式存在（NONE 时清空）；工具覆盖仅服务 NONE 时可配置；服务模式切 NONE 自动清服务名单。判定在调用侧用 `McpAccessPolicy`（domain 纯函数：服务层判定 + 工具层收窄，工具只能进一步限制）。

### `mcp_route_rule` (V28，F11 MCP 路由规则)

腾讯 doc 135482 语义：每 MCP 服务一组路由规则（`mcp_service_id` ON DELETE CASCADE），决定哪些入站请求可达服务（上游恒为服务本身，配置面先行）。`name`（≤64）服务内唯一 `(tenant_id, mcp_service_id, name)`；`priority`（0–65535，默认 1000）大者优先，0 为系统 default 保留；匹配条件列：`path_mode/path_value`（EXACT|PREFIX|REGEX + 值，RE2 全匹配，REGEX 豁免 `/` 前缀，DB CHECK 同步）、`host_mode/host_value`（同上，域名大小写不敏感）、`methods`（逗号 CSV 白名单，NULL=不限）、`header_conditions jsonb`（`[{name, mode, value}]` AND 语义，≤8，default `[]`）；`status`（ENABLED|DISABLED，仅启用参与匹配）；`version` 乐观锁。**default 行**（name=default/priority=0/无条件/ENABLED/created_by NULL）随服务创建生成、V28 对存量服务以确定性 md5 uuid 回填，API 层禁改禁删禁停；自定义行 `created_by` 必填。匹配/冲突/正则校验逻辑集中在 domain 纯函数 `McpRouteRules`（可被后续数据面复用，不读正文）。



### `mcp_access_log` (V29，F15 MCP 元数据访问日志；V45 增 `session_id`/`ttfb_ms`)

网关数据面 F01 代理的审计行（写方=网关异步批量 writer，读方=管理 API §5.24）。列：`id uuid`（网关侧生成）、`tenant_id`（FK tenants ON DELETE RESTRICT）、`service_id/service_name`、`consumer_id/consumer_name`（快照身份快照值，非 FK——服务/消费者删除不毁审计）、`rpc_method`（信封 method，可空=不可解析）、`tool_name`（tools/call 的 `params.name`，其余方法空）、`status`（CHECK：`FORWARDED|SERVICE_DENIED|TOOL_DENIED|TOOL_UNAVAILABLE|INVALID_ENVELOPE|UPSTREAM_FAILURE`）、`http_status`（FORWARDED=上游状态；拒绝类=客户端可见 403/400；UPSTREAM_FAILURE=空）、`gateway_request_id`、`occurred_at timestamptz`。**幂等**：唯一索引 `(tenant_id, gateway_request_id)`（重试 flush `ON CONFLICT DO NOTHING`）。查询索引：`(tenant_id, occurred_at DESC)`、`(tenant_id, service_name, occurred_at DESC)`、`(tenant_id, consumer_name, occurred_at DESC)`。正文永不入表。**V45（#358，I12）**增 `session_id varchar(128)`（客户端 `Session-Id` 头；SSE 入站分发未带头时回落为入站会话 id）与 `ttfb_ms bigint`（上游首字节毫秒，仅 FORWARDED 行）。

### `mcp_resilience_policy` (V30，F12/F13 韧性配置)

每 MCP 服务一行（`mcp_service_id` PK，FK mcp_services ON DELETE CASCADE）：重试门禁与熔断配置，**默认全关**（无行=行为不变）。F12 列：`retry_enabled`、`retry_max`（1–5）、`retry_conditions`（CSV `SERVER_5XX|CONNECTION_FAILURE|TIMEOUT`）、`retry_idempotency_confirmed`（POST/PUT/PATCH 工具调用重试需显式确认）。F13 列：`breaker_enabled`、`breaker_window_seconds`（1–60）、`breaker_min_requests`（1–100）、`breaker_error_enabled`/`breaker_error_ratio`（1–100）/`breaker_error_status_codes`（CSV 400–599，≤32，默认 500,502,503,504）、`breaker_slow_enabled`/`breaker_slow_call_ms`（100–60000）/`breaker_slow_ratio`、`breaker_open_seconds`（5–600）、`breaker_probe_count`（1–10）、`breaker_probe_success`（1–10 且 ≤probe_count）、`breaker_skip_retry`（默认 true）。`version`（每次 upsert +1）、`created_by`/`updated_by`、时间戳。慢阈值与服务 `upstream_timeout_ms`（V48，I20 基准修正：doc 134859 基准为后端请求超时）的**双向**跨字段校验在管理 API 层（`RESILIENCE_SLOW_EXCEEDS_TIMEOUT`：保存策略时阈值须严格小于预算；下调预算到 ≤ 已启用阈值同样拒绝）。数据面经路由快照读取本表（loader LEFT JOIN，无行→null=全关）。

### `mcp_tool_retry_policy` (V46，I13 Tool 级重试覆盖)

每工具一行（`mcp_tool_id` PK，FK mcp_tools ON DELETE CASCADE；`tenant_id` FK tenants）：`retry_enabled`/`retry_max`（CHECK 1..5）/`retry_conditions`（CSV）/`retry_idempotency_confirmed` + `version`/`updated_by`/时间戳。数据面经路由快照读取（loader LEFT JOIN，无行→null=跟随服务级策略）；覆盖仅替换重试字段，**熔断保持服务级**（含 `breaker_skip_retry`）。

### `retention_config` / `user_identity_link` (V31，ADR-0014 v3 Accepted；V47 增 `max_content_bytes`)

- `retention_config`：每租户一行（PK tenant_id FK tenants），`enabled`（默认 false）、`content_scope`（CHECK `USER_TEXT_ONLY`）、`key_version`（默认 'v1'，P5 信封密钥版本）、`version`（每次 upsert+1）、`updated_by`、`updated_at`。网关经路由快照读取（loader 全表入 `retentionByTenant`），控制面 PUT 后即时生效。
- `user_identity_link`：OAuth 平台映射骨架（R4/P7，等平台 claims 后接线）：`internal_user_id`（FK users）↔ `platform_user_id` + `idp`，唯一 `(tenant_id, idp, platform_user_id)`，索引按 internal_user_id。数据面暂不读取。
### `admin_api_keys` (V32，ADR-0015 Accepted，2026-09-07)

开放管理 API 机器凭据：`tenant_id`（FK tenants）、`name`（租户内唯一）、
`key_digest`（SHA-256 bytea，明文仅发行时展示一次）、`key_prefix`（`mqk_admin_…`）、
`created_by`（FK users，可空）、`expires_at`/`revoked_at`（可空，吊销即时生效，
按请求查库校验）、`created_at`。数据面不进网关快照；鉴权=管理面过滤链
`/api/v1/admin-api/**`（门户会话仅 SYSTEM_ADMIN 放行；Bearer 摘要匹配，无效/吊销/过期 401）。

### `mcp_tool_revisions`（V33，F16 Tools 定义版本管理，腾讯 raw 11）

- 工具定义（description/method/path）的**不可变修订快照**：发布编辑=追加下一
  `revision`（租户内按工具递增）并移动激活指针；历史修订**永不裁剪**。
- 每工具至多一个激活修订（部分唯一索引 `uq_mcp_tool_active_revision`）；激活
  修订的规格同步镜像到 `mcp_tools` 父行（路由快照照旧读父行）。
- 回滚=激活旧修订（幂等：重复激活当前激活修订为 no-op，不产生新版本号）；
  状态启停沿用 `mcp_tools` 乐观 `version`，不创建修订。

## 7. 告警、导出和审计

### `webhook_endpoints`

URL、加密签名 Secret、启停、超时、version。URL 必须通过 SSRF 校验。唯一约束 `(tenant_id, id)`（V74）供 `alert_rules` 复合外键引用。

### `alert_rules` / `alert_events` / `webhook_delivery_attempts`

规则保存 type、scope、threshold JSON Schema、去重窗口。事件保存实际值、对象、dedupe key 和状态；投递表保存 HTTP 状态、次数、下次重试和脱敏错误。

`alert_rules.webhook_endpoint_id` 的租户归属由复合外键 `(tenant_id, webhook_endpoint_id)` 保证（V74）：跨租户引用不可写，端点删除只解绑引用、不改变规则的租户。

### `export_jobs`

过滤条件 JSON、格式、状态、文件路径、SHA-256、创建/完成/过期时间、创建管理员。路径是内部相对标识，不接受用户路径。

### `usage_deletion_jobs`

过滤条件、预估行数、确认 token 摘要、实际行数、状态和管理员。

### `admin_audit_events`

追加写入：actor、action、target type/id、change summary JSON、gateway/admin request ID、时间、前一事件 hash、当前 hash、chain_position (数据库单调序列，**V3**)。禁止删除和外键 cascade。

Head selection 使用 `ORDER BY chain_position DESC` —— 数据库单调 identity/sequence 在 INSERT 时分配，反映真实因果提交顺序。JVM 时钟和随机 UUID 不用于 head 排序。

**V3 这一步做了什么**（`V3__audit_chain_position.sql`，append-only）：建序列 `admin_audit_events_chain_seq` → 加 `chain_position bigint`（先可空）→ PL/pgSQL 按 `(created_at, id)` 给**存量行**回填 `nextval` → `SET DEFAULT nextval(...)`、`SET NOT NULL` → 加 `UNIQUE (chain_position)` → `setval` 越过最大值（空表用 `setval(...,1,false)`，使首个 `nextval()` 返回 1）→ `ALTER SEQUENCE ... OWNED BY admin_audit_events.chain_position`。

> **为什么需要它**（文件头原文）：*"A later writer with an older Instant/UUID can be inserted after the current head, causing the next writer to select the wrong predecessor row and fork the audit hash chain."* —— 即**时间戳和 UUID 都不构成全序**，用它们选 head 会让哈希链分叉。改成数据库序列后，*"the highest position IS the most recent committed event regardless of JVM clock skew"*。
> 该列在 INSERT 时赋值，写入方**持有 `pg_advisory_xact_lock`**；不在网关请求路径上。

### `retention_log` (**V51**，ADR-0014 §8 增补，2026-09-15)

**内容留痕台账**——ADR-0014 显式放宽「不保存正文」红线后新增的密文通道，**默认关闭**。控制面侧的账本，由**可选的**内置 Kafka 消费者（`miqrokey.retention.consumer.*`）填充。

列（14 个，**全部 NOT NULL**）：

- `event_id uuid PRIMARY KEY` —— **幂等键**：at-least-once 流的重放是 no-op
- `tenant_id uuid REFERENCES tenants (id) ON DELETE RESTRICT`、`user_id uuid`、`virtual_key_id uuid`
- `wire_protocol varchar(32)`、`direction varchar(16) DEFAULT 'INPUT' CHECK (IN ('INPUT','OUTPUT'))`
- `gateway_request_id varchar(64)`、`occurred_at timestamptz`、`key_version varchar(16)`
- `ciphertext bytea`、`nonce bytea`、`text_char_count integer DEFAULT 0`、`truncated boolean DEFAULT FALSE`
- `created_at timestamptz DEFAULT now()`

索引（三个，**均非唯一、无谓词、未用 CONCURRENTLY**）：`(tenant_id, occurred_at DESC)`、`(tenant_id, user_id, occurred_at DESC)`、`(gateway_request_id)`。

> **为什么存字节而不是文本**（文件头原文）：*"one row per retention envelope, in the exact encrypted form shipped by the gateway — ciphertext/nonce stay `bytea`, plaintext exists only inside the control plane's decryption path for the authorized (admin) reader."*
> 即：**网关侧从不持有明文**，密文原样落库；只有控制面在授权（管理员）读取路径上解密。
> ⚠️ **写入方不是网关请求路径**，而是那个可选的 Kafka 消费者——所以这张表**不参与推理热路径**。
> ⚠️ 这张表在 **V51 建表前完全不在这份文档里**；`retention_log` 的读取/导出/公式注入防护见 `AdminRetentionLogService`（导出带 BOM + `=+-@\t\r` 前缀防护，#955）。

## 8. 调度与配置

### `scheduled_task_locks`

可采用 ShedLock 表结构或等价 advisory lock 方案；只能有一个方案，Phase 0/1 记录实现决定。

### `application_settings`

只保存非敏感动态设置、schema version、updated_by。Secret 只能保存外部引用或加密密文专表。

## 9. 删除规则

- 用户/项目默认软禁用，不物理删除历史引用。
- Credential 可退休，版本不可立即物理删，直到安全保留期和备份策略满足。
- Usage 只能通过 `usage_deletion_jobs` 按明确范围删除。
- Audit 永久保存。
- Subscription/Seat/Grant 有用量引用时禁止物理删除。

## 10. Migration 测试

- 空库升级到最新。
- 从上一个发布版本升级。
- 所有 FK/CHECK/unique/partial index 验证。
- V1 schema 与本文核心表一致。
- Testcontainers 每次测试使用真实 PostgreSQL，不用 H2 模拟。

