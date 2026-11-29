# ADR-0029：Key 级配额（给单把 Key 一道可审计的上限）

- 日期：2026-11-29
- 状态：**Accepted（2026-11-29，所有者采纳）**。
- 效力：扩展配额规则的作用域。不改变「默认不限流、不因预算阻断」的默认值（[ADR-0020](0020-quota-soft-landing.md) 仍然成立：只有显式标记 `REJECT` 的规则才阻断）。
- 关联：ADR-0020（软着陆与 `REJECT` 语义）、V23 / V59（`quota_rules` / `quota_enforcement`）、[ADR-0018](0018-single-key-multi-project.md)（Key×项目多绑定）、`docs/api-contract.md` §5.19（配额契约）与 §4.7（自助可见性）、`docs/database-schema.md` §`quota_rules` / §`quota_enforcement`。

---

## 1. 背景与现状

### 1.1 配额只有两层作用域

`QuotaScopeType` 只有 `USER` 与 `PROJECT`（`backend/domain/.../model/QuotaScopeType.java`）。两处 CHECK 钉死了这两个值：

- `quota_rules.scope_type IN ('USER','PROJECT')`（`V23__quota_rules.sql:12`），唯一键 `(tenant_id, scope_type, scope_id, metric, period)`（`:25`）。
- `quota_enforcement.scope_type IN ('USER','PROJECT')`（`V59__quota_soft_enforcement.sql:22`），索引 `(scope_type, scope_id)`（`:30`）。

两处 `scope_id` 都没有外键（多态引用）。

### 1.2 缺的是「配额意义上的单 Key 上限」，不是止损手段

管理员**已经可以**对单把 Key 采取动作：`VirtualKeyService.ownedKey` 放行 `SYSTEM_ADMIN` 操作任意同租户 Key，revoke / disable / enable / rotate 端点都在（`MeVirtualKeyController:65-89`），`/api/v1/admin-api/virtual-keys?userId=` 也能按用户列出 Key。

真正的缺口是：**没有一条规则能表达「这把 Key 最多用这么多」**。管理员只能手工处置单把 Key：`disable` 可逆（`enable` 会恢复绑定与路由），`revoke` 不可逆（需要重新签发与重新配置客户端）。两者都是**针对 Key 的状态操作**，不是可以提前声明、超限后自动生效的用量策略。

### 1.3 现有执行链路

- 控制面每 60 秒评估一次所有 `ACTIVE` + `REJECT` 规则（`QuotaEnforcementService.evaluate`），把**每条超限规则一行**写进 `quota_enforcement`；网关从不自己算配额。
- 网关从路由快照读出两个 map：`quotaBlockedUserUntil(userId)` / `quotaBlockedProjectUntil(projectId)`（`QuotaGate:28-33`）。
- `QuotaGate` 目前**先查 user、再查 project，先命中先返回**；报告的是先被检查到的那个作用域，**不保证**是最后解除的那个。
- 快照加载器把作用域**二分**：`"USER".equals(scope_type) ? users : projects`（`JdbcRouteSnapshotLoader:101`）。**任何非 USER 的新作用域都会被当成项目**。

### 1.4 SQL 层已支持 Key 维度，但服务层没有

`UsageFilter` 本来就有 `virtualKeyIds`（`UsageStatsRepository:99-106`），`aggregateObservedUsage` 也按它过滤（`UsageStatsRepositoryImpl:478-480`；`:250-291` 是过滤条件构造）。所以**不需要新的聚合 SQL**。

但水位走的是 `AdminUsageStatsService.summaryObservedUncapped(tenantId, groupBy, from, to, userId, projectId)`（`:163-171`）——**这个方法没有 Key 参数**。带 `virtualKeyId` 的是另一族 `summary(...)`（`:75-107`），它们读的是**调整后**（adjusted）口径并套 93 天窗口上限，**不能**用于水位。

