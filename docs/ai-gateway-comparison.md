# MiQroGate 与开源 / 云厂商闭源 AI 网关对比

> 最新刷新：**2026-12-29**（基于 `develop` 已合入代码：ADR-0001 至 ADR-0032）。下方 `2026-08-29 / 09-06 / 09-11` 章节作为**历史基线**保留，部分旧表述（如「无自定义产品」「仅全请求哈希」「无 Redis SPI」「无 Prompt Cache 编排」）已被 2026-12 章节覆盖。

---

## 2026-12 全面架构对标：开源网关 × 云厂商闭源网关 × MiQroGate

> **口径声明**：MiQroGate 一列全部锚定到仓库内已合入实现与 ADR；外部开源项目与云厂商（阿里云 / 腾讯云 / AWS）列仅引用其**公开产品定位与常见架构特征**，不编造未核实的内部实现细节或性能数字。

### 一句话差异化定位（对外 / 面试 / 融资口径）

- **开源通用路由派（LiteLLM / Maxim Bifrost / New API）**：核心卖点是「多模型统一入口 + 跨供应商路由 / 协议转换 / 负载均衡」。路由本身已高度商品化，且高阶可观测与缓存分析往往默认采集 Prompt 正文。
- **云原生基础设施派（Envoy AI Gateway / Higress）**：核心卖点是「K8s / Envoy 数据面 + 插件生态 + 云原生网关集成」。适合重度 K8s 平台团队，但组件链重（Redis / 向量库 / SLS 等），开箱财务对账与研发侧零正文诊断成本较高。
- **云厂商闭源托管派（阿里云 AI 网关 / 腾讯云 TSE / AWS Bedrock & API Gateway & AgentCore）**：核心卖点是「云上弹性托管 + 与自家云账号/IAM/KMS/监控体系深度耦合 + 多模型市场」。强在托管与生态，但在私有化零正文合规、独立于单一云的财务对账账本与 Coding Agent 前缀缓存诊断上并非其核心设计目标。
- **MiQroGate**：**零正文留存的企业级 Agent 治理、多级缓存加速与 FinOps 控制平面**——在不保存任何一行 Prompt / 代码 / 工具正文的红线下，解决 Coding Agents（Claude Code / Codex / Gemini CLI）与自主 Agent（MiqroForge）的凭证隔离、多级缓存击穿诊断、不可篡改成本账本与单机→集群平滑演进。

### 横向架构矩阵（2026-12）

