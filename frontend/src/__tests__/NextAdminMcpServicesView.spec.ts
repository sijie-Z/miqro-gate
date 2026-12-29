import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { nextTick } from 'vue';
import { createPinia, setActivePinia } from 'pinia';
import { defineComponent } from 'vue';
import NextAdminMcpServicesView from '@/views/next/NextAdminMcpServicesView.vue';
import * as api from '@/api';
import { ApiError } from '@/api/http';
import type {
  McpAccessView,
  McpResiliencePolicy,
  McpServiceView,
  McpToolView,
} from '@/types/generated-api';
import { toastState } from '@/ui/toast';

vi.mock('@/api', () => ({
  adminListMcpServices: vi.fn(),
  adminMcpServiceAccess: vi.fn(),
  adminMcpServiceVerify: vi.fn(),
  adminCreateMcpService: vi.fn(),
  adminSetMcpServiceUpstreamTimeout: vi.fn(),
  adminSetMcpStatus: vi.fn(),
  adminUpdateMcpHealthConfig: vi.fn(),
  adminMcpServiceTraffic: vi.fn(),
  adminListMcpTools: vi.fn(),
  adminSyncMcpTools: vi.fn(),
  adminCreateMcpTool: vi.fn(),
  adminSetMcpToolStatus: vi.fn(),
  adminListToolRevisions: vi.fn(),
  getMcpToolRetryPolicy: vi.fn(),
  putMcpToolRetryPolicy: vi.fn(),
  getMcpToolCachePolicy: vi.fn(),
  putMcpToolCachePolicy: vi.fn(),
  adminActivateToolRevision: vi.fn(),
  adminPublishToolRevision: vi.fn(),
  adminImportMcpTools: vi.fn(),
  getMcpServiceAccess: vi.fn(),
  listApiConsumers: vi.fn(),
  setMcpAccessMode: vi.fn(),
  setMcpAccessGrants: vi.fn(),
  clearMcpAccessGrants: vi.fn(),
  adminListMcpRouteRules: vi.fn(),
  adminCreateMcpRouteRule: vi.fn(),
  adminUpdateMcpRouteRule: vi.fn(),
  adminSetMcpRouteStatus: vi.fn(),
  adminDeleteMcpRouteRule: vi.fn(),
  getMcpServiceResilience: vi.fn(),
  putMcpServiceResilience: vi.fn(),
}));

const mockApi = vi.mocked(api);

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

const service = (overrides: Partial<McpServiceView> = {}): McpServiceView => ({
  id: 'm1',
  name: 'erp-mcp',
  description: 'ERP 查询服务',
  endpoint: 'https://erp.internal.example',
  transport: 'STREAMABLE_HTTP',
  status: 'ONLINE',
  healthStatus: 'HEALTHY',
  healthCheckedAt: '2026-09-02T00:00:00Z',
  checkIntervalSeconds: 30,
  checkTimeoutSeconds: 5,
  failThreshold: 3,
  recoverThreshold: 1,
  checkPath: '/health',
  createdAt: '2026-09-01T00:00:00Z',
  ...overrides,
});

const tool = (overrides: Partial<McpToolView> = {}): McpToolView => ({
  id: 't1',
  mcpServiceId: 'm1',
  toolName: 'query_order',
  description: '查询订单',
  method: 'GET',
  path: '/orders/{id}',
  status: 'ENABLED',
  createdAt: '2026-09-01T00:00:00Z',
  ...overrides,
});

const consumers = [
  {
    id: 'c1',
    name: 'billing-sync',
    keyPrefix: 'mk_bil_',
    status: 'ACTIVE',
    createdAt: '2026-08-01T00:00:00Z',
  },
  {
    id: 'c2',
    name: 'analytics-etl',
    keyPrefix: 'mk_ana_',
    status: 'ACTIVE',
    createdAt: '2026-08-02T00:00:00Z',
  },
];

const accessView = (overrides: Partial<McpAccessView> = {}): McpAccessView => ({
  serviceId: 'm1',
  serviceName: 'erp-mcp',
  mode: 'NONE',
  serverConsumers: [],
  tools: [],
  ...overrides,
});