这一点决定了实现方式：必须给 `summaryObservedUncapped` 增加 Key 维度（或在保持其口径的前提下新增一个同名重载），不能「拿来即用」。

---

## 2. 决策

### D1. 新增 `QuotaScopeType.VIRTUAL_KEY`

**选了什么**

- 枚举增加 `VIRTUAL_KEY`；`quota_rules` 与 `quota_enforcement` 的 CHECK 同步扩展（新 migration）。
- 规则的 `scope_id` 就是 `virtual_keys.id`。
- **「有 Key 的规则」不等于「一 Key 一规则也行」**：唯一键 `(tenant_id, scope_type, scope_id, metric, period)` 意味着同一把 Key、同一指标、同一周期只有一条规则；换周期要另建，和 USER/PROJECT 完全一致。

**为什么**

- 复用整套机制（周期、指标、阈值、告警、审计、执行快照），新增的是**一个作用域值**，不是第二套配额体系。

**否掉了什么**

- **单独建 `key_quota_rules` 表**：要复制周期/指标/阈值/审计/评估循环，两套语义迟早漂移。否决。

### D2. 多作用域同时命中时，报告**最后解除**的那个

**选了什么**

- 一次请求同时受 user / project / key 三层约束。只要任一层未解除，请求就仍被拒绝；因此**最早可以成功重试的时刻 = 所有命中作用域的 `window_end` 最大值**。
- 429 的作用域名与 `Retry-After` 都取这个「最后解除」的作用域。

**为什么**

- 我最初写的是「取最早」，那是错的：最早解除的那一层放开后，另一层仍然会拒绝，客户端按它重试必然再撞一次。**能成功重试的时刻由最晚者决定。**
- **同一作用域内也必须取最晚，这条要纠正 V59 的既有选择。** `quota_enforcement` 是「每条超限规则一行」，而加载器按作用域用 `min` 合并（`JdbcRouteSnapshotLoader:101-102` 的 `merge(..., a.isBefore(b) ? a : b)`，`V59:13-14` 注释也写 earliest）。但一个作用域要放行，必须它**所有**超限规则都解除：同一用户同时有 DAILY（10:00 结束）与 MONTHLY（12:00 结束）两条规则时，10:00 只是 DAILY 结束，MONTHLY 仍拦。所以合并方向应是 `max`。
  - 影响面比看上去小：`QuotaGate` 只用「map 里有没有这个 scope」决定是否阻断（`QuotaGate:28-33`），**快照合并后的 `window_end`** 只用于 `Retry-After`（表内的 `window_end` 列另被评估器用于粘性判定，但读的是每规则行，不受合并方向影响）。所以改 `min → max` **不改变谁被拦**，只让「什么时候能重试」这个答案变正确。
  - 这是对 V59 既有语义的**显式修正**，不是顺带调整：**不要修改 V59 迁移文件**（Flyway checksum 会让已执行过它的库校验失败，项目 CLAUDE.md §7 也禁止改已发布 migration）。修正要写进 `docs/database-schema.md`、`docs/api-contract.md`、ADR-0020 的修订说明；需要 DB 级注释时追加一条新的 `COMMENT ON` migration。实施轮同时补 DAILY+MONTHLY 同作用域用例。

**否掉了什么**

- **保持「先 user 后 project」的先命中先返回**：作用域越多，`Retry-After` 越不可靠。否决。
- **按固定优先级（key > user > project）**：优先级回答不了「什么时候恢复」。否决。
- **保留同作用域 `min`、只把措辞改成「最早可能发生变化的时间」**：那等于承认这个字段不再回答「能不能重试」，而它唯一的用途就是回答这个。否决。

### D3. 只能更严格，不能放宽

**选了什么**

- Key 级规则**只增加**阻断条件；任何一层命中即拒绝。没有「Key 级豁免」或「覆盖上游限制」。

**为什么**

- 一个能放宽上游限制的下层规则，会让「为什么这个用户还能用」永远查不清。

**否掉了什么**