| 维度 | 开源路由派<br/>（LiteLLM / Bifrost / New API） | 云原生网关派<br/>（Envoy AI GW / Higress） | 云厂商闭源<br/>（阿里云 / 腾讯云 TSE / AWS） | **MiQroGate（已合入代码）** |
|---|---|---|---|---|
| **运行内核与默认部署** | Python / Go，多需额外缓存或数据库配套 | Envoy / Istio（K8s CRD），通常配套 Redis / 向量库 / 日志系统 | 云端全托管（VPC / LB / IAM / KMS 绑定） | **Java 21 WebFlux / Reactor Netty + 单 PostgreSQL 17**（默认零 Redis / 零 Kafka，[ADR-0005](decisions/0005-no-redis-v1.md)）；企业集群按需开可选 Redis/Valkey L2 SPI（[ADR-0031 D7b](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)） |
| **隐私与正文留存** | 分析/日志/语义缓存通常需读取或留存正文 | 审计/SLS/语义缓存常涉及正文采集或脱敏 | 托管平台普遍提供审计/日志/护栏（依赖云端边界与配置） | **零正文留存硬红线**：Prompt / 代码 / 工具正文 / 回答永不落库、不进日志；缓存分析仅存 **32 字节（4×8B）不可逆结构哈希**（[ADR-0031 D3](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)） |
| **响应缓存与并发合并** | 精确/语义缓存（常见于单轮问答，多需 Redis 或向量库） | Redis + 向量库语义缓存 | 托管缓存 / Prompt Cache（依赖平台或上游模型） | **五层协同缓存体系**：非阻塞堆内字节权重 L1 Caffeine（EventLoop 直读）+ **解耦 Single-Flight 并发合并** + PG / 可选 Redis L2 + **Agent 专用 `POLICY_EXACT_WITH_TOOLS`**（免私有头、允许 `tools` 定义、全规范化正文构键防串台、含 `tool_call` 响应绝不缓存，[ADR-0031 D1/D2/D7](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)） |
| **上游 Prompt Cache 编排与诊断** | 多为透传或需外部 LLMOps 平台上传正文排查 | 聚焦网关侧响应缓存与路由 | 各自支持自家或接入模型的 Prompt Cache 能力 | **跨供应商 B1 字节保留式注入**（默认关，Anthropic `5m`/`1h` TTL 与非空字符串 `system` 块包裹 + OpenAI 不透明 `prompt_cache_key` 派生，[ADR-0023](decisions/0023-request-side-cache-breakpoint-injection.md) / [ADR-0031 D4](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)）+ **零正文 4 段指纹击穿诊断面板**（精确归因 `TOOLS_MUTATED` / `SYSTEM_PROMPT_DYNAMIC` / `TTL_EXPIRED` 等） |
| **大请求体 / 多模态通路** | 视框架而定，部分全量 JSON 反序列化内存抖动明显 | Envoy 流式强，但配合改体/缓存插件复杂度上升 | 云端托管网关有各自请求体上限与流式限制 | **两路径自适应流式数据面**（[ADR-0031 D5](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)，默认关）：≤256KB 走全功能缓冲路径；256KB–16MB 走流式前缀扫描提取 `model`/`stream` 后零拷贝 `Flux<DataBuffer>` 直通，**缺 `model` 时 fail-closed `400`**，仍完整记录尾部 Token 用量 |
| **MCP 工具治理与缓存** | 部分支持 MCP 代理，工具级只读缓存与版本回滚较少 | 支持 MCP 托管 / HTTP↔MCP 转换与插件扩展 | 提供云端 MCP Server 托管与访问控制 | **MCP 代理全栈治理**（[ADR-0013](decisions/0013-mcp-gateway.md) 两级 ACL、工具版本化与回滚、重试与熔断、元数据日志）+ **管理员显式确认的只读 MCP 工具与 `tools/list` 内存短 TTL 缓存**（[ADR-0031 D6](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)，默认全关） |
| **供应商目录与私网安全** | 配置即生效，URL 约束依赖管理员自律 | 强依赖 K8s Route/Secret/插件治理 | 云账号 IAM 与 VPC 内网策略 | **双轨信任目录**（[ADR-0032](decisions/0032-dual-trust-provider-catalog.md)）：`OFFICIAL_SIGNED` 离线 Ed25519 签名只读基线 + 默认关闭、仅 `SYSTEM_ADMIN` 可控的 `TENANT_CUSTOM` 私有端点（vLLM/SGLang/Ollama），强制 `UpstreamTargetValidator` + DNS 防重绑定 + CIDR 白名单 + 追加哈希链审计 |
| **归属、账本与计费确定性** | 多支持聚合 Key、权重路由与估算费率 | 偏流量观测指标，需自建财务对账体系 | 出账绑定自家云账单，跨云/多供应商统一账本较弱 | **1:1 固定 Virtual Key 绑定**（可多项目标签选择，[ADR-0018](decisions/0018-single-key-multi-project.md)）+ 不可变价格快照 + 按次显式免费/未定价诚实口径（[ADR-0028](decisions/0028-per-call-pricing.md)）+ Key 级配额软着陆（[ADR-0020](decisions/0020-quota-soft-landing.md) / [ADR-0029](decisions/0029-virtual-key-quota.md)）+ **哈希链防篡改审计** |
| **跨协议转换 / 智能路由** | **核心强项**（广泛支持转换、权重、Fallback） | **核心强项**（Envoy 路由、Fallback、插件） | **核心强项**（多模型路由、降级链、云端集成） | **刻意不做**：网关保持透明代理与固定归属，协议转换交给 CC Switch（[ADR-0002](decisions/0002-transparent-proxy.md)），Gemini 原生路径按协议族直通（[ADR-0030](decisions/0030-gemini-inbound-protocol.md)） |

### 面试 / 技术交流 6 大差异化问答速查（Q&A Playbook）

1. **Q：你们和 LiteLLM / New API / Bifrost 这些开源网关最大的区别是什么？**
   - **A**：他们解决的是「怎么用一个统一入口调通 100 家模型并做路由/转换」；我们解决的是**「企业让 Coding Agent 和自主 Agent 上生产时，如何在不留存一行代码正文的前提下把钱管清楚、把多轮缓存命中率拉满、把凭证和权限锁死」**。路由与转换交给端侧 CC Switch，网关专注确定性治理：固定 1:1 归属、不可变价格快照、追加哈希链审计、零正文 4 段指纹缓存诊断、以及默认零外部中间件即可落地的 Java 21 WebFlux 数据面。
