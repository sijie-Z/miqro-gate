# ADR-0028：服务端工具调用的计价单位（per-call pricing）

- 日期：2026-11-27
- 状态：**Accepted（2026-11-27，所有者采纳）**——按 §4 分轮实施；第 1 轮（V83 schema + 按种类采集）已实现。
- 效力：修订计价模型（新增 `PER_CALL` 单位与两个按次维度）。不改变「默认不限流、不因预算阻断」（[ADR-0020](0020-quota-soft-landing.md)），也不改变透明代理边界（[ADR-0002](0002-transparent-proxy.md)）。
- 关联：V82 / PR #1541（`server_tool_calls` 采集，`develop @ 091e6938`，当时明确「只采集与持久化，不参与计价」）；V64 / #710（`usage_event` 冻结价格基座）；V79 / #1299 / #1498（`price_snapshot` 阶梯档位）；[ADR-0002](0002-transparent-proxy.md)（透明代理：只读上游 `usage` 事实，不改写请求）；[ADR-0020](0020-quota-soft-landing.md)（本 ADR 不引入任何硬限流或预算阻断）；`docs/database-schema.md` §`price_snapshot` / §`usage_event`；`docs/api-contract.md` §5.6c / §5.9。
- 触发事件：V82 已经把 `usage.server_tool_use` 的总次数留住，但列注释写着「不参与任何计价」，而且只留总和、不留种类。按次计费无法用「每百万 token」的单价表达；如果直接把它塞进 `unit_price`，这一列就开始说谎。这个决策必须在第一次真正按次收费之前定下来。
- 费率：**本 ADR 不预设任何具体金额**。按次费率由管理员在价格目录中手工录入（D7），后续轮次也不得把任何供应商报价硬编码进代码或文档。

---

## 1. 背景与现状

### 1.1 今天的计价模型只有一种单位：每百万 token

- `price_snapshot` 建在 V5：`token_type` 被 CHECK 限定为 `INPUT | OUTPUT | CACHE_READ | CACHE_CREATION`，`unit_price numeric(24,10)` 的列注释写死为「price per 1,000,000 tokens」（`backend/persistence-postgres/src/main/resources/db/migration/V5__cache_and_price_tables.sql:52-68`）。`source` 的 CHECK 是 `MANUAL | OFFICIAL | ESTIMATED`（同文件 `:61-62`）。
- 表上**没有 UNIQUE 约束**，只有查询索引。V79 加阶梯档位时重建了索引，所以它今天的实际定义是 `(provider_product_id, model_id, token_type, effective_from DESC, tier_from_tokens)`（`V79__price_snapshot_tiers.sql:32-54`；V79 还加了可空的 `tier_from_tokens` / `tier_to_tokens`）。本文凡说「按 (product, model, dimension) 取最新一行」，都指这套按 product/model/dimension 查找、再按生效时间与 `id` 破平的规则；阶梯价还会在生效时间之后按档位键选择。
- 取价规则分散在三处，且三处的 SQL 形态并不相同：
  - `PriceSnapshotSql.asOfUnitPrice`：`ps.model_id = <modelExpr>` **精确匹配**，`ORDER BY ps.effective_from DESC, ps.id DESC`（`backend/persistence-postgres/src/main/java/com/miqroera/miqrokey/persistence/repository/PriceSnapshotSql.java:36-40`）。生产调用点在 `UsageStatsRepositoryImpl` 的三个读取块：`aggregateUsage`（`:462-469`，经 `frozenOrAsOf` 包装）、`aggregateHits`（`:586-593`，直接调用 `asOfUnitPrice`）、`recordsSql` 的逐行明细投影（`:853-860`，经 `frozenOrAsOf` 包装）；往返测试在 `PriceSnapshotDeterminismTest.asOfHelperAgreesWithRepository`（`:157-176`）。
  - `PriceSnapshotRepositoryImpl.findLatestAt`：平坦价查询与阶梯价查询各一条；后者按「档位覆盖累计量」选行（`backend/persistence-postgres/src/main/java/com/miqroera/miqrokey/persistence/repository/PriceSnapshotRepositoryImpl.java:60-78`、`:81-115`）。
  - `UsagePriceBackfillService` 的 `SELECT_BATCH`：四个 `LEFT JOIN LATERAL` 内联了同一套取价规则，并带阶梯条件（`backend/control-plane-app/src/main/java/com/miqroera/miqrokey/controlplane/service/UsagePriceBackfillService.java:114-207`，取价 join 在 `:155-206`）。
  - 说明：`PriceSnapshotSql` 的类注释（`:5-21`）说「repository 的 point lookup、历史回填、成本聚合三处共用它」。按当前代码，生产调用点全部集中在 `UsageStatsRepositoryImpl` 的三个读取块（见上）；`PriceSnapshotRepositoryImpl` 与 `UsagePriceBackfillService` 各自内联了 SQL，往返测试也只对比平坦重载。**这是注释漂移，不是本文要修的东西，但实现轮必须把上面三处都改到**（见 D2）。
- 价格同步 `AdminPriceSyncService` 从公开价格源（OpenRouter 索引）拉价：源报价是 USD/token，换算成 CNY/1M 后**只写四个 token 维度**（`AdminPriceSyncService.java:61`、`:150-170`、`:192-199`），写路径是 append-only 的 `insert`（`:174`），不是原地更新或删除。手动触发会以更新的 OFFICIAL 行覆盖同键人工价的「最新值」；定时触发保留人工价并报 conflict（`:44-56`、`:159-167`）。响应里的 `source` 明写 `openrouter`（`:222`）。
- `usage_event` 已经冻结每一维的价格：`price_input` / `price_output` / `price_cache_read` / `price_cache_creation`，外加 `price_currency`、`price_effective_from`、`price_source`、`price_status`（`V64__usage_event_price_snapshot.sql:35-64`）。状态语义是：`NULL` 未评估；`COMPLETE`；`PARTIAL`；`UNAVAILABLE`（同文件 `:16-22`、`:58-61`）。
- 状态判定规则在 `UsagePriceBackfillService.classify`（方法 `:552-569`，Javadoc `:544-551`）：**只统计「该行实际带量」的维度**（`carriesTokens`，`:571-574`）；参与维度全部有价（或没有参与维度）→ `COMPLETE`，部分有价 → `PARTIAL`，有参与维度但一个都没价 → `UNAVAILABLE`。`:216-219` 的注释把这条规则的原因写死：没有 cache_creation token 的行，即使目录里没有 cache_creation 价，也是 `COMPLETE`。
- 回填有三趟，不是一趟（`UsagePriceBackfillService.backfill`，`:362-406`）：
  1. **盖章**：只选 `price_status IS NULL` 的行（`:114-143` 的 `targets`，`:140`），写冻结价格、状态与 `base_cost_amount`（`UPDATE_ROW`，`:227-234`，更新条件也带 `price_status IS NULL`）。
  2. **重判**（#777）：扫已盖章行，**只改 `price_status`**，不改价格列、不改金额（`RECLASSIFY_BATCH`，`:312-327`；`RECLASSIFY_ROW`，`:342-346`；`reclassifyStampedRows`，`:429-456`）。`docs/api-contract.md:735-738` 明确写了它取代「已定状态的行永不重评」：**标签是派生，金额是事实**。
  3. **补金额**（#771）：只给「已盖章且状态为 `COMPLETE` / `PARTIAL`、`base_cost_amount` 为 NULL」的行从该行已冻结的 `price_*` 列补金额，不查价目、不改状态（`SELECT_BASE_COST_BATCH`，`:256-274`，状态过滤在 `:266`；`FILL_BASE_COST`，`:287-291`；`UNAVAILABLE` 行被按状态排除）。
