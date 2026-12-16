# ADR-0032：双轨信任供应商目录——官方签名基线 + 租户自定义私有模型上游

- 日期：2026-12-16
- 状态：**Accepted**（2026-12-16，所有者拍板采纳选项 B 双轨信任目录；详见 §0 采纳条件）。
- 效力：**生效（等对应实施批次交付）**。仅当部署级总开关 `MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED=true`（默认 `false`）且满足 §0 全部护栏时，才允许 `SYSTEM_ADMIN` 在独立的 `TENANT_CUSTOM` 轨道创建受控自定义上游产品；`OFFICIAL_SIGNED` 官方签名基线永久保持只读。
- 关联：issue #1581；[ADR-0002](0002-transparent-proxy.md)（透明代理）、[ADR-0030](0030-gemini-inbound-protocol.md)（Gemini 原生协议入站与目录阻塞）、`CatalogSeedService.java`、`ProviderCatalog.java`、`UpstreamTargetValidator.java`、`docs/security.md` §6/§9、`docs/provider-catalog.md`。
- 触发事件：两项长期实践矛盾同时收敛至此——① 官方公有云目录采用离线 Ed25519 私钥签名防供应链篡改，但私钥按设计不在代码库内，导致新协议（如 ADR-0030 Gemini 产品上线）在未签发新目录前受阻；② 内部与未来企业客户存在大量自有私有推理端点（vLLM / SGLang / Ollama / 企业内网网关 / Azure 专有域名），无法每次靠更新静态签名包上线。

---

## 0. 采纳条件（2026-12-16 所有者拍板）

1. **官方签名轨道（`OFFICIAL_SIGNED`）永久不可变**：`CatalogSeedService` 仅管理 `trust_tier='OFFICIAL_SIGNED'` 行；任何管理端 API 均禁止创建、编辑、覆盖或删除官方产品及其内置 `product_code` 命名空间。
2. **默认总开关关闭**：部署级环境变量 `MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED` 必须默认 `false`；未显式开启时，`TENANT_CUSTOM` 写入接口 fail-closed 拒绝。
3. **严格最小权限**：即使开启全局开关，也仅限 `SYSTEM_ADMIN` 操作（绝不对普通用户开放），且命名强制使用 `custom:*` 独立前缀与 UI 显式非签名警示。
4. **SSRF 与协议红线不降级**：录入、更新与转发全链路强制校验 `UpstreamTargetValidator` 与 `ValidatingAddressResolverGroup`（默认 `https` + 公网地址，内网需运维 `MIQROKEY_UPSTREAM_ALLOWED_CIDRS` 显式放行）；必须显式声明受支持的 `ProtocolFamily` 与白名单 `auth_scheme`（`BEARER` 或受控请求头），继续坚守 ADR-0002 零跨协议转换原则。
5. **不可抵赖全量审计与官方目录独立性**：全部变更写入 `admin_audit_events` 追加哈希链；官方 Google Gemini 产品目录依然遵循 [ADR-0030](0030-gemini-inbound-protocol.md) 离线签名流程，不由本 ADR 替代或绕过。

---

## 1. 现状与矛盾根源

| 现状防线 | 实现坐标 | 设计初衷 | 衍生摩擦 |
|---|---|---|---|
| **离线签名目录** | `ProviderCatalog.loadBuiltIn()`、`CatalogSeedService.java:21-59` | 确保内置 23+ 公有云上游端点防篡改、防恶意重定向窃密，启动校验失败即 fail-closed。 | 生产库无任何管理端创建/编辑 `provider_products` 的接口；私有化企业自建推理集群（vLLM/SGLang/Ollama）无法从控制台接入。 |
| **SSRF 双重门控** | `UpstreamTargetValidator.java:49-100`、`ProxyConfig.java` | 任何上游请求均在 `credentialDecryptScheduler` 上做 HTTPS 校验、禁止 `userinfo` 走私、DNS 防重绑定 pinned IP，内网仅由 `MIQROKEY_UPSTREAM_ALLOWED_CIDRS` 显式授权。 | 即便管理员已控制 `MIQROKEY_UPSTREAM_ALLOWED_CIDRS` 指向内网 vLLM，依然在数据库侧缺少对应的 `provider_product` 记录供建凭证/绑 Key。 |
| **原生协议白名单** | `supported_wire_protocols`（V85/V86/ADR-0030） | 只允许向声明了匹配 `ProtocolFamily` 的产品转发对应入站流量，不做跨协议转换（ADR-0002）。 | 即便 Gemini 入站 4 步代码（协议识别、用量解析、鉴权、定价）已全部合入，因签名目录不含 Google 条目，线上固定返回 `400 PROTOCOL_MISMATCH`。 |

