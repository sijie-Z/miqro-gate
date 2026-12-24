import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { defineComponent } from 'vue';
import NextKeysView from '@/views/next/NextKeysView.vue';
import * as api from '@/api';
import { ApiError } from '@/api/http';
import type {
  CreateVirtualKeyResponse,
  MeGrantsResponse,
  VirtualKeyView,
} from '@/types/generated-api';

vi.mock('@/api', () => ({
  listVirtualKeys: vi.fn(),
  myGrants: vi.fn(),
  createVirtualKey: vi.fn(),
  rotateVirtualKey: vi.fn(),
  revokeVirtualKey: vi.fn(),
  renameVirtualKey: vi.fn(),
  updateVirtualKey: vi.fn(),
  disableVirtualKey: vi.fn(),
  enableVirtualKey: vi.fn(),
  usageSummary: vi.fn(),
}));

const mockApi = vi.mocked(api);

/**
 * UiSelect is built on radix-vue's Select, whose pointer-driven popup state
 * machine is not deterministic in jsdom (same reasoning as the legacy TPopup
 * stub). The stub renders one option button per option; change semantics stay
 * user-like (click an option → page cascade handlers run).
 */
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
    return {
      pick,
      props,
    };
  },
  template: `
    <div class="ui-select-stub">
      <label v-if="props.label">{{ props.label }}</label>
      <button
        v-for="opt in props.options"
        :key="opt.value"
        type="button"
        class="stub-option"
        :class="{ selected: props.modelValue === opt.value }"
        @click="pick(opt.value)"
      >
        {{ opt.label }}
      </button>
    </div>
  `,
});

const key = (overrides: Partial<VirtualKeyView> = {}): VirtualKeyView => ({
  id: '0190-0001',
  name: 'claude-code-main',
  purpose: 'CLAUDE_CODE',
  status: 'ACTIVE',
  displayPrefix: 'mqk_live_abcdefghijklmnopqrstuv',
  lastFour: '8f2a',
  display: 'mqk_live_…8f2a',
  modelIds: ['claude-3-7-sonnet'],
  projectId: 'p1',
  projectTag: 'core-ai',
  cachePolicy: 'DISABLED',
  baseUrl: 'https://gateway.test.internal',
  createdAt: '2026-08-01T00:00:00Z',
  ...overrides,
});

const grants: MeGrantsResponse = {
  projects: [
    { id: 'p1', code: 'P1', name: 'Core AI', projectTag: 'core-ai' },
    { id: 'p2', code: 'P2', name: 'QA Team', projectTag: 'qa-team' },
  ],
  grants: [
    {
      id: 'g1',
      projectId: 'p1',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet', 'claude-3-5-haiku'],
    },
    {
      id: 'g2',
      projectId: 'p2',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet', 'claude-3-5-haiku'],
    },
  ],
  purposes: ['CLAUDE_CODE', 'CLAUDE_DESKTOP', 'CODEX', 'CUSTOM'],
};

/**
 * #1157: p3's only grant is for a **different** provider product, so no key whose
 * product is `claude-api` can bind it — the server matches each extra to that
 * project's own grant of the same product (409 PROJECT_GRANT_MISSING).
 */
const grantsWithForeignProduct: MeGrantsResponse = {
  ...grants,
  projects: [
    ...(grants.projects ?? []),
    { id: 'p3', code: 'P3', name: 'Other Vendor', projectTag: 'other' },
  ],
  grants: [
    ...(grants.grants ?? []),
    {
      id: 'g3',
      projectId: 'p3',
      providerProductId: '0190-other-product',
      providerProductCode: 'openai-api',
      providerProductName: 'OpenAI API',
      models: ['gpt-4o-mini'],
    },
  ],
};

/**
 * #1157: p1 and p2 each hold grants for **two** products, p3 only for the first.
 * Enough to check that the bound set follows the *selected* product, and that an
 * explicit uncheck is not resurrected when that product changes.
 */