- `baseCost` 把四个维度的 `tokens × unit_price` 相加，最后统一调用一次 `UsageStatsAggregator.dividePerMillion`（`UsagePriceBackfillService.java:588-601`；`UsageStatsAggregator.java:75-77`）。读取侧的 `CostParts` 也是四个 token 部分，且承诺「部分之和恰好等于总额」（`UsageStatsAggregator.java:289-302`）。
- V82 给 `usage_event` 与 `request_usage_records` 各加了可空的 `server_tool_calls`（`V82__usage_server_tool_calls.sql:21-29`）。口径是 `usage.server_tool_use` 下**所有数值字段之和**，非数值忽略；对象缺失是 `NULL`，明确报告 0 才是 `0`。两个解析入口都这么实现：SSE/非流式共用的 `SseUsageObserver.serverToolCalls`（`backend/gateway-app/src/main/java/com/miqroera/miqrokey/gateway/proxy/SseUsageObserver.java:434-462`）与 provider 侧的 `TokenUsageParser.serverToolCalls`（`backend/provider-adapters/src/main/java/com/miqroera/miqrokey/adapters/common/TokenUsageParser.java:150-170`）。V82 的列注释与 `docs/database-schema.md:220` 都明写：**只观察，不参与计价**。

### 1.2 缺口

1. **没有「按次」这个单位**：`unit_price` 的语义被写死为每 1M token。把按次价乘以 1,000,000 再存进去，列是「对」的算术，但所有读它的人都会读出荒谬数字；不改乘法则列本身在说谎。
2. **只有总和，没有种类**：`web_search` 与 `web_fetch` 可以不同价。只留总和，永远无法对不同种类用不同价；把总和乘一个价，就是拿不认识的那部分事实拍脑袋。
3. **未定价会被读成免费**：如果按次次数 > 0 却没有价，而状态仍是 `COMPLETE`、金额里没有这部分，报表会把「不知道」显示成零成本。V64 的全部设计就是为了避免这件事。
4. **一行只有一个币种**：`usage_event.price_currency` 只有一列（V64:40）。如果同一行的 token 价是按 CNY 录的、按次价是按 USD 录的，这一行没有诚实的单一币种可写。
5. **本仓库的同步客户端只解析 token 报价**：`SourceModelPrice` 只建模 `promptPerToken` / `completionPerToken` / `cacheReadPerToken` / `cacheWritePerToken`，`OpenRouterPriceSourceClient` 只解析这四个字段。让同步碰按次价，只能靠推测或换算，二者都会把「猜」写成 `OFFICIAL`。

---

## 2. 决策

### D1. 显式计价单位：`price_snapshot.price_unit ∈ {PER_MILLION_TOKENS, PER_CALL}`

**选了什么**

- V83 给 `price_snapshot` 加 `price_unit varchar(32) NOT NULL DEFAULT 'PER_MILLION_TOKENS'`，CHECK 限定两个值。存量行由默认值覆盖，语义零变化。
- 单位与维度必须匹配：`INPUT / OUTPUT / CACHE_READ / CACHE_CREATION` 只能是 `PER_MILLION_TOKENS`；`WEB_SEARCH_CALL / WEB_FETCH_CALL` 只能是 `PER_CALL`。用 CHECK（或等价的写入校验）把这对关系钉死，禁止「按次维度配每百万 token 单位」这类自相矛盾的行。本期按次价是产品级：`PER_CALL` 行必须是 `model_id='*'`，`PER_MILLION_TOKENS` 行必须写具体模型。V83 用两条 CHECK 钉死双向关系：`model_id <> '*' OR price_unit = 'PER_CALL'`（通配 ⇒ 按次）与 `price_unit <> 'PER_CALL' OR model_id = '*'`（按次 ⇒ 通配）。
- `PER_CALL` 行首版**必须是不带档位的平坦价**（`tier_from_tokens` / `tier_to_tokens` 均为 NULL）。阶梯档位按 token 累计量选档（V79 / #1498），对「次数」没有定义；按调用量做阶梯是另一个决策，本 ADR 不做。
- API 层：创建请求不接受客户端自填的 `priceUnit`，由服务端按 `priceDimension` 推导；查询视图返回 `priceUnit`，让 UI / SQL 直接看见单位。这样不存在「维度和单位各说各话」的输入组合。

**为什么**

- 「这笔钱是每次多少元」与「每百万 token 多少元」是两个量纲。单位是价格事实的一部分，必须落在数据里，而不是靠读代码的人记得。
- 把单位写进列后，SQL、导出、管理页和审计都能直接读出诚实的数字；以后再加新单位（例如按分钟）也有位置，不用再次改语义。

**否掉了什么**

- **把按次价乘以 1,000,000 存进 `unit_price`**：列会持续说谎；管理页会显示 1,000,000 倍的数字；任何按「每 1M token」写的查询/报表都会在无人察觉时算错。否决。
- **只在代码里区分，不加列**：SQL、导出、外部读库的人仍然只能靠约定；一旦有人直接查表就会误读。否决。
- **允许 `PER_CALL` 带阶梯档位**：V79 的选档依据是 token 累计量，按次维度没有这个量；硬套会选错档或永远选不到。否决，留作未来 ADR。

### D2. 产品级通配模型：`model_id = '*'`

**选了什么**

- 按次价格是**产品级**而不是模型级：一个 `price_dimension = 'WEB_SEARCH_CALL'` 的行可以写 `model_id = '*'`，表示「该产品下所有模型」。`model_id` 仍是 `NOT NULL varchar(128)`（V5:55），`'*'` 只是一个保留字面量。本期按次价只允许产品级通配行：`PER_CALL` ⇒ `model_id='*'`；**不存在模型级按次行**。token 维度仍必须写具体模型，且不允许通配（见 D1）。
- 取价查询的改动分两类：`PriceSnapshotSql`（按次维度也会走它）与 `PriceSnapshotRepositoryImpl.findLatestAt` 的**平坦重载**把 `model_id = <model>` 改为 `model_id IN (<model>, '*')`，并把排序改为**精确匹配优先**：`(ps.model_id = <model>) DESC` 放在最前面，其后保持 `effective_from DESC, id DESC`。阶梯重载只服务 token 维度，而本期 token 维度不允许通配（D1），所以它保持既有「档位覆盖累计量」的过滤与排序不变，避免为一个不可达的分支改语义。
- 回填侧同理：既有四个 token 维度的 LATERAL join 不需要通配；**新增的按次维度 join** 才使用 `IN (<model>, '*')` 与精确优先排序。
- 精确命中永远压过通配，即使通配行更晚生效。**注意：本期约束让这条优先级对现有数据是空操作**——按次维度只有通配行（D1 禁止模型级按次行），token 维度没有通配行（D1 禁止 token 通配）。保留这条排序是为了让共享取价表达式在将来放开某一侧时仍有确定行为，不是暗示现在可以录入模型级按次价。同精度下的胜负仍按既有 `effective_from` / `id` 决出。

