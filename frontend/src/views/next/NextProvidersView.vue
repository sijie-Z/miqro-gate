<script setup lang="ts">
/**
 * NextProvidersView — /app/providers v2 admin page (U2 platform batch).
 * Behaviour parity with the legacy providers page: catalogue of provider
 * product instances with protocol / base host / implementation / balance
 * source columns.
 */
import { computed, onMounted, ref, watch } from 'vue';
import * as api from '@/api';
import { countWhenLoaded } from '@/utils/load-state';
import { localDateTime } from '@/utils/datetime';
import { ApiError } from '@/api/http';
import {
  UiButton,
  UiDialog,
  UiInput,
  UiPageGuide,
  UiStatusBadge,
  UiTable,
  UiTooltip,
  toast,
} from '@/ui';
import ProviderBrandChip from '@/components/ProviderBrandChip.vue';
import type { ProviderProductView } from '@/types/api';
import type {
  CredentialView,
  Grant,
  ModelCatalogRow,
  SubscriptionView,
} from '@/types/generated-api';
import { PROVIDERS_GUIDE } from '@/content/pageGuides';

const products = ref<ProviderProductView[]>([]);
const loading = ref(true);
const loadError = ref('');
const loadRequestId = ref('');
// 依赖与目录元数据（#657）：一次并行取订阅/凭证/授权/全量模型目录，聚合成
// 列表上的「模型数 / 凭证数 / 授权数」——删除或停用前的轻量影响面。
const subscriptions = ref<SubscriptionView[]>([]);
const credentials = ref<CredentialView[]>([]);
const grants = ref<Grant[]>([]);
const catalogModels = ref<ModelCatalogRow[]>([]);

// ADR-0032: Track 2 (TENANT_CUSTOM) capability & dialog state (default OFF).
const customProductsEnabled = ref(false);
const allowedCustomProtocols = ref<string[]>([
  'ANTHROPIC_MESSAGES',
  'OPENAI_CHAT_COMPLETIONS',
  'OPENAI_RESPONSES',
  'OPENAI_COMPATIBLE',
  'GEMINI_GENERATE_CONTENT',
]);
const customDialogVisible = ref(false);
const customSaving = ref(false);
const customError = ref('');
const customForm = ref({
  productCode: 'custom:',
  displayName: '',
  baseUrl: '',
  protocols: ['OPENAI_COMPATIBLE'] as string[],
  authSchemeType: 'bearer' as 'bearer' | 'header',
  authHeaderName: 'x-api-key',
});

// UiTable slot rows arrive as loose Records; the catalogue list always returns
// complete product rows, so cast back to the handwritten view type (which is
// deliberately kept in @/types/api, not migrated to the generated hub).
function productOf(row: unknown): ProviderProductView {
  return row as unknown as ProviderProductView;
}

const columns = [
  { key: 'provider', title: '供应商', width: '220px' },
  { key: 'product', title: '产品', minWidth: '220px' },
  { key: 'protocols', title: '协议', width: '190px' },
  { key: 'baseUrl', title: '接入地址', minWidth: '220px' },
  { key: 'catalog', title: '模型目录', width: '110px' },
  { key: 'implementationStatus', title: '实现状态', width: '130px' },
  { key: 'balanceAuthority', title: '余额来源', width: '120px' },
  { key: 'deps', title: '依赖', width: '150px' },
  { key: 'actions', title: '操作', width: '200px' },
];

function implTone(status: string): 'success' | 'warning' | 'danger' | 'neutral' {
  switch (status) {
    case 'VERIFIED':
      return 'success';
    case 'IMPLEMENTED':
      return 'warning';
    case 'DEGRADED':
      return 'danger';
    default:
      return 'neutral';
  }
}

const implLabel: Record<string, string> = {
  DRAFT: '草稿',
  DOCUMENTED: '已文档化',
  VERIFIED: '已验证',
  IMPLEMENTED: '已实现',
  DEGRADED: '降级',
  DISABLED: '已停用',
};

// Status-badge explainers (#651) — the state ladder as defined in
// docs/provider-catalog.md §2, so the badge alone is not the whole story.
const implHint: Record<string, string> = {
  DRAFT: '产品条目已创建，尚未完成资料整理。',
  DOCUMENTED: '官方资料已确认设计与接入方式；适配器尚未完成验证。详见「接入文档」。',
  IMPLEMENTED: '适配器与 Mock 契约测试已完成，等待真实凭证验证。',
  VERIFIED: '已用真实供应商凭证完成契约测试。',
  DEGRADED: '部分能力只能本地估算或人工核对，详见接入文档。',
  DISABLED: '该产品实例已停用，不再用于新建凭证。',
};

