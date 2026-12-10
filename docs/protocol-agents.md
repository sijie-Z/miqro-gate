# Agent / 模型协议全景（Protocol Landscape）

> 范围：MiQroGate 网关对外暴露的「模型与 Agent 协议」面——哪些协议可入、如何判定、
> 上游侧协议如何声明、哪些客户端矩阵已验证。本文是**盘点与索引**；协议转换不在范围
> （CLAUDE.md 红线：CC Switch 负责客户端配置/协议转换与模型映射）。

## 1. 入站协议（Gateway 暴露的透明代理入口）

`ProxyController` 只放行下列入站路径，其余一律 `unsupported_path` 错误：

| 入口路径 | 协议 | 判定/用途 |
|---|---|---|
| `POST /v1/messages` | **Anthropic Messages** | `ProtocolFamily.ANTHROPIC_MESSAGES`（CC Switch 直连 Claude 系客户端） |
| `POST /v1/responses` | **OpenAI Responses** | `ProtocolFamily.OPENAI_RESPONSES`（Codex 等） |
| `POST /v1/chat/completions` | **OpenAI Chat Completions** | `ProtocolFamily.OPENAI_CHAT_COMPLETIONS`（广谱 OpenAI 风格客户端/上游） |
| `POST /v1beta/models/{model}:generateContent` | **Google Gemini generateContent** | `ProtocolFamily.GEMINI_GENERATE_CONTENT`（ADR-0030 第 1 步已识别；第 2 步已实现 `usageMetadata` 用量提取；产品目录/鉴权/路由待第 3 步；定价待第 4 步；当前目录无 Google 产品，稳定返回 `400 PROTOCOL_MISMATCH`） |
| `POST /v1beta/models/{model}:streamGenerateContent?alt=sse` | **Google Gemini（流式）** | 同上；用量按累计值 overlay（后帧覆盖，绝不求和）；模型段由 `GeminiPath` 解析（仅 `v1beta`、模型限 128 字符 `[A-Za-z0-9._-]`） |

- 单一 Virtual Key 同时可用任一路径；`/v1/models` 按 Key 权限返回允许模型（跨协议一致）。
- 上游产品在 provider catalog 里按 `ProtocolFamily` 声明协议（seed 见
  `CatalogSeedService`，例如 DeepSeek 类产品声明 OpenAI Chat 系）；不支持的组合在
  请求路径被上游适配层判定。
- **字节级透传原则**：透明代理不重排/标准化/补写请求正文；L1 缓存只读不写正文、
  缓存键派生只解析必要元数据（见 G7.4/ADR-0009）。
- 错误信封按客户端协议方言返回（Anthropic SSE `event: error` 形 vs OpenAI JSON
  error 形 vs Gemini/Google `{"error":{"code","message","status"}}` 形；只有
  `GeminiPath` 命中的路径使用 Google 形）；上游错误保留 requestId 上下文，不泄漏内部路径。

## 2. 客户端 × 协议矩阵（已人工/自动化验证的通道）

完整索引在 `cc-switch-compatibility/README.md`：

| 客户端 | 协议 | 通道 |
|---|---|---|
| Claude Code | Anthropic Messages（直连） | `matrix-claude-code-anthropic.md` |
| Claude Code + CC Switch 本地路由 | OpenAI Chat Completions | `matrix-claude-code-openai-routing.md` |
| Codex | OpenAI Responses | `matrix-codex-responses.md` |
| Claude Desktop | 直连 / 模型映射 | `matrix-claude-desktop.md` |

契约测试锚点（自动化，CI 执行）：

- `VirtualKeyAuthContractTest`：鉴权/协议路径/权限与 usage 语义（含 L1 缓存用例）。
- gateway 模块 `*ContractTest` 家族：字节一致、流式透传、usage 提取。
- e2e/前端 mock 均走同一协议面。

## 3. 上游协议声明（provider-catalog）

- 每个 `provider_product` 的 `protocols` 数组声明其上游协议族（如
  `["messages"]`、`["chat_completions"]`），seed 常量为准；实现状态
  VERIFIED/IMPLEMENTED 记录在 `docs/provider-catalog.md`（真实凭证矩阵见
  feature-backlog H 组，逐产品登记）。
- 上游侧协议能力（如 Anthropic 兼容端点 vs 原生 OpenAI 端点）以适配器实现为准，
  禁止下载执行远程插件式适配代码（provider-catalog §304）。

## 4. 缺口与红线

- 红线：**不做跨协议转换**（`/v1/messages` → 上游 OpenAI Chat 之类）——这是 CC
  Switch 的职责；网关按 Key 所属产品直接寻址。
- 已知开放项（记录待评估，不承诺实现）：
  - Google Gemini `generateContent` 家族：**ADR-0030 已接受**。第 1 步（协议族、
    路径识别、Google 错误信封）与第 2 步（`usageMetadata` 用量提取：prompt/
    candidates/cached-read/thoughts/total 映射，流式累计值 overlay）已实现；
    第 3–4 步（产品目录/鉴权/路由、缓存键/定价/矩阵行）未做。目录尚无 Google
    产品，已识别路径当前稳定返回 `400 PROTOCOL_MISMATCH`。
  - OpenAI Assistants/Realtime：与「工具正文/会话」边界待产品决策，默认不做。
  - MCP 作为协议面：MCP Server 管理/工具注册/ACL 已配置面化（F11/V25/V28）；
    MCP 经网关的**代理接线（F01）**后才成为完整协议面。

## 5. 变更入口

- 新增入站协议：改 `ProxyController` 的路径映射（静态路径用 `ALLOWED_PATHS`，
  带路径参数的协议用专用匹配器，如 `GeminiPath`）+ `ProtocolFamily` +
  usage 解析/错误信封分支 + 契约测试 + 本文矩阵行。必须 ADR 级评审（触碰红线面）。
- 仅新增上游产品协议声明：provider catalog + seed（无代码面）。