2. **Q：既然不存 Prompt 正文，怎么排查「为什么 Prompt Cache 命中率很低」？**
   - **A**：这是我们最有代表性的差异化设计（[ADR-0031 D3](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)，控制台「成本管理 → 缓存诊断」）。竞品排查必须把完整 Prompt 上传/落盘；我们只在内存中对 `tools`、`system`、`prefix`、`params` 四个结构段计算各 8 字节截断 SHA-256（每请求仅 32 字节不可逆哈希），对比相邻轮次与间隔即可零正文精准归因：`TOOLS_MUTATED`、`SYSTEM_PROMPT_DYNAMIC`、`PARAMS_CHANGED`、`CREDENTIAL_SWITCHED`、`HISTORY_REWRITTEN`、`TTL_EXPIRED`，并直接给出修复建议（如固定工具排序、剥离动态时间戳、开启 `BREAKPOINTS_1H`）。
3. **Q：Agent 请求几乎都带 `tools` 定义且不发私有缓存头，你们的缓存真能生效吗？**
   - **A**：早期的传统缓存（需要 `X-MiQroKey-Cacheable: 1` 且无 `tools`）在 Agent 流量上命中率接近 0%。我们按 [ADR-0031](decisions/0031-multi-tier-agent-cache-and-diagnostics.md) 重构为多级体系：
     - **L1 非阻塞快路径**：Caffeine 按字节权重控内存，直接在 Netty EventLoop 执行 `getIfPresent`，避免跨线程池调度；
     - **独立 Single-Flight（D2）**：与长期落盘解耦，拦截瞬时并发重试/fan-out 风暴；
     - **`POLICY_EXACT_WITH_TOOLS`（D1）**：Key 级显式启用后免私有头、允许 `tools` 定义，强制切到**完整规范化正文构键**（彻底杜绝「末条 user 相同」导致的多轮串台），且只缓存不含 `tool_call` 的确定性响应；
     - **跨供应商上游 KV 编排（D4）**：B1 字节拼接注入 Anthropic `5m/1h` 断点与字符串 `system` 单块包裹，以及 OpenAI 确定性不透明 `prompt_cache_key`；
     - **MCP 工具层缓存（D6）**：`tools/list` 与管理员显式确认只读幂等的 `tools/call` 内存短 TTL 缓存。
4. **Q：和阿里云 AI 网关（Higress）/ 腾讯云 TSE / AWS 闭源方案相比，企业为什么选你们？**
   - **A**：云厂商方案强在「云上托管 + 自家生态」，但在三类场景有明显摩擦：① **私有化与数据主权**：默认零 Redis / 零 Kafka / 零向量库，单 PostgreSQL 17 即可启动，绝不强绑单一云的日志/KMS/VPC 套件，且支持多副本 PG `LISTEN/NOTIFY` 或企业档可选 Redis/Valkey L2 SPI（D7a/D7b）；② **供应链安全与私网模型并存**：双轨目录（ADR-0032）同时提供 Ed25519 签名官方基线与受 SSRF 双门控/DNS 防重绑定保护的 `TENANT_CUSTOM` 私有推理接入；③ **财务级可审计账本**：价格快照不可变、显式区分「确认免费=0」与「未定价=NULL」、保留 `cache_entry` 持久化表以保护历史 `savedByGatewayCache` ROI 口径、配额软着陆（`429 + Retry-After`）与哈希链审计。
5. **Q：为什么透明代理网关允许做 B1 缓存断点注入和 `prompt_cache_key` 注入？会不会破坏透明性？**
   - **A**：我们把例外写死在 ADR 和代码里（[ADR-0023](decisions/0023-request-side-cache-breakpoint-injection.md) + [ADR-0031 D4](decisions/0031-multi-tier-agent-cache-and-diagnostics.md)）：默认 `OFF` 时逐字节原样转发；即使 Key 级显式开启，也采用 **B1 字节偏移拼接**——绝不解析后重序列化整份 JSON，不删不改不重排既有内容，并且单测用「去除记录的 `Insertion` 片段必须逐字节还原原始请求」做数学证明。
