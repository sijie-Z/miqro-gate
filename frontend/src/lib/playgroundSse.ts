/**
 * Pure helpers for the Playground (#1215): parameter validation, OpenAI
 * Chat Completions payload construction, and incremental SSE stream parsing.
 *
 * Kept pure and dependency-free so every boundary condition (chunk splits,
 * missing usage frames, omitted default parameters) can be unit-tested
 * deterministically without a browser.
 */

export const MAX_TOKENS_MIN = 1;
export const MAX_TOKENS_MAX = 128_000;
export const DEFAULT_MAX_TOKENS = 512;
export const TEMPERATURE_MIN = 0;
export const TEMPERATURE_MAX = 2;
export const TOP_P_MIN = 0;
export const TOP_P_MAX = 1;

export interface PlaygroundParamsInput {
  maxTokens: string;
  temperature: string;
  topP: string;
  stream: boolean;
}

export interface ValidatedPlaygroundParams {
  maxTokens?: number;
  temperature?: number;
  topP?: number;
  stream: boolean;
}

export type ParamValidationResult =
  { ok: true; params: ValidatedPlaygroundParams } | { ok: false; error: string };

export interface PlaygroundUsage {
  prompt_tokens?: number;
  completion_tokens?: number;
  total_tokens?: number;
}

export interface SseChunkCallbacks {
  onContent: (delta: string) => void;
  onReasoning?: (delta: string) => void;
  onUsage: (usage: PlaygroundUsage) => void;
}

const INTEGER_RE = /^\d+$/;
const NUMBER_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)$/;

/**
 * Validates optional generation parameters. Blank temperature / top_p are
 * omitted (never substituted with synthetic defaults) so the upstream's own
 * defaults remain untouched.
 */
export function validatePlaygroundParams(input: PlaygroundParamsInput): ParamValidationResult {
  let maxTokens: number | undefined;
  const rawMaxTokens = input.maxTokens.trim();
  if (rawMaxTokens !== '') {
    if (!INTEGER_RE.test(rawMaxTokens)) {
      return {
        ok: false,
        error: `max_tokens 必须为 ${MAX_TOKENS_MIN} 到 ${MAX_TOKENS_MAX} 之间的整数。`,
      };
    }
    const parsed = Number.parseInt(rawMaxTokens, 10);
    if (!Number.isSafeInteger(parsed) || parsed < MAX_TOKENS_MIN || parsed > MAX_TOKENS_MAX) {
      return {
        ok: false,
        error: `max_tokens 必须为 ${MAX_TOKENS_MIN} 到 ${MAX_TOKENS_MAX} 之间的整数。`,
      };
    }
    maxTokens = parsed;
  }

  let temperature: number | undefined;
  const rawTemperature = input.temperature.trim();
  if (rawTemperature !== '') {
    if (!NUMBER_RE.test(rawTemperature)) {
      return {
        ok: false,
        error: `temperature 必须为 ${TEMPERATURE_MIN} 到 ${TEMPERATURE_MAX} 之间的数值。`,
      };
    }
    const parsed = Number(rawTemperature);
    if (!Number.isFinite(parsed) || parsed < TEMPERATURE_MIN || parsed > TEMPERATURE_MAX) {
      return {
        ok: false,
        error: `temperature 必须为 ${TEMPERATURE_MIN} 到 ${TEMPERATURE_MAX} 之间的数值。`,
      };
    }
    temperature = parsed;
  }

  let topP: number | undefined;
  const rawTopP = input.topP.trim();
  if (rawTopP !== '') {
    if (!NUMBER_RE.test(rawTopP)) {
      return {
        ok: false,
        error: `top_p 必须为 ${TOP_P_MIN} 到 ${TOP_P_MAX} 之间的数值。`,
      };
    }
    const parsed = Number(rawTopP);
    if (!Number.isFinite(parsed) || parsed < TOP_P_MIN || parsed > TOP_P_MAX) {
      return {
        ok: false,
        error: `top_p 必须为 ${TOP_P_MIN} 到 ${TOP_P_MAX} 之间的数值。`,
      };
    }
    topP = parsed;
  }

  return {
    ok: true,
    params: {
      maxTokens,
      temperature,
      topP,
      stream: input.stream,
    },
  };
}