**为什么**

- 产品级价格只该存在一行。按模型复制 N 行会漂移：目录新增模型时忘了复制、两个模型的生效时间不一致、改价只改了一半——每一种都会让某个模型静默地按错价，或落到未定价（`PARTIAL`/`UNAVAILABLE`，见 D5）。前者是算错钱，后者是账不完整；两者都不是可接受的默认。
- 保留精确优先是为了未来放开某一侧时，让通配仍然只是「默认值」而不是「覆盖值」，符合管理员的直觉；本期它不改变任何实际取价结果（见上）。

**否掉了什么**

- **按模型复制 N 行**：维护面随模型数增长，且模型目录是动态的（`model_catalog` 的 ACTIVE 行会变）；任何一次遗漏都是静默错价。否决。
- **用 `model_id = NULL` 当通配**：`model_id` 现在是 `NOT NULL`；更根本的是，SQL 里 `NULL = NULL` 不是真，`WHERE model_id = :model` 永远匹配不到通配行，必须把每一处取价都改写成 `IS NULL`。当前表没有 UNIQUE 约束（§1.1），若未来加唯一约束，NULL 的去重语义也会更复杂；无论哪种情况，「同一产品的通配价只有一条最新行」都需要一条可稳定选出的规则，NULL 哨兵会让它更难写对。否决，用 `'*'`。

**必须同步改的取价点（实现轮照单核对）**

- `PriceSnapshotSql.asOfUnitPrice`（成本聚合与逐行明细读取的 as-of 回退）——第一处。
- `PriceSnapshotRepositoryImpl.findLatestAt` 的**平坦重载**（`:60-78`）——第二处。既有往返测试 `PriceSnapshotDeterminismTest.asOfHelperAgreesWithRepository` 只覆盖 4 参数平坦重载（`:157-176`，仓库调用在 `:171`）；5 参数阶梯重载只在 `PriceSnapshotTierLookupTest:100` 被测试，且**不比对** `PriceSnapshotSql`。因此实现轮必须扩展平坦往返测试，覆盖「按次通配行能被取到」「token 精确行语义不变」「同精度按 `id` 破平」；**不要构造「精确 vs 通配」竞争**——双向 CHECK 不允许同一维度同时存在精确行与通配行，精确优先是共享表达式的确定性规则，当前 schema 下不可达，未来放开某一侧再补该测试。阶梯重载保持既有 `PriceSnapshotTierLookupTest` 全绿即可，不能假定既有测试已经覆盖两者。
- `UsagePriceBackfillService` 的按次维度 LATERAL join（`SELECT_BATCH`，在既有 `:155-206` 的四个 token join 之外新增）——回填自己的 SQL，不在 `PriceSnapshotSql` 里，漏改会让历史回填与实时读取用两套优先级。既有四个 token join 不需要通配。
- `MePlazaService.priceOf`（`MePlazaService.java:200-211`）目前按 `(product, model, dimension)` 精确查 map；如果广场要展示按次价，必须回退到 `'*'`。首版也可以选择不在广场展示按次价，但实现轮必须显式决定，不能装作它自动生效。
- `findAllLatestAt`（`PriceSnapshotRepositoryImpl.java:118-145`）会把通配行作为 `model_id = '*'` 列出；管理页与同步的 latest map（`AdminPriceSyncService.java:122-124`）会看到它。UI 必须把它显示成「所有模型」；同步只按四个 token 维度取键，不会误用按次行。

**索引与规模**：现有索引以 `(provider_product_id, model_id, ...)` 开头，`model_id IN (model, '*')` 仍可用来过滤；单租户目录只有数十个产品，`(model_id = ...) DESC` 这个排序表达式不需要额外索引。

### D3. 维度改名：`token_type` → `price_dimension`，并增加两个按次维度

**选了什么**

- V83 把 `price_snapshot.token_type` 重命名为 `price_dimension`，CHECK 扩展为 `INPUT | OUTPUT | CACHE_READ | CACHE_CREATION | WEB_SEARCH_CALL | WEB_FETCH_CALL`。`source` 的取值不变。
- Java 侧 `PriceTokenType` 相应改名为 `PriceDimension`（文件与类型一起改），四个 token 值不变，新增 `WEB_SEARCH_CALL` / `WEB_FETCH_CALL`。
- API 字段 `tokenType` → `priceDimension`：`PriceSnapshotView`、`PriceCreateRequest`、`AdminPriceController`、`AdminPriceService`、审计摘要里的字段名、`AdminPriceSyncService` 同步冲突响应里的 `tokenType` 键（`:163`）、`docs/api-contract.md` §5.9（含同步响应的 `conflicts` schema，`:792`）、生成的 OpenAPI，以及前端 `frontend/src/api/index.ts:516`、`frontend/src/types/generated.ts:3776-3795`、`frontend/src/views/next/NextPricesView.vue:30-35,52,104-109` 的硬编码四维列表与标签。同步冲突响应是 Java 字符串字面量，TypeScript `typecheck` 不会打红，必须靠 grep/测试兜底。
- 同一 PR 内一次做完，不留双字段兼容层。

**为什么**

- 一个能存 `WEB_SEARCH_CALL` 却叫 `token_type` 的列，会在未来每一次查询、导出和新人阅读时误导人。现在改是机械改动；按次数据一旦落库再改，就要同时迁移数据与所有读路径。
- 字段名与值域一起改，TypeScript 的 `typecheck` 会把前端所有旧字段引用打红，比靠 grep 找漏更可靠。

**否掉了什么**

- **保留 `token_type` 名字，只扩值域**：列名与内容长期不一致；`token_type = 'WEB_SEARCH_CALL'` 会变成永久的技术债。否决。
- **新增一列 `price_dimension` 与旧列并存**：两个事实来源，CHECK 要维护两份，读写要决定听谁的。否决。
- **新开一张按次价格表**：取价、通配、梯度和「最新一行」逻辑都要复制一遍，且成本聚合要查两张表。否决；一张维度键控的表加一个维度值更简单。

**兼容性**：`/api/v1/admin/prices` 是管理端接口，控制面与前端同包发布；未发现仓库内的外部消费者依赖该字段。字段改名仍是破坏性变更，发布说明必须写明；本 ADR 不提供旧字段别名。

