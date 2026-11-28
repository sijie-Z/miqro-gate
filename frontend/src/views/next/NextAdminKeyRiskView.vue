<script setup lang="ts">
/**
 * NextAdminKeyRiskView — /app/admin/key-risk admin page.
 *
 * Read-only inventory of the tenant's ACTIVE Virtual Keys that hit at least one
 * posture risk: never expires, unused beyond the stale window, or expiring
 * within 7 days. The page never writes: it only lists and labels. Counts come
 * from the server (they cover every ACTIVE key, including health rows the table
 * does not show).
 */
import { computed, onMounted, ref } from 'vue';
import * as api from '@/api';
import { ApiError } from '@/api/http';
import { UiStatusBadge, UiTable } from '@/ui';
import { countWhenLoaded } from '@/utils/load-state';
import { localDateTime } from '@/utils/datetime';
import type { KeyRisk, VirtualKeyRiskView } from '@/types/generated-api';

const data = ref<VirtualKeyRiskView | null>(null);
const loading = ref(true);
const loadError = ref('');
const loadRequestId = ref('');

const columns = [
  { key: 'name', title: 'Key 名', minWidth: '180px' },
  { key: 'owner', title: '属主', width: '150px' },
  { key: 'project', title: '项目', width: '150px' },
  { key: 'purpose', title: '用途', width: '140px' },
  { key: 'createdAt', title: '创建时间', width: '170px' },
  { key: 'lastUsedAt', title: '最后使用', width: '170px' },
  { key: 'expiresAt', title: '到期时间', width: '170px' },
  { key: 'risks', title: '风险标签', minWidth: '220px' },
];

const purposeText: Record<string, string> = {
  CLAUDE_CODE: 'Claude Code',
  CLAUDE_DESKTOP: 'Claude Desktop',
  CODEX: 'Codex',
  CUSTOM: '自定义',
};

type Tone = 'info' | 'warning' | 'danger' | 'neutral';

/**
 * The three risk codes are contract values (api-contract §5.28). Colour follows
 * urgency: expiring soon is the nearest deadline, stale is next, never-expires
 * is informational. The label always carries the meaning, never colour alone.
 */
const riskMeta: Record<string, { label: string; tone: Tone }> = {
  NEVER_EXPIRES: { label: '永不过期', tone: 'info' },
  STALE: { label: '长期未用', tone: 'warning' },
  EXPIRING_SOON: { label: '即将过期', tone: 'danger' },
};

const rows = computed<KeyRisk[]>(() => data.value?.keys ?? []);

const stats = computed(() => [
  { key: 'total', label: '活跃 Key', value: data.value?.totalActive },
  { key: 'never', label: '永不过期', value: data.value?.neverExpires },
  { key: 'stale', label: '长期未用', value: data.value?.stale },
  { key: 'expiring', label: '即将过期', value: data.value?.expiringSoon },
]);

function statValue(value?: number | null): string {
  // #1120/#1104: a count is a conclusion about a successful read. While the
  // read is in flight, or after it failed, the number is unknown — not zero.
  if (loading.value || loadError.value) return '—';
  return (value ?? 0).toLocaleString();
}

function riskMetaOf(code: string): { label: string; tone: Tone } {
  return riskMeta[code] ?? { label: code, tone: 'neutral' };
}

function purposeOf(row: KeyRisk): string {
  return row.purpose ? (purposeText[row.purpose] ?? row.purpose) : '—';
}

function lastUsedOf(row: KeyRisk): string {
  return row.lastUsedAt ? localDateTime(row.lastUsedAt) : '从未使用';
}

function expiresAtOf(row: KeyRisk): string {
  return row.expiresAt ? localDateTime(row.expiresAt) : '永不过期';
}

async function load() {
  loading.value = true;
  loadError.value = '';
  try {
    data.value = await api.adminVirtualKeyRisks();
  } catch (error) {
    if (error instanceof ApiError) {
      loadError.value = error.message;
      loadRequestId.value = error.requestId ?? '';
    }
  } finally {
    loading.value = false;
  }
}

