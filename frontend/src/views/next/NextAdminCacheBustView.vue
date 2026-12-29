<script setup lang="ts">
/**
 * NextAdminCacheBustView — /app/admin/cache-bust admin page (ADR-0031 D3).
 *
 * Zero-content prompt-cache bust profiler: compares consecutive turns of a
 * session using only the four 8-byte (16 hex char) irreversible structural
 * hashes (tools_hash, system_hash, prefix_hash, params_hash), credential
 * switches, and turn spacing — zero prompt, code, tool payload, or response
 * text is ever read or stored.
 */
import { computed, onMounted, ref } from 'vue';
import * as api from '@/api';
import { ApiError } from '@/api/http';
import { UiButton, UiInput, UiStatusBadge, UiTable } from '@/ui';
import { countWhenLoaded } from '@/utils/load-state';
import { localDateTime } from '@/utils/datetime';
import type {
  ProfiledSessionSummary,
  SessionCacheBustReport,
  TurnDiagnosis,
} from '@/types/generated-api';

type Tone = 'success' | 'info' | 'warning' | 'danger' | 'neutral';

interface EnrichedTurn extends TurnDiagnosis {
  turnNumber: number;
  changedTools: boolean;
  changedSystem: boolean;
  changedPrefix: boolean;
  changedParams: boolean;
}

const sessions = ref<ProfiledSessionSummary[]>([]);
const sessionsLoading = ref(true);
const sessionsError = ref('');
const sessionsRequestId = ref('');

const querySessionId = ref('');
const activeSessionId = ref('');
const report = ref<SessionCacheBustReport | null>(null);
const reportLoading = ref(false);
const reportError = ref('');
const reportRequestId = ref('');

// Sequence guard prevents stale responses from overwriting newer queries.
let diagnoseSeq = 0;

const sessionColumns = [
  { key: 'sessionId', title: '会话 ID', minWidth: '220px' },
  { key: 'turns', title: '总轮次', width: '90px', align: 'right' as const },
  { key: 'cacheHitTurns', title: '命中轮次', width: '96px', align: 'right' as const },
  { key: 'hitRate', title: '命中率', width: '96px', align: 'right' as const },
  { key: 'lastOccurredAt', title: '最近请求', width: '170px' },
  { key: 'actions', title: '操作', width: '90px', align: 'center' as const },
];

const turnColumns = [
  { key: 'turnNumber', title: '#', width: '56px', align: 'right' as const },
  { key: 'occurredAt', title: '时间', width: '164px' },
  { key: 'modelId', title: '模型', minWidth: '150px' },
  { key: 'deltaSeconds', title: '间隔', width: '80px', align: 'right' as const },
  {
    key: 'tokens',
    title: 'Token（输入 / 读缓存 / 写缓存）',
    width: '210px',
    align: 'right' as const,
  },
  { key: 'reason', title: '归因与建议', minWidth: '220px' },
  { key: 'fingerprints', title: '四段结构指纹（8B 不可逆哈希）', minWidth: '300px' },
];

const reasonMeta: Record<string, { label: string; tone: Tone; hint: string }> = {
  FIRST_TURN: { label: '首轮冷启动', tone: 'neutral', hint: '' },
  CACHE_HIT: { label: '缓存命中', tone: 'success', hint: '' },
  TOOLS_MUTATED: {
    label: '工具定义变化',
    tone: 'danger',
    hint: '固定 MCP/工具定义排序',
  },
  SYSTEM_PROMPT_DYNAMIC: {
    label: 'System 动态变化',
    tone: 'danger',
    hint: '移除 System 中的动态时间戳/变量',
  },
  PARAMS_CHANGED: {
    label: '采样参数变化',
    tone: 'warning',
    hint: '保持会话内模型与采样参数稳定',
  },
  CREDENTIAL_SWITCHED: {
    label: '凭证切换',
    tone: 'warning',
    hint: '上游凭证变化导致冷启动',
  },
  HISTORY_REWRITTEN: {
    label: '历史前缀改写',
    tone: 'warning',
    hint: '避免裁剪或重写早期历史消息',
  },
  TTL_EXPIRED: {
    label: 'TTL 过期 (>300s)',
    tone: 'info',
    hint: '可为该 Key 开启 BREAKPOINTS_1H',
  },
  UNKNOWN_MISS: {
    label: '上游未命中',
    tone: 'neutral',
    hint: '指纹未变化，可能为上游节点驱逐',
  },
};