function implHintOf(status: string): string {
  return implHint[status] ?? '实现状态含义见接入文档。';
}

// Adapter-status persistent warning (#735). docs/provider-adapter-contract.md
// promises "生产默认目录只启用 VERIFIED 产品 … 页面必须持续警告": a badge plus
// a hover tooltip is not persistent, so every product whose status is not
// VERIFIED carries a visible warning in the list and in its detail surface.
// Display only — this never changes which products are enabled or usable.
function isUnverified(status: string): boolean {
  return status !== 'VERIFIED';
}

const unverifiedCount = computed(
  () => products.value.filter((product) => isUnverified(product.implementationStatus)).length,
);

// Per-provider docs deep links (#651): docs/provider-catalog.md §3.1–3.8 each
// cover one provider's endpoints, auth and reference materials. Anchor slugs
// follow GitHub's heading ids for the Chinese headings; an unknown provider
// falls back to the doc top.
const DOC_URL = 'https://github.com/sijie-Z/miqro-gate/blob/develop/docs/provider-catalog.md';
const DOC_ANCHORS: Record<string, string> = {
  aliyun: '32-阿里云百炼-model-studio',
  baidu: '36-百度千帆',
  deepseek: '38-deepseek-官方-api',
  minimax: '34-minimax',
  moonshot: '35-kimi--moonshot',
  tencent: '31-腾讯云-tokenhub',
  volcengine: '37-火山引擎方舟',
  zhipu: '33-智谱-glm',
};

function docUrl(product: ProviderProductView): string {
  const anchor = DOC_ANCHORS[product.providerSlug];
  return anchor ? `${DOC_URL}#${anchor}` : DOC_URL;
}

function balanceLabel(authority: string): string {
  switch (authority) {
    case 'OFFICIAL_API':
      return '官方 API';
    case 'LOCAL_ESTIMATE':
      return '本地估算';
    case 'UNAVAILABLE':
      return '不可用';
    default:
      return authority;
  }
}

// F18 model-catalog maintenance (manual entry fallback)
const modelsProduct = ref<ProviderProductView | null>(null);
const modelsVisible = ref(false);
const models = ref<ModelCatalogRow[]>([]);
const modelsLoading = ref(false);
const modelsError = ref('');
const modelForm = ref({ modelId: '', displayName: '' });
const modelSaving = ref(false);
const modelError = ref('');
const modelIdError = ref('');
watch(
  () => modelForm.value.modelId,
  () => {
    if (modelIdError.value) modelIdError.value = '';
  },
);
// Model probe (#346, I4): admin-triggered official catalog fetch
const probeStatus = ref<api.ModelProbeStatus | null>(null);
const probing = ref(false);
const probeError = ref('');

// #552 model test-run (console 在线调试): one real chat call per credential×model
const testRunVisible = ref(false);
const testRunModelId = ref('');
const testRunPrompt = ref('');
const testRunning = ref(false);
const testRunError = ref('');
const testRunResult = ref<api.ModelTestRunResult | null>(null);

function openTestRun(modelId: string) {
  testRunModelId.value = modelId;
  testRunPrompt.value = '';
  testRunError.value = '';
  testRunResult.value = null;
  testRunVisible.value = true;
}

async function runTestRun() {
  const product = modelsProduct.value;
  if (!product || !testRunModelId.value) {
    return;
  }
  testRunning.value = true;
  testRunError.value = '';
  testRunResult.value = null;
  try {
    testRunResult.value = await api.adminTestRunModel(
      product.id,
      testRunModelId.value,
      testRunPrompt.value.trim() || undefined,
    );
  } catch (error) {
    testRunError.value = error instanceof ApiError ? error.message : '试调失败，请稍后重试。';
  } finally {
    testRunning.value = false;
  }
}

// #440: request-sequence guard — a slow catalog load for product A must not
// land after the dialog re-targets product B (manual row actions would then
// act under the wrong product's header).
let modelsRequestSeq = 0;

