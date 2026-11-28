import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import NextAdminKeyRiskView from '@/views/next/NextAdminKeyRiskView.vue';
import * as api from '@/api';
import { ApiError } from '@/api/http';
import type { KeyRisk, VirtualKeyRiskView } from '@/types/generated-api';
import type { ProblemDetails } from '@/types/api';

vi.mock('@/api', () => ({
  adminVirtualKeyRisks: vi.fn(),
}));

const mockApi = vi.mocked(api);

const key = (overrides: Partial<KeyRisk> = {}): KeyRisk => ({
  id: 'k1',
  name: 'legacy-key',
  userId: 'u1',
  username: 'alice',
  projectId: 'p1',
  projectName: 'Project One',
  purpose: 'CLAUDE_CODE',
  createdAt: '2026-11-01T08:00:00Z',
  lastUsedAt: '2026-11-28T08:00:00Z',
  expiresAt: null,
  risks: ['NEVER_EXPIRES'],
  ...overrides,
});

const view = (overrides: Partial<VirtualKeyRiskView> = {}): VirtualKeyRiskView => ({
  generatedAt: '2026-11-29T12:00:00Z',
  staleDays: 90,
  totalActive: 5,
  neverExpires: 1,
  stale: 2,
  expiringSoon: 1,
  keys: [
    key(),
    key({ id: 'k2', name: 'old-key', lastUsedAt: '2026-08-01T08:00:00Z', risks: ['STALE'] }),
    key({
      id: 'k3',
      name: 'soon-key',
      expiresAt: '2026-12-02T08:00:00Z',
      risks: ['EXPIRING_SOON'],
    }),
  ],
  ...overrides,
});

describe('NextAdminKeyRiskView', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.resetAllMocks();
  });

  function mountView() {
    return mount(NextAdminKeyRiskView, { global: { plugins: [createPinia()] } });
  }

  it('renders the four posture counters and the risk rows', async () => {
    mockApi.adminVirtualKeyRisks.mockResolvedValue(view());
    const wrapper = mountView();
    await flushPromises();

    const total = wrapper.find('[data-testid="key-risk-stat-total"]');
    expect(total.text()).toContain('活跃 Key');
    expect(total.text()).toContain('5');
    expect(wrapper.find('[data-testid="key-risk-stat-never"]').text()).toContain('1');
    expect(wrapper.find('[data-testid="key-risk-stat-stale"]').text()).toContain('2');
    expect(wrapper.find('[data-testid="key-risk-stat-expiring"]').text()).toContain('1');

    const rows = wrapper.findAll('tbody tr');
    expect(rows).toHaveLength(3);
    expect(rows[0]!.text()).toContain('legacy-key');
    expect(rows[0]!.text()).toContain('alice');
    expect(rows[0]!.text()).toContain('Project One');
    expect(rows[0]!.find('[data-testid="key-risk-tags"]').text()).toContain('永不过期');
    expect(rows[1]!.find('[data-testid="key-risk-tags"]').text()).toContain('长期未用');
    expect(rows[2]!.find('[data-testid="key-risk-tags"]').text()).toContain('即将过期');
  });

  it('shows 从未使用 when lastUsedAt is empty, instead of a blank cell', async () => {
    mockApi.adminVirtualKeyRisks.mockResolvedValue(
      view({ keys: [key({ id: 'nu', name: 'never-used', lastUsedAt: null })] }),
    );
    const wrapper = mountView();
    await flushPromises();

    const cell = wrapper.find('[data-testid="key-risk-never-used"]');
    expect(cell.exists()).toBe(true);
    expect(cell.text()).toBe('从未使用');
  });

  it('shows an explicit empty state instead of an empty table', async () => {
    mockApi.adminVirtualKeyRisks.mockResolvedValue(
      view({ totalActive: 3, neverExpires: 0, stale: 0, expiringSoon: 0, keys: [] }),
    );
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.text()).toContain('没有命中风险的 Key');
    expect(wrapper.text()).toContain('所有活跃 Key 都未命中永不过期、长期未用或即将过期风险。');
    // No data rows: the empty state replaces them.
    expect(wrapper.findAll('tbody tr')).toHaveLength(1);
  });

  it('#1120: a failed read shows dashes, never a fabricated zero', async () => {
    mockApi.adminVirtualKeyRisks.mockRejectedValue(
      new ApiError({
        type: 'about:blank',
        title: 'Internal Server Error',
        status: 500,
        code: 'INTERNAL',
        detail: 'read failed',
        requestId: 'req-1',
      } as ProblemDetails),
    );
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="key-risk-stat-total"]').text()).toContain('—');
    expect(wrapper.find('[data-testid="key-risk-stat-expiring"]').text()).toContain('—');
    expect(wrapper.find('[data-testid="table-load-failed"]').exists()).toBe(true);
  });
});