- **Key 级白名单/豁免**：给配额开后门，审计无法解释。否决。

### D4. 只有系统管理员能创建 Key 级规则

**选了什么**

- 沿用现状：配额规则只在管理端创建/修改（`AdminQuotaRuleController` 为 SYSTEM_ADMIN-only），`admin-api` 只有读。

**为什么**

- 保持权限模型简单，不新增角色或委托规则。

**否掉了什么**

- **允许用户给自己的 Key 设上限**：会引入「用户能否修改/删除自己设的规则」这一整套权限问题。留待未来按需开 ADR。

### D5. 不引入默认 Key 预算

**选了什么**

- 新建 Key **不自动**产生任何 Key 级规则。
- **现状里没有可复用的「默认模板」**：`AdminQuotaDefaultTemplateService` 是「模板启用时，为新用户自动复制一条 USER + `ALERT` 规则」（`applyToNewUser:100-112` 硬编码 `QuotaScopeType.USER` 与 `QuotaAction.ALERT`），由 `AdminOrgService.createUser` 自动调用。它既不覆盖 Key，也不是 `REJECT`，与本 ADR 无关。

**为什么**

- 自动给每把新 Key 设 `REJECT` 上限，等于把产品默认从「不阻断」改成「阻断」——那是 ADR-0020 的边界，必须单独决策。

**否掉了什么**

- **默认给每把 Key 一个宽松上限**：即使很宽，它也是「默认阻断」。否决。

### D6. 水位口径与上层一致，但必须真的把 Key 传下去

**选了什么**

- Key 级规则的 `TOKENS` / `REQUESTS` / `COST` 分别读 `upstreamTokens` / `requests().upstream()` / `cost().upstreamPaid()`，与 USER / PROJECT 完全一致。
- 给 `summaryObservedUncapped` 增加 Key 维度（新重载或新参数），使其把 `virtualKeyIds = {scopeId}` 传进 `UsageFilter`；**保持它现有的「观察口径 + 不封顶窗口」语义**，不要改走 `summary(...)` 那族（adjusted + 93 天封顶）。
- Key 级用量按**该 Key 在所有绑定项目上的用量求和**（ADR-0018 的多项目绑定不会拆分这个数）：`usage_event.virtual_key_id` 每行都在，按 key 过滤天然跨项目。

**为什么**

- 同一份用量在不同作用域用不同口径，会让「Key 没超但项目超了」无法解释。
- **必须点名的实现陷阱**：`QuotaWatermarks.evaluate` 现在用两个三元表达式取 scope id（`rule.scopeType()==USER ? scopeId : null`、`==PROJECT ? scopeId : null`，`:52-54`）。新增枚举后两者都为 null，Key 规则会**按全租户用量**判定，而且**编译器不会报错**。实现轮必须把它改成穷举 switch（或等价的显式分派），并加一条「Key 规则的用量不等于租户用量」的测试。

**否掉了什么**

- **复用 `summary(...)` 的 adjusted 口径**：那是报表口径，带调整与窗口封顶，不是水位口径。否决。
- **Key 级用「含缓存命中、含合并」的全部请求**：合并请求没有打到上游。否决。

### D7. Key 不可路由时，规则保留但不再评估

**选了什么**

- `quota_rules.scope_id` 不加外键（与 USER/PROJECT 一致）。
- 评估器**跳过「当前不可路由」的 Key 作用域**，不写新的执行行；规则本身仍然存在且可查询。
- 管理端把这类规则标为「作用域已失效」，不自动删除。

**「可路由」必须与网关的判定一致，不能简化成 `status != ACTIVE`。** 加载器与请求时的真实规则是：