### D4. 按工具种类采集，同时保留总和

**选了什么**

- V83 给 `usage_event` 与 `request_usage_records` 各加 `web_search_calls bigint`、`web_fetch_calls bigint`，**保留** V82 的 `server_tool_calls` 作为总和。
- 列语义沿用 V82：可空、无默认值；`NULL` = 上游没上报，`0` = 上游明确报告 0。单字段缺失也按这个口径：对象存在但只报告了 `web_search_requests` 时，`web_fetch_calls` 是 NULL（未报告），不是 0；测试要覆盖「对象存在但只含一个字段」的情形。网关解析：`usage.server_tool_use.web_search_requests` → `web_search_calls`，`web_fetch_requests` → `web_fetch_calls`；总和仍按「所有数值字段之和」计算，非数值忽略。两个解析入口（`SseUsageObserver.parseUsageJson` 路径与 `TokenUsageParser`）都要同时产出「分种类」和「总和」。
- 传递链：`TokenBucket`、SSE 观察记录、SPI `UsageObservation` 各加两个分量。新计数器必须走既有 `TokenBucket.coalesce` 规则而不是朴素「非空覆盖」：后帧为 NULL 保留前值；后帧是字面 0 且前值已观察为正时也保留前值（`message_start` 的占位 0 不能清掉累计正数）；其余情况取后帧（`TokenBucket.java:106-114`）。因此 Anthropic 的累计计数取末帧（占位 0 例外，见前一句），不把多帧相加（`TokenBucketTest.java:65-92`、`SseUsageObserverTest.java:255-272`）。
- 落库：`PostgresUsageEventWriter` 的三条写路径都要带上新列：`usage_event` 的 INSERT 是 `ON CONFLICT DO NOTHING`（`PostgresUsageEventWriter.java:130-148`）；`request_usage_records` 的 start INSERT 也是 `DO NOTHING`（`:278-295`），只有 completed INSERT 是 `DO UPDATE`（`:328-366`）。不要把「三张写入 SQL」简化成一句「两表 upsert」。

**为什么**

- 不同工具种类可以不同价；只有总和无法定价。
- 总和是**完整性见证**：`server_tool_calls > web_search_calls + web_fetch_calls` 说明出现了我们不认识的工具种类。这个差额必须显式暴露出来（D5），而不是按某个已知价拍脑袋计掉。
- 保留总和也让「分种类之和 ≤ 总和」成为可断言的一致性检查。

**否掉了什么**

- **只留总和**：永远无法对不同种类用不同价；未来每加一种工具都要再改一次表。否决。
- **只留分种类、删掉总和**：失去「有没有不认识的种类」的见证；供应商以后新增一个计数器，我们会静默漏计。否决。
- **用总和减去已知种类，反推未知种类并按某个价计价**：反推出来的差额没有价格事实支撑，等价于编价。否决；差额只能作为「未定价」暴露。

**已知且不可逆的损失**：V82 之前与 V82 当时写入的行只有 `server_tool_calls` 总和，没有分种类计数；这些行**无法再拆分**成 web search / web fetch，也无法事后补采。这是先采集总和时就已经付出的代价，本 ADR 只把它写明，不假装能修复。V83 之后的行才具备分种类事实。

### D5. 未定价不等于免费：按次维度进入状态判定与 `PricingGap`

**选了什么**

- 把 `DIMENSIONS`（`UsagePriceBackfillService.java:223-225`）从四个 token 维度扩展为六个：（price 列，数量列）增加 `price_web_search_call`/`web_search_calls` 与 `price_web_fetch_call`/`web_fetch_calls`。
- 参与判定的规则沿用既有 `:216-219` 的口径：**数量为 0 或 NULL 的维度不参与**。这里的 NULL 不是「0」，而是「上游没报告」：既不能证明用过，也没有可用的价格事实，按 V82 的语义不作为「已发生」参与；真正的见证是 `server_tool_calls`，它 > 0 时下面的残差会参与。某行 `web_search_calls > 0` 但没有 `price_web_search_call` → 该维度参与且未定价 → 该行至少 `PARTIAL`；如果其他参与维度也都没价，则为 `UNAVAILABLE`。绝不把缺失价写成 0。
- 未知种类差额：`residual = max(server_tool_calls - COALESCE(web_search_calls, 0) - COALESCE(web_fetch_calls, 0), 0)`，但 `server_tool_calls IS NULL` 时**没有完整性见证**，残差不参与（既不是 0，也不是「已发生」）；`server_tool_calls = 0` 时残差为 0；若分种类之和反而大于总和（数据不应出现），按 0 截断并在实现中防御。`residual > 0` 时，它是一个「参与但永远没有已知价」的未定价维度：该行不能是 `COMPLETE`，至少 `PARTIAL`；若没有其他可定价维度，则 `UNAVAILABLE`。V82 时代的历史行若 `server_tool_calls > 0` 而分种类为 NULL，`residual` 就等于总和——它们会被诚实地标成未定价，而不是按某个价猜掉。
- `PricingGap`（`UsageStatsAggregator.java:113-154`）增加三个按次未定价字段：`unpricedWebSearchCalls`、`unpricedWebFetchCalls`、`unknownToolCalls`（残差）。`UsageStatsRepositoryImpl.unpricedColumns`（`:374-406`）相应扩展 `anyUnpriced` **与** `anyPriced` 判定及返回列：只加前者会把「一种按次维度已定价、另一种未定价且 token 为空」的行误算进 `unavailable_events`，把组状态从 `PARTIAL` 误推到 `UNAVAILABLE`。分组 `pricingStatus()`（`UsageStatsAggregator.java:495-505`）继续由 `unpricedEvents` 驱动，因此带未定价按次用量的行会自动把组状态推到 `PARTIAL`/`UNAVAILABLE`。
- `usage_missing` 的老规则不变：它为 true 时四个 token 维度按「未定价」参与（`unpricedColumns:381-389`），不会被按次字段洗成 `COMPLETE`。按次字段只在 `web_search_calls` / `web_fetch_calls` > 0 时参与；`usage_missing=true` 且按次计数为 NULL 时，不凭空造出工具调用次数，但组级 `PricingGap` / `pricingStatus` 已按未定价计入。若 token 未知、按次已定价，组状态可以是 `PARTIAL`（部分已知、部分未知），这比 `COMPLETE` 或 `UNAVAILABLE` 都更准确。测试要覆盖 `usage_missing=true` 且按次计数为 NULL 的行。注意行级/组级分工：行级 `price_status` 仍由 `classify`（`:552-569`）决定，它不看 `usage_missing`；`usage_missing` 的未定价由组级 `unpricedColumns` / `PricingGap` 表达。若要让行级也体现 `usage_missing`，那是另一个行为变更，不在本 ADR。
- 重判通道（#777）负责让已盖章行跟上新判据：它只改 `price_status`，不动冻结价格与金额（§1.1 第 2 趟）。因此，历史行只要真的用过服务端工具且未定价，会在下次回填/调和时被纠正为 `PARTIAL`/`UNAVAILABLE`；从不使用服务端工具的行不受影响。