function reasonMetaOf(reason?: string | null): { label: string; tone: Tone; hint: string } {
  if (!reason) return { label: '—', tone: 'neutral', hint: '' };
  return reasonMeta[reason] ?? { label: reason, tone: 'neutral', hint: '' };
}

const enrichedTurns = computed<EnrichedTurn[]>(() => {
  const list = report.value?.turns ?? [];
  return list.map((turn, idx) => {
    const prev = idx > 0 ? (list[idx - 1] ?? null) : null;
    return {
      ...turn,
      turnNumber: idx + 1,
      changedTools: prev !== null && prev.toolsHash !== turn.toolsHash,
      changedSystem: prev !== null && prev.systemHash !== turn.systemHash,
      changedPrefix: prev !== null && prev.prefixHash !== turn.prefixHash,
      changedParams: prev !== null && prev.paramsHash !== turn.paramsHash,
    };
  });
});

function asTurn(row: Record<string, unknown>): EnrichedTurn {
  return row as unknown as EnrichedTurn;
}

function formatRate(hit?: number | null, total?: number | null): string {
  const h = hit ?? 0;
  const t = total ?? 0;
  if (t <= 0) return '—';
  return `${Math.round((h / t) * 100)}%`;
}

function statValue(value?: number | null): string {
  if (reportLoading.value || reportError.value) return '—';
  return (value ?? 0).toLocaleString();
}

const effectiveHitRate = computed(() => {
  if (reportLoading.value || reportError.value || !report.value) return '—';
  const total = report.value.totalTurns ?? 0;
  if (total <= 1) return '—';
  const hits = report.value.cacheHitTurns ?? 0;
  return `${Math.round((hits / (total - 1)) * 100)}%`;
});

function formatDelta(seconds?: number | null): string {
  if (seconds === null || seconds === undefined) return '—';
  return `${seconds}s`;
}

function formatTokenCount(value?: number | null): string {
  if (value === null || value === undefined) return '—';
  return value.toLocaleString();
}

function hashText(value?: string | null): string {
  return value && value.length > 0 ? value : '—';
}

async function diagnose(sessionId: string) {
  const trimmed = sessionId.trim();
  if (!trimmed) return;
  activeSessionId.value = trimmed;
  querySessionId.value = trimmed;
  reportLoading.value = true;
  reportError.value = '';
  reportRequestId.value = '';
  const seq = ++diagnoseSeq;
  try {
    const res = await api.adminDiagnoseCacheBust(trimmed);
    if (seq !== diagnoseSeq) return;
    report.value = res;
  } catch (error) {
    if (seq !== diagnoseSeq) return;
    report.value = null;
    if (error instanceof ApiError) {
      reportError.value = error.message;
      reportRequestId.value = error.requestId ?? '';
    } else {
      reportError.value = '加载缓存诊断报告失败。';
    }
  } finally {
    if (seq === diagnoseSeq) {
      reportLoading.value = false;
    }
  }
}

async function loadSessions() {
  sessionsLoading.value = true;
  sessionsError.value = '';
  sessionsRequestId.value = '';
  try {
    const rows = await api.adminListCacheBustSessions(20);
    sessions.value = rows;
    if (!activeSessionId.value && rows.length > 0 && rows[0]?.sessionId) {
      await diagnose(rows[0].sessionId);
    }
  } catch (error) {
    sessions.value = [];
    if (error instanceof ApiError) {
      sessionsError.value = error.message;
      sessionsRequestId.value = error.requestId ?? '';
    } else {
      sessionsError.value = '加载已采集会话列表失败。';
    }
  } finally {
    sessionsLoading.value = false;
  }
}

