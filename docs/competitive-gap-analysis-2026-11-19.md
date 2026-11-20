# 竞品能力盘点与缺口分析（9 家，2026-11-19）

> **本文与 [`ai-gateway-comparison.md`](ai-gateway-comparison.md) 的关系**：那份文档（2026-08-29）只对比腾讯 TSE 与阿里 Higress，是**同赛道云厂商**的深度对位；本文把范围扩到 **9 家**（含开源自托管与商业 SaaS），目的是回答一个不同的问题：**"有哪些能力是多数竞品都有、而我们是刻意不做的？"** 与 **"有哪些是我们真的漏了、连登记都没有的？"**
>
> **事实来源**：本文所有"竞品有"的结论都标注了官方文档 URL；未能一手核实的条目在 §7 单列。**不要**把本文当作产品决策依据——产品边界以 [`product-requirements.md`](product-requirements.md) 与 Accepted ADR 为准。

## 0. 一句话总览

| 竞品 | 形态 | 定位 | 与 MiQroGate 的关系 |
|---|---|---|---|
| **New API** | 开源自托管（AGPLv3） | 「API 分发 + 计费运营」平台 | 同赛道（私有化），但卖**聚合 + 计费**，我们卖**凭证账本** |
| **one-api** | 开源自托管（MIT） | 个人 / 小团队的 Key 分发 | New API 的上游项目 |
| **LiteLLM** | Python SDK + OpenAI 兼容 Proxy（MIT） | 能力最全的 LLM 网关 | **交集能力最广**的对手 |
| **阿里云 AI 网关** | 云上托管（Higress 内核） | AI 流量中枢 | 云厂商：治理 + 安全 + MCP |
| **腾讯云 AI 网关** | 云上托管（TSE） | 治理最「厚」 | 云厂商：含**配额感知降级** |
| **华为云** | 能力散在 AgentArts / MCP / APIG / MaaS | Agent + MCP | 无独立 AI 网关产品 |
| **Kong AI Gateway** | Kong 插件集（核心需企业 License） | 通用网关的 AI 扩展 | 插件生态最强 |
| **Portkey** | SaaS / Hybrid（已被 Palo Alto 收购） | 企业 AI Gateway + LLMOps | 控制面在厂商侧 |
| **Cloudflare AI Gateway** | 纯 SaaS，**不可私有化** | 边缘托管 AI 控制面 | 与我们的部署形态根本不同 |

**我们的定位（不变）**：把一个真实上游 Key 安全映射为多个可追踪、可轮换、可吊销的 Virtual Key——卖**治理的确定性**，不卖「智能选择」。

---

## 1. 跨竞品交集能力（≥3 家共有，而我们没有）