**为什么**

- 这正是 V64 的核心纪律：`UNAVAILABLE` 与「单价 0」不是同一件事。按次调用如果没价却仍报 `COMPLETE`，等于把「不知道」伪装成「免费」。
- 总和作为见证只有在它能影响状态时才有意义；否则 `server_tool_calls` 只是一列没人敢用的数字。

**否掉了什么**

- **缺失按次价按 0 计**：静默低估成本，且 `base_cost_amount` 会把未知写成「已定价」的 0。否决。
- **保持 `COMPLETE`，只在 UI 上提示「按次未定价」**：API、导出、对账拿到的仍是「完整」标签；告警与预算读数也会把它当成完整金额。否决。
- **为未知种类猜一个价**：没有价格事实；任何猜测都会污染审计。否决。

### D6. 单币种不变量：同一行参与计价的维度必须同币种

**选了什么**

- 不变量：一条 `usage_event` 行里，所有「参与计价且已定价」的维度必须使用同一币种，因为该行只有一列 `price_currency`（V64:40）。
- 回填/汇总取价时必须**显式比较**各参与维度的币种。当前 `UsagePriceBackfillService.java:150` 用 `COALESCE(i.currency, o.currency, cr.currency, cc.currency)` 直接取第一个非空值——这是在「假定它们相同」，而不是验证。实现轮改为：收集实际选中的币种；若出现两个及以上不同的非空币种，该行标 `UNAVAILABLE`，**不冻结任何价格列、不写 `price_currency`**（行上仍是 NULL，表示「无法计价」），并通过回填结果计数与 `PricingGap` 的 `unavailable` 口径暴露。绝不按任何汇率折算。
- 管理员录入校验点（`POST /api/v1/admin/prices`，`AdminPriceService.create`，`:43-60`）：新行的币种必须与**同一产品当前生效、会与它共同参与计价**的价目行一致。具体比较集：非通配行 = 同产品同 `model_id` 的全部生效维度 + 该产品的生效通配（`model_id='*'`）行；通配行 = 该产品全部生效行。比较集中出现不同币种就返回 `400 PARAM_INVALID`，错误信息指明冲突的产品/币种。现状要说准：`AdminPriceController.PriceCreateRequest` 对 `currency` 只做 `@NotBlank @Size(max=8)`（`AdminPriceController.java:85`）；`AdminPriceService.create` 不做币种一致性校验；`PriceSnapshotRepositoryImpl.insert` 总是显式写 `currency`（`:39-55`），所以 V5 的 `DEFAULT 'CNY'` 在这条写路径上不生效。V83 补的是**一致性校验**，不是非空校验。单行 API 因此无法完成「整产品换币」；换币需要一次性的批量/迁移操作，明确不在本次范围（§5）。
- 同步边界校验：`AdminPriceSyncService` 固定写 `CNY`（`CURRENCY_CNY`，`:62`）。如果某产品当前生效的价目中**有任何一行不是 CNY**，同步**不得**再写 CNY 行制造混币种；应跳过该产品并计入冲突/跳过报告（具体字段名在实现轮定，但必须显式可见）。这里的「当前生效」= 对每个 (product, model, dimension) 取 `effective_from <= now()` 的最新一行（与 `findAllLatestAt` 的 map 一致），不是该产品的全部历史行。
- 展示侧同样不得猜：`MePlazaService.currencyOf`（`:217-227`）现在取第一个非空币种；混币种时应显示「无法确定」而不是随便挑一个。

**为什么**

- schema 只能存一个币种列；目前**没有任何约束**保证各维度同币种。混币种时，任何单一数字都只能靠静默换算或静默丢弃得到，两者都改变事实。
- 现在就能在录入时挡住，比事后从报表里发现「这行到底是人民币还是美元」便宜得多。

**否掉了什么**

- **按某个汇率自动换算**：汇率来源、时点、审计口径都没有授权；换出来的金额不是供应商账单事实。否决（也列入 §5 不在本次范围）。
- **取第一个非空币种继续算**：这正是当前 `COALESCE` 的行为，会把混币种伪装成单币种。否决。
- **给每个维度加一列币种**：能表达混币种，但会重构价格基座与所有成本路径；本 ADR 的目标是「不允许混币种」，不是「支持混币种」。否决。

### D7. 同步与手工的边界：同步永不写按次价

**选了什么**

- `AdminPriceSyncService` 只写 `PER_MILLION_TOKENS` 的四个 token 维度。它**永不写入、也永不覆盖或删除** `PER_CALL` 行；按次价只能由管理员手工录入，且 `source` 必须是 `MANUAL`。
- 代码层把允许清单写死：`perTokenPrices`（`:192-199`）目前显式映射四个 token 维度；实现轮保持这个显式清单，并加测试断言「同步写出的每一行 `price_unit = PER_MILLION_TOKENS` 且 `price_dimension` ∈ 四个 token 值」。
- 服务层校验：`POST /admin/prices` 对按次维度拒绝 `OFFICIAL` / `ESTIMATED`，只接受 `MANUAL`。现状要说准：`AdminPriceController.PriceCreateRequest` 对 `source` 只做 `@NotBlank @Size(max=32)`（`AdminPriceController.java:87`），DB CHECK 只枚举 `MANUAL | OFFICIAL | ESTIMATED`；服务层不校验 `source` 与维度的关系（允许 OFFICIAL/ESTIMATED 配按次维度）。V83 补齐这条关系校验，并加 DB CHECK `(price_unit <> 'PER_CALL' OR source = 'MANUAL')`，让直接写库也无法把 `PER_CALL` 标成 OFFICIAL/ESTIMATED。这个 CHECK 约束的是 `source` 标签，不证明操作者一定是管理员；操作者身份由管理 API 的鉴权与审计负责。
- 现有的手动/定时语义不变：手动同步可以追加更新的 OFFICIAL token 行来盖过同键人工 token 价；定时同步保留人工 token 价并报 conflict（`:44-56`、`:159-167`）。两者都不会碰到按次维度，因为键里的 `price_dimension` 不同。写路径仍是 append-only，没有删除或原地更新（`:174`）。

**为什么**

- 本仓库的同步客户端只建模/解析 token 报价，没有按次报价。让同步碰按次价，只能靠「用一个 token 价推算」或「把某次报价当按次价」，这两种都是猜测，而 `source = OFFICIAL` 会把猜测写成官方事实。
- 按次价是产品级人工决策（可能含合同价），不该被无人值守任务覆盖。

**否掉了什么**

- **让同步按某个系数从 token 价推算按次价**：没有依据，且会随 token 价波动。否决。
- **允许 `ESTIMATED` 按次价**：本仓库没有按次估算器；`ESTIMATED` 会让人以为有计算依据。首版只允许 `MANUAL`，未来若有估算器再开 ADR。否决。
- **同步时删除旧的按次行以「保持一致」**：价格快照是 append-only 的历史事实，删除会破坏回放。否决。

