import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { defineComponent } from 'vue';
import NextPricesView from '@/views/next/NextPricesView.vue';
import * as api from '@/api';
import { toastState } from '@/ui/toast';
import type { ProviderProductView } from '@/types/api';
import type { PriceSnapshotView } from '@/types/generated-api';

vi.mock('@/api', () => ({
  listPrices: vi.fn(),
  listProviderProducts: vi.fn(),
  createPrice: vi.fn(),
  syncPrices: vi.fn(),
}));

const mockApi = vi.mocked(api);

const SelectStub = defineComponent({
  name: 'UiSelect',
  props: {
    modelValue: { type: String, default: '' },
    options: { type: Array, default: () => [] },
    label: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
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

const product: ProviderProductView = {
  id: '0190-0000-0000-0020',
  providerSlug: 'deepseek',
  providerName: 'DeepSeek',
  productCode: 'deepseek-payg-api',
  displayName: 'DeepSeek PAYG',
  billingMode: 'PAYG',
  protocols: '["messages"]',
  baseUrlHost: 'api.deepseek.com',
  implementationStatus: 'VERIFIED',
  balanceAuthority: 'OFFICIAL_API',
};

const price = (overrides: Partial<PriceSnapshotView> = {}): PriceSnapshotView => ({
  id: '0190-0000-0000-0040',
  providerProductId: product.id,
  modelId: 'deepseek-chat',
  priceDimension: 'INPUT',
  priceUnit: 'PER_MILLION_TOKENS',
  currency: 'CNY',
  unitPrice: 2,
  effectiveFrom: '2026-08-26T00:00:00Z',
  source: 'MANUAL',
  createdBy: 'root',
  createdAt: '2026-08-26T00:00:00Z',
  ...overrides,
});

const syncReport = (overrides: Partial<api.PriceSyncReport> = {}): api.PriceSyncReport => ({
  source: 'openrouter',
  usdCnyRate: '7.2',
  written: 6,
  unchanged: 2,
  unmatched: [{ productCode: 'deepseek-payg-api', modelId: 'ghost-model' }],
  skippedProducts: [],
  skippedNonCnyProducts: [],
  syncedAt: '2026-09-15T08:00:00Z',
  ...overrides,
});

describe('NextPricesView', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.resetAllMocks();
    toastState.items.splice(0);
    mockApi.listPrices.mockResolvedValue([
      price(),
      price({ id: '0041', priceDimension: 'OUTPUT', unitPrice: 16, currency: 'USD' }),
    ]);
    mockApi.listProviderProducts.mockResolvedValue([product]);
  });

  function mountView() {
    return mount(NextPricesView, {
      global: { plugins: [createPinia()], stubs: { UiSelect: SelectStub } },
    });
  }

  async function openFormAndPickProduct(wrapper: ReturnType<typeof mountView>) {
    await wrapper.find('[data-testid="price-create-open"]').trigger('click');
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('DeepSeek PAYG'))!
      .trigger('click');
    await flushPromises();
  }

  function selectOptionByText(wrapper: ReturnType<typeof mountView>, testId: string, text: string) {
    return wrapper
      .find(`[data-testid="${testId}"]`)
      .findAll('.stub-option')
      .find((el) => el.text().includes(text))!
      .trigger('click');
  }

  it('renders price snapshots with resolved product names and prices', async () => {
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="prices-table"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('DeepSeek PAYG');
    expect(wrapper.text()).toContain('deepseek-chat');
    expect(wrapper.text()).toContain('¥2.0000 / 1M');
    expect(wrapper.text()).toContain('$16.0000 / 1M');
    expect(wrapper.text()).toContain('人工录入');
  });

  it('renders a wildcard per-call row as all models with a per-call unit', async () => {
    mockApi.listPrices.mockResolvedValue([
      price({
        id: '0093',
        modelId: '*',
        priceDimension: 'WEB_SEARCH_CALL',
        priceUnit: 'PER_CALL',
        unitPrice: 0.5,
      }),
    ]);
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.text()).toContain('所有模型');
    expect(wrapper.text()).toContain('网页搜索（按次）');
    expect(wrapper.text()).toContain('¥0.5000 / 次');
  });

  it('degrades gracefully when a snapshot has no unit price (#PH20-A)', async () => {
    mockApi.listPrices.mockResolvedValue([price({ id: '0091', unitPrice: undefined })]);
    const wrapper = mountView();
    await flushPromises();

    const cell = wrapper.find('.next-prices__price');
    expect(cell.exists()).toBe(true);
    expect(cell.text()).not.toContain('NaN');
    expect(cell.text()).not.toContain('undefined');
  });

  it('does not present a null unit price as a real ¥0.0000 (#PH20-A)', async () => {
    mockApi.listPrices.mockResolvedValue([
      price({ id: '0092', unitPrice: null as unknown as number }),
    ]);
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('.next-prices__price').text()).not.toContain('0.0000');
  });

  it('creates a token price snapshot and reloads', async () => {
    mockApi.createPrice.mockResolvedValue(price({ id: '0042' }));
    const wrapper = mountView();
    await flushPromises();
    const callsBefore = (mockApi.listPrices as ReturnType<typeof vi.fn>).mock.calls.length;

    await openFormAndPickProduct(wrapper);
    const model = wrapper.find('[data-testid="price-create-model"]');
    await model.setValue('deepseek-chat');
    const unit = wrapper.find('[data-testid="price-create-unit"]');
    await unit.setValue('2.5');
    await wrapper.find('[data-testid="price-create-tier-from"]').setValue('0');
    await wrapper.find('[data-testid="price-create-tier-to"]').setValue('1000000');
    // 默认 INPUT/CNY/MANUAL 已选 — currency 切 USD
    await selectOptionByText(wrapper, 'price-create-currency', 'USD（$）');
    await flushPromises();
    await wrapper.find('[data-testid="price-create-submit"]').trigger('click');
    await flushPromises();

    expect(mockApi.createPrice).toHaveBeenCalledWith({
      providerProductId: product.id,
      modelId: 'deepseek-chat',
      priceDimension: 'INPUT',
      currency: 'USD',
      unitPrice: '2.5',
      source: 'MANUAL',
      tierFromTokens: 0,
      tierToTokens: 1000000,
    });
    expect((mockApi.listPrices as ReturnType<typeof vi.fn>).mock.calls.length).toBeGreaterThan(
      callsBefore,
    );
  });

  it('offers six dimensions; per-call fixes the wildcard model, MANUAL source and disables tiers', async () => {
    mockApi.createPrice.mockResolvedValue(
      price({ id: '0044', priceDimension: 'WEB_SEARCH_CALL', priceUnit: 'PER_CALL' }),
    );
    const wrapper = mountView();
    await flushPromises();
    await openFormAndPickProduct(wrapper);

    const optionTexts = wrapper
      .find('[data-testid="price-create-type"]')
      .findAll('.stub-option')
      .map((el) => el.text());
    expect(optionTexts).toEqual([
      '输入（每百万 Token）',
      '输出（每百万 Token）',
      '缓存读（每百万 Token）',
      '缓存写（每百万 Token）',
      '网页搜索（每次）',
      '网页抓取（每次）',
    ]);

    await selectOptionByText(wrapper, 'price-create-type', '网页搜索（每次）');
    await flushPromises();

    const model = wrapper.find('[data-testid="price-create-model"]');
    expect((model.element as HTMLInputElement).value).toBe('所有模型');
    expect(model.attributes('disabled')).toBeDefined();
    expect(wrapper.find('[data-testid="price-create-model-wildcard"]').exists()).toBe(true);
    expect(
      wrapper.find('[data-testid="price-create-tier-from"]').attributes('disabled'),
    ).toBeDefined();
    expect(
      wrapper.find('[data-testid="price-create-tier-to"]').attributes('disabled'),
    ).toBeDefined();
    expect(
      wrapper
        .find('[data-testid="price-create-source"]')
        .findAll('.stub-option')
        .map((el) => el.text()),
    ).toEqual(['人工录入']);
    expect(wrapper.text()).toContain('单价（每次）');

    await wrapper.find('[data-testid="price-create-unit"]').setValue('0.5');
    await wrapper.find('[data-testid="price-create-submit"]').trigger('click');
    await flushPromises();

    expect(mockApi.createPrice).toHaveBeenCalledWith({
      providerProductId: product.id,
      modelId: '*',
      priceDimension: 'WEB_SEARCH_CALL',
      currency: 'CNY',
      unitPrice: '0.5',
      source: 'MANUAL',
    });
  });

  it('allows an explicit zero unit price and submits it unchanged', async () => {
    mockApi.createPrice.mockResolvedValue(
      price({
        id: '0045',
        modelId: '*',
        priceDimension: 'WEB_SEARCH_CALL',
        priceUnit: 'PER_CALL',
        unitPrice: 0,
      }),
    );
    const wrapper = mountView();
    await flushPromises();
    await openFormAndPickProduct(wrapper);

    await selectOptionByText(wrapper, 'price-create-type', '网页搜索（每次）');
    await flushPromises();

    const unit = wrapper.find('[data-testid="price-create-unit"]');
    expect(unit.attributes('min')).toBe('0');
    await unit.setValue('0');
    await flushPromises();

    const submit = wrapper.find('[data-testid="price-create-submit"]');
    expect(submit.attributes('disabled')).toBeUndefined();
    await submit.trigger('click');
    await flushPromises();

    expect(mockApi.createPrice).toHaveBeenCalledWith({
      providerProductId: product.id,
      modelId: '*',
      priceDimension: 'WEB_SEARCH_CALL',
      currency: 'CNY',
      unitPrice: '0',
      source: 'MANUAL',
    });
  });

  it('renders an explicit zero price as ¥0.0000, not a missing-price dash', async () => {
    mockApi.listPrices.mockResolvedValue([
      price({
        id: '0094',
        modelId: '*',
        priceDimension: 'WEB_SEARCH_CALL',
        priceUnit: 'PER_CALL',
        unitPrice: 0,
      }),
    ]);
    const wrapper = mountView();
    await flushPromises();

    const cell = wrapper.find('.next-prices__price');
    expect(cell.text()).toContain('¥0.0000 / 次');
    expect(cell.text()).not.toContain('—');
  });

  it('refuses a negative unit price', async () => {
    const wrapper = mountView();
    await flushPromises();
    await openFormAndPickProduct(wrapper);

    await wrapper.find('[data-testid="price-create-model"]').setValue('deepseek-chat');
    await wrapper.find('[data-testid="price-create-unit"]').setValue('-1');
    await flushPromises();

    const submit = wrapper.find('[data-testid="price-create-submit"]');
    expect(submit.attributes('disabled')).toBeDefined();
    await submit.trigger('click');
    await flushPromises();
    expect(mockApi.createPrice).not.toHaveBeenCalled();
  });

  it('refuses the wildcard model for token dimensions', async () => {
    const wrapper = mountView();
    await flushPromises();
    await openFormAndPickProduct(wrapper);

    await wrapper.find('[data-testid="price-create-model"]').setValue('*');
    await wrapper.find('[data-testid="price-create-unit"]').setValue('1');
    await flushPromises();

    expect(
      wrapper.find('[data-testid="price-create-submit"]').attributes('disabled'),
    ).toBeDefined();
  });

  it('blocks submission without a unit price', async () => {
    const wrapper = mountView();
    await flushPromises();

    await openFormAndPickProduct(wrapper);
    await wrapper.find('[data-testid="price-create-model"]').setValue('deepseek-chat');
    await flushPromises();

    expect(
      wrapper.find('[data-testid="price-create-submit"]').attributes('disabled'),
    ).toBeDefined();
    await wrapper.find('[data-testid="price-create-submit"]').trigger('click');
    await flushPromises();
    expect(mockApi.createPrice).not.toHaveBeenCalled();
  });

  it('syncs from the price source and reports skipped non-CNY products', async () => {
    mockApi.syncPrices.mockResolvedValue(
      syncReport({ skippedNonCnyProducts: ['deepseek-payg-api'] }),
    );
    const wrapper = mountView();
    await flushPromises();
    const callsBefore = (mockApi.listPrices as ReturnType<typeof vi.fn>).mock.calls.length;

    await wrapper.find('[data-testid="price-sync"]').trigger('click');
    await flushPromises();

    expect(mockApi.syncPrices).toHaveBeenCalled();
    const messages = toastState.items.map((t) => t.message);
    expect(messages.some((m) => m.includes('写入 6 条') && m.includes('未变化 2 条'))).toBe(true);
    expect(messages.some((m) => m.includes('未匹配 1 条'))).toBe(true);
    expect(messages.some((m) => m.includes('跳过非 CNY 产品 1 个'))).toBe(true);
    expect((mockApi.listPrices as ReturnType<typeof vi.fn>).mock.calls.length).toBeGreaterThan(
      callsBefore,
    );
  });
});