| # | 能力 | 有它的竞品（家数） | MiQroGate 的处置 | 判定 |
|---|---|---|---|---|
| 1 | **跨协议转换**（OpenAI↔Anthropic↔Gemini） | New API / LiteLLM / 阿里 / 腾讯 / Kong / Portkey / CF（**8**） | 交 CC Switch（ADR-0002） | ✅ **刻意不做**，红线 |
| 2 | **负载均衡 / 自动故障转移 / 重试** | 除华为外**全部**（9） | 固定 1:1、首字节前最多重试一次 | ✅ **刻意不做**，红线（ADR-0021 是窄例外） |
| 3 | **语义缓存** | LiteLLM / 阿里 / 腾讯 / Kong / Portkey（5） | 不启用（ADR-0022 已评估，P1 实测零召回） | ✅ **已评估后决定不做** |
| 4 | **Token/成本维度的硬限流或预算阻断** | New API / LiteLLM / 阿里 / 腾讯 / Kong / Portkey / CF（7） | 默认只告警；REJECT 规则 429（ADR-0020） | ⚠️ **部分**：额度治理已对齐，**速率（TPM/RPM）未做** |
| 5 | **内容安全 / Guardrails / PII 脱敏** | LiteLLM / 阿里 / 腾讯 / 华为 / Kong / Portkey / CF（7） | 不碰正文（用「不保存」代替「脱敏」） | ✅ **刻意不做**，红线 |
| 6 | **MCP 网关 / MCP 工具治理** | LiteLLM / 阿里 / 腾讯 / 华为 / Kong / Portkey（6） | **已有**：MCP 代理 + 两级 ACL + 工具版本/重试/熔断（ADR-0013） | ⚠️ **部分**：差「工具级鉴权 + 语义检索 + 市场」 |
| 7 | **内容级可观测**（完整请求/响应日志、trace） | 除 one-api/华为外（8） | 不存正文，只有元数据指标 | ✅ **刻意不做**，红线 |
| 8 | Prompt 管理 / 模板版本化 | LiteLLM / 华为 / Kong / Portkey（4） | 不存 prompt | ✅ **刻意不做** |
| 9 | 细粒度多租户（org/team/workspace + RBAC/SSO） | LiteLLM / 阿里 / 腾讯 / Kong / Portkey（4–6） | 单租户私有化，50 账号 | ✅ **不适用**（部署形态） |
| 10 | 计费闭环 / 在线支付 / 订阅套餐 | New API / 阿里 / 腾讯 / 华为 / Portkey / CF（6） | 有订阅/额度账本，**无在线支付** | ✅ **不适用**（内部系统） |
| 11 | 插件市场 / Wasm / SDK | New API / 阿里 / 腾讯 / 华为 / Kong（5–6） | 编译期适配器，无远程可执行插件 | ✅ **刻意不做**（供应链安全） |
| 12 | A2A / Agent 网关 | LiteLLM / 阿里 / 腾讯 / 华为 / Kong / Portkey（6） | Agent 实体已有（F27/F28 SCAFFOLD） | ⚠️ **已登记，等拍板** |
| 13 | 模型映射 / 请求参数改写 | New API / one-api / LiteLLM / 腾讯 / Kong / Portkey（5） | 透明代理，不改写 | ✅ **刻意不做**，红线 |
| 14 | **多端点**（embeddings/rerank/images/audio/batches/realtime） | LiteLLM / New API 明确（2–3） | 数据面只有 3 条路径 | ⚠️ **真缺口**，见 §3 |

**读法**：14 项里 **10 项是刻意边界**（红线或不适用），**2 项是已登记待拍板**，**2 项是真实缺口**（#4 的速率半边、#14 多端点）。

---

## 2. 我们的差异化锚点（竞品没有或做不到的）

调研中反向确认的四条，是 MiQroGate 存在的理由：

| 锚点 | 证据 | 谁做不到 |
|---|---|---|
| **可私有化 + 数据不出域** | 单客户 Docker Compose，零中间件 | **Cloudflare 明确只有 SaaS**、Portkey Hybrid 仍需连厂商控制面、阿里/腾讯是云服务 |
| **凭证全生命周期治理** | AES-256-GCM 落库、轮换原子、宽限期、版本历史、指纹比对 | 竞品的"密钥"只是**配置项**（阿里建议 KMS 引用、Kong 的 provider key 是插件参数） |
| **Virtual Key 的强归属** | 用户 × 项目 × 产品 × 凭证 × 用途，key×project 多绑定（ADR-0018） | **Cloudflare 无 per-user 虚拟 key**（BYOK 代理）；Portkey 的用户归属靠 `_user` 元数据**自愿上报**；Kong 的 virtual key 与 provider 凭证分离 |
| **默认不存正文** | 领域模型层面就没有正文列 | 多数竞品**默认存**（Cloudflare 明确默认存 prompt/response；Portkey 的 logs 含完整请求响应）；LiteLLM 需显式 `turn_off_message_logging` |

**一句话**：竞品卖"帮你选模型"，我们卖"每一笔流量归属无可辩驳"。

---

## 3. 真实缺口（有证据、未登记、可做）

按证据强度排序。**这四条都没有出现在 `feature-backlog.md` 的 F 编号里。**

### 3.1 🔴 阶梯价 / 免费额度定价模型（最明确的一条）