6. **Q：Coding Agent 动辄 100k+ token 或多模态大图，网关怎么避免 OOM 或 `413`？**
   - **A**：通过 [ADR-0031 D5](decisions/0031-multi-tier-agent-cache-and-diagnostics.md) 的两路径自适应流式数据面（opt-in，默认保底 256KB）：小包走缓冲快路径保留缓存/断点能力；超大请求（256KB–16MB）用 Jackson 非阻塞流式扫描首窗提取顶层 `model`/`stream`，授权校验 **fail-closed**（缺 `model` 直接 `400`），随后以原始 `Flux<DataBuffer>` 零拷贝直通上游，响应侧照常从尾窗采集 Token 用量不丢账。

---

## 历史基线（2026-08-29）：MiQroGate 与腾讯 / 阿里云 AI 网关对比

> 更新：2026-08-29。对比对象：腾讯云 AI 网关（TSE，[文档](https://cloud.tencent.com/document/product/1826)）、阿里云 AI 网关（Higress 内核，[文档](https://help.aliyun.com/zh/api-gateway/ai-gateway/)）。吸收记录见 [tencent-ai-gateway-mapping.md](tencent-ai-gateway-mapping.md)。

## 一句话定位

| 产品 | 定位 |
|---|---|
| 腾讯云 AI 网关 | **多模型流量治理平台**：统一接入 20+ 供应商，智能路由、限流、缓存、脱敏，卖「治理能力」 |
| 阿里云 AI 网关（Higress） | **AI 原生 API 网关**：协议转换 + 多供应商代理 + Fallback + 插件体系，卖「接入与迁移能力」（主打 Claude Code 迁移） |
| **MiQroGate** | **凭证与额度的账本**：把一个真实上游 Key 安全地映射为多个可追踪、可轮换、可吊销的 Virtual Key，卖「治理的确定性」 |

核心差异一句话：**腾讯和阿里是「帮你在多家模型之间做智能选择」，MiQroGate 是「帮你把每一笔流量对应到固定的凭证、项目和额度上」**。

## 架构与部署形态

| 维度 | 腾讯 TSE | 阿里云 Higress | MiQroGate |
|---|---|---|---|
| 内核 | 自研 TSE 微服务平台 | 开源 Higress（Istio + Envoy，CNCF Sandbox） | 自研 Spring WebFlux / Reactor Netty |
| 部署 | 云上多可用区集群（VPC/节点/LB 全托管） | 云上集群（或计算巢私有化） | **单客户私有化**（Docker Compose，客户自持） |
| 规模目标 | 企业级多租户 | 企业级多租户 | 单租户 50 账号 / 50 并发流 |
| 扩展 | 弹性扩缩容、多可用区 | 同左 + 多集群 | 单节点，客户侧水平扩展（无自动扩缩承诺） |
| 依赖 | 腾讯云全家桶 | Redis、SLS、dashvector 等 | PostgreSQL + JDK 21（零中间件） |

## 功能维度对比

| 功能 | 腾讯 TSE | 阿里云 Higress | MiQroGate | 备注 |
|---|---|---|---|---|
| **模型接入** | 20+ 供应商内置 | 20+ 供应商内置（百炼/DeepSeek/OpenAI/Anthropic…） | 8 家供应商 23 个产品（签名目录，Ed25519 校验） | 数量我们少，但目录签名防篡改是独有 |
| **凭证管理** | 模型密钥（控制台配置） | API Key（建议 KMS 引用） | **上游凭证全生命周期**：AES-256-GCM 加密落库、轮换原子、宽限期、版本历史、指纹比对验证 | 凭证治理是我们的核心，两家的密钥只是「配置项」 |
| **客户端身份** | 消费者 + 消费者组 API Key | 消费者 + API Key | 用户 + 项目 + Grants，**Virtual Key 固定 1:1 绑定**（用户/项目/产品/凭证/用途） | 我们不做「一个 Key 访问多模型」的聚合 |
| **路由策略** | 6 种（模型名/权重/意图/参数/标签/延迟） | 5 种（单模型/模型名通配/权重/观测指标/智能语义） | **固定 1:1，无智能路由**（产品锁定决策） | 刻意差异：不负载均衡、不跨供应商 |
| **降级/Fallback** | 触发条件多选 + 备用服务按序 | Fallback 按序兜底 | **不自动故障切换**（首字节前最多安全重试一次） | 刻意差异 |
| **限流 / 配额超限** | QPM + Token 限流（速率） | Token 限流降级（速率） | **不做速率限流**；**配额超限拒绝**已落地（#684/ADR-0020：规则级 opt-in，429 + Retry-After，默认只告警） | 刻意差异：速率治理不做；额度治理对齐两家 |
| **响应缓存** | L1 Redis + L2 向量库（键=最新用户消息） | Redis + 向量库（键=GJSON 提取消息 content） | **L1 Caffeine + PostgreSQL**（键=请求哈希，ADR-0009）；默认双重 opt-in | 我们更保守：默认不缓存、不引 Redis、字节重放 |
| **内容安全** | 数据脱敏（日志/转发） | 内容审核插件 + 脱敏 | **不碰正文**（不落库/不进日志/不解读） | 设计差异：用「不保存」代替「脱敏」 |
| **协议转换** | 内置（OpenAI/Anthropic 等） | 内置（含 HTTP↔MCP） | **透明代理**，协议转换交给 CC Switch | 边界差异（产品决策） |
| **MCP** | MCP 服务管理 + Tools | MCP 管理（代理/HTTP 转 MCP） | **MCP 代理与治理全量落地**（ADR-0013：注册/两级 ACL/工具版本/韧性/元数据日志/接入闭环/监控，2026-09-16 刷新）；HTTP 转 MCP 维持 CC Switch/平台侧 | 边界差异（产品决策） |
| **用量统计** | 全链路 Tokens 观测 | Tokens 消费观测 + 计费 | **分级用量**（输入/输出/缓存 Token 分列）+ 成本分摊（按单价快照） | 我们的记账更细：价格快照不可变，历史成本不重算 |
| **成本管理** | 模型单价 + 命中统计 + 节省报表 | 观测指标 + 缓存命中率 | **单价目录 + 成本分摊 + 成本报表 + 缓存节省卡 + CSV 导出** | G7.2/G7.3 落地 |
| **可观测性** | 控制台指标 | SLS 日志/追踪（可记正文） | Prometheus + JSON 日志 + Grafana + 告警；**无正文日志**（隐私测试锁死） | 差异：我们默认无正文，合规负担最小 |
| **审计** | 操作日志 | 操作日志 | **哈希链审计**（内容篡改可检测）+ 全操作审计事件 | 独有能力 |
| **安全** | 网关级 WAF/DDoS 集成 | 内容审核 | SSRF 双门控 + 凭证加密 + Key 摘要存储 + 目录签名 | 私有化安全纵深 |

## 设计哲学差异（为什么不同）

1. **我们不做「智能」**：腾讯的意图识别路由、阿里的智能路由/观测指标路由都依赖对请求的语义理解——**必须读正文**。MiQroGate 的「不碰正文」决策排除了这些能力，换来的是隐私确定性。
2. **我们不做「聚合」**：两家的核心价值是「一个入口接所有模型」，MiQroGate 的「1:1 固定绑定」反其道而行——每个 Key 是谁的、花哪个产品的钱、走哪个真实凭证，**审计上无可辩驳**。
3. **我们做「账本」**：价格快照不可变、成本分摊可重算、额度按 5h/周/月窗口滚动——成本故事比两家的「观测指标」更接近财务语义。
4. **我们的部署约束反过来塑造了功能**：单客户私有化 → 不需要租户限流、不需要多可用区、不需要注册中心接入；离线部署 → 本地 SVG 图标、无 CDN 依赖、零中间件。

## 借鉴与不采纳清单

**已借鉴并落地**：
- 模型密钥管理 → G7.1 上游凭证门户
- 模型单价配置 → G7.2 定价目录
- L1 精确缓存方案 → G7.4（ADR-0009），本土化为 PostgreSQL + 内存
- 成本报表/命中统计 → G7.3 成本报表页 + 缓存节省卡
- 命名与信息架构 → TDesign（腾讯设计体系）+ 浅色密集操作台

**记录为优化项**：
- 缓存键从「全请求哈希」升级为「提取最后一条 user 消息」（腾讯与阿里一致的做法，多轮对话命中率更高）
- 网关部署信息页（对应腾讯「查看网关详情」）

**刻意不采纳（与产品锁定决策冲突）**：
- 智能路由 6 策略 / 5 种路由模式
- 降级 Fallback / 自动故障切换
- QPM / Token 限流
- 语义缓存（向量库依赖）
- 参数改写（透明代理不得改写请求 JSON）
- MCP / 协议转换（CC Switch 职责）
- 内容审核 / 正文日志（不碰正文）

## 结论

- **腾讯/阿里适合**：多模型供应商并存、需要弹性与智能调度的云上企业。
- **MiQroGate 适合**：单客户私有化、需要「每笔流量可审计、每分钱可对账」的确定性治理场景——尤其是把公司内部的 AI 编码流量（Claude Code / Codex 等经 CC Switch）纳入统一凭证与额度管控。

## 补充：阿里云侧新情报（2026-09-06 研究，对照百炼/Token Plan/AI 网关 FinOps 与 Higress）

> 素材：百炼 Token Plan 概述（alibabacloud.com/help/model-studio/token-plan-overview）、百炼限流（help/model-studio/rate-limit）、阿里云 API 网关 AI 网关发布记录（help.aliyun.com/zh/api-gateway/ai-gateway）、Higress AI Gateway 官方（higress.cn/ai-gateway 与 higress.io/en/ai-gateway）及社区综述。只做研究对照，未改产品决策。

**对使用方有直接价值的运营事实（写入 runbook 候选）**：
1. **Key 区域绑定与多形态端点**：百炼按量 `sk-*` Key 与 Coding/Token Plan `sk-sp-*` Key 走不同 Base URL；Key 区域绑定，跨区域调用报 InvalidApiKey。**订阅 Key 若透传到网关走按量 URL 会静默按量扣费且订阅看板零消耗**——CC Switch/网关配置文档应提醒用户区分（我们已按产品目录锁定端点，但上游 Key 类型误配仍可能发生，凭证指纹校验与 400/401 归因已在验证流程内）。
2. **用量可见性 T+1**：百炼「模型监控」调用统计约一小时后可见——与我们的本地即时记账形成对账窗口差异；对账/水位的「官方值滞后」在文档中已有口径，此点可强化备注。
3. **429/403 语义**：RPM/TPM 超限 → 429（一分钟内自恢复）；免费额度用完（用完即停）→ 403。与网关上游错误归因文档兼容。

**功能形态对照（映射/不采纳）**：
| 阿里云形态 | 我们对应/裁决 |
|---|---|
| AI 网关 FinOps：消费者 Token/Credits 配额，周期=日/周/月/年 + 自定义 + 时区 + 水位监控；消费者组 + API 授权；模型资产 Credits 配额管控 | 对应我们配额规则（USER/PROJECT 作用域、TOKENS/REQUESTS/**COST**、DAILY/WEEKLY/MONTHLY/**YEARLY**、水位+告警**+即将超限档**不阻断，#683 已补齐 COST/YEARLY/NEAR_LIMIT）。**不采纳**：Credits 归一化单位（跨供应商换算引入估算语义）、自定义周期（内部 50 账号无此需求）、消费者组（无组实体）。配额超限拒绝：**已采纳为规则级 opt-in**（#684/ADR-0020，软着陆 429，默认仍 ALERT） |
| Higress 语义缓存（Embedding+向量库，宣称省 40-60%） | 与 ADR-0009 方向一致但**刻意不采纳向量库形态**（零中间件 + 不引正文特征化）；我们语义键=末条 user 消息哈希（腾讯/阿里精确缓存同源思路的轻量版） |
| Higress 多 Key 均衡/Key 池轮询 | **刻意不采纳**（1:1 固定绑定；Key 池轮询破坏审计映射） |
| Higress 模型 Fallback/降级链 | 刻意不采纳（不自动故障切换） |
| Higress MCP 托管/HTTP↔MCP 转换（唯一原生内置 MCP Server 的网关对比点） | MCP 代理按 ADR-0013 已落地（我们的范围=本网关出口的 MCP 服务代理与 ACL/韧性），HTTP-to-MCP 转换留给 CC Switch/平台侧 |
| Higress KMS 密钥集成、请求侧加密脱敏 | 对位=我们的 AES-256-GCM 信封加密 + ADR-0014 密文留痕（默认关）；KMS 集成不在私有化默认范围 |
| Higress Token 限流（Redis 令牌桶） | 速率限流刻意不采纳（零中间件；额度语义的「超限拒绝」另见 #684/ADR-0020，规则级 opt-in） |
| 百炼不支持 OpenAI `GET /models`，需手动填模型 ID | 佐证我们 `/v1/models` 按 Virtual Key 授权返回模型的决策价值（真实消费者需要它） |

**结论增量**：三家把「治理能力」越做越厚的同时，我们差异化的三根支柱（不碰正文 / 1:1 绑定 / 默认只告警）依旧成立——第三根已于 2026-09-16 修订为「默认只告警；REJECT 规则可超限拒绝」（#684/ADR-0020），仍不做速率限流与预算熔断；阿里侧新增的观察点只有两个**运营提醒**（Key 形态误配扣费、官方用量 T+1），不构成功能立项。

## 补充：官方文档直读（2026-09-11，四篇）

> 用户指定直读：腾讯 TKE「MCP Server 托管」（457/124005）、腾讯「模型 API」（1826/134816）、阿里「什么是 AI 网关」（产品概述）、阿里「消费者认证」（Agent API）。只做研究对照，未改产品决策；新 gap 已登记矩阵。

### 一、直接验证了近期交付的方向

1. **#387 JSON-RPC 探活**：TKE 托管 MCP Server 的官方形态=Streamable HTTP + Service/LB 暴露，**没有 HTTP 健康路径**——正是我们补 `check_mode=JSONRPC_INITIALIZE` 的动机；TKE 文档的验证流程（ping/telnet LB → 客户端 `transportType: "streamable-http"` 调用）与我们的 JSON-RPC 探针语义一致。
2. **I15 观测维度**：阿里指标集（按消费者/按模型 Token 统计、流式首包 RT、缓存命中数）与我们 `usage/summary` 的 user/model/month 维度 + `mcp_access_log.ttfb_ms` + `savedByGatewayCache` 一一对位。
3. **I6 消费者认证**：阿里消费者认证=API-Key + JWT 两种（概述另提 HMAC 三种）——我们数据面 Key/JWT 已有；与「开启认证未配授权=fail-closed」（阿里原文）一致的 ACL 语义已在两级 ACL 中落实。

### 二、新发现的真实缺口（已登记矩阵）

| 缺口 | 出处 | 结论 |
|---|---|---|
| **资源删除前置依赖检查**（409 + 依赖清单 + 解除指引） | 腾讯模型 API 删除章节：无依赖直删（级联路由），有依赖列清单并要求解除后重检 | **登记 I21（#393）**：我们删被引用资源时 FK RESTRICT → 裸 500，管理面不可操作 |
| **消费者 HMAC 签名认证** | 阿里概述：API-Key/JWT/HMAC 三种 | 需裁决：现库存摘要（单向）→ HMAC 验证需可验证密钥（新机密面+轮换语义） |
| **被动健康检查** | 阿里：主动+被动健康检查并列 | **已落地（#397，2026-09-12）**：`GET …/mcp-services/{id}/traffic` 窗口聚合（failureRate + topFailingTools）+ 健康弹窗「真实流量」区；主动健康但流量失败时显式提示 |
| **路由匹配模式 CONTAINS/EXISTS + 有条件优先于无条件** | 腾讯：Header 匹配 等于/开头为/包含/存在（AND；有条件优先命中） | F11 数据面复活时对齐（现 EXACT/PREFIX/REGEX 缺两式） |

### 三、再度确认的对齐分歧（维持不做）

- **模型多服务路由/负载均衡/灰度**（腾讯权重/参数/模型名路由；阿里 单/多模型按名/按比例）：红线（1:1 绑定、不自动故障切换）。
- **QPM/Token/消费者限流（速率语义）**：维持不做（红线：不限流、零中间件）。**额度语义**的「超限拒绝」已落地（#684/ADR-0020：规则级 opt-in，429 + Retry-After，自动恢复）——两家的「消费者维度配额治理」我们以此对位。
- **网关侧协议转换**（腾讯 OpenAI→Anthropic 单向、单服务）：CC Switch 职责（透明代理不变）。
- **AI 内容安全护栏**（内容合规/提示注入/敏感数据/恶意文件/水印）：建议维持不做（凭证治理≠内容安全；实时检查引入延迟/误杀/外部能力依赖）——列 §3 需裁决以便 leader 知情。
- **KMS/插件热插拔/多云服务发现（Nacos/FC/SAE…）**：私有化部署形态差异，维持不做。

