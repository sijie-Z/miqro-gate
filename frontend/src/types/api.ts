/**
 * API DTO types, mirroring the Control Plane JSON contract
 * (docs/api-contract.md §3–§4). Hand-written in lockstep with the Java DTOs;
 * CI generates the OpenAPI client as the machine-readable source of truth.
 */

/** RFC 9457 problem+json error body from the Control Plane. */
export interface ProblemDetails {
  type: string;
  title: string;
  status: number;
  code: string;
  detail?: string;
  requestId: string;
  fieldErrors?: Array<{ field: string; code: string }>;
  /** I21: resources blocking a delete (code=RESOURCE_IN_USE). */
  dependencies?: Array<{ type: string; id: string; name?: string; detail?: string }>;
}

export type UserRole = 'SYSTEM_ADMIN' | 'USER';
export type UserStatus = 'ACTIVE' | 'DISABLED' | 'LOCKED';
export type VirtualKeyStatus = 'ACTIVE' | 'ROTATING' | 'REVOKED' | 'DISABLED';
export type VirtualKeyPurpose = 'CLAUDE_CODE' | 'CLAUDE_DESKTOP' | 'CODEX' | 'CUSTOM';
/** ADR-0009 / ADR-0031 D1: per-key exact response cache policy. */
export type VirtualKeyCachePolicy = 'DISABLED' | 'ENABLED' | 'POLICY_EXACT_WITH_TOOLS';
/** ADR-0023 / ADR-0031 D4: per-key request-side prompt-cache orchestration policy. */
export type VirtualKeyCacheInjectionPolicy =
  'OFF' | 'BREAKPOINTS' | 'BREAKPOINTS_1H' | 'OPENAI_CACHE_KEY' | 'FULL_1H';
export type CacheLevel = 'UPSTREAM' | 'COALESCED' | 'L1_HIT' | 'L2_HIT';
export type UsageGroupBy =
  | 'project'
  | 'virtual_key'
  | 'cache_level'
  | 'day'
  | 'user'
  | 'team'
  | 'model'
  | 'month'
  | 'session';

export type BudgetLevel = 'NORMAL' | 'WARNING' | 'EXCEEDED';

export type ModelApprovalStatus = 'PENDING' | 'APPROVED' | 'REJECTED';

export type QuotaScopeType = 'USER' | 'PROJECT' | 'VIRTUAL_KEY';
export type QuotaMetric = 'TOKENS' | 'REQUESTS' | 'COST';
export type QuotaPeriod = 'DAILY' | 'WEEKLY' | 'MONTHLY' | 'YEARLY';
export type QuotaRuleStatus = 'ACTIVE' | 'DISABLED';
export type QuotaAction = 'ALERT' | 'REJECT';
export type QuotaLevel = 'NORMAL' | 'WARNING' | 'NEAR_LIMIT' | 'EXCEEDED';

export type McpAclMode = 'NONE' | 'ALLOW' | 'DENY';

// ---- admin organization (G5.2) ----

export type UserStatusValue = 'ACTIVE' | 'DISABLED' | 'LOCKED';
export type TeamStatusValue = 'ACTIVE' | 'DISABLED';
export type ProjectStatusValue = 'ACTIVE' | 'DISABLED';
export type GrantStatusValue = 'ACTIVE' | 'DISABLED' | 'EXPIRED';

export interface ProviderProductView {
  id: string;
  providerSlug: string;
  providerName: string;
  productCode: string;
  displayName: string;
  billingMode: string;
  protocols: string;
  baseUrlHost: string;
  implementationStatus: string;
  balanceAuthority: string;
  trustTier?: 'OFFICIAL_SIGNED' | 'TENANT_CUSTOM';
  status?: 'ACTIVE' | 'DISABLED';
  version?: number;
}

export interface ProviderCatalogCapabilitiesView {
  customProductsEnabled: boolean;
  allowedProtocols: string[];
}

export interface CreateCustomProductRequest {
  productCode: string;
  displayName: string;
  baseUrl: string;
  supportedWireProtocols: string[];
  authSchemeType: 'bearer' | 'header';
  authHeaderName?: string;
}

// ---- admin usage / export / deletion / webhook / alert / audit (G5.4) ----

export type AlertRuleType =
  | 'USAGE_MISSING_RATE'
  | 'UPSTREAM_ERROR_RATE'
  | 'BALANCE_UNAVAILABLE'
  | 'USAGE_SURGE'
  | 'BUDGET_THRESHOLD'
  | 'QUOTA_THRESHOLD'
  | 'MODEL_APPROVAL_SUBMITTED'
  | 'MODEL_APPROVAL_APPROVED'
  | 'MODEL_APPROVAL_REJECTED'
  | 'ADMIN_API_KEY_EXPIRING'
  | 'CONSUMER_KEY_EXPIRING'
  | 'VIRTUAL_KEY_EXPIRING'
  | 'USAGE_QUEUE_SATURATION'
  | 'UPSTREAM_RATE_LIMITED'
  | 'KEY_REQUEST_RATE';

/** #647 未归属请求策略（设置页）。 */
export type UnattributedPolicyView = {
  configured?: boolean;
  projectId?: string;
  providerProductId?: string;
  providerProductCode?: string;
  providerProductName?: string;
  credentialId?: string;
  credentialName?: string;
  models?: string[];
  updatedAt?: string;
  warning?: string;
};