---

## 2. 候选方案对比

### 选项 A：维持纯 Ed25519 单轨签名目录（不做任何运行时写接口）

- **做法**：拒绝一切运行时自定义模型端点；所有新模型/新端点（含企业自建推理或 Gemini）必须通过发版人员持有离线私钥签名 `provider-catalog.json` 并发布新制品。
- **优点**：供应链信任根最窄、零运行时 URL 篡改面、`CLAUDE.md` §3 原文一字不动。
- **缺点**：
  - 无法满足企业用户自建 vLLM / SGLang / Ollama / 私有代理接入需求（对外部商业化与融资 POC 是明显短板）；
  - 每次发版周期前都无法在自有或新增上游协议上快速验证。

### 选项 B（推荐）：双轨信任目录（`OFFICIAL_SIGNED` 不可变基线 + 受控 `TENANT_CUSTOM` 私有端点）

将目录显式拆分为两个受隔离的信任层级（`trust_tier`），**绝不混合或削弱官方基线签名校验**：

1. **Track 1 — `OFFICIAL_SIGNED`（官方签名只读基线）**：
   - 继续由离线 Ed25519 私钥签名并在启动时强制验签（`CatalogSeedService`），任何人工或管理 API **严禁修改、删除或覆盖** `OFFICIAL_SIGNED` 产品记录及其官方 `base_url_templates` 与 `auth_scheme`；
   - `product_code` 保留前缀隔离：例如 `custom:*` 命名空间专门保留给 Track 2，内置官方编码全局禁止自定义接口抢占/冲突。
2. **Track 2 — `TENANT_CUSTOM`（受强安全边界约束的管理员自定义产品）**：
   - **权限边界**：仅限 `SYSTEM_ADMIN`（可进一步要求显式功能总开关 `miqrokey.catalog.custom-products.enabled`，**默认 `false`**）为所属租户注册自定义产品，**绝不对普通用户开放**；
   - **协议约束（严格守住 ADR-0002）**：自定义产品创建时必须显式声明 `supported_wire_protocols`（从既有四族枚举中选择：`OPENAI_CHAT_COMPLETIONS` / `OPENAI_RESPONSES` / `ANTHROPIC_MESSAGES` / `GEMINI_GENERATE_CONTENT`），且必须写明原生 `auth_scheme`（`BEARER` 或 `HEADER` 白名单如 `x-api-key` / `x-goog-api-key`，禁止 URL query 传秘钥）；**依然绝不做任何跨协议转换**；
   - **SSRF 防线不降级（关键）**：
     - 录入/更新自定义 Base URL 时在控制面即调用 `UpstreamTargetValidator` 预检（拒绝 `userinfo`、拒绝未在 `MIQROKEY_UPSTREAM_ALLOWED_CIDRS` 授权的内网地址或明文 `http`）；
     - 网关实际转发时**照常**经过 `ValidatingAddressResolverGroup`（DNS 防重绑定与实时 CIDR 校验），即使部署配置收紧也能即时生效、无法逃逸；
     - 可增加选配域名白名单约束。
   - **清晰标识与账务诚实**：
     - UI、模型列表、导出报表与管理列表显著标记 `CUSTOM`（与 `OFFICIAL_SIGNED` 及适配器实测态 `IMPLEMENTED/VERIFIED` 严格区隔）；
     - 计费/对账层：允许管理员通过既有 `price_snapshot` 手工定价（`source=MANUAL`），未录价时按现有口径记为 `UNPRICED / UNAVAILABLE`，绝不猜测成本或伪造 `OFFICIAL` 价格。
   - **不可抵赖全量审计**：自定义产品的创建、Base URL 修改、协议/鉴权头修改与停用均强制写入现有追加哈希链 `admin_audit_events`（记变更前/后元数据摘要，不含真实 API Key）。