describe('NextAdminMcpServicesView', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.resetAllMocks();
    document.body.innerHTML = '';
    mockApi.adminListMcpServices.mockResolvedValue([]);
    mockApi.listApiConsumers.mockResolvedValue(consumers);
    mockApi.adminListMcpRouteRules.mockResolvedValue([]);
  });

  function mountView() {
    return mount(NextAdminMcpServicesView, {
      global: { plugins: [createPinia()], stubs: { UiSelect: SelectStub } },
    });
  }

  function pickStubOption(container: HTMLElement | Element, label: string) {
    const options = Array.from(container.querySelectorAll('.stub-option')) as HTMLButtonElement[];
    const option = options.find((o) => o.textContent?.trim() === label);
    expect(option, `option ${label} should exist`).toBeTruthy();
    option!.click();
  }

  it('renders MCP services with Chinese status/health labels', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([
      service(),
      service({
        id: 'm2',
        name: 'search-mcp',
        status: 'OFFLINE',
        healthStatus: 'UNHEALTHY',
        healthCheckedAt: null as unknown as string,
      }),
    ]);
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="mcp-table"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('erp-mcp');
    expect(wrapper.text()).toContain('STREAMABLE_HTTP');
    expect(wrapper.text()).toContain('在线');
    expect(wrapper.text()).toContain('健康');
    expect(wrapper.text()).toContain('已下线');
    expect(wrapper.text()).toContain('不健康');
  });

  it('registers an SSE service', async () => {
    mockApi.adminCreateMcpService.mockResolvedValue(service());
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-create-open"]').trigger('click');
    await wrapper.find('[data-testid="mcp-create-name"]').setValue('events-mcp');
    pickStubOption(wrapper.element, 'SSE');
    await wrapper
      .find('[data-testid="mcp-create-endpoint"]')
      .setValue('https://events.internal.example');
    await wrapper.find('[data-testid="mcp-create-submit"]').trigger('click');
    await flushPromises();

    expect(mockApi.adminCreateMcpService).toHaveBeenCalledWith({
      name: 'events-mcp',
      description: undefined,
      endpoint: 'https://events.internal.example',
      transport: 'SSE',
    });
  });

  it('takes a service offline through the confirm gate', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminSetMcpStatus.mockResolvedValue(service({ status: 'OFFLINE' }));
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-offline"]').trigger('click');
    await flushPromises();
    const buttons = Array.from(document.querySelectorAll('button')) as HTMLButtonElement[];
    const confirm = buttons.find(
      (b) => b.textContent?.trim() === '下线' && b.className.includes('ui-btn--danger'),
    );
    expect(confirm, 'confirm dialog should render').toBeTruthy();
    confirm!.click();
    await flushPromises();

    expect(mockApi.adminSetMcpStatus).toHaveBeenCalledWith('m1', 'OFFLINE');
  });

  it('saves the health-check configuration with numeric values', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminUpdateMcpHealthConfig.mockResolvedValue(service());
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-health-config"]').trigger('click');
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
    setInput('mcp-check-interval', '60');
    setInput('mcp-check-timeout', '10');
    setInput('mcp-check-fail', '5');
    setInput('mcp-check-recover', '2');
    setInput('mcp-check-path', '/readyz');
    await flushPromises();
    (document.querySelector('[data-testid="mcp-config-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.adminUpdateMcpHealthConfig).toHaveBeenCalledWith('m1', {
      checkIntervalSeconds: 60,
      checkTimeoutSeconds: 10,
      failThreshold: 5,
      recoverThreshold: 2,
      checkPath: '/readyz',
      checkMode: 'HEALTH_PATH',
    });
  });

  it('switches the health probe to JSON-RPC initialize (#387)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminUpdateMcpHealthConfig.mockResolvedValue(service());
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-health-config"]').trigger('click');
    await flushPromises();
    // Probe-shape select renders as stubbed option buttons inside the dialog.
    pickStubOption(document.body, 'JSON-RPC initialize');
    await flushPromises();
    const path = document.querySelector('[data-testid="mcp-check-path"]') as HTMLInputElement;
    expect(path.disabled).toBe(true);

    (document.querySelector('[data-testid="mcp-config-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.adminUpdateMcpHealthConfig).toHaveBeenCalledWith(
      'm1',
      expect.objectContaining({ checkMode: 'JSONRPC_INITIALIZE' }),
    );
  });

  it('shows the passive real-traffic view with the probe blind-spot hint (#397)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminMcpServiceTraffic.mockResolvedValue({
      serviceId: 'm1',
      serviceName: 'erp-mcp',
      windowHours: 24,
      totalCalls: 10,
      forwarded: 6,
      denied: 1,
      failed: 3,
      failureRate: 1 / 3,
      lastCallAt: '2026-09-12T01:00:00Z',
      lastFailureAt: '2026-09-12T01:00:00Z',
      topFailingTools: [{ name: 'query_order', failures: 3 }],
    });
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-health-config"]').trigger('click');
    await flushPromises();

    expect(mockApi.adminMcpServiceTraffic).toHaveBeenCalledWith('m1', 24);
    const summary = document.querySelector('[data-testid="mcp-traffic-summary"]');
    expect(summary?.textContent).toContain('转发 6');
    expect(summary?.textContent).toContain('33.3%');
    // Probe HEALTHY + real upstream failures → the blind-spot hint renders.
    const hint = document.querySelector('[data-testid="mcp-traffic-hint"]');
    expect(hint?.textContent).toContain('主动探测通过');
    const tools = document.querySelector('[data-testid="mcp-traffic-tools"]');
    expect(tools?.textContent).toContain('query_order');
  });

  it('discards stale traffic responses and fetches once per reopen (#399)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    const trafficView = (
      overrides: Partial<api.McpServiceTraffic> = {},
    ): api.McpServiceTraffic => ({
      serviceId: 'm1',
      serviceName: 'erp-mcp',
      windowHours: 24,
      totalCalls: 1,
      forwarded: 1,
      denied: 0,
      failed: 0,
      failureRate: 0,
      lastCallAt: '2026-09-12T01:00:00Z',
      lastFailureAt: null,
      topFailingTools: [],
      ...overrides,
    });
    let resolveFirst: (v: api.McpServiceTraffic) => void = () => {};
    let resolveSecond: (v: api.McpServiceTraffic) => void = () => {};
    mockApi.adminMcpServiceTraffic
      .mockImplementationOnce(
        () =>
          new Promise<api.McpServiceTraffic>((resolve) => {
            resolveFirst = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise<api.McpServiceTraffic>((resolve) => {
            resolveSecond = resolve;
          }),
      );
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-health-config"]').trigger('click');
    await flushPromises();
    expect(mockApi.adminMcpServiceTraffic).toHaveBeenCalledTimes(1);
    expect(mockApi.adminMcpServiceTraffic).toHaveBeenLastCalledWith('m1', 24);

    // Switch to 7d while the 24h request is still in flight.
    pickStubOption(document.body, '近 7 天');
    await flushPromises();
    expect(mockApi.adminMcpServiceTraffic).toHaveBeenLastCalledWith('m1', 168);

    // The 7d response lands first; the stale 24h response arrives afterwards
    // and must NOT overwrite the newer window's data.
    resolveSecond(trafficView({ windowHours: 168, totalCalls: 7, forwarded: 7 }));
    await flushPromises();
    resolveFirst(trafficView({ totalCalls: 24, forwarded: 24 }));
    await flushPromises();
    const summary = document.querySelector('[data-testid="mcp-traffic-summary"]');
    expect(summary?.textContent).toContain('转发 7');
    expect(summary?.textContent).not.toContain('转发 24');

    // Reopen: the window resets to 24h and exactly one request goes out (the
    // reset must not double-fire a load).
    mockApi.adminMcpServiceTraffic.mockResolvedValue(trafficView({ totalCalls: 3, forwarded: 3 }));
    await wrapper.find('[data-testid="mcp-health-config"]').trigger('click');
    await flushPromises();
    expect(mockApi.adminMcpServiceTraffic).toHaveBeenCalledTimes(3);
    expect(mockApi.adminMcpServiceTraffic).toHaveBeenLastCalledWith('m1', 24);
  });

  it('discards stale tool lists when the service target switches (#407)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([
      service(),
      service({ id: 'm2', name: 'crm-mcp' }),
    ]);
    let resolveFirst: (v: McpToolView[]) => void = () => {};
    let resolveSecond: (v: McpToolView[]) => void = () => {};
    mockApi.adminListMcpTools
      .mockImplementationOnce(
        () =>
          new Promise<McpToolView[]>((resolve) => {
            resolveFirst = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise<McpToolView[]>((resolve) => {
            resolveSecond = resolve;
          }),
      );
    const wrapper = mountView();
    await flushPromises();

    const openers = wrapper.findAll('[data-testid="mcp-tools"]');
    await openers[0]!.trigger('click');
    await flushPromises();
    expect(mockApi.adminListMcpTools).toHaveBeenLastCalledWith('m1');
    await openers[1]!.trigger('click');
    await flushPromises();
    expect(mockApi.adminListMcpTools).toHaveBeenLastCalledWith('m2');

    // The second service's list lands first; the stale first-service list
    // arrives afterwards and must NOT overwrite it.
    resolveSecond([tool({ toolName: 'crm-only-tool', mcpServiceId: 'm2' })]);
    await flushPromises();
    resolveFirst([tool({ toolName: 'erp-stale-tool' })]);
    await flushPromises();
    const list = document.querySelector('[data-testid="mcp-tool-list"]');
    expect(list?.textContent).toContain('crm-only-tool');
    expect(list?.textContent).not.toContain('erp-stale-tool');
  });

  it('lists tools and creates one with the chosen method', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    mockApi.adminCreateMcpTool.mockResolvedValue(
      tool({ toolName: 'list_orders', path: '/orders' }),
    );
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();
    const list = document.querySelector('[data-testid="mcp-tool-list"]');
    expect(list, 'tool list should render').toBeTruthy();
    expect(list!.textContent).toContain('query_order');
    expect(list!.textContent).toContain('GET /orders/{id}');
    expect(list!.textContent).toContain('已启用');

    (document.querySelector('[data-testid="mcp-tool-create-open"]') as HTMLButtonElement).click();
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
    setInput('mcp-tool-name', 'list_orders');
    setInput('mcp-tool-path', '/orders');
    const methodStub = document.querySelectorAll('.ui-select-stub')[0] as HTMLElement;
    pickStubOption(methodStub, 'POST');
    await flushPromises();
    (document.querySelector('[data-testid="mcp-tool-create-submit"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.adminCreateMcpTool).toHaveBeenCalledWith('m1', {
      toolName: 'list_orders',
      description: undefined,
      method: 'POST',
      path: '/orders',
    });
  });

  it('saves a server allowlist with checked consumers', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.getMcpServiceAccess.mockResolvedValue(
      accessView({
        mode: 'ALLOW',
        serverConsumers: [{ id: 'c1', name: 'billing-sync' }],
        tools: [],
      }),
    );
    mockApi.setMcpAccessGrants.mockResolvedValue(accessView({ mode: 'ALLOW' }));
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-access"]').trigger('click');
    await flushPromises();
    const dialog = document.querySelector('[data-testid="mcp-access-dialog"]');
    expect(dialog, 'access dialog should render').toBeTruthy();
    expect(dialog!.textContent).toContain('白名单：仅名单内的 API 消费者可调用该服务。');

    // c1 is pre-seeded from the server view; add c2 via the checkbox list.
    const checkboxes = Array.from(
      document.querySelectorAll('[data-testid="mcp-access-server-list"] input'),
    ) as HTMLInputElement[];
    expect(checkboxes).toHaveLength(2);
    expect(checkboxes.find((c) => c.value === 'c1')!.checked).toBe(true);
    const c2 = checkboxes.find((c) => c.value === 'c2')!;
    c2.checked = true;
    c2.dispatchEvent(new Event('change', { bubbles: true }));
    await flushPromises();
    (document.querySelector('[data-testid="mcp-access-server-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.setMcpAccessGrants).toHaveBeenCalledWith('m1', {
      mode: 'ALLOW',
      consumerIds: ['c1', 'c2'],
    });
  });

  it('saves a per-tool DENY override while the server stays open', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.getMcpServiceAccess.mockResolvedValue(
      accessView({
        mode: 'NONE',
        serverConsumers: [],
        tools: [
          {
            toolId: 't1',
            toolName: 'query_order',
            mode: null as unknown as 'NONE' | 'ALLOW' | 'DENY',
            consumers: [],
          },
        ],
      }),
    );
    mockApi.setMcpAccessGrants.mockResolvedValue(accessView({ mode: 'NONE' }));
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-access"]').trigger('click');
    await flushPromises();
    const dialog = document.querySelector('[data-testid="mcp-access-dialog"]');
    expect(dialog!.textContent).toContain('全部开放：任何调用方均可访问');

    const toolRow = document.querySelector('[data-tool-id="t1"]') as HTMLElement;
    expect(toolRow, 'tool row should render').toBeTruthy();
    // Switch the per-tool mode to 名单内禁止 (DENY).
    const segs = Array.from(toolRow.querySelectorAll('.next-mcp__seg')) as HTMLButtonElement[];
    const deny = segs.find((b) => b.textContent?.trim() === '名单内禁止')!;
    deny.click();
    await flushPromises();
    const checks = Array.from(
      toolRow.querySelectorAll('[data-testid="mcp-tool-consumer"]'),
    ) as HTMLInputElement[];
    expect(checks).toHaveLength(2);
    const c1 = checks.find((c) => c.value === 'c1')!;
    c1.checked = true;
    c1.dispatchEvent(new Event('change', { bubbles: true }));
    await flushPromises();
    (toolRow.querySelector('[data-testid="mcp-access-tool-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.setMcpAccessGrants).toHaveBeenCalledWith('m1', {
      toolId: 't1',
      mode: 'DENY',
      consumerIds: ['c1'],
    });
  });

  it('opens the route rules drawer with the immutable default rule', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpRouteRules.mockResolvedValue([
      {
        id: 'd1',
        mcpServiceId: 'm1',
        name: 'default',
        description: null as unknown as string,
        priority: 0,
        pathMode: null as unknown as string,
        pathValue: null as unknown as string,
        hostMode: null as unknown as string,
        hostValue: null as unknown as string,
        methods: null as unknown as string,
        headerConditions: [],
        status: 'ENABLED',
        version: 0,
        createdAt: '2026-09-01T00:00:00Z',
      },
      {
        id: 'r2',
        mcpServiceId: 'm1',
        name: 'gray-v2',
        description: '灰度 v2',
        priority: 1500,
        pathMode: 'PREFIX',
        pathValue: '/api/v2',
        hostMode: 'EXACT',
        hostValue: 'mcp-prod.example.com',
        methods: 'GET,POST',
        headerConditions: [{ name: 'X-Tenant-Id', mode: 'EXACT', value: 'acme' }],
        status: 'ENABLED',
        version: 1,
        createdAt: '2026-09-02T00:00:00Z',
        matchExpression:
          '路径 PREFIX /api/v2 · Host EXACT mcp-prod.example.com · 方法 GET,POST · 头 X-Tenant-Id EXACT acme',
      },
    ]);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-routes"]').trigger('click');
    await flushPromises();

    const drawer = document.querySelector('[data-testid="mcp-routes-drawer"]');
    expect(drawer, 'routes drawer should render').toBeTruthy();
    expect(document.querySelector('[data-testid="mcp-route-expr-r2"]')?.textContent).toContain(
      '路径 PREFIX /api/v2',
    );
    expect(drawer!.textContent).toContain('系统默认');
    expect(drawer!.textContent).toContain('gray-v2');
    expect(drawer!.textContent).toContain('GET / POST');
    expect(drawer!.textContent).toContain('全部请求（兜底）');
    // The default row carries no actions; the custom row does.
    const defaultRow = document.querySelector('[data-rule-id="d1"]') as HTMLElement;
    const customRow = document.querySelector('[data-rule-id="r2"]') as HTMLElement;
    expect(defaultRow.querySelector('[data-testid="mcp-route-edit"]')).toBeNull();
    expect(customRow.querySelector('[data-testid="mcp-route-edit"]')).toBeTruthy();
  });

  it('creates a route rule with path/method/header conditions', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminCreateMcpRouteRule.mockResolvedValue({
      id: 'r3',
      mcpServiceId: 'm1',
      name: 'canary',
      priority: 1000,
      pathMode: 'EXACT',
      pathValue: '/api',
      methods: 'POST',
      headerConditions: [{ name: 'X-Tenant-Id', mode: 'EXACT', value: 'acme' }],
      status: 'ENABLED',
      version: 0,
      createdAt: '2026-09-03T00:00:00Z',
    });
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-routes"]').trigger('click');
    await flushPromises();
    (document.querySelector('[data-testid="mcp-route-create-open"]') as HTMLButtonElement).click();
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
    setInput('mcp-route-name', 'canary');
    // Path: 精确 + value.
    const pathSeg = document.querySelector('[data-testid="mcp-route-path-mode"]') as HTMLElement;
    const exact = Array.from(pathSeg.querySelectorAll('button')).find(
      (b) => b.textContent === '精确',
    )!;
    exact.click();
    await flushPromises();
    setInput('mcp-route-path-value', '/api');
    // Methods: pick POST only.
    const post = Array.from(document.querySelectorAll('[data-testid="mcp-route-method"]')).find(
      (c) => (c as HTMLInputElement).value === 'POST',
    ) as HTMLInputElement;
    post.checked = true;
    post.dispatchEvent(new Event('change', { bubbles: true }));
    // One header condition.
    (document.querySelector('[data-testid="mcp-route-header-add"]') as HTMLButtonElement).click();
    await flushPromises();
    setInput('mcp-route-header-name', 'X-Tenant-Id');
    setInput('mcp-route-header-value', 'acme');
    await flushPromises();
    (document.querySelector('[data-testid="mcp-route-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.adminCreateMcpRouteRule).toHaveBeenCalledWith('m1', {
      name: 'canary',
      description: undefined,
      priority: 1000,
      pathMode: 'EXACT',
      pathValue: '/api',
      hostMode: undefined, // absent host conditions: hub contract sends omitted keys
      hostValue: undefined, // (server default = match any host)
      methods: ['POST'],
      headers: [{ name: 'X-Tenant-Id', mode: 'EXACT', value: 'acme' }],
    });
  });

  it('disables and deletes a custom rule through gates', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    const custom = {
      id: 'r2',
      mcpServiceId: 'm1',
      name: 'gray-v2',
      description: null as unknown as string,
      priority: 1500,
      pathMode: 'PREFIX',
      pathValue: '/api/v2',
      hostMode: null as unknown as string,
      hostValue: null as unknown as string,
      methods: 'GET',
      headerConditions: [],
      status: 'ENABLED',
      version: 1,
      createdAt: '2026-09-02T00:00:00Z',
    };
    mockApi.adminListMcpRouteRules.mockResolvedValue([
      {
        ...custom,
        id: 'd1',
        name: 'default',
        priority: 0,
        methods: null as unknown as string,
        status: 'ENABLED',
      },
      custom,
    ]);
    mockApi.adminSetMcpRouteStatus.mockResolvedValue({ ...custom, status: 'DISABLED' });
    mockApi.adminDeleteMcpRouteRule.mockResolvedValue(undefined);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-routes"]').trigger('click');
    await flushPromises();
    const customRow = document.querySelector('[data-rule-id="r2"]') as HTMLElement;
    const disable = Array.from(customRow.querySelectorAll('button')).find(
      (b) => b.textContent === '停用',
    ) as HTMLButtonElement;
    disable.click();
    await flushPromises();
    expect(mockApi.adminSetMcpRouteStatus).toHaveBeenCalledWith('m1', 'r2', 'DISABLED');

    (customRow.querySelector('[data-testid="mcp-route-delete"]') as HTMLButtonElement).click();
    await flushPromises();
    const buttons = Array.from(document.querySelectorAll('button')) as HTMLButtonElement[];
    const confirm = buttons.find(
      (b) => b.textContent?.trim() === '删除' && b.className.includes('ui-btn--danger'),
    );
    expect(confirm, 'delete gate should render').toBeTruthy();
    confirm!.click();
    await flushPromises();
    expect(mockApi.adminDeleteMcpRouteRule).toHaveBeenCalledWith('m1', 'r2');
  });
  it('opens the resilience drawer with the stored policy', async () => {
    const service = {
      id: 'svc-1',
      name: 'weather-mcp',
      status: 'ONLINE',
    } as McpServiceView;
    mockApi.adminListMcpServices.mockResolvedValue([service]);
    mockApi.getMcpServiceResilience.mockResolvedValue({
      retryEnabled: true,
      retryMax: 2,
      retryConditions: ['SERVER_5XX'],
      idempotencyConfirmed: true,
      breakerEnabled: false,
      breakerWindowSeconds: 10,
      breakerMinRequests: 10,
      breakerErrorEnabled: true,
      breakerErrorRatio: 50,
      breakerErrorStatusCodes: [500, 502, 503, 504],
      breakerSlowEnabled: false,
      breakerSlowCallMs: 3000,
      breakerSlowRatio: 80,
      breakerOpenSeconds: 30,
      breakerProbeCount: 3,
      breakerProbeSuccess: 2,
      breakerSkipRetry: true,
    });
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-resilience"]').trigger('click');
    await flushPromises();
    expect(mockApi.getMcpServiceResilience).toHaveBeenCalledWith('svc-1');
    const drawer = document.querySelector('[data-testid="mcp-resilience-drawer"]');
    expect(drawer?.textContent).toContain('韧性配置 · weather-mcp');
    expect(drawer?.textContent).toContain('已确认后端接口幂等');
  });

  it('saves the edited resilience policy', async () => {
    const service = { id: 'svc-1', name: 'weather-mcp', status: 'ONLINE' } as McpServiceView;
    mockApi.adminListMcpServices.mockResolvedValue([service]);
    mockApi.getMcpServiceResilience.mockResolvedValue({
      retryEnabled: false,
      retryMax: 1,
      retryConditions: [],
      idempotencyConfirmed: false,
      breakerEnabled: false,
      breakerWindowSeconds: 10,
      breakerMinRequests: 10,
      breakerErrorEnabled: true,
      breakerErrorRatio: 50,
      breakerErrorStatusCodes: [500, 502, 503, 504],
      breakerSlowEnabled: false,
      breakerSlowCallMs: 3000,
      breakerSlowRatio: 80,
      breakerOpenSeconds: 30,
      breakerProbeCount: 3,
      breakerProbeSuccess: 2,
      breakerSkipRetry: true,
    });
    mockApi.putMcpServiceResilience.mockResolvedValue({
      retryEnabled: true,
      retryMax: 1,
      retryConditions: ['CONNECTION_FAILURE'],
      idempotencyConfirmed: false,
      breakerEnabled: true,
      breakerWindowSeconds: 10,
      breakerMinRequests: 10,
      breakerErrorEnabled: true,
      breakerErrorRatio: 50,
      breakerErrorStatusCodes: [500, 502, 503, 504],
      breakerSlowEnabled: false,
      breakerSlowCallMs: 3000,
      breakerSlowRatio: 80,
      breakerOpenSeconds: 30,
      breakerProbeCount: 3,
      breakerProbeSuccess: 2,
      breakerSkipRetry: true,
    });
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-resilience"]').trigger('click');
    await flushPromises();
    const drawerEl = document.querySelector('[data-testid="mcp-resilience-drawer"]') as HTMLElement;
    const findInDrawer = (testId: string) => {
      const el = drawerEl.querySelector(`[data-testid="${testId}"]`) as HTMLInputElement;
      expect(el, testId).toBeTruthy();
      return el;
    };
    (findInDrawer('mcp-res-retry-enabled') as HTMLInputElement).click();
    await nextTick();
    (findInDrawer('mcp-res-idempotent') as HTMLInputElement).click();
    await nextTick();
    const retryMax = findInDrawer('mcp-res-retry-max');
    retryMax.value = '1';
    retryMax.dispatchEvent(new Event('input', { bubbles: true }));
    (findInDrawer('mcp-res-breaker-enabled') as HTMLInputElement).click();
    await nextTick();
    const save = drawerEl.querySelector('[data-testid="mcp-resilience-save"]') as HTMLElement;
    expect(save).toBeTruthy();
    save.click();
    await flushPromises();
    expect(mockApi.putMcpServiceResilience).toHaveBeenCalledTimes(1);
    const body = mockApi.putMcpServiceResilience.mock.calls[0]![1];
    expect(body.retryEnabled).toBe(true);
    expect(body.idempotencyConfirmed).toBe(true);
    expect(body.breakerEnabled).toBe(true);
    expect(body.breakerErrorStatusCodes).toContain(500);
  });

  it('F16: shows revision history and rolls back through the confirm dialog', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    const rev1 = {
      id: 'r1',
      revision: 1,
      description: '查询订单',
      method: 'GET',
      path: '/orders/{id}',
      createdAt: '2026-09-01T00:00:00Z',
      activatedAt: '2026-09-01T00:00:01Z',
    };
    const rev2 = {
      id: 'r2',
      revision: 2,
      description: '查询订单 v2',
      method: 'POST',
      path: '/orders/v2/{id}',
      createdAt: '2026-09-02T00:00:00Z',
      activatedAt: null as unknown as string,
      changedFields: ['description', 'method', 'path'],
    };
    mockApi.adminListToolRevisions.mockResolvedValue([rev2, rev1]);
    mockApi.adminActivateToolRevision.mockResolvedValue(rev1);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();
    (
      document.querySelector('[data-testid="mcp-tool-revisions-open"]') as HTMLButtonElement
    ).click();
    await flushPromises();

    const dialog = document.querySelector('[data-testid="mcp-tool-revisions-dialog"]');
    expect(dialog, 'revisions dialog should open').toBeTruthy();
    expect(dialog!.textContent).toContain('#2');
    expect(dialog!.textContent).toContain('已生效');
    expect(dialog!.textContent).toContain('#1');
    expect(dialog!.textContent).toContain('历史');
    const diff = document.querySelector('[data-testid="mcp-rev-diff-2"]');
    expect(diff?.textContent).toContain('描述');
    expect(diff?.textContent).toContain('方法');
    expect(diff?.textContent).toContain('路径');
    expect(document.querySelector('[data-testid="mcp-rev-baseline-1"]')?.textContent).toContain(
      '初始版本',
    );

    (document.querySelector('[data-testid="mcp-rev-rollback-2"]') as HTMLButtonElement).click();
    await flushPromises();
    const buttons = Array.from(document.body.querySelectorAll('button')).filter(
      (b) => b.textContent?.trim() === '回滚',
    );
    expect(buttons.length).toBeGreaterThan(0);
    buttons[buttons.length - 1]!.click();
    await flushPromises();

    expect(mockApi.adminActivateToolRevision).toHaveBeenCalledWith('m1', 't1', 2);
    expect(toastState.items.some((item) => item.message?.includes('已回滚到修订 #2'))).toBe(true);
  });

  it('F16: reports a failed rollback instead of closing the dialog silently', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    const rev2 = {
      id: 'r2',
      revision: 2,
      description: '查询订单 v2',
      method: 'POST',
      path: '/orders/v2/{id}',
      createdAt: '2026-09-02T00:00:00Z',
      activatedAt: null as unknown as string,
    };
    mockApi.adminListToolRevisions.mockResolvedValue([rev2]);
    mockApi.adminActivateToolRevision.mockRejectedValue(
      new ApiError({
        type: 'about:blank',
        title: 'revision conflict',
        status: 409,
        code: 'TOOL_REVISION_CONFLICT',
        detail: '该修订已被上游重新发布，回滚未执行，请刷新后重试。',
        requestId: 'rq-9',
      }),
    );
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();
    (
      document.querySelector('[data-testid="mcp-tool-revisions-open"]') as HTMLButtonElement
    ).click();
    await flushPromises();

    (document.querySelector('[data-testid="mcp-rev-rollback-2"]') as HTMLButtonElement).click();
    await flushPromises();
    const buttons = Array.from(document.body.querySelectorAll('button')).filter(
      (b) => b.textContent?.trim() === '回滚',
    );
    expect(buttons.length).toBeGreaterThan(0);
    buttons[buttons.length - 1]!.click();
    await flushPromises();

    expect(mockApi.adminActivateToolRevision).toHaveBeenCalledWith('m1', 't1', 2);
    // The failure must reach the operator — the dialog closing is not a result.
    expect(toastState.items.some((item) => item.message?.includes('回滚未执行'))).toBe(true);
  });

  it('F16: keeps a successful rollback successful when only the refresh fails', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    const rev2 = {
      id: 'r2',
      revision: 2,
      description: '查询订单 v2',
      method: 'POST',
      path: '/orders/v2/{id}',
      createdAt: '2026-09-02T00:00:00Z',
      activatedAt: null as unknown as string,
    };
    // 打开修订弹窗时列表是好的，回滚后的刷新才失败。
    mockApi.adminListToolRevisions.mockResolvedValueOnce([rev2]).mockRejectedValue(
      new ApiError({
        type: 'about:blank',
        title: 'gateway timeout',
        status: 504,
        code: 'UPSTREAM_TIMEOUT',
        detail: '读取修订列表超时，请重试。',
        requestId: 'rq-10',
      }),
    );
    mockApi.adminActivateToolRevision.mockResolvedValue(rev2);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();
    (
      document.querySelector('[data-testid="mcp-tool-revisions-open"]') as HTMLButtonElement
    ).click();
    await flushPromises();

    (document.querySelector('[data-testid="mcp-rev-rollback-2"]') as HTMLButtonElement).click();
    await flushPromises();
    const buttons = Array.from(document.body.querySelectorAll('button')).filter(
      (b) => b.textContent?.trim() === '回滚',
    );
    expect(buttons.length).toBeGreaterThan(0);
    buttons[buttons.length - 1]!.click();
    await flushPromises();

    // 回滚本身成功：成功提示必须在，刷新失败也不能被讲成回滚失败。
    expect(toastState.items.some((item) => item.message?.includes('已回滚到修订 #2'))).toBe(true);
    expect(toastState.items.some((item) => item.message?.includes('读取修订列表超时'))).toBe(true);
    expect(toastState.items.some((item) => item.message?.includes('回滚失败'))).toBe(false);
  });

  it('F16: publishes an edited revision from the tool row', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    mockApi.adminPublishToolRevision.mockResolvedValue({
      id: 'r2',
      revision: 2,
      description: '查询订单（已改）',
      method: 'POST',
      path: '/orders/{id}',
      createdAt: '2026-09-08T00:00:00Z',
      activatedAt: '2026-09-08T00:00:01Z',
    });
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();
    (document.querySelector('[data-testid="mcp-tool-edit-open"]') as HTMLButtonElement).click();
    await flushPromises();
    const dialog = document.querySelector('[data-testid="mcp-tool-edit-dialog"]');
    expect(dialog, 'edit dialog should open').toBeTruthy();
    const setEdit = (testid: string, value: string) => {
      const el = document.querySelector(`[data-testid="${testid}"]`) as HTMLInputElement;
      const setter = Object.getOwnPropertyDescriptor(
        window.HTMLInputElement.prototype,
        'value',
      )?.set;
      setter?.call(el, value);
      el.dispatchEvent(new Event('input', { bubbles: true }));
    };
    setEdit('mcp-tool-edit-path', '/orders/{id}');
    setEdit('mcp-tool-edit-desc', '查询订单（已改）');
    (document.querySelector('[data-testid="mcp-tool-edit-submit"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.adminPublishToolRevision).toHaveBeenCalledWith('m1', 't1', {
      description: '查询订单（已改）',
      method: 'GET',
      path: '/orders/{id}',
    });
  });

  it('F17: imports tools from a pasted OpenAPI document', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([]);
    mockApi.adminImportMcpTools.mockResolvedValue({
      created: [{ toolName: 'list_orders', method: 'GET', path: '/orders' }],
      skipped: [],
      parseSkips: [{ toolName: '', reason: 'HTTP 方法不支持：TRACE' }],
    });
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();
    (document.querySelector('[data-testid="mcp-tool-import-open"]') as HTMLButtonElement).click();
    await flushPromises();
    const textarea = document.querySelector(
      '[data-testid="mcp-tool-import-spec"]',
    ) as HTMLTextAreaElement;
    textarea.value = JSON.stringify({
      paths: { '/orders': { get: { operationId: 'listOrders' } } },
    });
    textarea.dispatchEvent(new Event('input', { bubbles: true }));
    (document.querySelector('[data-testid="mcp-tool-import-submit"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.adminImportMcpTools).toHaveBeenCalledTimes(1);
    const result = document.querySelector('[data-testid="mcp-tool-import-result"]');
    expect(result, 'import result should render').toBeTruthy();
    expect(result!.textContent).toContain('新建 1');
    expect(result!.textContent).toContain('TRACE');
  });

  it('I13: loads and saves the tool-level retry override', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    mockApi.getMcpToolRetryPolicy.mockResolvedValue({
      retryEnabled: true,
      retryMax: 2,
      retryConditions: ['SERVER_5XX'],
      idempotencyConfirmed: true,
      version: 3,
    });
    mockApi.putMcpToolRetryPolicy.mockResolvedValue({
      retryEnabled: true,
      retryMax: 2,
      retryConditions: ['SERVER_5XX', 'TIMEOUT'],
      idempotencyConfirmed: false,
      version: 4,
    });
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();

    (document.querySelector('[data-testid="mcp-tool-retry-open"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.getMcpToolRetryPolicy).toHaveBeenCalledWith('m1', 't1');
    const dialog = document.querySelector('[data-testid="mcp-tool-retry-dialog"]');
    expect(dialog, 'retry dialog should render').toBeTruthy();
    expect(
      (document.querySelector('[data-testid="mcp-tool-retry-max"]') as HTMLInputElement).value,
    ).toBe('2');

    (document.querySelector('[data-testid="mcp-tool-retry-timeout"]') as HTMLInputElement).click();
    await flushPromises();
    (document.querySelector('[data-testid="mcp-tool-retry-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.putMcpToolRetryPolicy).toHaveBeenCalledWith('m1', 't1', {
      retryEnabled: true,
      retryMax: 2,
      retryConditions: ['SERVER_5XX', 'TIMEOUT'],
      idempotencyConfirmed: true,
    });
  });

  it('does not carry the previous tool retry policy into the dialog when the next load fails', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([
      tool(),
      tool({ id: 't2', toolName: 'refund_order' }),
    ]);
    mockApi.getMcpToolRetryPolicy.mockResolvedValueOnce({
      retryEnabled: true,
      retryMax: 5,
      retryConditions: ['SERVER_5XX'],
      idempotencyConfirmed: true,
      version: 3,
    });
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();

    const openers = document.querySelectorAll<HTMLButtonElement>(
      '[data-testid="mcp-tool-retry-open"]',
    );
    expect(openers).toHaveLength(2);

    // Tool A loads its own policy: 5 retries with the idempotency gate confirmed.
    openers[0]!.click();
    await flushPromises();
    expect(
      (document.querySelector('[data-testid="mcp-tool-retry-max"]') as HTMLInputElement).value,
    ).toBe('5');

    // Tool B's policy does not load.
    mockApi.getMcpToolRetryPolicy.mockRejectedValueOnce(
      new ApiError({
        type: 'about:blank',
        title: 'internal error',
        status: 500,
        code: 'INTERNAL_ERROR',
        detail: '服务内部错误，请稍后重试。',
        requestId: 'rq-ph83',
      }),
    );
    openers[1]!.click();
    await flushPromises();

    expect(mockApi.getMcpToolRetryPolicy).toHaveBeenLastCalledWith('m1', 't2');
    expect(
      document.querySelector('[data-testid="mcp-tool-retry-error"]'),
      'the failed load should be reported',
    ).toBeTruthy();

    // B has no loaded policy, so A's policy must not be presented as B's.
    expect(
      (document.querySelector('[data-testid="mcp-tool-retry-max"]') as HTMLInputElement | null)
        ?.value ?? '',
    ).not.toBe('5');

    // The form is not silently left editable over A's fields.
    const save = document.querySelector<HTMLButtonElement>('[data-testid="mcp-tool-retry-save"]');
    expect(save, 'the save button should render').toBeTruthy();
    expect(save!.hasAttribute('disabled')).toBe(true);

    // And saving must not write A's policy onto B. dispatchEvent reaches the handler
    // even on a disabled button, so this asserts the entry guard itself.
    save!.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    await flushPromises();
    expect(mockApi.putMcpToolRetryPolicy).not.toHaveBeenCalled();
  });

  it('does not carry the previous service resilience policy into the drawer when the next load fails', async () => {
    const policy = (retryMax: number): McpResiliencePolicy => ({
      retryEnabled: true,
      retryMax,
      retryConditions: ['SERVER_5XX'],
      idempotencyConfirmed: true,
      breakerEnabled: false,
      breakerWindowSeconds: 10,
      breakerMinRequests: 10,
      breakerErrorEnabled: true,
      breakerErrorRatio: 50,
      breakerErrorStatusCodes: [500, 502, 503, 504],
      breakerSlowEnabled: false,
      breakerSlowCallMs: 3000,
      breakerSlowRatio: 80,
      breakerOpenSeconds: 30,
      breakerProbeCount: 3,
      breakerProbeSuccess: 2,
      breakerSkipRetry: true,
    });
    mockApi.adminListMcpServices.mockResolvedValue([
      service({ id: 'svc-1', name: 'weather-mcp' }),
      service({ id: 'svc-2', name: 'search-mcp' }),
    ]);
    mockApi.getMcpServiceResilience.mockResolvedValueOnce(policy(5));
    const wrapper = mountView();
    await flushPromises();

    const openers = wrapper.findAll('[data-testid="mcp-resilience"]');
    expect(openers).toHaveLength(2);

    // Service A loads its own policy: 5 retries.
    await openers[0]!.trigger('click');
    await flushPromises();
    expect(
      (document.querySelector('[data-testid="mcp-res-retry-max"]') as HTMLInputElement).value,
    ).toBe('5');

    // Service B's policy does not load.
    mockApi.getMcpServiceResilience.mockRejectedValueOnce(
      new ApiError({
        type: 'about:blank',
        title: 'internal error',
        status: 500,
        code: 'INTERNAL_ERROR',
        detail: '服务内部错误，请稍后重试。',
        requestId: 'rq-ph83b',
      }),
    );
    await openers[1]!.trigger('click');
    await flushPromises();

    expect(mockApi.getMcpServiceResilience).toHaveBeenLastCalledWith('svc-2');
    expect(
      document.querySelector('[data-testid="mcp-resilience-error"]'),
      'the failed load should be reported',
    ).toBeTruthy();

    // B has no loaded policy, so A's policy must not be presented as B's.
    expect(
      (document.querySelector('[data-testid="mcp-res-retry-max"]') as HTMLInputElement | null)
        ?.value ?? '',
    ).not.toBe('5');

    // The drawer body is collapsed and the save affordance is disabled, not a live button.
    expect(document.querySelector('[data-testid="mcp-res-breaker-enabled"]')).toBeNull();
    const save = document.querySelector<HTMLButtonElement>('[data-testid="mcp-resilience-save"]');
    expect(save, 'the save button should render').toBeTruthy();
    expect(save!.hasAttribute('disabled')).toBe(true);

    // dispatchEvent reaches the handler even on a disabled button, so this asserts
    // the entry guard itself: B must not receive A's 17-field draft.
    save!.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    await flushPromises();
    expect(mockApi.putMcpServiceResilience).not.toHaveBeenCalled();
  });

  it('previews the upstream tools/list sync and applies it on confirm', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([]);
    const preview = {
      dryRun: true,
      upstreamToolCount: 2,
      added: ['alpha', 'beta'],
      updated: [],
      unchanged: 0,
      absentUpstream: [],
      skipped: [],
    };
    mockApi.adminSyncMcpTools
      .mockResolvedValueOnce(preview)
      .mockResolvedValueOnce({ ...preview, dryRun: false });
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();

    (document.querySelector('[data-testid="mcp-tool-sync"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.adminSyncMcpTools).toHaveBeenCalledWith('m1', true);
    const report = document.querySelector('[data-testid="mcp-tool-sync-report"]');
    expect(report, 'sync report should render').toBeTruthy();
    expect(report!.textContent).toContain('alpha');
    expect(report!.textContent).toContain('预览');

    (document.querySelector('[data-testid="mcp-tool-sync-apply"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.adminSyncMcpTools).toHaveBeenLastCalledWith('m1', false);
    expect(mockApi.adminListMcpTools).toHaveBeenCalledTimes(2);
    expect(
      document.querySelector('[data-testid="mcp-tool-sync-apply"]'),
      'apply button hides after the preview turns into an applied report',
    ).toBeNull();
  });

  it('edits the upstream budget from the row dialog (I20 follow-up)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminSetMcpServiceUpstreamTimeout.mockResolvedValue(service());
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-upstream-timeout"]').trigger('click');
    await flushPromises();
    // Dialogs teleport to body.
    const input = document.querySelector('[data-testid="mcp-timeout-input"]') as HTMLInputElement;
    expect(input).toBeTruthy();
    expect(input.value).toBe('60000');

    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')?.set;
    setter?.call(input, '20000');
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await flushPromises();
    (document.querySelector('[data-testid="mcp-timeout-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.adminSetMcpServiceUpstreamTimeout).toHaveBeenCalledWith('m1', 20000);
  });

  it('rejects an out-of-range budget locally (I20 follow-up)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="mcp-upstream-timeout"]').trigger('click');
    await flushPromises();
    const input = document.querySelector('[data-testid="mcp-timeout-input"]') as HTMLInputElement;
    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')?.set;
    setter?.call(input, '500');
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await flushPromises();
    (document.querySelector('[data-testid="mcp-timeout-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.adminSetMcpServiceUpstreamTimeout).not.toHaveBeenCalled();
    expect(document.body.textContent).toContain('1000–600000');
  });

  it('#674: shows the onboarding guide until dismissed (persisted)', async () => {
    localStorage.clear();
    const wrapper = mountView();
    await flushPromises();

    const guide = wrapper.find('[data-testid="mcp-guide"]');
    expect(guide.exists()).toBe(true);
    expect(guide.text()).toContain('MCP 服务接入指引');
    expect(guide.text()).toContain('适合：已有 MCP Server 的团队');

    await wrapper.find('[data-testid="mcp-guide-dismiss"]').trigger('click');
    expect(wrapper.find('[data-testid="mcp-guide"]').exists()).toBe(false);
    expect(localStorage.getItem('miqrogate.mcp-guide.hidden')).toBe('1');

    // A remount keeps the guide dismissed.
    const wrapper2 = mountView();
    await flushPromises();
    expect(wrapper2.find('[data-testid="mcp-guide"]').exists()).toBe(false);
    localStorage.clear();
  });

  it('#674: the guide CTA opens the register form', async () => {
    localStorage.clear();
    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="mcp-create-form"]').exists()).toBe(false);
    await wrapper.find('[data-testid="mcp-guide-create"]').trigger('click');
    expect(wrapper.find('[data-testid="mcp-create-form"]').exists()).toBe(true);
    localStorage.clear();
  });

  it('shows the gateway access URLs and copies them (#685)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminMcpServiceAccess.mockResolvedValue({
      serviceId: 'm1',
      name: 'erp-mcp',
      mcpUrl: 'http://gw.test/mcpservers/erp-mcp/mcp',
      sseUrl: 'http://gw.test/mcpservers/erp-mcp/sse',
      authHint: '认证：Authorization: Bearer <消费者 API Key 或 JWT>（需 mcp:call 作用域）',
    });
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-access-info"]').trigger('click');
    await flushPromises();

    expect(mockApi.adminMcpServiceAccess).toHaveBeenCalledWith('m1');
    const dialog = document.querySelector('[data-testid="mcp-access-info-dialog"]');
    expect(dialog, 'access dialog should render').toBeTruthy();
    expect(dialog!.textContent).toContain('http://gw.test/mcpservers/erp-mcp/mcp');
    expect(dialog!.textContent).toContain('http://gw.test/mcpservers/erp-mcp/sse');
    expect(dialog!.textContent).toContain('mcp:call');

    (document.querySelector('[data-testid="mcp-copy-mcp-url"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(writeText).toHaveBeenCalledWith('http://gw.test/mcpservers/erp-mcp/mcp');
  });

  it('runs the on-demand probe and shows the result (#685)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminMcpServiceVerify.mockResolvedValue({
      serviceId: 'm1',
      reachable: true,
      checkMode: 'JSONRPC_INITIALIZE',
      latencyMs: 42,
      detail: 'JSON-RPC initialize 通过（HTTP 200）',
      checkedAt: '2026-09-16T00:00:00Z',
    });

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-verify"]').trigger('click');
    await flushPromises();

    expect(mockApi.adminMcpServiceVerify).toHaveBeenCalledWith('m1');
    const result = document.querySelector('[data-testid="mcp-verify-result"]');
    expect(result, 'verify result should render').toBeTruthy();
    expect(result!.textContent).toContain('可达');
    expect(result!.textContent).toContain('JSON-RPC initialize 通过（HTTP 200）');

    (document.querySelector('[data-testid="mcp-verify-rerun"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.adminMcpServiceVerify).toHaveBeenCalledTimes(2);
  });

  it('renders the verify failure detail without touching row state (#685)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminMcpServiceVerify.mockResolvedValue({
      serviceId: 'm1',
      reachable: false,
      checkMode: 'HEALTH_PATH',
      latencyMs: 8,
      detail: '连接失败：Connection refused',
      checkedAt: '2026-09-16T00:00:00Z',
    });

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-verify"]').trigger('click');
    await flushPromises();

    const result = document.querySelector('[data-testid="mcp-verify-result"]');
    expect(result!.textContent).toContain('不可达');
    expect(result!.textContent).toContain('连接失败');
  });

  it('ADR-0031 D6: loads, enables, validates TTL, and saves tool read-only cache policy', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    mockApi.getMcpToolCachePolicy.mockResolvedValue({
      cacheableReadOnly: false,
      cacheTtlSeconds: 0,
    });
    mockApi.putMcpToolCachePolicy.mockResolvedValue({
      cacheableReadOnly: true,
      cacheTtlSeconds: 120,
    });

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();

    (document.querySelector('[data-testid="mcp-tool-cache-open"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.getMcpToolCachePolicy).toHaveBeenCalledWith('m1', 't1');
    expect(document.querySelector('[data-testid="mcp-tool-cache-dialog"]')).toBeTruthy();

    const toggle = document.querySelector(
      '[data-testid="mcp-tool-cache-enabled"]',
    ) as HTMLInputElement;
    toggle.click();
    await flushPromises();

    const ttlInput = document.querySelector(
      '[data-testid="mcp-tool-cache-ttl"]',
    ) as HTMLInputElement;
    ttlInput.value = '0';
    ttlInput.dispatchEvent(new Event('input'));
    await flushPromises();
    (document.querySelector('[data-testid="mcp-tool-cache-save"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.putMcpToolCachePolicy).not.toHaveBeenCalled();
    expect(document.querySelector('[data-testid="mcp-tool-cache-error"]')?.textContent).toContain(
      '1 到 3600',
    );

    ttlInput.value = '9999';
    ttlInput.dispatchEvent(new Event('input'));
    await flushPromises();
    (document.querySelector('[data-testid="mcp-tool-cache-save"]') as HTMLButtonElement).click();
    await flushPromises();
    expect(mockApi.putMcpToolCachePolicy).not.toHaveBeenCalled();

    ttlInput.value = '120';
    ttlInput.dispatchEvent(new Event('input'));
    await flushPromises();
    (document.querySelector('[data-testid="mcp-tool-cache-save"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(mockApi.putMcpToolCachePolicy).toHaveBeenCalledWith('m1', 't1', {
      cacheableReadOnly: true,
      cacheTtlSeconds: 120,
    });
  });

  it('ADR-0031 D6: keeps save disabled when loading tool cache policy fails (#1386)', async () => {
    mockApi.adminListMcpServices.mockResolvedValue([service()]);
    mockApi.adminListMcpTools.mockResolvedValue([tool()]);
    mockApi.getMcpToolCachePolicy.mockRejectedValue(
      new ApiError({
        type: 'about:blank',
        title: 'internal error',
        status: 500,
        code: 'INTERNAL_ERROR',
        detail: '加载失败',
        requestId: 'rq-cache-1',
      }),
    );

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="mcp-tools"]').trigger('click');
    await flushPromises();

    (document.querySelector('[data-testid="mcp-tool-cache-open"]') as HTMLButtonElement).click();
    await flushPromises();

    expect(document.querySelector('[data-testid="mcp-tool-cache-error"]')?.textContent).toContain(
      '加载失败',
    );
    const saveBtn = document.querySelector(
      '[data-testid="mcp-tool-cache-save"]',
    ) as HTMLButtonElement;
    expect(saveBtn.disabled).toBe(true);
    saveBtn.click();
    await flushPromises();
    expect(mockApi.putMcpToolCachePolicy).not.toHaveBeenCalled();
  });
});