| 情况 | 是否可路由 | 依据 |
|---|---|---|
| Key `ACTIVE` 且 `expires_at` 为 NULL 或晚于现在，属主 `ACTIVE` | 是 | `JdbcRouteSnapshotLoader:162-169`、`VirtualKeyResolver:143` |
| Key `ROTATING` 且 `revoked_at > now()`（宽限期）**且未过期**，属主 `ACTIVE` | **是** | `JdbcRouteSnapshotLoader:162-169`、`VirtualKeyResolver:143` |
| Key `ROTATING` 但在宽限期内**已过期** | 否 | 加载器不过滤 `expires_at`，但 `VirtualKeyResolver:143` 对所有已加载 Key 都检查过期 |
| Key `ROTATING` 且宽限期已过（`revoked_at <= now()`） | 否 | 加载器只取宽限期内的 ROTATING |
| Key `ACTIVE` 但已过期 | 否 | `VirtualKeyResolver:143` |
| Key `DISABLED` / `REVOKED` | 否 | 加载器只取 ACTIVE / 宽限期内的 ROTATING |
| 属主用户非 `ACTIVE` | 否 | 加载器 join `users ... WHERE u.status='ACTIVE'` |

所以谓词是「属主 ACTIVE **且 Key 未过期** **且**（Key ACTIVE **或** Key ROTATING 且仍在宽限期）」。照字面写 `status != ACTIVE 就跳过` 会犯两个错：**把宽限期内仍能产生流量的 ROTATING Key 提前解除限制**，以及**放过已过期但状态仍是 ACTIVE 的 Key**（它的历史用量会继续产生执行行，正是本决策要消除的噪音）。把「未过期」只挂在 ACTIVE 分支上也会犯第三个错：**宽限期内已过期的 ROTATING Key 同样不可路由**（`KeyRecord` 不带 status，解析器对每一把 Key 都做过期检查），却被当成可路由。

**「作用域已失效」的定义**：不是「Key 不存在」，而是「按上面的谓词当前不可路由」。因此管理端标记、规则列表提示、以及 D7 的跳过谓词都用同一套判断，避免三处各写一套。两个边角也一并说明：

- 为一把已 `REVOKED` / 已过期的 Key **新建**规则是允许的（`requireScope` 只校验存在与租户）；它不会生效，列表里显示为已失效。理由不是「等它恢复」——`REVOKED` 不可逆（`enable` 只接受 `DISABLED`），过期也没有续期路径（`VirtualKeyRepositoryImpl.updateLifecycle:157-175` 不更新 `expires_at`，`rotate` 的替代 Key 还继承旧 Key 的 `expiresAt`）——而是**先落策略、留审计**：一次批量录入时可以连同当前不活跃的 Key 一起写入。
- 一把 Key 从 `DISABLED` 重新 `enable` 后，**下一轮评估（默认 60 秒）**会重新判定；如果该窗口的用量仍在，它会立刻重新命中规则。这是**预期行为**：配额是窗口口径，不是「启用后重新计数」。若窗口用量已被保留策略删除，则不会基于已删除的历史重新拦截。

**为什么**

- **纠正一个错误认识**：吊销 Key 不会删除历史用量（`usage_event.virtual_key_id` 是无外键的 `NOT NULL` 列），所以「吊销后自然匹配不到流量」是错的——MONTHLY/YEARLY 规则的聚合仍会把历史用量算进去，继续产生执行行。跳过不可路由的作用域，才是让它们停止产生噪音的正确做法。
- 规则本身是审计事实（谁在什么时候给哪把 Key 设过什么上限），自动删除会挖掉审计链。

**否掉了什么**

- **级联删除规则**：抹掉审计事实。否决。
- **让已吊销 Key 继续产生执行行**：没有流量可挡，只是噪音，还会让「当前生效的封锁」列表失真。否决。
- **只按 `status` 判断**：与网关的可路由性不一致（见上表），会错误地解除 ROTATING 宽限期的限制、又漏掉过期 Key。否决。

### D8. 429 必须说清是哪个作用域、等到什么时候

**选了什么**

