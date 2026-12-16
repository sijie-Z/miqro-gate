import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { defineComponent } from 'vue';
import NextPlaygroundView from '@/views/next/NextPlaygroundView.vue';
import * as api from '@/api';
import type { MePlazaView } from '@/types/generated-api';

const push = vi.fn();
const routeQuery: Record<string, string> = {};

vi.mock('vue-router', () => ({
  useRouter: () => ({ push }),
  useRoute: () => ({ query: routeQuery }),
}));

vi.mock('@/api', () => ({
  getPlazaModels: vi.fn(),
}));

const mockApi = vi.mocked(api);

/** radix-vue popups are not deterministic in jsdom — same stub as the keys spec. */
const SelectStub = defineComponent({
  name: 'UiSelect',
  props: {
    modelValue: { type: String, default: '' },
    options: { type: Array, default: () => [] },
    label: { type: String, default: '' },
    placeholder: { type: String, default: '' },
  },
  emits: ['update:modelValue', 'change'],
  setup(props, { emit }) {
    function pick(value: unknown) {
      emit('update:modelValue', value);
      emit('change', value);
    }
    return { pick, props };
  },
  template: `
    <div class="ui-select-stub">
      <label v-if="props.label">{{ props.label }}</label>
      <button
        v-for="opt in props.options"
        :key="opt.value"
        type="button"
        class="stub-option"
        @click="pick(opt.value)"
      >
        {{ opt.label }}
      </button>
    </div>
  `,
});

const PLAZA: MePlazaView = {
  models: [
    {
      modelId: 'deepseek-v4-flash',
      displayName: 'DeepSeek V4 Flash',
      providerProductId: 'p1',
      providerProductCode: 'deepseek-api',
      providerProductName: 'DeepSeek API',
      price: {
        inputPerMillion: 0.14,
        outputPerMillion: 0.28,
        currency: 'USD',
      },
      keys: [],
    },
  ],
  requestable: [],
};

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

function sseResponse(events: string[], status = 200) {
  const encoder = new TextEncoder();
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const evt of events) {
        controller.enqueue(encoder.encode(evt));
      }
      controller.close();
    },
  });
  return new Response(stream, {
    status,
    headers: { 'Content-Type': 'text/event-stream; charset=utf-8' },
  });
}

async function mountView() {
  const wrapper = mount(NextPlaygroundView, { global: { stubs: { UiSelect: SelectStub } } });
  await flushPromises();
  return wrapper;
}

async function fillKeyAndLoad(wrapper: Awaited<ReturnType<typeof mountView>>) {
  const keyInput = wrapper.get('[data-testid="playground-key"]');
  await keyInput.setValue('mqk_live_test_secret');
  await wrapper.get('[data-testid="playground-load-models"]').trigger('click');
  await flushPromises();
}