| 事实 | 出处 |
|---|---|
| 我们的 schema 自己写着：「`单价 × 数量` 只在费率平坦时成立，**引入阶梯价/免费额度后不成立**」 | `docs/database-schema.md:241` |
| 同处预留了 `amount_delta` 列：「避免以后为…**阶梯价**再改一次表」 | `docs/database-schema.md:268` |
| 但腾讯对标文档写的是「**已吸收**」 | `docs/tencent-ai-gateway-mapping.md:25` |
| 实际：`feature-backlog.md` 无对应 F 编号，`coverage-matrix.md` 无对应行 | 两份文档全文检索 |

**判定**：这是**"文档声称已吸收、实际没做、且 schema 里留了伏笔"**的典型缺口。腾讯支持固定价/阶梯价，我们只有一个平坦费率。

**风险**：一旦某供应商改成分段计价，现有成本计算会**静默算错**（不是报错，是给出错误数字）。

**进展（2026-11-20）**：V79（#1299）已加 `tier_from_tokens`/`tier_to_tokens` 列与档位感知的仓储查询；#1498 把档位接通到管理 API（录入 + 回读 + 校验）与价格基座回填（按事件时刻累计量选档，无档位覆盖时落 `UNAVAILABLE` 而非借用相邻档）。仍**未**覆盖：免费额度（0 价格档可用 `unit_price=0` 表达但无专门语义）、跨档「分段叠加」计价（当前模型是「整笔按所在档单价」，不是「前 N 个按一档、超出部分按另一档」的逐段累加）、供应商日历月/合同周期口径的累计窗口（当前用网关侧观测累计，见 `PriceSnapshot` javadoc 的估算口径说明）。

### 3.2 🟡 MCP 消费者 OAuth 2.0 / OIDC 鉴权

| 事实 | 出处 |
|---|---|
| 腾讯 MCP Server 调用方鉴权支持 **API Key / JWT / OAuth 2.0 / OIDC 四种**，单个 Server 只能选一种 | `docs/tencent-ai-gateway-study/raw/15-mcp-access-control.md:4-8` |
| 我们 MCP 面只有消费者 Key + JWT | `docs/api-contract.md:848-849` |
| `coverage-matrix.md:93` 只把**阿里侧的 HMAC** 列入待裁决 | 矩阵 §3 |

**判定**：MCP 消费侧的 OAuth2/OIDC **从未登记**（F38 是门户侧 OIDC/LDAP、F33 是平台 OAuth 确权，都不是 MCP 调用方鉴权）。

**成本**：新增机密面 + 轮换语义，需 ADR。

### 3.3 🟡 JWT 的提取位置 / 最大有效期 / CORS

| 事实 | 出处 |
|---|---|
| 腾讯：JWT 可从 **Header / Cookie / URI 参数**提取，可配**最大有效期**、CORS 预检、消费者标识匹配 | `docs/tencent-ai-gateway-study/raw/15:6` |
| 我们：ADR-0011 只做 `Authorization: Bearer <jwt>` + RS256 + `exp/nbf` | `docs/api-contract.md:848` |

**判定**：Cookie/URI 提取、max-TTL、CORS 均未登记。是否值得补取决于实际接入方形态。

### 3.4 🟡 模型级 TTFT / TPOT 监控

> **2026-11-19 二次订正（实现时逐层核实代码）**：这一条的初版判断「等于未登记」**错误**，第一次订正说「展示缺口」**也不准确**。核实到的事实链是：
>
> | 层 | 事实 | 出处 |
> |---|---|---|
> | 采集 | **TTFB 指标已在采集**，零标签（user/key/model/vendor 禁作标签），符合高基数红线 | `GatewayTtfbMetrics`（#486），`miqrokey_gateway_ttfb` Timer |
> | 落库 | `duration_ms` / `time_to_first_byte_ms` / `output_tokens` 都已在 | `V8__request_usage_records.sql:48-51` |
> | 契约 | `UsageRecordView.durationMs` / `timeToFirstByteMs` 已对外 | `frontend/src/types/generated.ts:4656,4658` |
> | 展示 | **「用时 / 首字」列已存在**，另有「平均延迟」趋势指标 | `NextUsageView.vue:261,1005-1015,58,63` |
>
> **真正缺的只有 TPOT**（每输出 token 耗时）：`(duration_ms − time_to_first_byte_ms) / output_tokens`。分子分母都已在库、已对外、已在页面——只差一个派生展示，**不需要任何采集或契约改动**。