- `Retry-After` = `max(MIN_RETRY_AFTER_SECONDS, 最后解除的 window_end − now)`，`MIN_RETRY_AFTER_SECONDS` 保持既有的 90 秒（`QuotaGate:22,59-62`）。
- 错误信息带上作用域名（`user` / `project` / `key`）。
- 该时刻是**「不早于」**：评估器每 60 秒才重算一次，规则解除与快照刷新之间有延迟；不要把 `Retry-After` 当成精确的解除时刻。

**为什么**

- D2 改了「选谁」，就必须同时改「报告谁」，否则客户端拿到的仍是误导性的等待时间。
- **不能写成「`Retry-After` 等于 window_end」**：既有实现有 90 秒下限，窗口剩余不足 90 秒时两者不相等；把它写成「等于」会让验收测试必然失败或变成偶发。

### D9. 这是「护栏」，不是「防越权边界」

**选了什么**

- 明确写进文档与 UI 提示：Key 级配额约束的是**一把 Key 的用量**，不是一个人的总用量。
- 两道已知的绕过路径，本 ADR 不试图封堵，但必须写明：
  1. **轮换**：`VirtualKeyService.rotate` 生成新的 key id 并复制绑定与模型，**不复制配额规则**；旧 Key 进入 `ROTATING` 宽限期。用户轮换后规则不跟随。
  2. **自助新建**：普通用户免审批创建自己的 Key，而 D5 规定新建不自动带规则。拥有自助建 Key 权限的用户可以换一把 Key 继续用。

**为什么**

- 把 Key 级配额说成「安全边界」会误导管理员：它真正挡住的是**失控的客户端**（重试风暴、脚本写错、Key 被复制到别处但没人重新建 Key），不是**有意绕过的人**。
- 要约束「一个人」，正确工具是 USER 级规则——它本来就存在，且不会被换 Key 绕过。本 ADR 不改变这一点。
- 写清楚边界比假装堵住更诚实，也避免未来的实现者把它当作安全控制来依赖。

**否掉了什么**

- **轮换时自动复制规则到新 Key**：会让「换 Key 即继承旧上限」成为一个隐藏行为；而且规则是按 key id 定向的，自动复制等于悄悄扩大规则数量。若要支持，应作为单独决策（例如「按用户模板」）。
- **禁止自助新建 Key**：与产品「普通用户免审批」的既定决策冲突。

---

## 3. 被否方案汇总

| 方案 | 否决理由 | 对应决策 |
|---|---|---|
| 单独建 `key_quota_rules` 表 | 复制整套周期/指标/审计/评估，两套语义会漂移 | D1 |
| 跨作用域取「最早解除」 | 最早解除的那层放开后另一层仍拒绝，重试必然再撞 | D2 |
| 保持「先命中先返回」 | `Retry-After` 指向先被检查者而非最后解除者 | D2 |
| Key 级豁免/白名单 | 给配额开后门，审计无法解释 | D3 |
| 用户可给自己的 Key 设上限 | 引入一套新的权限问题 | D4 |
| 默认给每把新 Key 设上限 | 把「默认不阻断」改成「默认阻断」，越过 ADR-0020 边界 | D5 |
| 复用 `summary(...)` 的 adjusted 口径做水位 | 报表口径带调整与 93 天封顶，不是水位口径 | D6 |
| 让已吊销 Key 继续产生执行行 | 没有流量可挡，只让「当前生效封锁」失真 | D7 |
| 轮换时自动复制规则 | 隐藏行为，且等于悄悄扩规则数量 | D9 |
| 禁止自助新建 Key | 与既定产品决策冲突 | D9 |

---

## 4. 迁移计划（未来实施轮，按顺序）

> ADR-0029 已采纳（2026-11-29）。第 1 轮（V85 + 控制面评估 + 快照/网关）已在实施分支实现；第 4、5 步仍待后续轮次。

### 第 1 步：V85 schema

- `quota_rules.scope_type`、`quota_enforcement.scope_type` 两处 CHECK 扩到 `('USER','PROJECT','VIRTUAL_KEY')`。只放宽枚举值，不改列、唯一键、索引。
- 验证：既有行迁移后行为不变；`VIRTUAL_KEY` 可插入；非法值仍被拒。