### 选项 C：放开管理员直接编辑全部 `provider_products` 表（**明确否决**）

- **否决理由**：允许直接覆写官方产品 Base URL 会造成供应链降级与“官方名称 + 恶意重定向窃取真实 API Key”的混淆攻击面，彻底破坏 G2.1 签名目录的安全语义，不可采纳。

---

## 3. 与现有「Gemini 签名目录阻塞」的关系澄清

**重要边界声明**：采纳选项 B **不等于**「把自定义产品当作绕过官方签名目录的后门」。

1. **官方 Google Gemini 产品上线**：仍应优先按 [ADR-0030](0030-gemini-inbound-protocol.md) 由所有者决定官方签名目录私钥流程（提供私钥重新签名、授权信任根轮换或保持暂缓）；
2. **选项 B 的定位**：解决的是**企业内部/客户私有部署端点（如自有 Gemini 反代、公司内网 vLLM/SGLang 集群、第三方可控 OpenAI/Anthropic 兼容端点）**的合规接入问题，且默认关闭、只由 `SYSTEM_ADMIN` 显式授权、每条路由受 `UpstreamTargetValidator` 与追加哈希链审计双重制约。

---

## 4. 决策风险与补救控制

| 风险点 | 补偿控制 |
|---|---|
| 管理员误配或被盗用账号将真实 API Key 导向受控外网主机窃密 | ① 双重开关（部署级总开关默认 `false` + 仅 `SYSTEM_ADMIN`）；② `custom:*` 独立标记且不可使用内置官方产品名称，UI 在绑定凭证页弹窗强提示「自定义端点不受官方签名目录担保」；③ `admin_audit_events` 哈希链追溯责任人与前后 Base URL；④ 支持可选管理端出站域名/CIDR 白名单。 |
| 内网 SSRF 横向探测 | 网关侧 `ValidatingAddressResolverGroup` 与控制面预检共享 `UpstreamTargetValidator` 硬规则：默认 `https` + 公网地址强制；内网集群必须由运维在环境变量显式配置 `MIQROKEY_UPSTREAM_ALLOWED_CIDRS`。 |
| 与内置 `ProviderCatalog` 启动幂等同步冲突 | 新迁移给 `provider_products` 显式加 `trust_tier varchar(32) NOT NULL DEFAULT 'OFFICIAL_SIGNED'`（与 `tenant_id` 可空作用域）；`CatalogSeedService` 仅管理 `trust_tier = 'OFFICIAL_SIGNED'` 行，永不碰 `TENANT_CUSTOM` 行。 |

---

## 5. 拍板结论与文档/测试交付约束

- **拍板结论**：采纳选项 B（双轨信任目录），总开关 `MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED=false` 默认关闭，且仅授权 `SYSTEM_ADMIN` 管理 `TENANT_CUSTOM` 条目。
- **官方 Gemini 签名目录**：继续维持按 ADR-0030 离线签名流程等待所有者私钥/信任根发布；私有 Gemini 反代或内部推理网关可在对应实施批次通过 `TENANT_CUSTOM` 合规接入。
- **实施与文档同步要求**：交付该能力的 PR 必须同步更新 `docs/security.md` §6、`docs/database-schema.md` 及 `docs/api-contract.md`，并附带权限隔离（普通用户 403）、`OFFICIAL_SIGNED` 不可变保护、SSRF 阻断与审计哈希链契约测试。