const grantsAcrossProducts: MeGrantsResponse = {
  projects: [
    { id: 'p1', code: 'P1', name: 'Core AI', projectTag: 'core-ai' },
    { id: 'p2', code: 'P2', name: 'QA Team', projectTag: 'qa-team' },
    { id: 'p3', code: 'P3', name: 'Agent Lab', projectTag: 'agent-lab' },
  ],
  grants: [
    {
      id: 'g1',
      projectId: 'p1',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet'],
    },
    {
      id: 'g1b',
      projectId: 'p1',
      providerProductId: '0190-other-product',
      providerProductCode: 'openai-api',
      providerProductName: 'OpenAI API',
      models: ['gpt-4o-mini'],
    },
    {
      id: 'g2',
      projectId: 'p2',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet'],
    },
    {
      id: 'g2b',
      projectId: 'p2',
      providerProductId: '0190-other-product',
      providerProductCode: 'openai-api',
      providerProductName: 'OpenAI API',
      models: ['gpt-4o-mini'],
    },
    {
      id: 'g3',
      projectId: 'p3',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet'],
    },
  ],
  purposes: ['CLAUDE_CODE'],
};

/**
 * #1157: disjoint products — neither project is bindable while the other is primary.
 * This is the shape that used to leave a stale id checked after bouncing the primary.
 */
const grantsDisjointProducts: MeGrantsResponse = {
  projects: [
    { id: 'p1', code: 'P1', name: 'Core AI', projectTag: 'core-ai' },
    { id: 'p2', code: 'P2', name: 'QA Team', projectTag: 'qa-team' },
  ],
  grants: [
    {
      id: 'g1',
      projectId: 'p1',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet'],
    },
    {
      id: 'g2',
      projectId: 'p2',
      providerProductId: '0190-other-product',
      providerProductCode: 'openai-api',
      providerProductName: 'OpenAI API',
      models: ['gpt-4o-mini'],
    },
  ],
  purposes: ['CLAUDE_CODE'],
};

/**
 * #1149: a project with **no routing tag**. Creation would refuse it
 * (`409 ROUTING_TAG_MISSING`), so the picker has to say what is missing rather
 * than print the raw missing value.
 */
const grantsWithTaglessProject: MeGrantsResponse = {
  projects: [
    { id: 'p1', code: 'P1', name: 'Core AI', projectTag: 'core-ai' },
    // `projectTag` is NULL in the database for this row, and the wire carries that
    // as `"projectTag": null` rather than by omitting the key — Jackson includes
    // nulls by default and nothing here changes that. The generated type only says
    // the field is *optional* (`projectTag?: string`), which is why the cast is
    // needed to write the shape the browser actually receives.
    { id: 'p2', code: 'P2', name: 'Legacy Project', projectTag: null as unknown as string },
  ],
  grants: [
    {
      id: 'g1',
      projectId: 'p1',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet'],
    },
    {
      id: 'g2',
      projectId: 'p2',
      providerProductId: '0190-product',
      providerProductCode: 'claude-api',
      providerProductName: 'Claude API',
      models: ['claude-3-7-sonnet'],
    },
  ],
  purposes: ['CLAUDE_CODE'],
};

const created: CreateVirtualKeyResponse = {
  id: '0190-0002',
  secret: 'mqk_live_newkey',
  baseUrl: 'https://gateway.test.internal',
  display: 'mqk_live_…0002',
  shownOnce: true,
  createdAt: '2026-08-25T00:00:00Z',
  version: 1,
};