### 第 2 步：控制面评估

- `QuotaScopeType` 增加 `VIRTUAL_KEY`，并更新其 Javadoc（现在只写 user/project）。
- `AdminQuotaRuleService.requireScope` 增加分支（key 存在且属于本租户）；`scopeInfo`（`:182-189`）同样处理——它现在把非 USER 一律当 project 查。
- `QuotaWatermarks.evaluate`：把两个三元表达式改成**穷举分派**，把 Key id 传进新增的 Key 维度参数。
- `AdminUsageStatsService`：给 `summaryObservedUncapped` 增加 Key 维度（保持 observe + 不封顶语义）。
- `QuotaEnforcementService`：按 D7 的**可路由性**谓词跳过 Key 作用域（属主 ACTIVE **且 Key 未过期** **且**（Key ACTIVE **或** ROTATING 且仍在宽限期）），不是简单地按 `status`。
- 验证：Key 规则判定等于该 Key 的用量、且**不等于**租户用量（防止三元表达式的静默退化）；不可路由的 Key（吊销 / 停用 / 已过期 / 宽限期外 / 属主停用）不再产出执行行，且**已有的执行行被清除**并发布快照刷新；USER/PROJECT 不受影响。

### 第 3 步：快照与网关（**必须与第 2 步同版发布**）

- `JdbcRouteSnapshotLoader.loadQuotaEnforcement`：把二分改为三分（users / projects / keys）。**这是安全相关的一步**：今天非 USER 一律进 projects，若 V85 先上而网关未更新，Key 行会被当成项目行。
- **同一处把每个作用域的合并方向由 `min` 改成 `max`**（D2 的修正）：作用域要所有超限规则都解除才放行，取最早会给出必然失败的 `Retry-After`。**快照合并后的** `window_end` 只影响 `Retry-After`、不影响「是否阻断」（表内列仍被评估器的粘性判定使用，但读的是每规则行），所以这个改动不改变谁被拦。
- `RouteSnapshot` 增加第三个 map 与 `quotaBlockedKeyUntil(keyId)`；`empty()`、`equals/hashCode`（现在已漏掉 quota map）、测试夹具（`GatewayTestKeys` 等直接构造 `RouteSnapshot` 的地方）一并更新。
- `QuotaGate` 改为 D2 的「取最后解除者」，并按 D8 生成 `Retry-After`。
- 验证：三层同时命中 → `Retry-After = max(90, 最晚 window_end − now)`，错误信息指名作用域；**同作用域 DAILY+MONTHLY 两条规则 → `Retry-After` 取较晚者**；单层命中与今天一致；Key 行不会被读成项目行（专门的回归用例）。

### 第 4 步：管理 API 与前端

- 规则视图/创建请求接受 `VIRTUAL_KEY`；列表显示作用域名称与「作用域已失效」。
- 前端：`NextQuotaRulesView.vue` 的作用域选择器（现在非 USER 一律按 projects 处理，`:134-139`）增加「单把 Key」；`frontend/src/types/api.ts` 的 `QuotaScopeType` 联合类型**是手写的，不在 OpenAPI 生成链路里**，必须手工改。
- Key 选择器：现在没有「按项目筛选的 Key 列表」——`admin-api` 列表强制 `userId`，`/admin/virtual-keys` 只有 `/risk`。「单把 Key」选择器需要按用户选 Key，或者新增一个按项目筛选的查询；这是本步骤的额外工作量，不得假设已有。
- 自助可见性：`/api/v1/me/quota-rules` 只返回 USER 规则（`listForUser:75-79`），被 Key 规则挡住的自助用户看不到对应规则。要么在自助视图里展示「你的一把 Key 超限」，要么在 429 信息里给出足够线索——实现轮必须二选一并写测试。
- **OpenAPI 基线与生成类型必须重新生成**：新增枚举值会改变生成的 spec，`docs/openapi/openapi-3.1.json` 与 `frontend/src/types/generated.ts` 都要用既有命令重建，并通过 `deploy/openapi/check-openapi-breaking.py`（enum value added 属允许的新增）。

