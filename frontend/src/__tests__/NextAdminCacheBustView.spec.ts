import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import NextAdminCacheBustView from '@/views/next/NextAdminCacheBustView.vue';
import * as api from '@/api';
import { ApiError } from '@/api/http';
import type { ProfiledSessionSummary, SessionCacheBustReport } from '@/types/generated-api';

vi.mock('@/api', () => ({
  adminListCacheBustSessions: vi.fn(),
  adminDiagnoseCacheBust: vi.fn(),
}));

const mockApi = vi.mocked(api);

function sessionsFixture(): ProfiledSessionSummary[] {
  return [
    {
      sessionId: 'sess-alpha',
      turns: 4,
      cacheHitTurns: 2,
      lastOccurredAt: '2026-12-29T08:00:00Z',
    },
    {
      sessionId: 'sess-beta',
      turns: 2,
      cacheHitTurns: 0,
      lastOccurredAt: '2026-12-29T07:00:00Z',
    },
  ];
}

function reportFixture(sessionId = 'sess-alpha'): SessionCacheBustReport {
  return {
    sessionId,
    totalTurns: 9,
    cacheHitTurns: 1,
    bustTurns: 7,
    turns: [
      {
        usageEventId: 'u1',
        occurredAt: '2026-12-29T08:00:00Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1200,
        cacheReadTokens: 0,
        cacheCreationTokens: 1200,
        deltaSeconds: null,
        reason: 'FIRST_TURN',
        toolsHash: '1111111111111111',
        systemHash: '2222222222222222',
        prefixHash: '3333333333333333',
        paramsHash: '4444444444444444',
      },
      {
        usageEventId: 'u2',
        occurredAt: '2026-12-29T08:00:20Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 150,
        cacheReadTokens: 1200,
        cacheCreationTokens: 0,
        deltaSeconds: 20,
        reason: 'CACHE_HIT',
        toolsHash: '1111111111111111',
        systemHash: '2222222222222222',
        prefixHash: '3333333333333333',
        paramsHash: '4444444444444444',
      },
      {
        usageEventId: 'u3',
        occurredAt: '2026-12-29T08:00:40Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1350,
        cacheReadTokens: 0,
        cacheCreationTokens: 1350,
        deltaSeconds: 20,
        reason: 'TOOLS_MUTATED',
        toolsHash: 'aaaaaaaaaaaaaaaa',
        systemHash: '2222222222222222',
        prefixHash: '3333333333333333',
        paramsHash: '4444444444444444',
      },
      {
        usageEventId: 'u4',
        occurredAt: '2026-12-29T08:01:00Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1400,
        cacheReadTokens: 0,
        cacheCreationTokens: 1400,
        deltaSeconds: 20,
        reason: 'SYSTEM_PROMPT_DYNAMIC',
        toolsHash: 'aaaaaaaaaaaaaaaa',
        systemHash: 'bbbbbbbbbbbbbbbb',
        prefixHash: '3333333333333333',
        paramsHash: '4444444444444444',
      },
      {
        usageEventId: 'u5',
        occurredAt: '2026-12-29T08:01:20Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1420,
        cacheReadTokens: 0,
        cacheCreationTokens: 1420,
        deltaSeconds: 20,
        reason: 'PARAMS_CHANGED',
        toolsHash: 'aaaaaaaaaaaaaaaa',
        systemHash: 'bbbbbbbbbbbbbbbb',
        prefixHash: '3333333333333333',
        paramsHash: 'cccccccccccccccc',
      },
      {
        usageEventId: 'u6',
        occurredAt: '2026-12-29T08:01:40Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1420,
        cacheReadTokens: 0,
        cacheCreationTokens: 1420,
        deltaSeconds: 20,
        reason: 'CREDENTIAL_SWITCHED',
        toolsHash: 'aaaaaaaaaaaaaaaa',
        systemHash: 'bbbbbbbbbbbbbbbb',
        prefixHash: '3333333333333333',
        paramsHash: 'cccccccccccccccc',
      },
      {
        usageEventId: 'u7',
        occurredAt: '2026-12-29T08:02:00Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1420,
        cacheReadTokens: 0,
        cacheCreationTokens: 1420,
        deltaSeconds: 20,
        reason: 'HISTORY_REWRITTEN',
        toolsHash: 'aaaaaaaaaaaaaaaa',
        systemHash: 'bbbbbbbbbbbbbbbb',
        prefixHash: 'dddddddddddddddd',
        paramsHash: 'cccccccccccccccc',
      },
      {
        usageEventId: 'u8',
        occurredAt: '2026-12-29T08:08:00Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1420,
        cacheReadTokens: 0,
        cacheCreationTokens: 1420,
        deltaSeconds: 360,
        reason: 'TTL_EXPIRED',
        toolsHash: 'aaaaaaaaaaaaaaaa',
        systemHash: 'bbbbbbbbbbbbbbbb',
        prefixHash: 'dddddddddddddddd',
        paramsHash: 'cccccccccccccccc',
      },
      {
        usageEventId: 'u9',
        occurredAt: '2026-12-29T08:08:30Z',
        modelId: 'claude-sonnet-4-5',
        inputTokens: 1420,
        cacheReadTokens: 0,
        cacheCreationTokens: 1420,
        deltaSeconds: 30,
        reason: 'UNKNOWN_MISS',
        toolsHash: 'aaaaaaaaaaaaaaaa',
        systemHash: 'bbbbbbbbbbbbbbbb',
        prefixHash: 'dddddddddddddddd',
        paramsHash: 'cccccccccccccccc',
      },
    ],
  };
}