describe('NextKeysView', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.resetAllMocks();
    mockApi.listVirtualKeys.mockResolvedValue([]);
    mockApi.usageSummary.mockResolvedValue({ groupBy: 'virtual_key', groups: [], totals: {} });
    document.body.innerHTML = '';
    Object.assign(navigator, { clipboard: { writeText: vi.fn().mockResolvedValue(undefined) } });
  });

  function mountView() {
    return mount(NextKeysView, {
      global: {
        plugins: [createPinia()],
        stubs: { UiSelect: SelectStub },
      },
    });
  }

  it('V81: reads an empty expiry as never, and a near one as a countdown', async () => {
    const soon = new Date(Date.now() + 3 * 24 * 60 * 60 * 1000).toISOString();
    mockApi.listVirtualKeys.mockResolvedValue([
      key({ id: 'k-never' }),
      key({ id: 'k-soon', name: 'expiring', expiresAt: soon }),
      key({ id: 'k-past', name: 'expired', expiresAt: '2020-01-01T00:00:00Z' }),
    ]);

    const wrapper = mountView();
    await flushPromises();

    const text = wrapper.text();
    // NULL is the shape every pre-V81 row has: saying so is what keeps an
    // operator from reading a blank cell as "unknown".
    expect(text).toContain('永不过期');
    expect(text).toContain('剩 3 天');
    expect(text).toContain('已过期');
    expect(wrapper.findAll('.next-keys__expiry--soon')).toHaveLength(1);
    expect(wrapper.findAll('.next-keys__expiry--past')).toHaveLength(1);
  });

  it('V81: sends the picked local expiry as an absolute instant', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await wrapper.find('[data-testid="create-name"]').setValue('dated-key');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Core AI'))!
      .trigger('click');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'))!
      .trigger('click');
    await flushPromises();

    await wrapper.find('[data-testid="create-expires-at"]').setValue('2027-03-04T05:06');
    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const sent = mockApi.createVirtualKey.mock.calls.at(-1)?.[0];
    // The widget has no zone, so the value is local; the wire wants UTC.
    expect(sent?.expiresAt).toBe(new Date('2027-03-04T05:06').toISOString());
  });

  it('ADR-0023 / ADR-0031 D4: renders the per-key cache-injection state', async () => {
    mockApi.listVirtualKeys.mockResolvedValue([
      key({ id: 'k-on', cacheInjectionPolicy: 'BREAKPOINTS' }),
      key({ id: 'k-off', name: 'off-key', cacheInjectionPolicy: 'OFF' }),
      key({ id: 'k-1h', name: '1h-key', cacheInjectionPolicy: 'BREAKPOINTS_1H' }),
      key({ id: 'k-oai', name: 'oai-key', cacheInjectionPolicy: 'OPENAI_CACHE_KEY' }),
      key({ id: 'k-full', name: 'full-key', cacheInjectionPolicy: 'FULL_1H' }),
    ]);
    const wrapper = mountView();
    await flushPromises();

    const cells = wrapper.findAll('[data-testid="key-cache-injection"]');
    expect(cells.map((cell) => cell.text())).toEqual([
      '开启',
      '关闭',
      'Anthropic 1h',
      'OpenAI Key',
      '全协议 1h',
    ]);
  });

  it('ADR-0023 / ADR-0031 D4: the create form defaults to OFF and sends selected policy', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await wrapper.find('[data-testid="create-name"]').setValue('inject-key');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Core AI'))!
      .trigger('click');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'))!
      .trigger('click');
    await flushPromises();

    const group = wrapper.find('[data-testid="create-cache-injection"]');
    const radios = group.findAll('input[type="radio"]');
    expect(radios).toHaveLength(5);
    const offRadio = radios[0]!;
    const full1hRadio = radios[4]!;
    expect((offRadio.element as HTMLInputElement).checked).toBe(true);
    await full1hRadio.setValue(true);
    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const sent = mockApi.createVirtualKey.mock.calls.at(-1)?.[0];
    expect(sent?.cacheInjectionPolicy).toBe('FULL_1H');
  });

  it('#1149: a tagless project is listed and labelled, never printed as the raw missing value', async () => {
    mockApi.myGrants.mockResolvedValue(grantsWithTaglessProject);

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();

    // The ordinary shape is unchanged — pinned, because the rest of this test would
    // still pass if the label dropped the tag entirely for *every* project.
    const labels = wrapper.findAll('.stub-option').map((el) => el.text());
    expect(labels).toContain('Core AI（core-ai）');
    // Kept in the list (hiding it would leave the user wondering where their
    // project went) …
    expect(labels.some((l) => l.includes('Legacy Project（需补路由标签）'))).toBe(true);
    // … and the same wording on the extra-project checkbox. Its data-testid lands
    // on the hidden input, so the text has to be read from the wrapping label —
    // reading `.text()` off the input silently yields ''.
    const extraLabel =
      wrapper.find('[data-testid="create-extra-project-p2"]').element.closest('label')
        ?.textContent ?? '';
    expect(extraLabel).toContain('需补路由标签');
    // Both of these are belts rather than the primary guard: a label regression
    // trips the `需补路由标签` assertions above first. They pin the two reject-shapes
    // a regression would produce — the JS-built option label printing the raw value
    // (`（null）`), and the template interpolation printing empty parens.
    expect(labels.join('|')).not.toContain('（null）');
    expect(extraLabel).not.toContain('（）');
  });

  it('renders masked keys with Chinese statuses, never the plaintext', async () => {
    mockApi.listVirtualKeys.mockResolvedValue([
      key(),
      key({
        id: '0190-0009',
        name: 'codex-extra',
        status: 'REVOKED',
        cachePolicy: 'ENABLED',
        projectId: 'p2',
        projectTag: 'tools',
      }),
    ]);

    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="keys-table"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('mqk_live_…8f2a');
    expect(wrapper.text()).not.toContain('mqk_live_abcdefghijklmnopqrstuv');
    expect(wrapper.text()).toContain('可用');
    expect(wrapper.text()).toContain('已吊销');
    expect(wrapper.text()).toContain('开启');
    expect(wrapper.find('[data-testid="keys-summary"]').text()).toContain('共 2 个');
    expect(wrapper.text()).toContain('core-ai');
  });

  it('#1218: the keys list renders a tagless project as the empty marker, not the picker wording', async () => {
    // #1218 (owner decision 3): the two wordings are intentional. The picker
    // asks "which project do you want to bind" and must say what to do
    // （需补路由标签, #1149）, while this column states where an existing key is
    // bound and follows the page's `—` empty-value convention (120px column).
    // Via the API a tagless non-system project cannot exist (create derives
    // the tag, update rejects blanks, V4 CHECK, V53 backfilled the history),
    // so `—` here is a fuse for a writer outside those paths — pinned so a
    // future "consistency" pass does not silently rewrite one side.
    // `undefined` rather than `null`: the view renders both as the `—` marker,
    // and the generated type still says `string | undefined` (the nullable
    // sweep in #1488 is not merged yet). The property under test is "a key
    // without a project tag renders `—`", not which of the two empty values
    // the API happens to send.
    mockApi.listVirtualKeys.mockResolvedValue([
      key({ id: '0190-0041', name: 'tagless-binding', projectTag: undefined }),
    ]);
    mockApi.myGrants.mockResolvedValue(grantsWithTaglessProject);
    const wrapper = mountView();
    await flushPromises();

    const tagCell = wrapper
      .findAll('[data-testid="keys-table"] tbody tr')
      .map((r) => r.text())
      .some((t) => t.includes('tagless-binding'));
    expect(tagCell).toBe(true);
    // The empty marker, not the picker's （需补路由标签）.
    const rows = wrapper.findAll('[data-testid="keys-table"] tbody tr');
    const rowText = rows.map((r) => r.text()).find((t) => t.includes('tagless-binding'));
    expect(rowText).toContain('—');
    expect(rowText).not.toContain('需补路由标签');
    // And the picker keeps the #1149 wording on the other half of the same
    // page — read together, the two assertions document the intentional split.
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    const labels = wrapper.findAll('.stub-option').map((el) => el.text());
    expect(labels.some((l) => l.includes('需补路由标签'))).toBe(true);
  });

  it('#1013: the truncated allowed-models cell is reachable as a tooltip', async () => {
    // 多模型必然被 nowrap+ellipsis 截断，而截掉的部分在页面上没有第二个入口
    // （行内「更多」只有接入/轮换/重命名/停用/吊销）——所以这一格必须带 tooltip 触发器。
    mockApi.listVirtualKeys.mockResolvedValue([
      key({
        modelIds: [
          'deepseek-flash',
          'deepseek-v4-pro',
          'deepseek-v4-flash',
          'deepseek-v4-flash-vision-exp',
        ],
      }),
    ]);

    const wrapper = mountView();
    await flushPromises();

    const cell = wrapper.find('.next-keys__models');
    expect(cell.exists()).toBe(true);
    expect(cell.element.closest('.ui-tooltip__anchor')).not.toBeNull();
  });

  it('copies the masked key id from the row action', async () => {
    mockApi.listVirtualKeys.mockResolvedValue([key({ id: 'k-copy-1', display: 'mqk_live_…8f2a' })]);
    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="key-copy-k-copy-1"]').trigger('click');
    await flushPromises();

    expect(navigator.clipboard.writeText).toHaveBeenCalledWith('mqk_live_…8f2a');
  });

  it('shows the admin-contact onboarding when the account is in no project', async () => {
    mockApi.myGrants.mockResolvedValue({ projects: [], grants: [], purposes: [] });

    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="onboard-no-project"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('等待管理员开通');
  });

  it('#1065: a failed load is not diagnosed as "not in any project"', async () => {
    mockApi.myGrants.mockResolvedValue({ projects: [], grants: [], purposes: [] });
    mockApi.listVirtualKeys.mockRejectedValue(
      new ApiError({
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

    // The request failed — that says nothing about project membership, so the
    // onboarding (and its "ask your admin" steps) must not be what the user sees.
    expect(wrapper.find('[data-testid="onboard-no-project"]').exists()).toBe(false);
    expect(wrapper.text()).not.toContain('还没有被加入任何项目');
    expect(wrapper.find('[data-testid="table-load-failed"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="keys-summary"]').text()).toBe('—');
  });

  it('keeps the plain empty invite once the account has a project', async () => {
    mockApi.myGrants.mockResolvedValue(grants);

    const wrapper = mountView();
    await flushPromises();

    expect(wrapper.find('[data-testid="onboard-no-project"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="onboard-has-project"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('还没有虚拟密钥');
  });

  it('labels purpose as a declarative, non-restrictive tag (#596)', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    mockApi.listVirtualKeys.mockResolvedValue([key()]);

    const wrapper = mountView();
    await flushPromises();

    // Every purpose value explains the label semantics through the shared
    // hover-bubble pattern (#651).
    expect(wrapper.findAll('.ui-tooltip__anchor').length).toBeGreaterThan(0);

    // Create form explains the label once the cascade reaches the purpose step.
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await wrapper.find('[data-testid="create-name"]').setValue('miqi-dev');
    await flushPromises();
    const projectButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Core AI'));
    await projectButton!.trigger('click');
    await flushPromises();
    const grantButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'));
    await grantButton!.trigger('click');
    await flushPromises();

    const hint = wrapper.find('[data-testid="create-purpose-hint"]');
    expect(hint.exists()).toBe(true);
    expect(hint.text()).toContain('不限制客户端');
    expect(hint.text()).toContain('允许模型');
  });

  it('binds additional projects through the optional checkboxes (ADR-0018)', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await wrapper.find('[data-testid="create-name"]').setValue('multi-project');

    const projectButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Core AI'));
    await projectButton!.trigger('click');
    await flushPromises();
    const grantButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'));
    await grantButton!.trigger('click');
    await flushPromises();

    // Extra-project checkbox appears once a primary project is chosen.
    const extra = wrapper.find('[data-testid="create-extra-project-p2"]');
    expect(extra.exists()).toBe(true);
    await extra.setValue(true);
    await flushPromises();

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const payload = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(payload.projectIds).toEqual(['p1', 'p2']);
  });

  it('#646: defaults to ALL projects — primary = first, every other project pre-selected', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('default-all');

    // No project interaction at all: pick the grant for the default primary.
    const grantButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'));
    await grantButton!.trigger('click');
    await flushPromises();

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const payload = mockApi.createVirtualKey.mock.calls[0]![0] as {
      projectId?: string;
      projectIds?: string[];
    };
    expect(payload.projectId).toBe('p1');
    expect(payload.projectIds).toEqual(['p1', 'p2']);
  });

  it('#1157: an extra project granted another product is listed but not pre-selected', async () => {
    mockApi.myGrants.mockResolvedValue(grantsWithForeignProduct);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('mixed-products');

    const grantButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'));
    await grantButton!.trigger('click');
    await flushPromises();

    // Still offered: hiding it would leave the user guessing why a project they can
    // see elsewhere is missing here. What must not happen is the form pre-selecting
    // a combination the server refuses — that 409 arrives without the user doing
    // anything, which is the opposite of what Default-All is for.
    expect(wrapper.find('[data-testid="create-extra-project-p3"]').exists()).toBe(true);

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const payload = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(payload.projectIds).toEqual(['p1', 'p2']);
  });

  it('#1157: bouncing the primary across products leaves no non-bindable project checked', async () => {
    // Disjoint products: neither project is bindable while the other is primary, so
    // every step here leaves the bindable set empty. Storing the selection used to
    // backfill p2 on the way past and keep it checked even after the Claude grant was
    // re-picked — an untouched form then submitted a pair the server refuses.
    mockApi.myGrants.mockResolvedValue(grantsDisjointProducts);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('bounce');

    const pick = async (label: string) => {
      const option = wrapper.findAll('.stub-option').find((el) => el.text().includes(label));
      await option!.trigger('click');
      await flushPromises();
    };
    await pick('Claude API');
    await pick('QA Team');
    await pick('Core AI');
    await pick('Claude API');

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const payload = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(payload.projectIds).toEqual(['p1']);
  });

  it('#1157: switching the grant to another product re-binds the extras that match it', async () => {
    mockApi.myGrants.mockResolvedValue(grantsAcrossProducts);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('switch-grant');

    const pick = async (label: string) => {
      const option = wrapper.findAll('.stub-option').find((el) => el.text().includes(label));
      await option!.trigger('click');
      await flushPromises();
    };
    await pick('Claude API'); // p2 and p3 both hold Claude grants
    await pick('OpenAI API'); // only p2 holds one

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const payload = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(payload.projectIds).toEqual(['p1', 'p2']);
  });

  it('#1157: an explicit uncheck survives a change of product', async () => {
    mockApi.myGrants.mockResolvedValue(grantsAcrossProducts);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('keep-uncheck');

    const pick = async (label: string) => {
      const option = wrapper.findAll('.stub-option').find((el) => el.text().includes(label));
      await option!.trigger('click');
      await flushPromises();
    };
    await pick('Claude API');
    await wrapper.find('[data-testid="create-extra-project-p2"]').setValue(false);
    await flushPromises();
    // p2 is bindable for OpenAI too — re-deriving the selection must not undo the
    // user's explicit removal (that would silently bind a project they dropped).
    await pick('OpenAI API');

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const payload = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(payload.projectIds).toEqual(['p1']);
  });

  it('#1157: explicitly checking a non-bindable project still submits it', async () => {
    // The deliberate half of the design: the list stays complete, and a user who
    // insists gets the server's actionable refusal rather than a silent no-op. Pin
    // it, so a later "let's just filter the list" edit has to argue with a test.
    mockApi.myGrants.mockResolvedValue(grantsWithForeignProduct);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('insist');

    const pick = async (label: string) => {
      const option = wrapper.findAll('.stub-option').find((el) => el.text().includes(label));
      await option!.trigger('click');
      await flushPromises();
    };
    await pick('Claude API');
    await wrapper.find('[data-testid="create-extra-project-p3"]').setValue(true);
    await flushPromises();

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const sent = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(sent.projectIds).toEqual(['p1', 'p2', 'p3']);
  });

  it('#1157: promoting a checked extra to primary does not submit it twice', async () => {
    mockApi.myGrants.mockResolvedValue(grantsWithForeignProduct);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('promote');

    const pick = async (label: string) => {
      const option = wrapper.findAll('.stub-option').find((el) => el.text().includes(label));
      await option!.trigger('click');
      await flushPromises();
    };
    await pick('Claude API');
    await wrapper.find('[data-testid="create-extra-project-p3"]').setValue(true);
    await flushPromises();
    await pick('Other Vendor'); // p3 becomes the primary
    await pick('OpenAI API'); // …and its own grant

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const sent = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(sent.projectIds).toEqual(['p3']);
  });

  it('#1157: a second form session starts from the default again', async () => {
    mockApi.myGrants.mockResolvedValue(grantsAcrossProducts);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('first');

    const pick = async (label: string) => {
      const option = wrapper.findAll('.stub-option').find((el) => el.text().includes(label));
      await option!.trigger('click');
      await flushPromises();
    };
    await pick('Claude API');
    await wrapper.find('[data-testid="create-extra-project-p2"]').setValue(false);
    await flushPromises();
    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();
    expect(
      (mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] }).projectIds,
    ).toEqual(['p1', 'p3']);

    // Reopen: the uncheck belonged to the previous session, not to the form.
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('second');
    await pick('Claude API');
    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const second = mockApi.createVirtualKey.mock.calls[1]![0] as { projectIds?: string[] };
    expect(second.projectIds).toEqual(['p1', 'p2', 'p3']);
  });

  it('#646: switching the primary keeps the previous project as an extra (no silent drop)', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="create-name"]').setValue('switch-primary');

    const qaButton = wrapper.findAll('.stub-option').find((el) => el.text().includes('QA Team'));
    await qaButton!.trigger('click');
    await flushPromises();

    // The previous primary (Core AI / p1) stays bound as an extra.
    expect(wrapper.find('[data-testid="create-extra-project-p1"]').exists()).toBe(true);

    const grantButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'));
    await grantButton!.trigger('click');
    await flushPromises();

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    const payload = mockApi.createVirtualKey.mock.calls[0]![0] as { projectIds?: string[] };
    expect(payload.projectIds).toEqual(['p2', 'p1']);
  });

  it('creates a key through the cascade and reveals the secret once (ack required)', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();

    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await wrapper.find('[data-testid="create-name"]').setValue('claude-code-main');
    await flushPromises();

    // Project option button (stub) — Core AI（core-ai）
    const projectButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Core AI'));
    expect(projectButton).toBeTruthy();
    await projectButton!.trigger('click');
    await flushPromises();

    const grantButton = wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'));
    expect(grantButton).toBeTruthy();
    await grantButton!.trigger('click');
    await flushPromises();

    // #646: extras default to ALL projects — deselect to keep this single-
    // project cascade under test (and prove unchecking works).
    const extraP2 = wrapper.find('[data-testid="create-extra-project-p2"]');
    expect(extraP2.exists()).toBe(true);
    await extraP2.setValue(false);
    await flushPromises();

    const submitBtn = wrapper.find('[data-testid="create-submit"]');
    // Cascade complete (name + project + grant + models defaulted) — enabled.
    expect(submitBtn.attributes('disabled')).toBeUndefined();
    // Models default to the full grant set on grant change.
    expect(wrapper.findAll('.next-keys__model--on').length).toBeGreaterThan(0);
    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    expect(mockApi.createVirtualKey).toHaveBeenCalledWith({
      name: 'claude-code-main',
      projectId: 'p1',
      projectIds: ['p1'],
      providerProductId: '0190-product',
      credentialGrantId: 'g1',
      purpose: 'CLAUDE_CODE',
      allowedModels: ['claude-3-7-sonnet', 'claude-3-5-haiku'],
      cachePolicy: 'DISABLED',
      cacheInjectionPolicy: 'OFF',
      expiresAt: null,
    });

    // Secret dialog teleports to body — query the real DOM.
    expect(document.body.textContent).toContain('mqk_live_newkey');
    const closeButton = document.querySelector('[data-testid="secret-close"]') as HTMLButtonElement;
    expect(closeButton).toBeTruthy();
    expect(closeButton.disabled).toBe(true);

    const ack = document.querySelector('[data-testid="secret-ack"]') as HTMLInputElement;
    ack.click();
    await flushPromises();
    expect(closeButton.disabled).toBe(false);

    // CC Switch one-click import + copy-ready snippets ride along the one-time dialog.
    expect(document.querySelector('[data-testid="secret-ccswitch"]')).toBeTruthy();
    expect(document.querySelector('[data-testid="secret-copy-env"]')).toBeTruthy();
    expect(document.querySelector('[data-testid="secret-copy-settings"]')).toBeTruthy();
    // #839: the import panel offers both targets, defaulting from the purpose
    // (this key is CLAUDE_CODE) — Codex stays one click away.
    expect(document.querySelector('[data-testid="secret-ccswitch-app-claude"]')).toBeTruthy();
    const codexTarget = document.querySelector(
      '[data-testid="secret-ccswitch-app-codex"]',
    ) as HTMLInputElement;
    expect(codexTarget).toBeTruthy();
    expect(codexTarget.checked).toBe(false);
  });

  it('surfaces API errors with request ids in the create form', async () => {
    mockApi.myGrants.mockResolvedValue(grants);
    mockApi.createVirtualKey.mockRejectedValue(
      new ApiError({
        type: 'about:blank',
        status: 400,
        code: 'MODEL_NOT_GRANTED',
        detail: 'One or more models are not granted',
        requestId: 'req-123',
        title: 'Bad Request',
      }),
    );

    const wrapper = mountView();
    await flushPromises();
    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await wrapper.find('[data-testid="create-name"]').setValue('bad-key');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Core AI'))!
      .trigger('click');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'))!
      .trigger('click');
    await flushPromises();

    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    expect(wrapper.find('[data-testid="create-error"]').text()).toContain('models are not granted');
    expect(wrapper.find('[data-testid="create-error"]').text()).toContain('req-123');
  });

  it('#582: the status filter narrows the list to one lifecycle state', async () => {
    mockApi.listVirtualKeys.mockResolvedValue([
      key(),
      key({ id: 'k-off', name: 'paused-key', status: 'DISABLED' }),
      key({ id: 'k-dead', name: 'old-key', status: 'REVOKED' }),
    ]);

    const wrapper = mountView();
    await flushPromises();

    const offOption = wrapper.findAll('.stub-option').find((el) => el.text().trim() === '停用');
    await offOption!.trigger('click');
    await flushPromises();

    const tableText = wrapper.find('[data-testid="keys-table"]').text();
    expect(tableText).toContain('paused-key');
    expect(tableText).not.toContain('claude-code-main');
    expect(tableText).not.toContain('old-key');
  });

  it('#582: shows per-key 7-day usage inline and degrades to — for unused keys', async () => {
    mockApi.listVirtualKeys.mockResolvedValue([key(), key({ id: 'k-idle', name: 'idle-key' })]);
    mockApi.usageSummary.mockResolvedValue({
      groupBy: 'virtual_key',
      groups: [
        {
          groupKey: '0190-0001',
          label: 'claude-code-main',
          requests: { upstream: 3 },
          tokens: { input: 1000, output: 500 },
        },
      ],
      totals: {},
    });

    const wrapper = mountView();
    await flushPromises();

    const usageCells = wrapper.findAll('[data-testid="key-usage-inline"]');
    expect(usageCells).toHaveLength(1);
    expect(usageCells[0]!.text()).toContain('3 次');
    expect(usageCells[0]!.text()).toContain('1.5K tok');
    // The unused key renders the muted dash placeholder.
    expect(wrapper.findAll('.next-keys__usage--empty').length).toBe(1);
  });

  it('ADR-0031 D1: supports selecting POLICY_EXACT_WITH_TOOLS on create and rendering its badge in the table', async () => {
    mockApi.listVirtualKeys.mockResolvedValue([
      key(),
      key({ id: 'k-agent', name: 'agent-key', cachePolicy: 'POLICY_EXACT_WITH_TOOLS' }),
    ]);
    mockApi.myGrants.mockResolvedValue(grants);
    mockApi.createVirtualKey.mockResolvedValue(created);

    const wrapper = mountView();
    await flushPromises();

    const badges = wrapper.findAll('[data-testid="key-cache-policy"]');
    expect(badges).toHaveLength(2);
    expect(badges[0]!.text()).toBe('关闭');
    expect(badges[1]!.text()).toBe('Agent 精确');
    expect(badges[1]!.classes()).toContain('next-keys__cache--on');

    await wrapper.find('[data-testid="create-key-open"]').trigger('click');
    await wrapper.find('[data-testid="create-name"]').setValue('agent-key');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Core AI'))!
      .trigger('click');
    await flushPromises();
    await wrapper
      .findAll('.stub-option')
      .find((el) => el.text().includes('Claude API'))!
      .trigger('click');
    await flushPromises();

    const agentRadio = wrapper.find(
      '[data-testid="create-cache-policy"] input[value="POLICY_EXACT_WITH_TOOLS"]',
    );
    expect(agentRadio.exists()).toBe(true);
    await agentRadio.setValue(true);
    await wrapper.find('[data-testid="create-submit"]').trigger('click');
    await flushPromises();

    expect(mockApi.createVirtualKey).toHaveBeenCalledWith(
      expect.objectContaining({
        cachePolicy: 'POLICY_EXACT_WITH_TOOLS',
      }),
    );
  });
});
