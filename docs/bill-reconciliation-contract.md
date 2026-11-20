# F19 供应商账单对账：契约先行稿（v0，待真实样本）

> 状态：CONTRACT-DRAFT（2026-09-09）；**2026-09-10 更新：端点层已交付（#334，V42）**——
> canonical 导入 / 元数据 / 四态明细 / 幂等重传 / gzip / 审计全部落地并有集成测试（ReconciliationApiIntegrationTest 2/2）；
> 残留 WAITING_FOR_SAMPLE 的为：**供应商私有格式解析器**与**指纹级（二级"指纹+模型+时间"）匹配**，
> 以及前端页与导出接入（follow-up）；另有两项**按实现订正/披露**（#1289，2026-11-16）：
> ① 下文「端点契约」段的字段集**已被实现取代，以 api-contract §5.27 为准**（§5.27 与
> `database-schema.md` 的 `reconciliation_reports` 是唯一事实来源）——实现新增了
> `lineErrorCount/uploadSha256/uploadBytes/status`，并把草案的 `amountDiffMicros` 落地为
> **十进制字符串 `amountDiff`**（不是微单位整数）；② 第 1 级承诺的**金额容差（±0.5% 或 <0.01 币种差异）
> 当时未实现**（#1289 披露）；**2026-11-20 更新（#715）：金额容差已实现**——见「匹配规则」段
> 第 1 条内的口径说明。
> 关联：usage-accounting §11（四级匹配）、api-contract §5.27/§6（端点与异步任务形态）、
> F20（adjustment 追加机制，依赖本稿差异输出）、F23（可对账等级标记）。

## 目标与边界
- 目标：定义「官方账单 → 本地 usage_event」差异对账的**端到端契约**：上传格式（canonical）、
  匹配规则、报告输出；让 F20/F23 与 UI 可以并行准备。
- 边界：本稿不定义任何供应商私有格式的解析规则（等样本）；不写 usage_event；结果只读可审计；
  红线（不存正文等）全适用。

## Canonical 账单行（JSONL v0，逐行一条计费记录）
字段（全部 camelCase；金额以整数微单位或 decimal string + currency，不用浮点）：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `provider_request_id` | string | 条件 | 上游请求 ID（chatcmpl-…/request_…）；无则走二级匹配 |
| `occurred_at` | string(UTC RFC3339) | 是 | 官方计费时间 |
| `model_id` | string | 条件 | 官方模型标识（二级匹配用） |
| `provider_product_code` | string | 条件 | 供应商产品（与本地 provider_products.product_code 对齐用） |
| `input_tokens` / `output_tokens` | int | 条件 | 三级匹配用 |
| `cache_read_tokens` | int | 否 | 缓存读 token（若账单单列） |
| `amount` | decimal string | 是 | 账单金额（原币种） |
| `currency` | string(ISO 4217) | 是 | 币种（默认 USD/CNY 由导入请求指定） |
| `status` | string | 否 | 官方状态（success/error/…），非 success 行只参与四态计数 |
| `provider_row_ref` | string（最长 256 字符） | 否 | 账单原始行号/ID，报告回溯用；超长按码点截断到 256 并记一条 `FIELD_TOO_LONG` 行错误，所在行仍参与四态计数 |

上传文件 = UTF-8 JSONL（逐行一个对象）；`.gz` 可选。首行不允许 BOM/元数据行（元数据放请求参数）。

请求参数里的 `providerCode` 取 `provider_products.product_code`（供应商*产品*码，如 `tencent-coding-plan`），
**不是 `providers.slug`**；同请求另有 `currency`（ISO-4217）与 `windowFrom` / `windowTo`（UTC RFC3339）。

## 匹配规则（usage-accounting §11，落实到引擎）
对每行账单记录，按优先级取本地 `usage_event`（同租户）：
1. **request ID 精确**：`provider_request_id` 等值（usage_event 有唯一 (tenant, provider_request_id)
   索引）。命中即 MATCHED。
   **金额容差（±0.5% 或 ≤0.01 币种差异）已实现（#715，2026-11-20）**：命中 1–3 级后，
   `AmountTolerance.check` 用账单 `amount` 对本地冻结成本 `usage_event.base_cost_amount`
   （V66；币种取 `price_currency`，V64）做比较，结果落在明细行的 `detail.amountCheck`
   = `OK` / `OUT_OF_TOLERANCE` / `UNCOMPARABLE`。**它只是标记，不改判决**——超容差的行
   仍计 MATCHED（改判决会波及 V42 的四态 CHECK、API 过滤与前端枚举，属另一件事）。
   `UNCOMPARABLE` 的三种来源：本地未定价（`base_cost_amount` 为 NULL，V66 明确 NULL ≠ 0）、
   两侧币种不同或任一为空、账单 `amount` 不是十进制字面量（不抛异常、不中断整份报告）。
   币种比较忽略大小写；**任一为空按 UNCOMPARABLE**（保守口径：未知币种不能证明是同一币种）。
   容差 = `max(|账单金额| × 0.005, 0.01)`，`BigDecimal` 精确比较，边界值算 OK。
   引擎的 `Report.amountMismatch` 是 `OUT_OF_TOLERANCE` 行数（进程内聚合，供测试与后续报表使用）；
   **它不落库、也不出现在端点响应里**——`reconciliation_reports` 没有对应列，新增列需 migration，
   本批不做；API 可见面是每行的 `detail.amountCheck`。**`amountDiff` 语义不变**
   （仍是 UNMATCHED_PROVIDER 金额之和，见「端点契约」段的实现说明）。
