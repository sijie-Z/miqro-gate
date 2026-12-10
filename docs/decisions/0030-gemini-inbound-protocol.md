# ADR-0030：Gemini 原生协议入站（第四条协议面，仍不做转换）

- 日期：2026-12-09
- 状态：**Accepted（2026-12-09，所有者明确要求「必须也能支持谷歌的模型协议」）**。
- 效力：新增一条**入站**协议面。**不改变** [ADR-0002](0002-transparent-proxy.md) 的透明代理红线：Gemini 请求只允许发往声明支持 Gemini 的上游产品，**绝不**翻译成 Anthropic / OpenAI，也绝不把其它协议翻译成 Gemini。
- 关联：ADR-0002（透明代理）、[ADR-0009](0009-enable-response-cache.md)（响应缓存）、[ADR-0028](0028-per-call-pricing.md)（定价维度）、`docs/protocol-agents.md` §4/§5（新增入站协议的变更入口）、`docs/provider-catalog.md`。

---

## 1. 背景

- 当前入站只有三条路径：`/v1/messages`、`/v1/responses`、`/v1/chat/completions`（`ProxyController.ALLOWED_PATHS`），对应 Anthropic Messages 与 OpenAI 的两个面。
- `docs/protocol-agents.md:57` 已登记 Gemini `generateContent` 家族为「当前非入站协议；如需接入按产品协议」。
- 产品目录（`backend/provider-adapters/src/main/resources/catalog/provider-catalog.json`）现有 8 个 vendor（aliyun / baidu / deepseek / minimax / moonshot / tencent / volcengine / zhipu），**没有任何 Google 产品**。
- 所有者判断：Google 的模型质量已足够好，必须支持其原生协议。

## 2. 决策

### D1. 新增协议族

新增 `ProtocolFamily.GEMINI_GENERATE_CONTENT`。它进入：缓存键的 `family` 维度、错误信封分支、用量归属、适配器协议面。

### D2. 路径形态与匹配器

上游官方形态（已核实）：

```
POST /v1beta/models/{model}:generateContent
POST /v1beta/models/{model}:streamGenerateContent?alt=sse
```

**这是第一条带路径参数的入站协议。** `ALLOWED_PATHS` 目前是静态 `Set<String>`（`ProxyController:110`），无法表达 `{model}`。必须改为**匹配器**（前缀 + 正则），且：

- 只接受 `v1beta`（Q2 见 §4）；
- `{model}` 段必须非空、不含 `/`；
- 动作后缀只接受 `:generateContent` 与 `:streamGenerateContent`；
- 其余一律 404 `unsupported_path`（沿用既有语义，不要新增「像但不对」的 400）。

### D3. 不转换（红线不变）

入站 Gemini 的请求**只能**路由到声明了 `GEMINI_GENERATE_CONTENT` 的产品；否则按协议校验规则返回 `PROTOCOL_MISMATCH`（见 ADR-0031 / `ProtocolSupport`）。

反向同样成立：Anthropic / OpenAI 入站不得路由到 Gemini 产品。

### D4. 模型名来自路径

`{model}` 是本协议**唯一**的模型标识来源（body 里没有 model 字段）。它必须进入：

1. 模型白名单校验（Key 的 `models` 集合与 grant 的模型集合）；
2. 缓存键（`CacheKeyFactory`）；
3. 用量归属（`usage_event.model_id`）；
4. 定价（`price_snapshot.model_id`，含 `'*'` 通配）。

**从路径取模型是本 ADR 引入的第一处「语义来自 URL 而非 body」**，实现时必须保证：模型名在进入审计/日志前做长度与字符边界（沿用既有 `bounded` 风格），且**不得**用它构造上游地址（上游地址仍来自产品的 `base_url_templates`，红线）。

### D5. 上游鉴权

Gemini API 使用 `x-goog-api-key` 头（官方 curl 示例；已核实）。凭证注入沿用产品 `auth_scheme` 的既有机制（`{"type":"header","header":"x-goog-api-key"}`）。

**不支持 `?key=` 查询参数**：查询串会进入访问日志、审计与浏览器历史，属于凭证泄露面。客户端若把 key 放在查询串里，网关不识别、也不转发该参数。

### D6. 用量提取（`usageMetadata`）

已核实的字段：

| Gemini 字段 | 映射到 | 说明 |
|---|---|---|
| `promptTokenCount` | `inputTokens` | **减去 `cachedContentTokenCount`**：Gemini 的 prompt 计数**已含**缓存部分，`cachedContentTokenCount` 是它的子集而非可加项（官方文档原文）。我们的 `inputTokens` 语义是未缓存输入（Anthropic 两个字段是相加关系），不减就会让同一批 token 在 INPUT 与 CACHE_READ 上被计两次钱。 |
| `candidatesTokenCount` | `outputTokens` | |
| `cachedContentTokenCount` | `cacheReadInputTokens` | 按 `CACHE_READ` 维度计价 |
| `thoughtsTokenCount` | `reasoningTokens`，**并计入 output** | 官方 `totalTokenCount = prompt + candidates + toolUsePrompt + thoughts`，两者**并列不相交**；Google 按 output 价收 thinking。我们只按 `outputTokens` 计价、`reasoningTokens` 仅作观测列，所以必须把 thoughts 并进 output，否则**漏收**。与 Anthropic/OpenAI「reasoning ⊆ output」的口径一致。 |
| `toolUsePromptTokenCount` | 仅观测 | 是否单独计价见 Q3 |
| `totalTokenCount` | 完整性见证 | 与分项之和比对；不一致时不改事实，只标记 |

