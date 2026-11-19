import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { defineComponent } from 'vue';
import NextCostView from '@/views/next/NextCostView.vue';
import * as api from '@/api';
import { toastState } from '@/ui/toast';
import type { BudgetView, UsageCost, UsageSummary } from '@/types/generated-api';

vi.mock('@/api', () => ({
  adminUsageSummary: vi.fn(),
  adminBudgets: vi.fn(),
  listProjects: vi.fn(),
  putProjectBudget: vi.fn(),
  deleteProjectBudget: vi.fn(),
}));

const mockApi = vi.mocked(api);

const SelectStub = defineComponent({
  name: 'UiSelect',
  props: {
    modelValue: { type: String, default: '' },
    options: { type: Array, default: () => [] },
    label: { type: String, default: '' },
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

const summary = (project: boolean): UsageSummary => ({
  groupBy: project ? 'project' : 'day',
  groups: project
    ? [
        {
          groupKey: 'p1',
          label: 'Core AI',
          requests: { upstream: 100, coalesced: 2, l1Hit: 5, l2Hit: 0 },
          tokens: { input: 100_000, output: 40_000, cacheRead: 0, cacheCreation: 0 },
          cost: {
            upstreamPaid: '1.000000',
            projectAllocated: '1.500000',
            gatewayObserved: '0.010000',
          } as unknown as UsageCost,
        },
        {
          groupKey: 'p2',
          label: 'QA 回归',
          requests: { upstream: 50, coalesced: 0, l1Hit: 0, l2Hit: 0 },
          tokens: { input: 20_000, output: 8_000, cacheRead: 0, cacheCreation: 0 },
          cost: {
            upstreamPaid: '0.200000',
            projectAllocated: '0.300000',
            gatewayObserved: '0.002000',
          } as unknown as UsageCost,
        },
      ]
    : [
        {
          groupKey: '2026-09-03',
          label: '2026-09-03',
          requests: { upstream: 150, coalesced: 2, l1Hit: 5, l2Hit: 0 },
          tokens: { input: 120_000, output: 48_000, cacheRead: 0, cacheCreation: 0 },
          cost: {
            upstreamPaid: '1.200000',
            projectAllocated: '1.800000',
            gatewayObserved: '0.012000',
          } as unknown as UsageCost,
        },
      ],
  totals: {
    groupKey: '__totals__',
    label: '合计',
    requests: { upstream: 150, coalesced: 2, l1Hit: 5, l2Hit: 0 },
    tokens: { input: 120_000, output: 48_000, cacheRead: 12_000, cacheCreation: 0 },
    cost: {
      upstreamPaid: '1.200000',
      projectAllocated: '1.800000',
      savedByGatewayCache: '0.040000',
      gatewayObserved: '0.012000',
    } as unknown as UsageCost,
  },
});

const budget = (overrides: Partial<BudgetView> = {}): BudgetView =>
  ({
    projectId: 'p1',
    projectCode: 'CORE',
    projectName: 'Core AI',
    month: '2026-09',
    amount: '1000',
    currency: 'CNY',
    alertThresholdPct: '80',
    status: 'ACTIVE',
    spent: '900',
    spentPct: '90',
    level: 'WARNING',
    ...overrides,
  }) as unknown as BudgetView;

describe('NextCostView', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.resetAllMocks();
    toastState.items.splice(0);
    document.body.innerHTML = '';
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) =>
      q.groupBy === 'day' ? summary(false) : { ...summary(true), groupBy: q.groupBy ?? 'project' },
    );
    mockApi.adminBudgets.mockResolvedValue([budget()]);
    mockApi.listProjects.mockResolvedValue([
      {
        id: 'p1',
        code: 'CORE',
        name: 'Core AI',
        status: 'ACTIVE',
        projectTag: 'core-ai',
        createdAt: '2026-08-01T00:00:00Z',
      },
      {
        id: 'p2',
        code: 'QA',
        name: 'QA 回归',
        status: 'ACTIVE',
        projectTag: 'qa',
        createdAt: '2026-08-01T00:00:00Z',
      },
    ]);
  });

  function mountView() {
    return mount(NextCostView, {
      global: { plugins: [createPinia()], stubs: { UiSelect: SelectStub } },
    });
  }

  it('renders cost stats, project table with shares and budget rows', async () => {
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-stats"]').text()).toContain('¥1.8000');
    expect(wrapper.find('[data-testid="cost-stats"]').text()).toContain('缓存节省');
    expect(wrapper.find('[data-testid="cost-table"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('Core AI');
    expect(wrapper.text()).toContain('83.3%'); // 1.5 / 1.8
    expect(wrapper.find('[data-testid="budget-summary"]').text()).toContain('¥1000.0000');
    expect(wrapper.find('[data-testid="budget-row"]').text()).toContain('预警');
  });

  it('#1097: draws each row a composition bar for the figure it prints, from the same basis', async () => {
    const withSplit = summary(true);
    // Only the first group carries a split: the second has none to draw, and the bar
    // renders nothing there rather than a rail that claims something it cannot say.
    withSplit.groups![0]!.cost = {
      ...withSplit.groups![0]!.cost,
      gatewayObservedParts: { input: 0.9, output: 0.4, cacheRead: 0.1, cacheCreation: 0.1 },
    } as unknown as UsageCost;
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) => ({
      ...withSplit,
      groupBy: q.groupBy ?? 'project',
    }));

    const wrapper = mountView();
    await flushPromises();

    const bars = wrapper.findAll('[data-testid="cost-split-bar"]');
    // Only the row that has a split gets a bar: a rail under a figure we cannot break
    // down would be a mark claiming something it cannot say.
    expect(bars).toHaveLength(1);
    // The column prints projectAllocated (1.50), so the bar has to be the observed
    // split — the paid split covers different rows and would explain another number.
    expect(bars[0]!.attributes('aria-label')).toBe(
      '分摊成本构成：输入 ¥0.9000 · 输出 ¥0.4000 · 缓存读 ¥0.1000 · 缓存写 ¥0.1000（合计 ¥1.5000）',
    );
  });

  it('#1203: shows input and output cost as columns that add up to the row total', async () => {
    const withSplit = summary(true);
    const g0 = withSplit.groups![0]!;
    // input + output = 0.9 + 0.4 = 1.3 of the row's 1.5; cacheRead/cacheCreation
    // make up the remaining 0.2 (issue #1203 asks for the two dominant ones).
    g0.cost = {
      ...g0.cost,
      gatewayObservedParts: { input: 0.9, output: 0.4, cacheRead: 0.1, cacheCreation: 0.1 },
    } as unknown as UsageCost;
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) => ({
      ...withSplit,
      groupBy: q.groupBy ?? 'project',
    }));

    const wrapper = mountView();
    await flushPromises();

    const headers = wrapper.findAll('[data-testid="cost-table"] thead th').map((th) => th.text());
    expect(headers).toContain('输入成本');
    expect(headers).toContain('输出成本');

    const firstRow = wrapper.findAll('[data-testid="cost-table"] tbody tr')[0]!.text();
    expect(firstRow).toContain('¥0.9000');
    expect(firstRow).toContain('¥0.4000');
    // 输入 + 输出 + 缓存读 + 缓存写 must equal the 分摊成本 figure printed beside them.
    expect(firstRow).toContain('¥1.5000');
  });

  it('#1203: an unpriced row shows the dash, not ¥0.0000, in both component columns', async () => {
    const unpriced = summary(true);
    // No parts at all: the group carries a total but was never broken down.
    unpriced.groups![0]!.cost = { projectAllocated: 1.5 } as unknown as UsageCost;
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) => ({
      ...unpriced,
      groupBy: q.groupBy ?? 'project',
    }));

    const wrapper = mountView();
    await flushPromises();

    const cells = wrapper.findAll('[data-testid="cost-table"] tbody tr')[0]!.findAll('td');
    const texts = cells.map((c) => c.text());
    // A zero here would claim "this cost nothing", which is the misreading #878
    // exists to prevent; the honest cell is the same dash the report uses elsewhere.
    expect(texts).not.toContain('¥0.0000');
    expect(texts.filter((t) => t === '—').length).toBeGreaterThanOrEqual(2);
  });

  it('#1104: a failed load shows unknown on the cost cards, not ¥0.0000', async () => {
    mockApi.adminUsageSummary.mockRejectedValue(
      new (await import('@/api/http')).ApiError({
        type: 'about:blank',
        status: 500,
        code: 'INTERNAL',
        detail: '数据库不可用',
        requestId: 'req-500',
        title: 'Error',
      }),
    );

    const wrapper = mountView();
    await flushPromises();

    const stats = wrapper.find('[data-testid="cost-stats"]');
    expect(stats.text()).not.toContain('¥0.0000');
    expect(stats.text()).toContain('—');
    expect(stats.text()).toContain('加载失败');
  });

  it('shows a dash, not 0.0%, when there is no total to take a share of (#853)', async () => {
    // Every row unpriced: the total is 0, so 0/0 — the share cannot be computed.
    // Printing 0.0% would read as "this project accounts for none of the spend",
    // and the column would sum to 0% instead of 100%.
    const unpriced = summary(true);
    unpriced.groups = unpriced.groups!.map((g) => ({
      ...g,
      cost: {
        upstreamPaid: '0',
        projectAllocated: '0',
        gatewayObserved: '0',
      } as unknown as UsageCost,
    }));
    unpriced.totals!.cost = {
      upstreamPaid: '0',
      projectAllocated: '0',
      gatewayObserved: '0',
    } as unknown as UsageCost;
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) => ({
      ...unpriced,
      groupBy: q.groupBy ?? 'project',
    }));

    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-table"]').text()).not.toContain('0.0%');
    const dashes = wrapper.findAll('[data-testid="cost-share-undefined"]');
    expect(dashes.length).toBe(2);
    expect(dashes[0]?.text()).toBe('—');
  });

  it('still reports a genuine zero share when the total is non-zero', async () => {
    // The guard must not swallow a real zero: QA 回归 costs nothing while the
    // total is 1.5, and that is a true 0%, not an unknown.
    const mixed = summary(true);
    mixed.groups![1]!.cost = {
      upstreamPaid: '0',
      projectAllocated: '0',
      gatewayObserved: '0',
    } as unknown as UsageCost;
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) => ({
      ...mixed,
      groupBy: q.groupBy ?? 'project',
    }));

    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-table"]').text()).toContain('0.0%');
    expect(wrapper.findAll('[data-testid="cost-share-undefined"]').length).toBe(0);
  });

  it('#801: marks both cost cards as not-a-total when a gap exists', async () => {
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) => {
      const base = q.groupBy === 'day' ? summary(false) : summary(true);
      return {
        ...base,
        groupBy: q.groupBy ?? 'project',
        totals: {
          ...base.totals,
          pricingStatus: 'PARTIAL',
          unpriced: { unpricedEvents: 617, unavailableEvents: 565 },
        },
      } as never;
    });

    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-unpriced-total"]').text()).toContain('未定价');
    expect(wrapper.find('[data-testid="cost-unpriced-upstream"]').text()).toContain('未定价');
  });

  it('#801: leaves fully priced costs unmarked', async () => {
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-unpriced-total"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="cost-unpriced-upstream"]').exists()).toBe(false);
  });

  it('#790: says the saving is a lower bound when hits could not be priced', async () => {
    mockApi.adminUsageSummary.mockImplementation(async (q: { groupBy?: string }) => {
      const base = q.groupBy === 'day' ? summary(false) : summary(true);
      return {
        ...base,
        groupBy: q.groupBy ?? 'project',
        totals: { ...base.totals, unpriced: { unpricedHitEvents: 4 } },
      } as never;
    });

    const wrapper = mountView();
    await flushPromises();

    const card = wrapper.find('[data-testid="cost-stat-cache-saved"]');
    expect(card.text()).toContain('下界');
    expect(card.text()).toContain('4');
  });

  it('#790: leaves a fully priced saving without the lower-bound note', async () => {
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-stat-cache-saved"]').text()).not.toContain('下界');
  });

  it('switches to the day table', async () => {
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="cost-mode-day"]').trigger('click');
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-day-table"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('2026-09-03');
  });

  it('saves a new budget through the dialog', async () => {
    mockApi.putProjectBudget.mockResolvedValue(budget({ amount: '500' as unknown as number }));
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="budget-create-open"]').trigger('click');
    await flushPromises();
    // Dialog teleports to body.
    const projectButton = Array.from(
      document.querySelectorAll('.stub-option'),
    ) as HTMLButtonElement[];
    const pick = projectButton.find((b) => b.textContent?.includes('QA 回归'));
    expect(pick).toBeTruthy();
    pick!.click();
    await flushPromises();

    const setInput = (testid: string, value: string) => {
      const el = document.querySelector(`[data-testid="${testid}"]`) as HTMLInputElement;
      const setter = Object.getOwnPropertyDescriptor(
        window.HTMLInputElement.prototype,
        'value',
      )?.set;
      setter?.call(el, value);
      el.dispatchEvent(new Event('input', { bubbles: true }));
    };
    setInput('budget-amount', '500');
    setInput('budget-threshold', '70');
    await flushPromises();
    (document.querySelector('[data-testid="budget-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.putProjectBudget).toHaveBeenCalledWith('p2', {
      month: expect.stringMatching(/^\d{4}-\d{2}$/),
      amount: 500,
      alertThresholdPct: 70,
    });
  });

  it('deletes a budget through the confirmation gate', async () => {
    mockApi.deleteProjectBudget.mockResolvedValue(undefined);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="budget-delete"]').trigger('click');
    await flushPromises();

    const buttons = Array.from(document.querySelectorAll('button')) as HTMLButtonElement[];
    const confirm = buttons.find(
      (b) => b.textContent?.trim() === '删除' && b.className.includes('ui-btn--danger'),
    );
    expect(confirm).toBeTruthy();
    confirm!.click();
    await flushPromises();

    expect(mockApi.deleteProjectBudget).toHaveBeenCalledWith('p1', '2026-09');
  });

  /**
   * #1291: 面板的「月」必须是后端解释这个月名时用的那个日历月。
   * `month=YYYY-MM` 由服务端按 **UTC 日历月** 解析成窗口
   * （AdminBudgetService.spend() → UsageStatsService.summary(from, to)），
   * 告警引擎也在同一窗口上评估 BUDGET_THRESHOLD；而这里过去用 new Date()
   * 的本地 getter 造月名。UTC+8 的浏览器在本地 10-01 00:00–08:00 之间会
   * 请求 2026-10 —— 那个 UTC 窗口还没开始：面板显示 已用 0 / 正常，
   * 而告警引擎此刻评估的是仍在跑的 2026-09。
   *
   * 断言本身与时区无关（该瞬时在 UTC 就是 9 月）；它在 UTC+8 下复现红，
   * 因为那时本地月已经是 10 月。只伪造 Date，flushPromises 的 setTimeout
   * 仍是真时钟。
   */
  it('#1291: 预算面板取的是 UTC 日历月，与后端窗口同口径', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-09-30T16:30:00Z')); // 本地(UTC+8) = 2026-10-01 00:30
    try {
      mountView();
      await flushPromises();

      expect(mockApi.adminBudgets).toHaveBeenCalledWith('2026-09');
    } finally {
      vi.useRealTimers();
    }
  });

  it('shows the top-consumer and cache-hit token cards (I15)', async () => {
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cost-stat-top-consumer"]').text()).toContain('Core AI');
    expect(wrapper.find('[data-testid="cost-stat-top-consumer"]').text()).toContain('140.0k');
    expect(wrapper.find('[data-testid="cost-stat-cache-tokens"]').text()).toContain('12.0k');
    expect(mockApi.adminUsageSummary).toHaveBeenCalledWith(
      expect.objectContaining({ groupBy: 'user' }),
    );
  });

  it('switches to the consumer/model/month dimensions (I15)', async () => {
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="cost-mode-user"]').trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('调用方');

    await wrapper.find('[data-testid="cost-mode-model"]').trigger('click');
    await flushPromises();
    expect(mockApi.adminUsageSummary).toHaveBeenCalledWith(
      expect.objectContaining({ groupBy: 'model' }),
    );

    await wrapper.find('[data-testid="cost-mode-month"]').trigger('click');
    await flushPromises();
    expect(mockApi.adminUsageSummary).toHaveBeenCalledWith(
      expect.objectContaining({ groupBy: 'month' }),
    );
    expect(wrapper.text()).toContain('月份');
    expect(wrapper.find('[data-testid="cost-table"]').exists()).toBe(true);
  });

  it('#1160: a failed project read in the budget dialog is visible, with retry', async () => {
    mockApi.listProjects.mockRejectedValue(
      new (await import('@/api/http')).ApiError({
        type: 'about:blank',
        status: 500,
        code: 'INTERNAL',
        detail: '数据库不可用',
        requestId: 'req-projects',
        title: 'Error',
      }),
    );
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="budget-create-open"]').trigger('click');
    await flushPromises();

    // Before the fix the picker was simply empty and the save gate said
    // 「请选择项目。」 — nothing told the user the list itself had failed to load.
    const error = document.querySelector('[data-testid="budget-projects-error"]');
    expect(error, 'the failed project read must be visible').toBeTruthy();
    expect(error!.textContent).toContain('数据库不可用');
    const retry = document.querySelector(
      '[data-testid="budget-projects-retry"]',
    ) as HTMLButtonElement;
    expect(retry, 'a retry entry must exist').toBeTruthy();

    // Retry goes through the same loader and offers the projects. While the
    // re-read is in flight the button must say so (disabled/spinner) — the
    // dialog otherwise shows a bare empty picker and no sign of progress.
    let release: ((value: unknown) => void) | null = null;
    mockApi.listProjects.mockImplementation(
      () =>
        new Promise((resolve) => {
          release = resolve as (value: unknown) => void;
        }),
    );
    retry.click();
    await flushPromises();

    expect(retry.disabled, 'retry must disable while the re-read is in flight').toBe(true);

    release!([
      {
        id: 'p1',
        code: 'CORE',
        name: 'Core AI',
        status: 'ACTIVE',
        projectTag: 'core-ai',
        createdAt: '2026-08-01T00:00:00Z',
      },
      {
        id: 'p2',
        code: 'QA',
        name: 'QA 回归',
        status: 'ACTIVE',
        projectTag: 'qa',
        createdAt: '2026-08-01T00:00:00Z',
      },
    ]);
    await flushPromises();

    expect(mockApi.listProjects).toHaveBeenCalledTimes(2);
    const options = Array.from(document.querySelectorAll('.stub-option')).map((o) => o.textContent);
    expect(options.some((o) => o?.includes('QA 回归'))).toBe(true);
  });
});
