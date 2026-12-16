import { describe, expect, it } from 'vitest';
import {
  buildChatRequestBody,
  consumeChatSseStream,
  parseSseEventBlock,
  validatePlaygroundParams,
  type PlaygroundUsage,
} from '@/lib/playgroundSse';

function streamFromChunks(chunks: string[]): ReadableStream<Uint8Array> {
  const encoder = new TextEncoder();
  return new ReadableStream({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(encoder.encode(chunk));
      }
      controller.close();
    },
  });
}

describe('playgroundSse — parameter validation and payload shape', () => {
  it('omits temperature and top_p when left blank so upstream defaults apply', () => {
    const res = validatePlaygroundParams({
      maxTokens: '512',
      temperature: '',
      topP: '   ',
      stream: true,
    });
    expect(res.ok).toBe(true);
    if (!res.ok) return;

    const body = buildChatRequestBody('deepseek-v4-flash', 'hello', res.params);
    expect(body).toEqual({
      model: 'deepseek-v4-flash',
      messages: [{ role: 'user', content: 'hello' }],
      stream: true,
      stream_options: { include_usage: true },
      max_tokens: 512,
    });
    expect('temperature' in body).toBe(false);
    expect('top_p' in body).toBe(false);
  });

  it('includes explicit max_tokens, temperature, top_p and omits stream_options when stream=false', () => {
    const res = validatePlaygroundParams({
      maxTokens: '1024',
      temperature: '0.7',
      topP: '0.9',
      stream: false,
    });
    expect(res.ok).toBe(true);
    if (!res.ok) return;

    const body = buildChatRequestBody('deepseek-v4-flash', 'hello', res.params);
    expect(body).toEqual({
      model: 'deepseek-v4-flash',
      messages: [{ role: 'user', content: 'hello' }],
      stream: false,
      max_tokens: 1024,
      temperature: 0.7,
      top_p: 0.9,
    });
    expect('stream_options' in body).toBe(false);
  });

  it('rejects out-of-range or non-integer max_tokens', () => {
    for (const bad of ['0', '-5', '128001', '12.5', 'abc']) {
      const res = validatePlaygroundParams({
        maxTokens: bad,
        temperature: '',
        topP: '',
        stream: true,
      });
      expect(res.ok, `expected ${bad} to fail`).toBe(false);
    }
  });

  it('rejects out-of-range temperature and top_p', () => {
    for (const badTemp of ['-0.1', '2.1', 'NaN', 'hot']) {
      const res = validatePlaygroundParams({
        maxTokens: '512',
        temperature: badTemp,
        topP: '',
        stream: true,
      });
      expect(res.ok, `expected temperature=${badTemp} to fail`).toBe(false);
    }
    for (const badTopP of ['-0.01', '1.01', 'abc']) {
      const res = validatePlaygroundParams({
        maxTokens: '512',
        temperature: '',
        topP: badTopP,
        stream: true,
      });
      expect(res.ok, `expected top_p=${badTopP} to fail`).toBe(false);
    }
  });
});

describe('playgroundSse — SSE incremental parsing', () => {
  it('reassembles content deltas across split TCP chunks and captures final usage frame', async () => {
    const stream = streamFromChunks([
      'data: {"choices":[{"delta":{"content":"你好"}}]}\n\n',
      'data: {"choices":[{"delta":{"cont',
      'ent":"，世界"}}]}\r\n\r\n',
      'data: {"choices":[],"usage":{"prompt_tokens":15,"completion_tokens":6,"total_tokens":21}}\n\n',
      'data: [DONE]\n\n',
    ]);

    const parts: string[] = [];
    let usage: PlaygroundUsage | null = null;
    await consumeChatSseStream(stream, {
      onContent: (d) => parts.push(d),
      onUsage: (u) => {
        usage = u;
      },
    });

    expect(parts.join('')).toBe('你好，世界');
    expect(usage).toEqual({ prompt_tokens: 15, completion_tokens: 6, total_tokens: 21 });
  });

  it('ignores malformed JSON frames and handles streams without a usage frame', async () => {
    const stream = streamFromChunks([
      ': heartbeat\n\n',
      'data: not-json\n\n',
      'data: {"choices":[{"delta":{"content":"ok"}}]}\n\n',
      'data: [DONE]\n\n',
    ]);

    const parts: string[] = [];
    let usage: PlaygroundUsage | null = null;
    await consumeChatSseStream(stream, {
      onContent: (d) => parts.push(d),
      onUsage: (u) => {
        usage = u;
      },
    });

    expect(parts.join('')).toBe('ok');
    expect(usage).toBeNull();
  });

  it('tracks reasoning_content deltas when content is absent', () => {
    const reasoning: string[] = [];
    const { done } = parseSseEventBlock(
      'data: {"choices":[{"delta":{"reasoning_content":"step 1"}}]}',
      {
        onContent: () => {},
        onReasoning: (r) => reasoning.push(r),
        onUsage: () => {},
      },
    );
    expect(done).toBe(false);
    expect(reasoning).toEqual(['step 1']);
  });
});