function submitQuery() {
  void diagnose(querySessionId.value);
}

onMounted(loadSessions);
</script>

<template>
  <div class="ui-page next-cache-bust">
    <header class="ui-page-header">
      <div>
        <h1 class="ui-page-title">缓存诊断</h1>
        <p class="ui-page-desc">
          零正文 Prompt Cache 击穿诊断仪（ADR-0031 D3）：仅比对 4 段 8 字节不可逆结构指纹（Tools /
          System / Prefix / Params）与轮次间隔，不读取、不留存任何提示词或代码正文。
        </p>
      </div>
    </header>

    <section class="ui-panel next-cache-bust__query">
      <form class="next-cache-bust__query-form" @submit.prevent="submitQuery">
        <UiInput
          v-model="querySessionId"
          placeholder="输入 sessionId 诊断指定会话"
          aria-label="会话 ID"
          data-testid="cache-bust-session-input"
        />
        <UiButton
          variant="primary"
          type="submit"
          :disabled="!querySessionId.trim() || reportLoading"
          data-testid="cache-bust-query-submit"
        >
          诊断会话
        </UiButton>
        <UiButton
          variant="ghost"
          type="button"
          :loading="sessionsLoading"
          data-testid="cache-bust-refresh-sessions"
          @click="loadSessions"
        >
          刷新列表
        </UiButton>
      </form>
    </section>

    <div
      v-if="sessionsError"
      class="ui-alert ui-alert--error"
      data-testid="cache-bust-sessions-error"
    >
      {{ sessionsError
      }}<span v-if="sessionsRequestId" class="ui-request-id">
        requestId: {{ sessionsRequestId }}</span
      >
    </div>

    <section class="ui-panel next-cache-bust__section">
      <div class="ui-panel-toolbar">
        <span class="ui-panel-title">已采集会话</span>
        <span class="ui-panel-sub"
          >共 {{ countWhenLoaded(sessionsError, sessions.length) }} 个会话</span
        >
      </div>
      <UiTable
        :columns="sessionColumns"
        :data="sessions"
        :loading="sessionsLoading"
        :error="sessionsError"
        row-key="sessionId"
        empty-title="没有已采集的诊断会话"
        empty-description="开启 MIQROKEY_GATEWAY_CACHE_PROFILER_ENABLED=true 后，网关将自动记录 32 字节不可逆结构指纹（不含正文）。"
        data-testid="cache-bust-sessions-table"
        @retry="loadSessions"
      >
        <template #sessionId="{ row }">
          <span class="ui-mono">{{ (row as ProfiledSessionSummary).sessionId || '—' }}</span>
        </template>
        <template #turns="{ row }">
          <span class="ui-num">{{
            ((row as ProfiledSessionSummary).turns ?? 0).toLocaleString()
          }}</span>
        </template>
        <template #cacheHitTurns="{ row }">
          <span class="ui-num">{{
            ((row as ProfiledSessionSummary).cacheHitTurns ?? 0).toLocaleString()
          }}</span>
        </template>
        <template #hitRate="{ row }">
          <span class="ui-num">{{
            formatRate(
              (row as ProfiledSessionSummary).cacheHitTurns,
              (row as ProfiledSessionSummary).turns,
            )
          }}</span>
        </template>
        <template #lastOccurredAt="{ row }">
          {{ localDateTime((row as ProfiledSessionSummary).lastOccurredAt) }}
        </template>
        <template #actions="{ row }">
          <UiButton
            variant="link"
            size="sm"
            data-testid="cache-bust-session-inspect"
            @click="diagnose((row as ProfiledSessionSummary).sessionId || '')"
          >
            诊断
          </UiButton>
        </template>
      </UiTable>
    </section>

    <section
      v-if="activeSessionId"
      class="ui-panel next-cache-bust__section"
      data-testid="cache-bust-report-panel"
    >
      <div class="ui-panel-toolbar">
        <span class="ui-panel-title"
          >会话诊断 · <span class="ui-mono">{{ activeSessionId }}</span></span
        >
        <span class="ui-panel-sub">T=Tools · S=System · P=Prefix · M=Params</span>
      </div>

      <div
        v-if="reportError"
        class="ui-alert ui-alert--error next-cache-bust__inline-alert"
        data-testid="cache-bust-report-error"
      >
        {{ reportError
        }}<span v-if="reportRequestId" class="ui-request-id">
          requestId: {{ reportRequestId }}</span
        >
      </div>

      <div class="next-cache-bust__stats" data-testid="cache-bust-stats">
        <div class="next-cache-bust__stat" data-testid="cache-bust-stat-total">
          <span class="next-cache-bust__stat-label">总轮次</span>
          <span class="next-cache-bust__stat-value ui-num">{{
            statValue(report?.totalTurns)
          }}</span>
        </div>
        <div class="next-cache-bust__stat" data-testid="cache-bust-stat-hits">
          <span class="next-cache-bust__stat-label">缓存命中</span>
          <span class="next-cache-bust__stat-value ui-num">{{
            statValue(report?.cacheHitTurns)
          }}</span>
        </div>
        <div class="next-cache-bust__stat" data-testid="cache-bust-stat-busts">
          <span class="next-cache-bust__stat-label">击穿次数</span>
          <span class="next-cache-bust__stat-value ui-num">{{ statValue(report?.bustTurns) }}</span>
        </div>
        <div class="next-cache-bust__stat" data-testid="cache-bust-stat-rate">
          <span class="next-cache-bust__stat-label">有效命中率</span>
          <span class="next-cache-bust__stat-value ui-num">{{ effectiveHitRate }}</span>
        </div>
      </div>

      <UiTable
        :columns="turnColumns"
        :data="enrichedTurns"
        :loading="reportLoading"
        :error="reportError"
        row-key="usageEventId"
        empty-title="该会话没有诊断轮次记录"
        empty-description="请确认会话 ID 正确且已开启缓存击穿诊断指纹采集。"
        data-testid="cache-bust-turns-table"
        @retry="diagnose(activeSessionId)"
      >
        <template #turnNumber="{ row }">
          <span class="ui-num">{{ asTurn(row).turnNumber }}</span>
        </template>
        <template #occurredAt="{ row }">
          {{ localDateTime(asTurn(row).occurredAt) }}
        </template>
        <template #modelId="{ row }">
          <span class="ui-mono">{{ asTurn(row).modelId || '—' }}</span>
        </template>
        <template #deltaSeconds="{ row }">
          <span class="ui-num">{{ formatDelta(asTurn(row).deltaSeconds) }}</span>
        </template>
        <template #tokens="{ row }">
          <span class="ui-num next-cache-bust__tokens">
            {{ formatTokenCount(asTurn(row).inputTokens) }} /
            {{ formatTokenCount(asTurn(row).cacheReadTokens) }} /
            {{ formatTokenCount(asTurn(row).cacheCreationTokens) }}
          </span>
        </template>
        <template #reason="{ row }">
          <div class="next-cache-bust__reason">
            <UiStatusBadge
              variant="pill"
              :tone="reasonMetaOf(asTurn(row).reason).tone"
              :label="reasonMetaOf(asTurn(row).reason).label"
              data-testid="cache-bust-reason-badge"
            />
            <span
              v-if="reasonMetaOf(asTurn(row).reason).hint"
              class="next-cache-bust__hint"
              data-testid="cache-bust-reason-hint"
            >
              {{ reasonMetaOf(asTurn(row).reason).hint }}
            </span>
          </div>
        </template>
        <template #fingerprints="{ row }">
          <div class="next-cache-bust__fps" data-testid="cache-bust-fingerprints">
            <span
              class="next-cache-bust__fp ui-mono"
              :class="{ 'next-cache-bust__fp--changed': asTurn(row).changedTools }"
              data-testid="cache-bust-fp-tools"
              >T:{{ hashText(asTurn(row).toolsHash) }}</span
            >
            <span
              class="next-cache-bust__fp ui-mono"
              :class="{ 'next-cache-bust__fp--changed': asTurn(row).changedSystem }"
              data-testid="cache-bust-fp-system"
              >S:{{ hashText(asTurn(row).systemHash) }}</span
            >
            <span
              class="next-cache-bust__fp ui-mono"
              :class="{ 'next-cache-bust__fp--changed': asTurn(row).changedPrefix }"
              data-testid="cache-bust-fp-prefix"
              >P:{{ hashText(asTurn(row).prefixHash) }}</span
            >
            <span
              class="next-cache-bust__fp ui-mono"
              :class="{ 'next-cache-bust__fp--changed': asTurn(row).changedParams }"
              data-testid="cache-bust-fp-params"
              >M:{{ hashText(asTurn(row).paramsHash) }}</span
            >
          </div>
        </template>
      </UiTable>
    </section>
  </div>