| 事实 | 出处 |
|---|---|
| 腾讯：流量镜像/模型监控采集 TTFT、TPOT、Token、成本 | `raw/07`、`raw/01` |
| 我们：TTFT 三层（采集/落库/展示）全部已具备 | 见上表 |
| 我们：TPOT 未展示（分子分母都已存在） | `NextUsageView.vue` 的列只有 `latencyMs` / `ttfbMs` |

**判定（二次订正后）**：TTFT **完全不缺**；只差 **TPOT 一个派生展示**。工作量极小，且不触碰热路径、不违反零标签红线。



### 3.5 其他较小缺口

| 缺口 | 证据强度 | 说明 |
|---|---|---|
| **多端点**（embeddings/rerank/images/audio/batches/realtime） | 中 | LiteLLM/New API 明确支持；我们数据面只有 3 条 POST 路径（`api-contract.md:1283`）。但是否需要取决于客户实际用法 |
| 防重放攻击 | 弱 | 腾讯有；矩阵只括注「未做-可选」（`coverage-matrix.md:24`），无 F 编号 |
| 只读系统监控页（CPU/内存/连接数） | 弱 | 腾讯有；矩阵括注「可立即-可选」（`:46`），未进 §2 清单 |
| MCP 会话管理配置面 | 弱 | 矩阵括注「可立即-低价值」（`:26`） |

---

## 4. 已登记但未做（可认领）

来自 `feature-backlog.md`，提方案前先确认各行的「前置/依赖」。

| ID | 能力 | 状态 | 等什么 |
|---|---|---|---|
| F07 | 告警类型补齐 | SCAFFOLD | 部分数据源缺失 |
| F25 | 消费者组 | SCAFFOLD | **需反转旧裁决 + 收益证据** |
| F26 | 计费查询开放维度 | SCAFFOLD | 等 leader 定维度 |
| F27/F28 | Agent 入口认证 + 绑定语义 | SCAFFOLD | 入口形态未定 |
| F44 | Prometheus 按 Route 粒度 | SCAFFOLD | 路由数据面出现后 |
| F45 | 凭证类审计差异化保留期 | SCAFFOLD | 审计策略拍板 |
| F29–F33 | 服务来源 / 全局配置热更新 / SkillHub / 平台用户同步 / OAuth 确权 | BLOCKED | 外部或 leader |
| F11 / F14 / F22 / F36–F43 / F58 | 见 backlog | DEFERRED | — |
| F19 | 供应商私有解析器 + 指纹匹配 | 部分 | WAITING_FOR_SAMPLE |
| F53 | 23 产品真机矩阵 | BLOCKED | WAITING_FOR_CREDENTIAL |

---

## 5. 红线对照表（提案前必查）

以下能力**不得**作为"竞品都有所以我们也该有"的理由提出——每一条都有明确的产品决策。

| 能力 | 红线来源 | 一句话理由 |
|---|---|---|
| 跨供应商路由 / 负载均衡 / 故障切换 | PRD:27-28、CLAUDE.md:35-36 | 1:1 固定绑定，审计上无可辩驳 |
| 速率限流（QPM/TPM/令牌桶） | PRD:32、ADR-0026（仅评估） | 锁定"只告警" |
| 协议转换 | ADR-0002 | 交 CC Switch |
| 参数改写 / 流量镜像 / 日志包体 | PRD:31、F49 | 「不碰正文」 |
| 语义缓存 / Redis | ADR-0005、ADR-0022 | 已评估，零召回 |
| Credits 归一化 | F52 | 引入估算语义 |
| 内容审核 / Guardrails | ADR-0027（仅本地规则 shadow） | 凭证治理 ≠ 内容安全 |
| Key 池轮询 | mapping:35 | 破坏审计映射 |
| 远程可执行插件 | provider-catalog:304 | 供应链安全 |
| 模拟登录抓取余额 | provider-catalog:298 | 禁止 |