### 第 5 步：文档

- `docs/api-contract.md` **§5.19**（配额契约）与 **§4.7**（自助可见性）——注意 **§5.12 / §5.13 分别是 SkillHub 与 Agent，不是配额**。
- `docs/database-schema.md` 的 `quota_rules` / `quota_enforcement` 两节（现在明写作用域为 USER|PROJECT），并写明同作用域合并方向已由本 ADR 改为 `max`。
- **仍写着 earliest 的既有文档要同步**：`docs/decisions/0020-quota-soft-landing.md:52,111`、`docs/handover/02-开发者手册-后端-网关服务.md:381,610`、`docs/handover/05-HTTP-API手册.md:550,1147`。ADR-0020 已 Accepted，修改时以「修订说明」形式追加（或在索引里标注 amended），不要重写其历史结论。
- `docs/product-requirements.md` 的配额段落；`docs/progress.md`。

---

## 5. 不在本次范围

1. 默认 Key 预算（D5）。
2. 用户自建 Key 级规则（D4）。
3. Key 级豁免/白名单（D3）。
4. 轮换时把规则复制到新 Key（D9）。
5. 自动停用超限 Key：`REJECT` 只拒绝请求，不改 Key 状态。
6. 按 Key 的阶梯计价——不在本 ADR 范围。（它也不是 ADR-0028 覆盖的东西：ADR-0028 定义的是「按次」与「按百万 token」两种计价单位，并把按调用量做阶梯明确留给未来的 ADR。）
7. 跨租户或全局 Key 规则：单客户私有化，作用域始终在租户内。
8. **「可路由」的进一步精确化**：本 ADR 的谓词是「属主 ACTIVE 且 Key 未过期且（ACTIVE 或宽限期内 ROTATING）」。一把 Key 若没有 ACTIVE 的 binding/grant，实际上也发不出成功请求，但谓词仍视其为可路由——这类 Key 的规则会产生执行行。把可路由性扩到 binding/grant 层面是后续可做项，不在本轮。

---

## 6. 验收条件（实施轮）

- V85 在空库与存量库上迁移成功；存量 USER/PROJECT 行行为不变；`VIRTUAL_KEY` 行可插入；非法值仍被拒。
- 评估：Key 规则的判定等于**该 Key** 的 `upstreamTokens` / `requests().upstream()` / `cost().upstreamPaid()`，且有测试证明它**不等于**租户总量。
- 评估（**逐种可路由性**）：不可路由的 Key——吊销、停用、已过期（含宽限期内已过期的 ROTATING）、ROTATING 宽限期已过、属主已停用——不再产生执行行，且**已有的执行行被清除**并发布快照刷新；反过来，**未过期**且仍在宽限期内的 ROTATING Key **仍然**产生执行行（它还能发请求）。规则本身在所有情况下都仍可查询。
- 快照：Key 行只进 keys map，不会被读成项目；有专门的回归用例。
- 网关：三层同时命中时，`Retry-After = max(90, 最晚 window_end − now)`，错误信息指明作用域；**同作用域 DAILY+MONTHLY 两条规则同时超限时取较晚者**（V59 的 `min` 已被本 ADR 修正）；单层命中与今天一致；窗口剩余不足 90 秒时返回 90；评估器每 60 秒才刷新一次，所以该值应理解为「不早于」。
- 权限：非管理员不能创建/修改/删除 Key 级规则；跨租户 key id 被拒。
- 生命周期：轮换后的新 Key **不**继承旧 Key 的规则（D9），且该行为在文档与测试中明确写出。
- 文档与 OpenAPI 一致（基线重新生成，enum 新增被判定为允许）；无费率或阈值被硬编码进代码。