2. **指纹 + 模型 + 时间**：真实凭证指纹（本地有）∩ model_id ∩ `occurred_at` 精确秒 ±60s，
   唯一候选即 MATCHED（低置信，报告中标记 `matchedBy: fingerprint+model+time`）。
3. **Token/状态/费用组合**：input/output（±cache）全等且唯一候选 → MATCHED（标记 level2）。
   账单行未单列 `cache_read_tokens`（缺省/null）时仅比对 input/output；单列时须与本地缓存读
   全等（#625：此前 null 与本地 0 恒不等，未单列缓存的账单行三级永不命中）。
4. **聚合时间窗**：以上均不中的按 `(provider_product_code, occurred_at 的 5 分钟桶)` 聚合，
   与本地同桶汇总比较 → 桶级 PARTIAL（仅报告，不落逐行结论）。

结论四态：`MATCHED`（1–3 级，附 matchedBy）、`PARTIAL`（4 级桶级）、
`UNMATCHED_PROVIDER`（账单行无本地对应）、`UNMATCHED_LOCAL`（窗口内本地 usage_event 无
账单对应——由引擎从本地侧反查得出，需 provider_request_id 非空子集，避免"未对账行"把
无 ID 的本地行全部误报）。

## 端点契约（**已交付——本段为历史稿，字段集以 api-contract §5.27 为准**）

> ⚠️ **#1289（2026-11-16）**：端点层（#334，V42）交付后，实现相对本段草案**改了字段名与单位、补了字段**，
> 以实现与 `api-contract.md` §5.27 为准。差异对照（草案 → 实现）：
>
> | 草案 | 实现（api-contract §5.27） | 差异 |
> |---|---|---|
> | `total` | `totalRows` | 改名 |
> | `partial` | `partialBuckets` | 改名 |
> | `amountDiffMicros` | `amountDiff` | **改名 + 单位不同**：实现是 `BigDecimal.toPlainString()` 的**十进制字符串**（原币种），不是微单位整数 |
> | （无） | `lineErrorCount` | 新增 |
> | （无） | `uploadSha256` / `uploadBytes` / `status` | 新增 |
>
> **`amountDiff` 的实现语义**（ReconciliationTypes.Report javadoc）：**UNMATCHED_PROVIDER 账单行金额之和**——
> 即「已出账但未归因到本地行」的缺口；本地行不带账单金额，所以它不是逐行金额差。
> 本稿 v0 曾把它描述为「已匹配行的金额校验差额」——**同名不同义，已废弃**，照草案读会把
> 归因缺口当成匹配差额。
>
> **#715（2026-11-20）补记**：已匹配行的金额校验以**独立字段**落地，不复用 `amountDiff`——
> 明细行 `detail.amountCheck`（`OK|OUT_OF_TOLERANCE|UNCOMPARABLE`）+ `detail.localAmount`；
> 引擎内的 `Report.amountMismatch` 不落库（见「匹配规则」段）。`amountDiff` 的上述语义**未改变**。
> 字段定义见 `api-contract.md` §5.27。
>
> 以下保留草案原文仅供追溯，**不得照此实现客户端**：

- `POST /api/v1/admin/reconciliations`（SYSTEM_ADMIN，multipart 或 JSONL body）
  params：`provider_code`（目录内枚举）、`windowFrom/windowTo`（校验 ≤31 天且覆盖账单范围；窗口为**半开区间
  `[windowFrom, windowTo)`**——`windowFrom` 含、`windowTo` 不含，边界行只归一份报告，与用量统计/导出同一约定）、
  `currency`；→ 202 `{id, status: PENDING}`；异步执行：解析→匹配→报告落盘（不落 usage）。
- `GET /api/v1/admin/reconciliations/{id}` → 元数据 + 汇总
  `{total, matched, partial, unmatchedProvider, unmatchedLocal, amountDiffMicros}`。
- `GET /api/v1/admin/reconciliations/{id}/rows?state=&cursor=` → 明细页（四态过滤，按行）。
- 导出沿用导出任务基建（CSV，含 reconcile-level 列 → F23 一次打通）。
- 审计：`RECONCILIATION_CREATED/RUNNING/SUCCEEDED/FAILED`（含上传文件摘要，不存正文）。

## 拍板点
1. canonical v0 字段集是否够（尤其金额单位与 cache token 是否需要）；
2. 四级匹配中 2/3 级的"唯一候选"严格性（宁缺毋滥默认=仅唯一候选，重名不裁决）；
3. 报告是否要跨账单文件累积历史（默认否：每次导入=一次独立对账报告，可再次导入同一
   账单幂等覆盖该窗口报告，不写历史表；F20 才引入 adjustment 持久化）。

## 验收（样本到位后）
- 用任一真实供应商导出样本（CSV/JSONL 皆可）做适配器 → canonical；引擎四级匹配正确率
  人工抽检 100%；差异报告四态与金额差可看可导出；幂等重跑；审计完整。
- 无样本阶段：本稿 + canonical 校验器 + 纯合成 fixture 的引擎单测可先行（合成样本显式
  标注 `synthetic`，不冒充官方）。
