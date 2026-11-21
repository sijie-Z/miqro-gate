/**
 * #1238: EN mode leaves no Chinese on the plaza and playground pages.
 *
 * The i18n layer is a DOM-level phrase table (src/i18n). These specs mount the
 * two #1201 views (plus the shell that renders their nav labels), switch the
 * language to English and walk the rendered DOM: every text node carrying CJK
 * after translation must be explained — it is on the known-residual allowlist
 * (upstream copy, masked key material). Failing this spec is how a future edit
 * to either view re-introduces untranslated copy.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import NextPlazaView from '@/views/next/NextPlazaView.vue';
import NextPlaygroundView from '@/views/next/NextPlaygroundView.vue';
import { applyLanguageTo, setLanguage } from '@/i18n';
import * as api from '@/api';
import type { MePlazaView } from '@/types/generated-api';

const CJK = /[一-鿿]/;

const push = vi.fn();

vi.mock('vue-router', () => ({
  useRouter: () => ({ push }),
  useRoute: () => ({ query: {} }),
}));

vi.mock('@/api', () => ({
  getPlazaModels: vi.fn(),
}));

const mockApi = vi.mocked(api);

const PLAZA: MePlazaView = {
  models: [
    {
      modelId: 'deepseek-v4-flash',
      displayName: 'DeepSeek V4 Flash',
      contextWindow: 128000,
      maxOutputTokens: 8192,
      providerProductId: 'p1',
      providerProductCode: 'deepseek-api',
      providerProductName: 'DeepSeek API',
      price: {
        inputPerMillion: 0.14,
        outputPerMillion: 0.28,
        currency: 'USD',
      },
      keys: [{ id: 'k1', name: 'claude-code-main', display: 'mqk_live_…8f2a' }],
    },
  ],
  requestable: [
    {
      modelId: 'deepseek-v4.1',
      displayName: 'DeepSeek V4.1',
      contextWindow: 128000,
      providerProductId: 'p1',
      providerProductCode: 'deepseek-api',
      providerProductName: 'DeepSeek API',
      keyId: 'k1',
      keyName: 'claude-code-main',
    },
  ],
};

/** Text nodes EN mode may legitimately leave untranslated, with the reason. */
const ALLOWED_RESIDUAL: Array<{ match: RegExp; reason: string }> = [
  // Upstream error/status copy arrives verbatim through the gateway envelope;
  // only the 429 retry suffix is ours (PATTERNS rule).
  { match: /^HTTP \d/, reason: 'upstream HTTP status line' },
  { match: /^mqk_live_/, reason: 'masked key material' },
];

function expectNoCjkResidual(root: ParentNode): void {
  const residuals: string[] = [];
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  while (walker.nextNode()) {
    const node = walker.currentNode as Text;
    const parent = node.parentElement;
    if (!parent) continue;
    const tag = parent.tagName;
    if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'CODE' || tag === 'PRE') continue;
    if (parent.closest('[data-i18n-ignore]')) continue;
    const text = (node.data ?? '').replace(/\s+/g, ' ').trim();
    if (!text || !CJK.test(text)) continue;
    if (ALLOWED_RESIDUAL.some((r) => r.match.test(text))) continue;
    residuals.push(`"${text}" in <${tag.toLowerCase()}>`);
  }
  expect(residuals).toEqual([]);
}

describe('#1238 EN mode leaves the plaza and playground free of Chinese', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    push.mockClear();
    mockApi.getPlazaModels.mockReset();
    setLanguage('en');
    return () => {
      setLanguage('zh-Hans');
    };
  });

  it('renders the plaza page fully in English, and Chinese comes back on zh-Hans', async () => {
    mockApi.getPlazaModels.mockResolvedValue(PLAZA);
    const wrapper = mount(NextPlazaView, { global: { stubs: { teleport: true } } });
    await flushPromises();
    applyLanguageTo(wrapper.element as Element);

    expect(wrapper.find('[data-testid="plaza-table"]').exists()).toBe(true);
    expectNoCjkResidual(wrapper.element);

    // The four classes the issue sampled: page title, buttons, section, table.
    expect(wrapper.find('.ui-page-title').text()).toBe('Model Plaza');
    expect(wrapper.text()).toContain('Open Playground');
    expect(wrapper.text()).toContain('Available models');
    expect(wrapper.text()).toContain('Requestable models (1)');

    setLanguage('zh-Hans');
    applyLanguageTo(wrapper.element as Element);
    expect(wrapper.find('.ui-page-title').text()).toBe('模型广场');
  });

  it('renders the playground page fully in English, and Chinese comes back on zh-Hans', async () => {
    const fetchMock = vi.fn(async (url: string | URL) => {
      if (String(url) === '/v1/models') {
        return new Response(
          JSON.stringify({ object: 'list', data: [{ id: 'deepseek-v4-flash' }] }),
          {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          },
        );
      }
      throw new Error(`unexpected fetch: ${url}`);
    });
    vi.stubGlobal('fetch', fetchMock);
    mockApi.getPlazaModels.mockResolvedValue(PLAZA);

    const wrapper = mount(NextPlaygroundView, { global: { stubs: { teleport: true } } });
    await flushPromises();
    // Type the key so the Show/Hide/Clear row renders, then translate.
    await wrapper.get('[data-testid="playground-key"]').setValue('mqk_live_test');
    await wrapper.get('[data-testid="playground-load-models"]').trigger('click');
    await flushPromises();
    applyLanguageTo(wrapper.element as Element);
    expectNoCjkResidual(wrapper.element);

    expect(wrapper.find('.ui-page-title').text()).toBe('Playground');
    // The issue sampled the four secret-visibility/clear controls; the toggle
    // starts hidden, so this state renders Show (toggling renders Hide).
    expect(wrapper.text()).toContain('Show');
    expect(wrapper.text()).toContain('Clear');
    expect(wrapper.text()).toContain('Send');
    expect(wrapper.find('[data-testid="playground-models-count"]').text()).toContain(
      'Found 1 available models.',
    );

    setLanguage('zh-Hans');
    applyLanguageTo(wrapper.element as Element);
    expect(wrapper.find('.ui-page-title').text()).toBe('试调台');
    vi.unstubAllGlobals();
  });
});