describe('NextPlaygroundView', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    Object.keys(routeQuery).forEach((k) => delete routeQuery[k]);
    push.mockClear();
    mockApi.getPlazaModels.mockReset();
    mockApi.getPlazaModels.mockResolvedValue(PLAZA);
  });

  it('streams SSE deltas by default, omits blank optional params, and displays usage', async () => {
    const calls: Array<{ url: string; init?: RequestInit }> = [];
    const fetchMock = vi.fn(async (url: string | URL, init?: RequestInit) => {
      calls.push({ url: String(url), init });
      if (String(url) === '/v1/models') {
        return jsonResponse({
          object: 'list',
          data: [{ id: 'deepseek-v4-flash' }, { id: 'glm-5.1' }],
        });
      }
      if (String(url) === '/v1/chat/completions') {
        return sseResponse([
          'data: {"choices":[{"delta":{"content":"你好，"}}]}\n\n',
          'data: {"choices":[{"delta":{"content":"这是一次流式调用。"}}]}\n\n',
          'data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}\n\n',
          'data: [DONE]\n\n',
        ]);
      }
      throw new Error(`unexpected fetch: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);

    routeQuery.model = 'glm-5.1';
    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);

    expect(calls[0]?.url).toBe('/v1/models');
    expect((calls[0]?.init?.headers as Record<string, string>)?.Authorization).toBe(
      'Bearer mqk_live_test_secret',
    );
    expect(wrapper.find('[data-testid="playground-models-count"]').text()).toContain('2');

    await wrapper.get('.stub-option').trigger('click');
    await wrapper.get('[data-testid="playground-prompt"]').setValue('用一句话解释 API 网关');
    await wrapper.get('[data-testid="playground-send"]').trigger('click');
    await flushPromises();

    const chat = calls.find((c) => c.url === '/v1/chat/completions');
    expect(chat).toBeDefined();
    const body = JSON.parse(String(chat?.init?.body));
    expect(body).toEqual({
      model: 'deepseek-v4-flash',
      messages: [{ role: 'user', content: '用一句话解释 API 网关' }],
      stream: true,
      stream_options: { include_usage: true },
      max_tokens: 512,
    });
    expect('temperature' in body).toBe(false);
    expect('top_p' in body).toBe(false);

    expect(wrapper.find('[data-testid="playground-reply"]').text()).toBe(
      '你好，这是一次流式调用。',
    );
    const meta = wrapper.find('[data-testid="playground-meta"]').text();
    expect(meta).toContain('首字');
    expect(meta).toContain('输入 12 tokens');
    expect(meta).toContain('输出 8 tokens');
    expect(meta).toContain('USD');

    vi.unstubAllGlobals();
  });

  it('degrades to 未返回用量 (not 0) when a stream completes without a usage frame', async () => {
    const fetchMock = vi.fn(async (url: string | URL) => {
      if (String(url) === '/v1/models') {
        return jsonResponse({ object: 'list', data: [{ id: 'deepseek-v4-flash' }] });
      }
      return sseResponse([
        'data: {"choices":[{"delta":{"content":"没有 usage 帧"}}]}\n\n',
        'data: [DONE]\n\n',
      ]);
    });
    vi.stubGlobal('fetch', fetchMock);

    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);
    await wrapper.get('.stub-option').trigger('click');
    await wrapper.get('[data-testid="playground-prompt"]').setValue('hello');
    await wrapper.get('[data-testid="playground-send"]').trigger('click');
    await flushPromises();

    expect(wrapper.find('[data-testid="playground-reply"]').text()).toBe('没有 usage 帧');
    const missing = wrapper.find('[data-testid="playground-usage-missing"]');
    expect(missing.exists()).toBe(true);
    expect(missing.text()).toBe('未返回用量');
    const meta = wrapper.find('[data-testid="playground-meta"]').text();
    expect(meta).not.toContain('输入 0 tokens');
    expect(meta).not.toContain('输出 0 tokens');

    vi.unstubAllGlobals();
  });

  it('supports non-streaming toggle and forwards custom max_tokens, temperature, and top_p verbatim', async () => {
    const calls: Array<{ url: string; init?: RequestInit }> = [];
    const fetchMock = vi.fn(async (url: string | URL, init?: RequestInit) => {
      calls.push({ url: String(url), init });
      if (String(url) === '/v1/models') {
        return jsonResponse({ object: 'list', data: [{ id: 'deepseek-v4-flash' }] });
      }
      return jsonResponse({
        choices: [{ message: { content: '非流式回复' } }],
        usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);
    await wrapper.get('.stub-option').trigger('click');

    await wrapper.get('[data-testid="playground-stream"]').setValue(false);
    await wrapper.get('[data-testid="playground-max-tokens"]').setValue('1024');
    await wrapper.get('[data-testid="playground-temperature"]').setValue('0.6');
    await wrapper.get('[data-testid="playground-top-p"]').setValue('0.85');
    await wrapper.get('[data-testid="playground-prompt"]').setValue('hello');
    await wrapper.get('[data-testid="playground-send"]').trigger('click');
    await flushPromises();

    const chat = calls.find((c) => c.url === '/v1/chat/completions');
    const body = JSON.parse(String(chat?.init?.body));
    expect(body).toEqual({
      model: 'deepseek-v4-flash',
      messages: [{ role: 'user', content: 'hello' }],
      stream: false,
      max_tokens: 1024,
      temperature: 0.6,
      top_p: 0.85,
    });
    expect(wrapper.find('[data-testid="playground-reply"]').text()).toBe('非流式回复');

    vi.unstubAllGlobals();
  });

  it('blocks invalid generation parameters before calling the gateway', async () => {
    const fetchMock = vi.fn(async (url: string | URL) => {
      if (String(url) === '/v1/models') {
        return jsonResponse({ object: 'list', data: [{ id: 'deepseek-v4-flash' }] });
      }
      throw new Error('gateway must not be called with invalid params');
    });
    vi.stubGlobal('fetch', fetchMock);

    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);
    await wrapper.get('.stub-option').trigger('click');
    await wrapper.get('[data-testid="playground-temperature"]').setValue('2.5');
    await wrapper.get('[data-testid="playground-prompt"]').setValue('hello');
    await wrapper.get('[data-testid="playground-send"]').trigger('click');
    await flushPromises();

    expect(wrapper.find('[data-testid="playground-params-error"]').text()).toContain('temperature');
    expect(fetchMock).toHaveBeenCalledTimes(1); // only /v1/models

    vi.unstubAllGlobals();
  });

  it('aborts an in-flight stream on stop without faking completion', async () => {
    const encoder = new TextEncoder();
    let capturedSignal: AbortSignal | undefined;

    const fetchMock = vi.fn(async (url: string | URL, init?: RequestInit) => {
      if (String(url) === '/v1/models') {
        return jsonResponse({ object: 'list', data: [{ id: 'deepseek-v4-flash' }] });
      }
      capturedSignal = init?.signal ?? undefined;
      const stream = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(
            encoder.encode('data: {"choices":[{"delta":{"content":"半截内容"}}]}\n\n'),
          );
          init?.signal?.addEventListener('abort', () => {
            controller.error(new DOMException('The operation was aborted.', 'AbortError'));
          });
        },
      });
      return new Response(stream, {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);
    await wrapper.get('.stub-option').trigger('click');
    await wrapper.get('[data-testid="playground-prompt"]').setValue('长回复');
    await wrapper.get('[data-testid="playground-send"]').trigger('click');
    await flushPromises();

    // Partial chunk rendered and stop button visible while streaming.
    expect(wrapper.find('[data-testid="playground-reply"]').text()).toBe('半截内容');
    await wrapper.get('[data-testid="playground-stop"]').trigger('click');
    await flushPromises();

    expect(capturedSignal?.aborted).toBe(true);
    expect(wrapper.find('[data-testid="playground-cancelled"]').text()).toContain('已停止生成');
    expect(wrapper.find('[data-testid="playground-meta"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="playground-reply"]').text()).toBe('半截内容');

    vi.unstubAllGlobals();
  });

  it('aborts an in-flight request on unmount (page navigation)', async () => {
    let capturedSignal: AbortSignal | undefined;
    const fetchMock = vi.fn(async (url: string | URL, init?: RequestInit) => {
      if (String(url) === '/v1/models') {
        return jsonResponse({ object: 'list', data: [{ id: 'deepseek-v4-flash' }] });
      }
      capturedSignal = init?.signal ?? undefined;
      return new Promise<Response>(() => {
        // stays pending until aborted
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);
    await wrapper.get('.stub-option').trigger('click');
    await wrapper.get('[data-testid="playground-prompt"]').setValue('hello');
    await wrapper.get('[data-testid="playground-send"]').trigger('click');
    await flushPromises();

    expect(capturedSignal?.aborted).toBe(false);
    wrapper.unmount();
    expect(capturedSignal?.aborted).toBe(true);

    vi.unstubAllGlobals();
  });

  it('renders the gateway 429 envelope with the retry hint', async () => {
    const fetchMock = vi.fn(async (url: string | URL) => {
      if (String(url) === '/v1/models') {
        return jsonResponse({ object: 'list', data: [{ id: 'deepseek-v4-flash' }] });
      }
      return jsonResponse(
        { error: { type: 'quota_exceeded', message: 'Monthly quota exceeded' } },
        429,
        { 'Retry-After': '3600' },
      );
    });
    vi.stubGlobal('fetch', fetchMock);

    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);
    await wrapper.get('.stub-option').trigger('click');
    await wrapper.get('[data-testid="playground-prompt"]').setValue('hello');
    await wrapper.get('[data-testid="playground-send"]').trigger('click');
    await flushPromises();

    const error = wrapper.find('[data-testid="playground-error"]').text();
    expect(error).toContain('Monthly quota exceeded');
    expect(error).toContain('quota_exceeded');
    expect(error).toContain('3600 秒后重试');

    vi.unstubAllGlobals();
  });

  it('reports a bad key instead of silently showing zero models', async () => {
    const fetchMock = vi.fn(async () =>
      jsonResponse({ error: { type: 'invalid_api_key', message: 'Unknown virtual key' } }, 401),
    );
    vi.stubGlobal('fetch', fetchMock);

    const wrapper = await mountView();
    await fillKeyAndLoad(wrapper);

    const error = wrapper.find('[data-testid="playground-models-error"]').text();
    expect(error).toContain('Unknown virtual key');
    expect(error).toContain('invalid_api_key');

    vi.unstubAllGlobals();
  });

  it('gives the prompt textarea the accessible name 内容 (#1231)', async () => {
    const wrapper = await mountView();
    const textarea = wrapper.get('[data-testid="playground-prompt"]')
      .element as HTMLTextAreaElement;

    const labelledby = textarea.getAttribute('aria-labelledby');
    const referenced = labelledby
      ? labelledby
          .split(/\s+/)
          .map((id) => document.getElementById(id)?.textContent?.trim() ?? '')
          .join(' ')
      : '';
    const name =
      referenced ||
      textarea.getAttribute('aria-label')?.trim() ||
      [...(textarea.labels ?? [])].map((label) => label.textContent?.trim() ?? '').join(' ') ||
      '';
    expect(name).toBe('内容');
    expect(textarea.getAttribute('placeholder')).not.toBe('内容');
  });
});