**注意**：ADR-0021（同产品凭证回退）、ADR-0023（缓存断点注入）、ADR-0024（整流重试）、ADR-0027（内容过滤）是**点状例外**，不可引作通例。

---

## 6. 调研发现的文档漂移（读旧文档会误判）

| 漂移 | 影响 |
|---|---|
| `coverage-matrix.md` 状态日期停在 2026-09-10/11 | 把已 DONE 的 F51（硬阻断）仍列为红线 |
| `product-requirements.md:32` 未同步 ADR-0020 | 仍写"不做硬限流或预算熔断"，与已落地的 REJECT 冲突 |
| `product-requirements.md:35` 未同步 ADR-0017 | 写"第一版不交付 OIDC"，但平台 OIDC 已交付 |
| `feature-backlog.md:54-56` F16/F17/F18 | 同一行"清晰度"列 DONE、"状态"列 IN_PROGRESS |
| `tencent-ai-gateway-mapping.md:25` 称阶梯价"已吸收" | **名不副实**（见 §3.1） |
| `docs/decisions/0008-*.md` 不存在 | 全仓 22 处引用（D01） |
| `tencent-ai-gateway-study/README.md:3` 称 30 篇 | 实际 29 篇，raw 04 缺失 |

---

## 7. 未核实 / 二手来源

| 项 | 状态 |
|---|---|
| LiteLLM 预算超限状态码 429 vs 422 | 官方 error reference 写 429，第三方称新版默认 422，需按部署版本确认 |
| 阿里配额超限确切状态码 | 社区称 429，官方只写"无法调用模型" |
| 华为是否有官方独立 AI 网关产品页 | 未找到；限流证据只在 MaaS 接入点 |
| Kong 是否内置 `/v1/models` | 未见官方列出，社区用 post-function 自实现 |
| New API 是否保存请求/回答正文 | README 与文档均未明确 |
| Cloudflare Evaluations 现状 | 有来源称已废弃，未核实 |

---

## 8. 结论

1. **14 项跨竞品交集能力里，10 项是我们的刻意边界** —— 这不是"落后"，是定位差异。竞品卖"帮你选模型"，我们卖"每笔流量的归属确定性"。
2. **真正该补的 4 项**（§3.4 已订正其性质）：
   - **阶梯价** 🔴 —— 唯一有**静默算错**风险的：V79 已备档位地基（#1499），取价接线待窗口口径拍板
   - **MCP OAuth2/OIDC** 🟡 —— 需 ADR（新机密面 + 轮换语义）
   - **JWT 提取位置/max-TTL/CORS** 🟡 —— 取决于接入方实际形态
   - **模型级 TTFT/TPOT** 🟡 —— **TTFT 三层（采集/落库/展示）全部已具备**；只差 TPOT 一个派生展示，分子分母都已在库（`V8:48-51`）
3. **最有差异化价值的四条**：可私有化、凭证全生命周期、Virtual Key 强归属、默认不存正文 —— 竞品或因架构（CF 只有 SaaS）、或因产品取向（Portkey 靠自愿上报）做不到。
4. **提任何新能力前**，先过 §5 红线对照表。

> **本文的方法学教训**（记在此处供后续调研复用）：§3.4 这一条我改判了**两次**才收敛——初版说「等于未登记」（只读了 `coverage-matrix` 的行，没读代码），一订正说「展示缺口」（读了 `GatewayTtfbMetrics` 和 `V8`，但没看前端），二订正才发现 TTFT 连展示都有（`NextUsageView.vue:1005`）。
>
> **每多读一层就推翻一次结论**，而三次的工作量估计差了一个数量级（"加采集点" vs "加一列"）。**判断"我们缺什么"必须一路读到展示层，文档只能提示去哪找。**

---

**调研方式**：两路并行 —— 仓库内文档（腾讯 29 篇语料 + 既有对比 + backlog/矩阵）+ 外部官方文档（9 家）。所有"竞品有"标注来源 URL；仓库内结论标注 `文件:行号`。