onMounted(load);
</script>

<template>
  <div class="ui-page next-key-risk">
    <header class="ui-page-header">
      <div>
        <h1 class="ui-page-title">密钥风险</h1>
        <p class="ui-page-desc">
          只读清单：跨用户展示活跃 Virtual Key
          中永不过期、长期未用与即将到期的风险项；不会修改或停用任何 Key。
        </p>
      </div>
    </header>

    <div v-if="loadError" class="ui-alert ui-alert--error">
      {{ loadError
      }}<span v-if="loadRequestId" class="ui-request-id"> requestId: {{ loadRequestId }}</span>
    </div>

    <section class="next-key-risk__stats" data-testid="key-risk-stats">
      <div
        v-for="stat in stats"
        :key="stat.key"
        class="next-key-risk__stat"
        :data-testid="`key-risk-stat-${stat.key}`"
      >
        <span class="next-key-risk__stat-label">{{ stat.label }}</span>
        <span class="next-key-risk__stat-value ui-num">{{ statValue(stat.value) }}</span>
      </div>
    </section>

    <section class="ui-panel">
      <div class="ui-panel-toolbar">
        <span class="ui-panel-sub"
          >共 {{ countWhenLoaded(loadError, rows.length) }} 个风险 Key</span
        >
        <span class="ui-panel-sub"
          >判定窗口 {{ data?.staleDays ?? 90 }} 天 · 即将过期 = 7 天内到期</span
        >
      </div>
      <UiTable
        :columns="columns"
        :data="rows"
        :loading="loading"
        row-key="id"
        empty-title="没有命中风险的 Key"
        empty-description="所有活跃 Key 都未命中永不过期、长期未用或即将过期风险。"
        data-testid="key-risk-table"
        :error="loadError"
        @retry="load"
      >
        <template #name="{ row }">
          <span class="next-key-risk__key-name">{{ (row as KeyRisk).name || '未命名' }}</span>
        </template>
        <template #owner="{ row }">{{ (row as KeyRisk).username || '—' }}</template>
        <template #project="{ row }">{{ (row as KeyRisk).projectName || '—' }}</template>
        <template #purpose="{ row }">{{ purposeOf(row as KeyRisk) }}</template>
        <template #createdAt="{ row }">{{ localDateTime((row as KeyRisk).createdAt) }}</template>
        <template #lastUsedAt="{ row }">
          <span v-if="(row as KeyRisk).lastUsedAt">{{ lastUsedOf(row as KeyRisk) }}</span>
          <span v-else class="next-key-risk__never-used" data-testid="key-risk-never-used">{{
            lastUsedOf(row as KeyRisk)
          }}</span>
        </template>
        <template #expiresAt="{ row }">{{ expiresAtOf(row as KeyRisk) }}</template>
        <template #risks="{ row }">
          <span class="next-key-risk__risks" data-testid="key-risk-tags">
            <UiStatusBadge
              v-for="code in (row as KeyRisk).risks ?? []"
              :key="code"
              variant="pill"
              :tone="riskMetaOf(code).tone"
              :label="riskMetaOf(code).label"
            />
          </span>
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

.next-key-risk__stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--ui-space-3);
  margin-bottom: var(--ui-space-5);
}

.next-key-risk__stat {
  display: flex;
  flex-direction: column;
  gap: var(--ui-space-1);
  padding: var(--ui-space-3);
  background: var(--ui-muted);
  border: 1px solid var(--ui-border-muted);
  border-radius: var(--ui-radius-control);
}

.next-key-risk__stat-label {
  font-size: var(--ui-font-size-xs);
  color: var(--ui-foreground-secondary);
}

.next-key-risk__stat-value {
  font-size: var(--ui-font-size-lg);
  font-weight: var(--ui-weight-semibold);
}

.next-key-risk__key-name {
  font-weight: var(--ui-weight-medium);
}

.next-key-risk__risks {
  display: inline-flex;
  flex-wrap: wrap;
  gap: var(--ui-space-2);
}

.next-key-risk__never-used {
  color: var(--ui-foreground-secondary);
}
</style>