### D8. 冻结与回填：新增两列冻结价，维度扩展，价格与金额永不改写

**选了什么**

- V83 给 `usage_event` 加 `price_web_search_call numeric(24,10)`、`price_web_fetch_call numeric(24,10)`，与 V64 的四列同量纲规则（token 维度是每 1M token；按次维度是每次）。行级 `price_effective_from` / `price_source` 沿用既有 `COALESCE` 摘要语义（第一个非空），不新增按维度的 source/effective 列；每一维的权威事实是各自的冻结价格列，行级元数据只是摘要。
- `DIMENSIONS` 扩展到六个；`classify` 的参与规则与 `baseCost` 的求和都按维度单位计算：
  - token 维度：`count × unit_price`，最后统一 `/1,000,000`；
  - 按次维度：`calls × unit_price`，**不除 1,000,000**。
  `baseCost` 目前对 `DIMENSIONS` 里的全部维度乘积累加后只除一次（`:588-601`）。`DIMENSIONS` 扩到六维后如果仍只除一次，按次价会被无意除以一百万；实现轮必须改成分单位计算，再相加。
- 读取侧成本拆分同样要单位感知：`CostParts`（`UsageStatsAggregator.java:289-302`）现在只有四个 token 部分，且承诺「部分之和 = 总额」。本 ADR 决定把它扩成六个部分（四个 token + web search 按次 + web fetch 按次），`total()` 与 `gatewayObserved` / `upstreamPaid` 的严格对账保持不变；OpenAPI、用量 API 与前端展示随之更新。不能把按次成本混进任一 token 部分。
- 冻结不变式不变：**盖章只处理 `price_status IS NULL` 的行**（`:140`、`:227-234`）；已写下的 `price_*` 与 `base_cost_amount` **永不改写**。已盖章行可以被 #777 重判，但只改 `price_status`，不改价格、不动金额——`docs/api-contract.md:732-738` 已把这一点写死。
- 回填不猜价：某个维度查不到价时保持 NULL，行按 D5 落到 `PARTIAL`/`UNAVAILABLE`。

**为什么**

- 历史成本可重建是 V64/#710 的既定承诺：每行冻结「当时采用的价格」，而不是让读取方用今天的价目猜过去。
- 按次维度沿用同一套冻结语义，才不需要为「按次历史成本」再造第二套账。

**否掉了什么**

- **只在查询时按当前价目算按次成本，不冻结**：改一次价，历史报表金额就跟着变——这正是 V64 要消灭的行为。否决。
- **存一个「混合单价」把 token 与按次合成一个数**：无法审计、无法解释、无法对应到供应商账单的计价项。否决。
- **为了补齐按次价格去改写已盖章行**：会违反「价格是事实、只写一次」的既有不变式。否决。代价是：已盖章、**实际承载服务端工具调用**、且当时没有按次价的行，即使后来管理员补录了价，也**不会**被追溯定价，只会保持 `PARTIAL`/`UNAVAILABLE`；从未使用服务端工具的行状态不受影响，仍可 `COMPLETE`。这是冻结语义的已知代价，和今天 token 维度的行为一致。

---

## 3. 被否方案汇总

| 方案 | 否决理由 | 对应决策 |
|---|---|---|
| 按次价 × 1,000,000 塞进 `unit_price` | 列说谎；UI/SQL 读出荒谬数字；所有按每百万 token 写的查询静默算错 | D1 |
| 只加枚举值，不加 `price_unit` | 单位是价格事实的一部分；SQL/导出无法区分量纲 | D1 |
| 按模型复制 N 行按次价 | 目录动态变化，复制会漂移；漏一个模型就落到未定价（`PARTIAL`/`UNAVAILABLE`），或按错价 | D2 |
| `model_id = NULL` 当通配 | 列是 NOT NULL；NULL 等值比较匹配不到，每一处取价都要改写 | D2 |
| 保留 `token_type` 名字并扩值域 | 列名长期误导所有查询与读者 | D3 |
| 只保留 `server_tool_calls` 总和 | 无法按种类定价；未来加种类又要改表 | D4 |
| 只保留分种类、删掉总和 | 失去「有不认识的工具种类」的见证 | D4 |
| 按次无价按 0 计，状态保持 COMPLETE | 把「未知」伪装成「免费」；低估成本与预算读数 | D5 |
| 混币种时按汇率折算或取第一个币种 | 改变事实；汇率口径未授权；审计无法解释 | D6 |
| 让同步写/覆盖按次价 | 本仓库同步客户端只解析 token 报价；`OFFICIAL` 会变成猜测的标签 | D7 |
| 查询时现算按次成本，不冻结 | 改价会改写历史金额，违反 V64/#710 | D8 |

---

## 4. 迁移计划（未来实施轮，按顺序）

> 本文是 Proposed，以下步骤**都没有执行**。每一步只描述影响面与验证方式；实施轮必须按仓库的 Goal 协议单独开分支、先补测试。

### 第 1 步：V83 schema

- `price_snapshot`：加 `price_unit`（默认 `PER_MILLION_TOKENS`）+ 值域 CHECK（`price_unit IN ('PER_MILLION_TOKENS','PER_CALL')`）；`token_type` 重命名为 `price_dimension`；替换旧 CHECK（V5 的自动生成名，迁移前用 `\d price_snapshot` 确认）为六值 CHECK；加「单位与维度匹配」CHECK；加「按次维度必须平坦」CHECK；加**双向**通配 CHECK：`model_id <> '*' OR price_unit = 'PER_CALL'` 与 `price_unit <> 'PER_CALL' OR model_id = '*'`（按次 ⇔ 通配）；加「按次价只能 MANUAL」CHECK（`price_unit <> 'PER_CALL' OR source = 'MANUAL'`）。索引随列重命名自动更新，不需要重建；如实施时发现索引定义未跟随，再显式重建。
- `usage_event`：加 `web_search_calls`、`web_fetch_calls`、`price_web_search_call`、`price_web_fetch_call`，全部可空、无默认值，并写列注释（NULL = 未上报，0 = 明确报告 0；价格列不写 0）。
- `request_usage_records`：加 `web_search_calls`、`web_fetch_calls`。V82 的迁移注释记录了「分区表 `ADD COLUMN` 自动传播到现有分区」（`V82__usage_server_tool_calls.sql:17-18`）；这是注释级依据，实施时要在含分区的库上用 `\d+ request_usage_records` 验证子分区列确实存在。
- **影响面**：Flyway、`PriceSnapshot`/`PriceSnapshotView`、`PriceSnapshotRepositoryImpl` 的 INSERT/SELECT/row mapper、`PriceTokenType` 改名、所有 `token_type` SQL。
- **验证**：migration 在空库与含 V82 存量数据的库上都能跑；存量 `price_snapshot` 行全部读出 `PER_MILLION_TOKENS`；V5 的四个维度值仍通过新 CHECK；按次维度 + 每百万单位被拒绝；按次维度 + 档位被拒绝；`model_id='*'` + token 维度被拒绝；`model_id='*'` + `PER_MILLION_TOKENS` 被拒绝；`price_unit='PER_CALL'` + 具体模型被拒绝；`PER_CALL` + `source<>MANUAL` 被拒绝；token 维度 + `PER_CALL` 被拒绝；非法 `price_unit` 被拒绝。
- **迁移前审计**：V83 之前 `model_id` 只要求非空（`AdminPriceController.PriceCreateRequest` 的 `@Size(max=200)`，服务层不校验是否在 `model_catalog`），可能有人把 `'*'` 当字面模型名录入。先跑 `SELECT id, provider_product_id, model_id, token_type, source FROM price_snapshot WHERE model_id='*';`；若有结果，人工确认后改名（不要静默删除或改变含义），或先用 `NOT VALID` 加约束、清理后再 `VALIDATE CONSTRAINT`。