/**
 * Builds the exact OpenAI Chat Completions JSON payload to send through the
 * transparent proxy. Unspecified optional parameters are omitted verbatim.
 */
export function buildChatRequestBody(
  model: string,
  prompt: string,
  params: ValidatedPlaygroundParams,
): Record<string, unknown> {
  const payload: Record<string, unknown> = {
    model,
    messages: [{ role: 'user', content: prompt }],
    stream: params.stream,
  };
  if (params.stream) {
    payload.stream_options = { include_usage: true };
  }
  if (params.maxTokens !== undefined) {
    payload.max_tokens = params.maxTokens;
  }
  if (params.temperature !== undefined) {
    payload.temperature = params.temperature;
  }
  if (params.topP !== undefined) {
    payload.top_p = params.topP;
  }
  return payload;
}

/**
 * Parses one SSE event block (everything between blank lines). Returns
 * `{ done: true }` when the upstream sends the standard `data: [DONE]` sentinel.
 */
export function parseSseEventBlock(block: string, callbacks: SseChunkCallbacks): { done: boolean } {
  const dataLines: string[] = [];
  for (const rawLine of block.split(/\r?\n/)) {
    if (rawLine.startsWith('data:')) {
      const value = rawLine.slice(5);
      dataLines.push(value.startsWith(' ') ? value.slice(1) : value);
    }
  }
  if (dataLines.length === 0) {
    return { done: false };
  }
  const payload = dataLines.join('\n').trim();
  if (!payload) {
    return { done: false };
  }
  if (payload === '[DONE]') {
    return { done: true };
  }

  let parsed: {
    choices?: Array<{
      delta?: { content?: unknown; reasoning_content?: unknown };
    }>;
    usage?: {
      prompt_tokens?: unknown;
      completion_tokens?: unknown;
      total_tokens?: unknown;
    } | null;
  };
  try {
    parsed = JSON.parse(payload);
  } catch {
    return { done: false };
  }

  const delta = parsed.choices?.[0]?.delta;
  if (typeof delta?.content === 'string' && delta.content.length > 0) {
    callbacks.onContent(delta.content);
  }
  if (typeof delta?.reasoning_content === 'string' && delta.reasoning_content.length > 0) {
    callbacks.onReasoning?.(delta.reasoning_content);
  }

  const usage = parsed.usage;
  if (usage && typeof usage === 'object') {
    const normalized: PlaygroundUsage = {};
    if (typeof usage.prompt_tokens === 'number' && Number.isFinite(usage.prompt_tokens)) {
      normalized.prompt_tokens = usage.prompt_tokens;
    }
    if (typeof usage.completion_tokens === 'number' && Number.isFinite(usage.completion_tokens)) {
      normalized.completion_tokens = usage.completion_tokens;
    }
    if (typeof usage.total_tokens === 'number' && Number.isFinite(usage.total_tokens)) {
      normalized.total_tokens = usage.total_tokens;
    }
    if (
      normalized.prompt_tokens !== undefined ||
      normalized.completion_tokens !== undefined ||
      normalized.total_tokens !== undefined
    ) {
      callbacks.onUsage(normalized);
    }
  }

  return { done: false };
}

/**
 * Incrementally reads a `text/event-stream` response body, handling arbitrary
 * UTF-8 and SSE frame boundaries. Releases the reader lock in all exits
 * (including caller abort).
 */
export async function consumeChatSseStream(
  body: ReadableStream<Uint8Array>,
  callbacks: SseChunkCallbacks,
): Promise<void> {
  const reader = body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  let sawDone = false;

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });

      const parts = buffer.split(/\r?\n\r?\n/);
      buffer = parts.pop() ?? '';
      for (const block of parts) {
        if (parseSseEventBlock(block, callbacks).done) {
          sawDone = true;
          break;
        }
      }
      if (sawDone) break;
    }

    if (!sawDone) {
      buffer += decoder.decode();
      if (buffer.trim()) {
        parseSseEventBlock(buffer, callbacks);
      }
    }
  } finally {
    try {
      reader.releaseLock();
    } catch {
      // Lock may already be released after stream cancellation.
    }
  }
}