**完整性规则沿用既有口径**：分项齐全才写总价；`totalTokenCount` 只用于交叉校验。

### D7. 流式

`:streamGenerateContent?alt=sse` 返回 `data: {json}` 帧。`usageMetadata` 可能只在末帧出现（也可能每帧都带累计值）。

沿用 `SseUsageObserver` 的 **overlay 语义**（后帧覆盖前帧、绝不求和），因为 Google 的计数同样是累计值。

### D8. 错误信封

Google 的形状与既有两种都不同：

```json
{"error":{"code":400,"message":"...","status":"INVALID_ARGUMENT"}}
```

`ErrorEnvelopes` 增加第三个分支：入站路径匹配 Gemini 时用该形状。**不得**把上游的原始错误体透传给客户端（可能含上游内部信息）——沿用既有做法：网关生成信封，上游状态码保留。

### D9. 响应缓存

- 缓存键的 `family` 维度取 `GEMINI_GENERATE_CONTENT`；
- `scope`（system + 最后一条用户消息）**不复用** Anthropic/OpenAI 的提取器 —— Gemini 的 `contents[].parts[]` 结构不同，首批**回退为完整 body**（宁可少命中，不能错命中）；
- 双重 opt-in、tools 不缓存等既有规则不变。

### D10. 定价

沿用 ADR-0028 的六个 `PriceDimension`。首批映射：

- `promptTokenCount − cachedContentTokenCount` → `INPUT`（见 D6 表：不减会双计）
- `candidatesTokenCount` → `OUTPUT`
- `cachedContentTokenCount` → `CACHE_READ`
- `thoughtsTokenCount` → `OUTPUT`（Q4 待实测确认）
- `toolUsePromptTokenCount` → 不单独计价（Q3）

## 3. 边界（本 ADR 明确不做）

- **不做** Gemini ↔ Anthropic / OpenAI 协议转换（红线）。
- **不做** Files API、Batch API、Live / Realtime、视频生成。
- **不做** `?key=` 查询参数鉴权（D5）。
- **首批不做** Vertex AI（OAuth service account）；`aiplatform.googleapis.com` 属另一套鉴权与路径，见 Q5。
- **不解析** body 正文（除缓存键的整包回退）。

## 4. 未决（实现前必须逐条定，不得默认）

| # | 问题 | 影响 |
|---|---|---|
| Q1 | 协议族命名：`GEMINI_GENERATE_CONTENT` 还是 `GOOGLE_GENERATE_CONTENT` | 枚举、缓存键、文档 |
| Q2 | 是否同时支持 `/v1/models/...`（Google 同时提供 v1 与 v1beta） | 路径匹配器 |
| Q3 | `toolUsePromptTokenCount` 是否单独计价 | 定价维度 |
| Q4 | `thoughtsTokenCount` 按 `OUTPUT` 还是单列维度 | 定价、报表口径 |
| Q5 | Vertex AI 是否纳入、何时纳入 | 鉴权面、产品目录 |
| Q6 | 模型白名单来源：产品目录的模型列表，还是允许路径任意值再由白名单拦 | 安全边界 |

**Q6 的风险最高**：如果允许路径任意值，客户端可以拿一个不在目录里的模型名去请求上游。建议取「必须以产品目录声明的模型集合为准」——但这要求目录侧先有 Google 产品的模型清单。

## 5. 后果

- `ALLOWED_PATHS` 从静态集合改为匹配器：**这是本次改动风险最高的一处**，必须保证既有三条路径的行为逐字节不变（回归测试）。
- 新增 `ProtocolFamily` 值 → 两处穷举 `switch` 会编译失败（缓存键、错误信封），这是保护，逐处补齐。
- `provider-catalog.json` 增加 Google 产品（AI Studio 的 API key 面）。
- 需要新的 fixture 与字节级契约测试（`GEMINI_*ContractTest`），覆盖：非流式、SSE、用量、错误信封、模型在路径。
- 用量、配额、定价、缓存、审计各一处分支；`usage_event.model_id` 的取值改为「路径模型」。

## 6. 实施顺序

1. `ProtocolFamily` + 路径匹配器 + 错误信封（含既有三条路径的回归）。
2. 用量提取 + 契约测试（mock 上游，fixture 对齐官方文档）。
3. 产品目录 + 鉴权头 + 路由（含 D3 的协议校验联动）。
   - **已完成（可做部分，`feat/gemini-auth-plumbing`）**：目录 schema 可选 `authScheme`（缺省仍 bearer）；`CatalogSeedService` 在插入时透传该值（`ON CONFLICT` 仍只更新 `implementation_status`，不覆盖 `auth_scheme`）；`JdbcCredentialInjector` 支持 `header` 类型并保留未知类型的 bearer 回退（WARN 写明请求会以错误鉴权头发出）；Gemini 路径的 `modelName` 取自路径（既有三条 `/v1/**` 路径仍取 body）；夹具产品的端到端测试覆盖上游头/路径/查询串与 `usage_event.model_id`。
   - **待签名目录阻塞（未完成）**：正式可用还要求 `provider-catalog.json` 出现声明 `GEMINI_GENERATE_CONTENT` 的 Google 产品并重新签名。Ed25519 私钥按设计不在仓库（`provider-catalog.md` §7.1），目录条目与签名只能由发布者完成。所有者的三条可选路径：提供私钥 / 轮换信任根 / 暂缓。在此之前，部署实例对已识别的 Gemini 路径返回 **400 `PROTOCOL_MISMATCH`**（已知、已登记，不是回归）。
4. 缓存键 / 定价 / 文档 / `docs/protocol-agents.md` 矩阵行。

每一步独立可验证；任一步不通过不进入下一步。