### 第 2 步：网关按种类采集（不影响计价）

- `TokenBucket` / `UsageObservation` / SSE 观察记录增加 `webSearchCalls`、`webFetchCalls`；`SseUsageObserver.serverToolCalls` 与 `TokenUsageParser.serverToolCalls` 拆成「按字段取两个计数 + 求和」；`PostgresUsageEventWriter` 的三条写路径都要带新列：`usage_event` INSERT（`ON CONFLICT DO NOTHING`，`:130-148`）、`request_usage_records` start INSERT（`DO NOTHING`，`:278-295`）、completed INSERT（`DO UPDATE`，`:328-366`）。
- **影响面**：gateway / provider-adapters / domain / queue-spi；热路径只增加内存字段，不查库、不阻塞。
- **验证**：缺失 `server_tool_use` 时两表三列均为 NULL；对象存在时逐字段：显式报告 0 的字段为 0，未报告的字段为 NULL（例如只含 `web_search_requests` 时，`web_fetch_calls` 为 NULL，不是 0）；`web_search_requests=1, web_fetch_requests=3` 时分别为 1、3、总和 4；多帧累计时取末帧（占位 0 例外）；`server_tool_calls >= web_search_calls + web_fetch_calls`；补「对象存在但只含一个字段」测试。

### 第 3 步：通配取价（读取路径）

- 按 D2 改 `PriceSnapshotSql`、`PriceSnapshotRepositoryImpl.findLatestAt` 平坦重载、回填新增的按次维度 LATERAL join；阶梯重载保持原样。扩 `PriceSnapshotDeterminismTest`：按次通配行能被取到、token 精确行语义不变、同精度按 `id` 破平；不构造「精确 vs 通配」竞争（双向 CHECK 不允许）。`PriceSnapshotTierLookupTest` 保持全绿。
- **影响面**：按次维度的读取与回填取价；token 维度的取价语义不变（没有通配行可匹配）。
- **验证**：新测试覆盖按次通配取价、token 精确语义、同精度按 `id` 破平；不构造「精确 vs 通配」竞争；既有平坦确定性测试与阶梯档位测试全绿；回填与查询对同一行选出同一价。

### 第 4 步：回填、状态与币种

- 扩展 `SELECT_BATCH` / `SELECT_BASE_COST_BATCH` / `RECLASSIFY_BATCH` 的列与 `priceRow`/`stampedRow` 映射；`DIMENSIONS` 六维；`baseCost` 单位感知；未知种类差额参与判定；`unpricedColumns` 的 `anyUnpriced` 与 `anyPriced`、`PricingGap`、`CostParts` 扩展；`price_currency` 改为显式校验（D6）。在 `UsageStatsRepositoryImpl.aggregateUsage` 与 `recordsSql` 的成本/明细 SQL 中增加两个按次的 `frozenOrAsOf`（明细）与按次成本表达式（聚合）；不能只扩 `CostParts` 结构而不取价。
- **影响面**：回填端点、用量汇总、ROI/配额读数、OpenAPI 与前端类型。历史行可能被 #777 从 `COMPLETE` 改为 `PARTIAL`/`UNAVAILABLE`（只改标签）。
- **验证**：无工具调用的历史行仍为 `COMPLETE`；有工具调用但无价的行是 `PARTIAL`/`UNAVAILABLE`；`base_cost_amount` 不含按次部分时为下界且状态不为 `COMPLETE`；混币种行 `UNAVAILABLE` 且价格列保持 NULL；重跑不改变已冻结的价格与金额。

### 第 5 步：管理 API、前端与文档

- `tokenType` → `priceDimension`；视图增加 `priceUnit`；模型输入允许 `'*'` 且 UI 显示「所有模型」；六个维度的标签与选项；按次价只允许 `MANUAL`；币种校验（D6）；`docs/api-contract.md` §5.9、OpenAPI、前端生成的类型一起更新。`PricingGap` 新增的三个字段与 `CostParts` 新增的两个按次部分会改变用量 API / ROI / 配额视图与 OpenAPI，前端类型与展示一并更新。
- 服务端按 `priceDimension` 推导 `priceUnit` 后（客户端不填 `priceUnit`，D1），显式校验推导结果并返回 `400 PARAM_INVALID`（不要让 DB CHECK 变成 500）：按次维度 ⇒ `model_id='*'`、`price_unit=PER_CALL`、`source=MANUAL`、`tier_from_tokens` / `tier_to_tokens` 均为 NULL；token 维度 ⇒ 具体模型、`PER_MILLION_TOKENS`。UI：选按次维度时模型固定为「所有模型」并禁用档位，选 token 维度时禁止 `'*'`。补管理 API 的正向/负向测试。
- **影响面**：管理 API（破坏性字段改名）、管理页表单/列表、OpenAPI 生成物、前端测试与 e2e fixture（`frontend/e2e/baseline.spec.ts:324`、`frontend/src/__tests__/NextPricesView.spec.ts`）。
- **验证**：`npm --prefix frontend run typecheck` / `lint` / `test`；OpenAPI 生成物与 DTO 一致；旧字段请求被明确拒绝（400），不是静默忽略。

### 第 6 步：同步边界与文档收口

- `perTokenPrices` 保持四个 token 维度；同步写出的行 `price_unit=PER_MILLION_TOKENS`；按次维度服务端拒绝非 `MANUAL`；同步遇到任何非 CNY 生效价时跳过并显式报告（D6/D7）。
- 更新 `docs/database-schema.md`（V83 列与新 CHECK）、`docs/api-contract.md`（§5.6c 的判据与返回计数、§5.9 的单位与通配）、`docs/configuration-reference.md`（如新增开关）、`docs/progress.md`（实施轮）。
- **验证**：同步测试断言「永不写按次维度、永不写 PER_CALL、永不删除」；一次真实/契约同步后按次行数量不变；文档与 OpenAPI 一致。

### 部署顺序