async function openModels(product: ProviderProductView) {
  const seq = ++modelsRequestSeq;
  modelsProduct.value = product;
  models.value = [];
  modelsError.value = '';
  modelForm.value = { modelId: '', displayName: '' };
  modelError.value = '';
  modelIdError.value = '';
  modelsVisible.value = true;
  modelsLoading.value = true;
  probeError.value = '';
  probeStatus.value = null;
  try {
    const rows = await api.adminListModels(product.id);
    // #PH78: 行上的计数与抽屉名单同源 —— 抽屉被抢占也照写（计数按产品 id 归档）。
    setCatalogForProduct(product.id, rows);
    if (seq !== modelsRequestSeq) {
      return; // a newer dialog target won — this response is stale
    }
    models.value = rows;
  } catch (error) {
    if (seq === modelsRequestSeq) {
      modelsError.value = error instanceof ApiError ? error.message : '加载模型目录失败。';
    }
  } finally {
    if (seq === modelsRequestSeq) {
      modelsLoading.value = false;
    }
  }
  try {
    const status = await api.adminModelProbeStatus(product.id);
    if (seq === modelsRequestSeq) {
      probeStatus.value = status;
    }
  } catch {
    // Probe status is best-effort; the dialog works without it.
  }
}

async function probeModels() {
  const target = modelsProduct.value;
  if (!target) {
    return;
  }
  const seq = ++modelsRequestSeq;
  probing.value = true;
  probeError.value = '';
  try {
    const report = await api.adminProbeModels(target.id);
    toast.success(`探测完成：发现 ${report.modelCount} 个模型`);
    const rows = await api.adminListModels(target.id);
    // #PH78: 探测刚改过这张表，同一次读数也要喂给行上的计数。
    setCatalogForProduct(target.id, rows);
    if (seq === modelsRequestSeq) {
      models.value = rows;
    }
  } catch (error) {
    probeError.value = error instanceof ApiError ? error.message : '探测失败，请稍后重试。';
  } finally {
    probing.value = false;
    // #1347 (#440 family): the probe re-lists the catalogue, so it also
    // supersedes an in-flight catalogue load — which can no longer clear its
    // own spinner. Guarded: a newer dialog target owns its own loader and must
    // keep it.
    if (seq === modelsRequestSeq) {
      modelsLoading.value = false;
    }
  }
  try {
    const status = await api.adminModelProbeStatus(target.id);
    if (seq === modelsRequestSeq) {
      probeStatus.value = status;
    }
  } catch {
    // Best-effort status refresh.
  }
}

async function addManualModel() {
  const target = modelsProduct.value;
  if (!target) {
    return;
  }
  const modelId = modelForm.value.modelId.trim();
  if (!modelId) {
    modelIdError.value = '请填写模型 ID——与上游 API 的 model 名完全一致。';
    return;
  }
  modelSaving.value = true;
  modelError.value = '';
  modelIdError.value = '';
  try {
    await api.adminCreateModel(target.id, {
      modelId,
      displayName: modelForm.value.displayName.trim() || undefined,
    });
    modelForm.value = { modelId: '', displayName: '' };
    toast.success('人工模型已录入');
    const seq = ++modelsRequestSeq;
    const rows = await api.adminListModels(target.id);
    // #PH78: 录入改动了这张表，行上的计数必须跟着走。
    setCatalogForProduct(target.id, rows);
    if (seq === modelsRequestSeq) {
      models.value = rows;
    }
  } catch (error) {
    modelError.value = error instanceof ApiError ? error.message : '录入失败，请稍后重试。';
  } finally {
    modelSaving.value = false;
  }
}

async function removeManualModel(row: ModelCatalogRow) {
  // Model rows come from adminListModels; the server always issues ids.
  try {
    await api.adminDeleteModel(row.id!);
    toast.success(`已删除 ${row.modelId}`);
    const target = modelsProduct.value;
    if (target) {
      const seq = ++modelsRequestSeq;
      const rows = await api.adminListModels(target.id);
      // #PH78: 删除改动了这张表，行上的计数必须跟着走。
      setCatalogForProduct(target.id, rows);
      if (seq === modelsRequestSeq) {
        models.value = rows;
      }
    }
  } catch (error) {
    if (error instanceof ApiError) {
      toast.error(error.message);
    }
  }
}

const catalogCountByProduct = computed(() => {
  const counts = new Map<string, number>();
  for (const row of catalogModels.value) {
    if (row.providerProductId) {
      counts.set(row.providerProductId, (counts.get(row.providerProductId) ?? 0) + 1);
    }
  }
  return counts;
});

const credentialCountByProduct = computed(() => {
  const productBySubscription = new Map(
    subscriptions.value.map((s) => [s.id, s.providerProductId]),
  );
  const counts = new Map<string, number>();
  for (const c of credentials.value) {
    const productId = c.subscriptionId ? productBySubscription.get(c.subscriptionId) : undefined;
    if (productId) counts.set(productId, (counts.get(productId) ?? 0) + 1);
  }
  return counts;
});