</template>

<style scoped>
.ui-alert {
  padding: var(--ui-space-3) var(--ui-space-4);
  margin-bottom: var(--ui-space-4);
  border-radius: var(--ui-radius-control);
  font-size: var(--ui-font-size-sm);
}

.ui-alert--error {
  background: var(--ui-danger-bg);
  color: var(--ui-danger-fg);
}

.next-cache-bust__query {
  padding: var(--ui-space-3) var(--ui-space-4);
  margin-bottom: var(--ui-space-4);
}

.next-cache-bust__query-form {
  display: flex;
  align-items: center;
  gap: var(--ui-space-3);
  max-width: 680px;
}

.next-cache-bust__query-form :deep(.ui-field) {
  flex: 1;
  min-width: 0;
}

.next-cache-bust__section {
  margin-bottom: var(--ui-space-5);
}

.next-cache-bust__inline-alert {
  margin: var(--ui-space-3) var(--ui-space-4) 0;
}

.ui-panel-title {
  font-size: var(--ui-font-size-sm);
  font-weight: var(--ui-weight-semibold);
  color: var(--ui-foreground);
}

.next-cache-bust__stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--ui-space-3);
  padding: var(--ui-space-4);
  border-bottom: 1px solid var(--ui-border-muted);
}

.next-cache-bust__stat {
  display: flex;
  flex-direction: column;
  gap: var(--ui-space-1);
  padding: var(--ui-space-3);
  background: var(--ui-muted);
  border: 1px solid var(--ui-border-muted);
  border-radius: var(--ui-radius-control);
}