V83（加可空列与默认值）→ 网关开始采分种类 → 管理员录入按次价 → 跑回填/等待调和 → 打开读取与 UI。代码可以先于费率上线：在管理员录入之前，按次维度按 D5 一律是未定价，不会被当成免费。若 V83 走 `NOT VALID` 路径，必须先完成存量 `model_id='*'` 行的清理并 `VALIDATE CONSTRAINT` 成功，再部署启用通配读取的版本；或把清理放进 V83 前的数据迁移。

---

## 5. 不在本次范围

1. **按次配额 / 预算阻断**：不新增限流、不因按次成本拒绝请求；ADR-0020 的边界不变。
2. **从供应商同步按次价格**：本仓库的同步客户端只解析 token 报价；按次价只能管理员手工录入。
3. **汇率换算**：混币种行标 `UNAVAILABLE`，不折算、不猜测。
4. **按调用量阶梯计价**：V79 的档位是 token 累计量语义；按次阶梯需要另开 ADR。
5. **追溯重定价**：不回写已盖章行；V82 之前/当时的总和无法拆分，也不尝试拆分。
6. **新增更多工具种类**：本 ADR 只落 `WEB_SEARCH_CALL` / `WEB_FETCH_CALL`；未来的种类先由总和差额暴露为未定价，再单独决策是否加维度。
7. **客户端工具（含 MCP）**：只有上游在 `usage.server_tool_use` 报告的服务端工具才有计价事实；客户端执行的工具调用不在本 ADR。
8. **保存工具正文 / 参数 / 结果**：仍只保存次数与价格事实，不保存任何工具载荷。
9. **价格行的删除与原地编辑**：价格快照继续保持 append-only。
10. **整产品换币的批量录入**：D6 的单行校验只允许同一产品在任一时点保持单一币种；一次把整套价目切到另一币种需要批量/迁移操作，另开实现项。

---

## 6. 验收条件（实施轮）

- V83 在空库与存量库上迁移成功；存量行 `price_unit = PER_MILLION_TOKENS`，既有四维行为不变。
- 通配取价有测试：按次通配行可取到、token 精确行语义不变、确定性 tie-break；「精确 vs 通配」竞争作为未来放开约束后的测试，不在本轮；阶梯档位测试保持全绿；回填与查询结果一致。
- 解析有测试：分种类计数、总和、NULL 与 0 的区别、多帧累计取末帧（占位 0 例外）。
- 状态有测试：有按次用量但无价 → `PARTIAL`/`UNAVAILABLE`；无按次用量 → 不因按次维度缺价而变 `PARTIAL`；未知种类差额参与判定。
- 币种有测试：混币种 → `UNAVAILABLE` 且价格列 NULL；管理员录入混币种被拒；同步遇非 CNY 显式跳过。
- 同步有测试：永不写按次维度、永不写 `PER_CALL`、永不删除价格行。
- 成本有测试：按次成本不除以 1,000,000；`CostParts` 部分之和与总额对账不变；`base_cost_amount` 与汇总金额一致。
- schema CHECK 有负向测试：`model_id='*'` + token 维度、`model_id='*'` + `PER_MILLION_TOKENS`、`PER_CALL` + 具体模型、`PER_CALL` + `source<>MANUAL`、按次维度 + `PER_MILLION_TOKENS`、token 维度 + `PER_CALL`、非法 `price_unit` 都被拒绝；按次维度 + 档位被拒绝。
- 文档与 OpenAPI 一致；`ADR index` 检查通过；没有任何费率数字被硬编码（费率由管理员录入）。

---

## 修订：显式免费（2026-11-27，采纳后补充）

> 本修订不改变 D1–D8 的任何结构决策，只放宽 `unit_price` 的值域并固定其语义。已按 §4 落地的 V83 与三轮实现不受影响。

### 背景

原 D1/D8 把「价格」写成一个必须为正的数：`POST /api/v1/admin/prices` 的 `@DecimalMin(value="0", inclusive=false)` 只接受 `> 0`。这留下一个无法表达的事实——**供应商确认某项不收费**（合同赠送、促销免费、产品打包内含）。用过的行因此在状态判定中永远无法达到 `COMPLETE`，报表永远缺一块；而把「确认免费」记成「没有价格」又会把一条真实的价格事实降级成未知。两者都不是可接受的默认。

### 决策

- `price_snapshot.unit_price` **允许为 0**，含义是「管理员确认这一项不收费」。这是价格事实，不是缺失值。
- `NULL`（没有任何生效价目行）仍然表示「没有价格事实」。`0` 与 `NULL` 在账本上必须可区分：
  - `0` → 该维度**已定价**，成本贡献 `0`，参与状态判定，该行可以为 `COMPLETE`，`base_cost_amount` 可以是 `0`（不是 NULL）；
  - `NULL` → 该维度**未定价**，行至少 `PARTIAL`（若所有参与维度都无价则 `UNAVAILABLE`），未定价部分的金额保持 NULL。
- 校验边界：负数仍然被拒（`400`）；按次维度的 0 价只可能来自管理 API（`POST /api/v1/admin/prices`，人工调用）——同步永不写按次维度（D7），所以按次 0 价不可能来自同步或估算。token 维度同样可以通过该 API 写 0（例如合同内的免费输入 token）；同步的源报价过滤是 `signum() > 0`，但极小正报价经 CNY/1M 换算并按 6 位小数取整后理论上可落为 0（既有取整边界，本次不改；这类 0 带 `OFFICIAL` 标签，不属于「管理员确认免费」的人工事实）。
- V84 只更新列注释（`usage_event.price_web_search_call` / `price_web_fetch_call`、`price_snapshot.unit_price`），不改任何约束、不改数据；现有 CHECK 本来就不要求 `unit_price > 0`。前端单价表单从「必须 > 0」改为「必须 >= 0」，0 在列表中显示为 `¥0.0000`，与「—（无价格）」不同。
- 竞品证据（调研核实）：
  - **Kong**：价格 0 合法，按 0 计费且不报警；未定价调用单独计 `unpriced_events`。**双轨区分「显式免费」与「未定价」，是本修订的目标形态。**
  - **New API**：0 = 免费；未配置价格直接 `400` 拒绝，绝不按 0 记账。
  - **LiteLLM**：全 0 = 免费；缺键 → 0 成本 + `zero_cost_diagnostic`。
  - **OpenRouter**：`pricing` 中 `"0"` 明确表示 free。
  - **Portkey**：未跟踪的模型显示 $0.00 且不计入预算——把未知伪装成零，是反例。
  - **Helicone**：未知模型落库 0，与显式免费无法区分，也是反例。
- 风险与缓解：0 价会让成本看起来「为零」，因此它必须是一个显式的人工决定而不是缺省。缓解有三层：① 写入路径只有管理 API（按次维度还锁定 `MANUAL`）；② UI 显示 `¥0.0000 / 次`（或 `/ 1M`），不会渲染成空白或破折号；③ 状态与金额仍按 D5/D8 的规则区分——只有真正存在价目行（哪怕值为 0）的维度才会被算作已定价，无价目行仍是 NULL 与 `PARTIAL`/`UNAVAILABLE`。