const grantCountByProduct = computed(() => {
  const counts = new Map<string, number>();
  for (const g of grants.value) {
    if (g.providerProductId) {
      counts.set(g.providerProductId, (counts.get(g.providerProductId) ?? 0) + 1);
    }
  }
  return counts;
});

function catalogCountOf(productId: string): number {
  return catalogCountByProduct.value.get(productId) ?? 0;
}

/**
 * #PH78: 行上的「N 个模型」与抽屉里的模型列表是同一实体的两份副本。抽屉每次重读
 * 拿到的都是**该产品的完整目录**（`adminListModels` 的 providerProductId 只是对同
 * 一张表过滤，不是第二个数据源），所以同一份读数必须同时喂给两份副本 —— 否则关掉
 * 抽屉看到的还是旧数字，管理员会以为刚才那次探测或增删没生效。
 *
 * 只替换这个产品的那一段，别的产品不受影响。计数以产品 id 归档，因此这一行写在抽
 * 屉的 `modelsRequestSeq` 守卫**之外**：守卫保护的是「当前打开的那个抽屉」的列表，
 * 而一次已经落地的读数对它所读产品而言始终是真的。
 */
function setCatalogForProduct(productId: string, rows: ModelCatalogRow[]) {
  catalogModels.value = [
    ...catalogModels.value.filter((row) => row.providerProductId !== productId),
    ...rows,
  ];
}

function credentialCountOf(productId: string): number {
  return credentialCountByProduct.value.get(productId) ?? 0;
}

function grantCountOf(productId: string): number {
  return grantCountByProduct.value.get(productId) ?? 0;
}

function openCustomDialog() {
  customError.value = '';
  customForm.value = {
    productCode: 'custom:',
    displayName: '',
    baseUrl: '',
    protocols: allowedCustomProtocols.value.includes('OPENAI_COMPATIBLE')
      ? ['OPENAI_COMPATIBLE']
      : allowedCustomProtocols.value.slice(0, 1),
    authSchemeType: 'bearer',
    authHeaderName: 'x-api-key',
  };
  customDialogVisible.value = true;
}

function toggleCustomProtocol(protocol: string) {
  const idx = customForm.value.protocols.indexOf(protocol);
  if (idx >= 0) {
    customForm.value.protocols.splice(idx, 1);
  } else {
    customForm.value.protocols.push(protocol);
  }
}

async function submitCustomProduct() {
  customError.value = '';
  const code = customForm.value.productCode.trim();
  const displayName = customForm.value.displayName.trim();
  const baseUrl = customForm.value.baseUrl.trim();
  if (!code.startsWith('custom:') || code.length < 8) {
    customError.value = '产品编码必须以 custom: 开头。';
    return;
  }
  if (!displayName || !baseUrl) {
    customError.value = '请填写显示名称和上游 Base URL。';
    return;
  }
  if (!customForm.value.protocols.length) {
    customError.value = '至少选择一个支持的原生协议。';
    return;
  }
  customSaving.value = true;
  try {
    await api.createCustomProduct({
      productCode: code,
      displayName,
      baseUrl,
      supportedWireProtocols: [...customForm.value.protocols],
      authSchemeType: customForm.value.authSchemeType,
      authHeaderName:
        customForm.value.authSchemeType === 'header'
          ? customForm.value.authHeaderName.trim()
          : undefined,
    });
    customDialogVisible.value = false;
    toast.success('自定义端点已创建');
    await load();
  } catch (error) {
    customError.value = error instanceof ApiError ? error.message : '创建自定义端点失败。';
  } finally {
    customSaving.value = false;
  }
}

async function toggleCustomStatus(product: ProviderProductView) {
  try {
    if (product.status === 'DISABLED') {
      await api.enableCustomProduct(product.id);
      toast.success('自定义端点已启用');
    } else {
      await api.disableCustomProduct(product.id);
      toast.success('自定义端点已停用');
    }
    await load();
  } catch (error) {
    toast.error(error instanceof ApiError ? error.message : '操作失败，请稍后重试。');
  }
}