.next-cache-bust__stat-label {
  font-size: var(--ui-font-size-xs);
  color: var(--ui-foreground-secondary);
}

.next-cache-bust__stat-value {
  font-size: var(--ui-font-size-lg);
  font-weight: var(--ui-weight-semibold);
}

.next-cache-bust__tokens {
  font-size: var(--ui-font-size-xs);
  color: var(--ui-foreground-secondary);
  white-space: nowrap;
}

.next-cache-bust__reason {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--ui-space-1);
}

.next-cache-bust__hint {
  font-size: var(--ui-font-size-xs);
  color: var(--ui-foreground-secondary);
}

.next-cache-bust__fps {
  display: flex;
  flex-wrap: wrap;
  gap: var(--ui-space-1);
}

.next-cache-bust__fp {
  display: inline-block;
  padding: 2px 6px;
  font-size: var(--ui-font-size-xs);
  border-radius: var(--ui-radius-control);
  background: var(--ui-muted);
  border: 1px solid var(--ui-border-muted);
  color: var(--ui-foreground-secondary);
}

.next-cache-bust__fp--changed {
  background: var(--ui-warning-bg);
  border-color: var(--ui-warning-fg);
  color: var(--ui-warning-fg);
  font-weight: var(--ui-weight-medium);
}
</style>