describe('NextAdminCacheBustView (ADR-0031 D3)', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.resetAllMocks();
  });

  function mountView() {
    return mount(NextAdminCacheBustView, { global: { plugins: [createPinia()] } });
  }

  it('loads profiled sessions, auto-diagnoses the first session, renders all 9 reasons and highlights changed segments', async () => {
    mockApi.adminListCacheBustSessions.mockResolvedValue(sessionsFixture());
    mockApi.adminDiagnoseCacheBust.mockResolvedValue(reportFixture('sess-alpha'));

    const wrapper = mountView();
    await flushPromises();

    expect(mockApi.adminListCacheBustSessions).toHaveBeenCalledWith(20);
    expect(mockApi.adminDiagnoseCacheBust).toHaveBeenCalledWith('sess-alpha');

    const sessionRows = wrapper.findAll('[data-testid="cache-bust-sessions-table"] tbody tr');
    expect(sessionRows).toHaveLength(2);
    expect(sessionRows[0]!.text()).toContain('sess-alpha');
    expect(sessionRows[0]!.text()).toContain('50%');

    expect(wrapper.find('[data-testid="cache-bust-stat-total"]').text()).toContain('9');
    expect(wrapper.find('[data-testid="cache-bust-stat-hits"]').text()).toContain('1');
    expect(wrapper.find('[data-testid="cache-bust-stat-busts"]').text()).toContain('7');
    expect(wrapper.find('[data-testid="cache-bust-stat-rate"]').text()).toContain('13%');

    const turnRows = wrapper.findAll('[data-testid="cache-bust-turns-table"] tbody tr');
    expect(turnRows).toHaveLength(9);

    const badges = turnRows.map((row) =>
      row.find('[data-testid="cache-bust-reason-badge"]').text(),
    );
    expect(badges).toEqual([
      '首轮冷启动',
      '缓存命中',
      '工具定义变化',
      'System 动态变化',
      '采样参数变化',
      '凭证切换',
      '历史前缀改写',
      'TTL 过期 (>300s)',
      '上游未命中',
    ]);

    expect(turnRows[2]!.find('[data-testid="cache-bust-reason-hint"]').text()).toContain(
      '固定 MCP/工具定义排序',
    );
    expect(turnRows[3]!.find('[data-testid="cache-bust-reason-hint"]').text()).toContain(
      '移除 System 中的动态时间戳/变量',
    );
    expect(turnRows[7]!.find('[data-testid="cache-bust-reason-hint"]').text()).toContain(
      'BREAKPOINTS_1H',
    );

    // Changed fingerprint segments get highlighted relative to the previous turn.
    expect(turnRows[2]!.find('[data-testid="cache-bust-fp-tools"]').classes()).toContain(
      'next-cache-bust__fp--changed',
    );
    expect(turnRows[2]!.find('[data-testid="cache-bust-fp-system"]').classes()).not.toContain(
      'next-cache-bust__fp--changed',
    );
    expect(turnRows[3]!.find('[data-testid="cache-bust-fp-system"]').classes()).toContain(
      'next-cache-bust__fp--changed',
    );
    expect(turnRows[4]!.find('[data-testid="cache-bust-fp-params"]').classes()).toContain(
      'next-cache-bust__fp--changed',
    );
    expect(turnRows[6]!.find('[data-testid="cache-bust-fp-prefix"]').classes()).toContain(
      'next-cache-bust__fp--changed',
    );
  });

  it('supports clicking inspect on another session and manual sessionId search', async () => {
    mockApi.adminListCacheBustSessions.mockResolvedValue(sessionsFixture());
    mockApi.adminDiagnoseCacheBust
      .mockResolvedValueOnce(reportFixture('sess-alpha'))
      .mockResolvedValueOnce({
        sessionId: 'sess-beta',
        totalTurns: 1,
        cacheHitTurns: 0,
        bustTurns: 0,
        turns: [],
      })
      .mockResolvedValueOnce({
        sessionId: 'sess-manual',
        totalTurns: 2,
        cacheHitTurns: 1,
        bustTurns: 0,
        turns: [],
      });

    const wrapper = mountView();
    await flushPromises();

    const inspectButtons = wrapper.findAll('[data-testid="cache-bust-session-inspect"]');
    await inspectButtons[1]!.trigger('click');
    await flushPromises();
    expect(mockApi.adminDiagnoseCacheBust).toHaveBeenCalledWith('sess-beta');
    expect(wrapper.find('[data-testid="cache-bust-stat-rate"]').text()).toContain('—');

    await wrapper.find('[data-testid="cache-bust-session-input"]').setValue('sess-manual');
    await wrapper.find('form').trigger('submit');
    await flushPromises();
    expect(mockApi.adminDiagnoseCacheBust).toHaveBeenCalledWith('sess-manual');
    expect(wrapper.find('[data-testid="cache-bust-stat-rate"]').text()).toContain('100%');
  });

  it('shows visible error alerts and dash stats when API calls fail', async () => {
    mockApi.adminListCacheBustSessions.mockRejectedValue(
      new ApiError({
        type: 'about:blank',
        status: 500,
        code: 'INTERNAL',
        detail: '诊断查询失败',
        requestId: 'req-bust-1',
        title: 'Error',
      }),
    );

    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="cache-bust-sessions-error"]').text()).toContain(
      '诊断查询失败',
    );
    expect(wrapper.find('[data-testid="cache-bust-sessions-error"]').text()).toContain(
      'req-bust-1',
    );

    mockApi.adminDiagnoseCacheBust.mockRejectedValue(
      new ApiError({
        type: 'about:blank',
        status: 500,
        code: 'INTERNAL',
        detail: '会话读取失败',
        requestId: 'req-bust-2',
        title: 'Error',
      }),
    );
    await wrapper.find('[data-testid="cache-bust-session-input"]').setValue('bad-session');
    await wrapper.find('form').trigger('submit');
    await flushPromises();

    expect(wrapper.find('[data-testid="cache-bust-report-error"]').text()).toContain(
      '会话读取失败',
    );
    expect(wrapper.find('[data-testid="cache-bust-stat-total"]').text()).toContain('—');
    expect(wrapper.find('[data-testid="cache-bust-stat-rate"]').text()).toContain('—');
  });
});