async function load() {
  loading.value = true;
  try {
    // 产品目录是主数据（失败必须可见）；订阅/凭证/授权/模型目录是依赖与目录
    // 元数据，任一失败降级为空（计数显示 0 / 未探测），不阻塞列表（#657）。
    const [productList, subscriptionList, credentialList, grantList, modelList, caps] =
      await Promise.all([
        api.listProviderProducts(),
        api.listSubscriptions().catch(() => []),
        api.listCredentials().catch(() => []),
        api.listGrants().catch(() => []),
        api.adminListModels().catch(() => []),
        api
          .getProviderCatalogCapabilities()
          .catch(() => ({ customProductsEnabled: false, allowedProtocols: [] })),
      ]);
    products.value = productList;
    subscriptions.value = subscriptionList;
    credentials.value = credentialList;
    grants.value = grantList;
    catalogModels.value = modelList;
    customProductsEnabled.value = caps.customProductsEnabled;
    if (caps.allowedProtocols.length) {
      allowedCustomProtocols.value = caps.allowedProtocols;
    }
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
  <div class="ui-page next-providers">
    <header class="ui-page-header">
      <div>
        <h1 class="ui-page-title">供应商</h1>
        <p class="ui-page-desc">供应商产品实例：协议、Plan 形态、验证状态与余额来源。</p>
      </div>
    </header>

    <UiPageGuide :guide="PROVIDERS_GUIDE" storage-key="providers" />

    <div v-if="loadError" class="ui-alert ui-alert--error">
      {{ loadError
      }}<span v-if="loadRequestId" class="ui-request-id"> requestId: {{ loadRequestId }}</span>
    </div>

    <!-- #735 adapter-status persistent warning: stays on the page for as long
         as any listed product is not VERIFIED (hover tooltips can be missed). -->
    <div
      v-if="!loadError && unverifiedCount"
      class="ui-alert ui-alert--warning"
      data-testid="adapter-warning-banner"
    >
      <div class="next-providers__warning-title">目录中存在未处于「已验证」状态的产品</div>
      <div>共 {{ unverifiedCount }} 个产品实例当前不是 VERIFIED。</div>
      <div>
        未处于「已验证」状态的产品仍按当前配置可用（已停用的除外），但不应承载生产流量；本提示不改变产品的启用与可用行为。
      </div>
    </div>

    <section class="ui-panel">
      <div class="ui-panel-toolbar">
        <span class="ui-panel-sub"
          >共 {{ countWhenLoaded(loadError, products.length) }} 个产品实例</span
        >
        <UiButton
          v-if="customProductsEnabled"
          variant="primary"
          size="sm"
          data-testid="custom-product-create-open"
          @click="openCustomDialog"
          >新增自定义端点</UiButton
        >
      </div>
      <UiTable
        :columns="columns"
        :data="products"
        :loading="loading"
        row-key="id"
        empty-title="暂无产品实例"
        empty-description="产品目录由签名目录播种；接入从「上游凭证」录入第一把真实密钥开始。"
        data-testid="products-table"
        :error="loadError"
        @retry="load"
      >
        <template #provider="{ row }">
          <span class="next-providers__provider">
            <ProviderBrandChip
              :slug="productOf(row).providerSlug"
              :name="productOf(row).providerName"
              size="sm"
            />
            <span>{{ productOf(row).providerName }}</span>
          </span>
        </template>
        <template #product="{ row }">
          <div class="next-providers__name">
            {{ productOf(row).displayName }}
            <UiStatusBadge
              v-if="productOf(row).trustTier === 'TENANT_CUSTOM'"
              tone="warning"
              label="CUSTOM · 未签名"
              data-testid="product-custom-badge"
            />
            <UiStatusBadge
              v-if="productOf(row).status === 'DISABLED'"
              tone="neutral"
              label="已停用"
              data-testid="product-disabled-badge"
            />
          </div>
          <div class="ui-mono next-providers__code">{{ productOf(row).productCode }}</div>
        </template>
        <template #protocols="{ row }">
          <span class="ui-mono">{{ productOf(row).protocols }}</span>
        </template>
        <template #baseUrl="{ row }">
          <span class="ui-mono">{{ productOf(row).baseUrlHost || '—' }}</span>
        </template>
        <template #catalog="{ row }">
          <span
            v-if="catalogCountOf(productOf(row).id)"
            class="ui-num"
            data-testid="product-catalog-count"
            >{{ catalogCountOf(productOf(row).id) }} 个模型</span
          >
          <span v-else class="next-providers__muted" data-testid="product-catalog-count"
            >未探测</span
          >
        </template>
        <template #implementationStatus="{ row }">
          <UiTooltip :text="implHintOf(productOf(row).implementationStatus)">
            <UiStatusBadge
              :tone="implTone(productOf(row).implementationStatus)"
              :label="
                implLabel[productOf(row).implementationStatus] ??
                productOf(row).implementationStatus
              "
            />
          </UiTooltip>
          <span
            v-if="isUnverified(productOf(row).implementationStatus)"
            class="next-providers__warning-inline"
            data-testid="adapter-warning-row"
            >⚠ 非已验证</span
          >
        </template>
        <template #balanceAuthority="{ row }">
          <span class="next-providers__balance">{{
            balanceLabel(productOf(row).balanceAuthority)
          }}</span>
        </template>
        <template #deps="{ row }">
          <span class="ui-num" data-testid="product-deps"
            >凭证 {{ credentialCountOf(productOf(row).id) }} · 授权
            {{ grantCountOf(productOf(row).id) }}</span
          >
        </template>
        <template #actions="{ row }">
          <div class="next-providers__actions">
            <UiButton
              variant="link"
              size="sm"
              data-testid="product-models-open"
              @click="openModels(productOf(row))"
              >模型目录</UiButton
            >
            <UiButton
              v-if="customProductsEnabled && productOf(row).trustTier === 'TENANT_CUSTOM'"
              variant="link"
              size="sm"
              data-testid="custom-product-toggle-status"
              @click="toggleCustomStatus(productOf(row))"
              >{{ productOf(row).status === 'DISABLED' ? '启用' : '停用' }}</UiButton
            >
            <a
              class="ui-link-action"
              :href="docUrl(productOf(row))"
              target="_blank"
              rel="noopener"
              data-testid="product-doc-open"
              >接入文档<svg
                width="12"
                height="12"
                viewBox="0 0 16 16"
                fill="none"
                aria-hidden="true"
              >
                <path
                  d="M12 9.5V12a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1h2.5"
                  stroke="currentColor"
                  stroke-width="1.5"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                />
                <path
                  d="M9.5 3H13v3.5M13 3 7.5 8.5"
                  stroke="currentColor"
                  stroke-width="1.5"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                /></svg
            ></a>
          </div>
        </template>
      </UiTable>
    </section>

    <!-- F18 model catalog (manual entry fallback) -->
    <UiDialog
      :open="modelsVisible"
      :title="modelsProduct ? `模型目录 · ${modelsProduct.displayName}` : '模型目录'"
      width="620px"
      data-testid="product-models-dialog"
      @update:open="modelsVisible = false"
    >
      <!-- #735: the per-product detail surface repeats the persistent warning,
           so the state is visible without hovering the row badge. -->
      <div
        v-if="modelsProduct && isUnverified(modelsProduct.implementationStatus)"
        class="ui-alert ui-alert--warning"
        data-testid="product-models-adapter-warning"
      >
        <div class="next-providers__warning-title">
          当前状态「{{
            implLabel[modelsProduct.implementationStatus] ?? modelsProduct.implementationStatus
          }}」：适配器尚未完成验证
        </div>
        <div>
          {{ implHintOf(modelsProduct.implementationStatus) }}
          模型目录仍可查看与补录；用于生产流量前，请先在上游凭证页用真实凭证完成验证。
        </div>
      </div>
      <div v-if="modelsError" class="ui-alert ui-alert--error">{{ modelsError }}</div>
      <div class="next-providers__probe">
        <UiButton
          variant="secondary"
          size="sm"
          :loading="probing"
          data-testid="product-probe"
          @click="probeModels"
          >探测模型</UiButton
        >
        <span
          v-if="probeStatus?.probedAt"
          class="next-providers__probe-status"
          data-testid="product-probe-status"
        >
          <template v-if="probeStatus.status === 'SUCCEEDED'">
            上次探测成功：{{ probeStatus.modelCount }} 个模型（{{
              localDateTime(probeStatus.probedAt)
            }}）
          </template>
          <template v-else>
            上次探测失败：{{ probeStatus.error || '未知原因' }}（{{
              localDateTime(probeStatus.probedAt)
            }}）
          </template>
        </span>
      </div>
      <div v-if="probeError" class="ui-alert ui-alert--error" data-testid="product-probe-error">
        {{ probeError }}
      </div>
      <div v-if="modelsLoading" class="ui-panel-sub">加载中…</div>
      <div v-else class="next-providers__model-list" data-testid="product-models-list">
        <div v-for="m in models" :key="m.id ?? undefined" class="next-providers__model-row">
          <div class="next-providers__model-info">
            <span class="ui-mono">{{ m.modelId }}</span>
            <span class="next-providers__balance">{{ m.displayName || '—' }}</span>
          </div>
          <UiStatusBadge
            :tone="m.source === 'MANUAL' ? 'warning' : 'success'"
            :label="m.source === 'MANUAL' ? '人工' : '官方'"
          />
          <UiButton
            variant="link"
            size="sm"
            :data-testid="`product-model-testrun-${m.modelId}`"
            @click="openTestRun(m.modelId ?? '')"
            >试调</UiButton
          >
          <UiButton
            v-if="m.source === 'MANUAL'"
            variant="link-danger"
            size="sm"
            :data-testid="`product-model-delete-${m.modelId}`"
            @click="removeManualModel(m)"
            >删除</UiButton
          >
        </div>
        <p v-if="!models.length" class="next-providers__empty">
          暂无目录模型。点上方「探测模型」可从供应商官方拉取全部模型；若该产品没有公开的模型列表接口（探测失败），
          可在下方按上游真实的模型名手工补录。
        </p>
      </div>
      <div class="next-providers__model-form" data-testid="product-models-form">
        <div v-if="modelError" class="ui-alert ui-alert--error">{{ modelError }}</div>
        <div class="next-providers__model-form-row">
          <UiInput
            v-model="modelForm.modelId"
            label="模型 ID"
            placeholder="deepseek-chat"
            hint="必须与上游 API 的 model 名完全一致（客户端请求按此名路由）。"
            :error="modelIdError"
            data-testid="product-models-id"
          />
          <UiInput
            v-model="modelForm.displayName"
            label="显示名（可选）"
            hint="仅控制台展示用；留空则显示模型 ID。"
            data-testid="product-models-name"
          />
          <UiButton
            variant="secondary"
            :loading="modelSaving"
            data-testid="product-models-add"
            @click="addManualModel"
            >录入人工模型</UiButton
          >
        </div>
      </div>
      <template #footer>
        <UiButton variant="secondary" @click="modelsVisible = false">关闭</UiButton>
      </template>
    </UiDialog>

    <!-- #552 model test-run (console 在线调试) -->
    <UiDialog
      :open="testRunVisible"
      :title="`试调 · ${testRunModelId}`"
      width="620px"
      data-testid="model-testrun-dialog"
      @update:open="testRunVisible = false"
    >
      <p class="ui-panel-sub">
        以该产品首个 ACTIVE 凭证向上游发一条真实消息（≤256 token
        预算；正文不落库、不入日志，审计仅记元数据）。
      </p>
      <UiInput
        v-model="testRunPrompt"
        label="消息（留空使用默认「请回复OK」）"
        data-testid="model-testrun-prompt"
      />
      <div v-if="testRunError" class="ui-alert ui-alert--error" data-testid="model-testrun-error">
        {{ testRunError }}
      </div>
      <div
        v-if="testRunResult"
        class="next-providers__testrun-result"
        data-testid="model-testrun-result"
      >
        <div class="next-providers__testrun-meta">
          HTTP {{ testRunResult.httpStatus }} · {{ testRunResult.latencyMs }} ms<template
            v-if="testRunResult.totalTokens != null"
          >
            · tokens {{ testRunResult.totalTokens }}</template
          >
        </div>
        <pre class="next-providers__testrun-content">{{
          testRunResult.content || '（空回复）'
        }}</pre>
      </div>
      <template #footer>
        <UiButton variant="secondary" @click="testRunVisible = false">关闭</UiButton>
        <UiButton
          variant="primary"
          :loading="testRunning"
          data-testid="model-testrun-run"
          @click="runTestRun"
          >发送试调</UiButton
        >
      </template>
    </UiDialog>

    <UiDialog
      v-model:open="customDialogVisible"
      title="新增自定义上游端点（TENANT_CUSTOM）"
      width="560px"
      data-testid="custom-product-dialog"
    >
      <div class="ui-alert ui-alert--warning">
        自定义端点不受离线 Ed25519 官方签名目录担保；地址受 SSRF 守卫校验（默认仅允许公网
        HTTPS，内网需运维显式配置 MIQROKEY_UPSTREAM_ALLOWED_CIDRS），变更将写入不可抵赖审计日志。
      </div>
      <div v-if="customError" class="ui-alert ui-alert--error" data-testid="custom-product-error">
        {{ customError }}
      </div>
      <UiInput
        v-model="customForm.productCode"
        label="产品编码（须以 custom: 开头）"
        placeholder="custom:vllm-internal"
        data-testid="custom-product-code"
      />
      <UiInput
        v-model="customForm.displayName"
        label="显示名称"
        placeholder="内部 vLLM 集群"
        data-testid="custom-product-name"
      />
      <UiInput
        v-model="customForm.baseUrl"
        label="上游 Base URL"
        placeholder="https://inference.internal.example"
        data-testid="custom-product-url"
      />
      <div class="next-providers__field">
        <div class="next-providers__field-label">支持的原生协议（不做跨协议转换）</div>
        <div class="next-providers__protocols">
          <label
            v-for="proto in allowedCustomProtocols"
            :key="proto"
            class="next-providers__proto-opt"
          >
            <input
              type="checkbox"
              :checked="customForm.protocols.includes(proto)"
              :data-testid="`custom-proto-${proto}`"
              @change="toggleCustomProtocol(proto)"
            />
            <span class="ui-mono">{{ proto }}</span>
          </label>
        </div>
      </div>
      <div class="next-providers__field">
        <div class="next-providers__field-label">上游鉴权方式</div>
        <div class="next-providers__protocols">
          <label class="next-providers__proto-opt">
            <input v-model="customForm.authSchemeType" type="radio" value="bearer" />
            <span>Bearer Token</span>
          </label>
          <label class="next-providers__proto-opt">
            <input v-model="customForm.authSchemeType" type="radio" value="header" />
            <span>指定请求头</span>
          </label>
        </div>
      </div>
      <UiInput
        v-if="customForm.authSchemeType === 'header'"
        v-model="customForm.authHeaderName"
        label="请求头名称"
        placeholder="x-api-key"
        data-testid="custom-product-header"
      />
      <template #footer>
        <UiButton variant="secondary" @click="customDialogVisible = false">取消</UiButton>
        <UiButton
          variant="primary"
          :loading="customSaving"
          data-testid="custom-product-submit"
          @click="submitCustomProduct"
          >创建自定义端点</UiButton
        >
      </template>
    </UiDialog>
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

.ui-alert--warning {
  background: var(--ui-warning-bg);
  color: var(--ui-warning-fg);
}

.next-providers__warning-title {
  font-weight: var(--ui-weight-medium);
}

.next-providers__warning-status {
  font-weight: var(--ui-weight-medium);
}

/* Row-level marker (#735): persistent, not a hover affordance. */
.next-providers__warning-inline {
  display: block;
  margin-top: var(--ui-space-1);
  font-size: var(--ui-font-size-xs);
  color: var(--ui-warning-fg);
}

.next-providers__muted {
  color: var(--ui-foreground-faint);
}

.next-providers__provider {
  display: inline-flex;
  align-items: center;
  gap: var(--ui-space-2);
}

.next-providers__name {
  font-weight: var(--ui-weight-medium);
}

.next-providers__code {
  font-size: var(--ui-font-size-xs);
  color: var(--ui-foreground-faint);
}

.next-providers__balance {
  font-size: var(--ui-font-size-xs);
  color: var(--ui-foreground-secondary);
}

.next-providers__model-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.next-providers__model-row {
  display: flex;
  align-items: center;
  gap: 12px;
}
.next-providers__model-info {
  display: flex;
  flex-direction: column;
  min-width: 0;
  flex: 1;
}
.next-providers__model-form-row {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  margin-top: 14px;
  flex-wrap: wrap;
}
.next-providers__actions {
  display: inline-flex;
  align-items: center;
  gap: var(--ui-space-1);
}
.next-providers__empty {
  color: var(--ui-foreground-faint);
  font-size: var(--ui-font-size-sm);
}

.next-providers__probe {
  display: flex;
  align-items: center;
  gap: var(--ui-space-3);
  margin-bottom: var(--ui-space-3);
  flex-wrap: wrap;
}

.next-providers__probe-status {
  font-size: var(--ui-font-size-xs);
  color: var(--ui-foreground-secondary);
}

.next-providers__testrun-result {
  margin-top: var(--ui-space-3);
}

.next-providers__testrun-meta {
  font-size: var(--ui-font-size-sm);
  color: var(--ui-foreground-faint);
  margin-bottom: var(--ui-space-2);
}

.next-providers__testrun-content {
  margin: 0;
  padding: var(--ui-space-3);
  background: var(--ui-surface-sunken, #f6f7f9);
  border-radius: var(--ui-radius-control);
  font-size: var(--ui-font-size-sm);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 240px;
  overflow: auto;
}

.next-providers__field {
  margin-top: var(--ui-space-3);
}

.next-providers__field-label {
  font-size: var(--ui-font-size-sm);
  color: var(--ui-foreground-muted);
  margin-bottom: var(--ui-space-1);
}

.next-providers__protocols {
  display: flex;
  flex-wrap: wrap;
  gap: var(--ui-space-2) var(--ui-space-4);
}

.next-providers__proto-opt {
  display: inline-flex;
  align-items: center;
  gap: var(--ui-space-1);
  font-size: var(--ui-font-size-sm);
}
</style>
