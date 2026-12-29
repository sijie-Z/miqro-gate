/**
 * Curated type aliases over the openapi-typescript output
 * (src/types/generated.ts <- docs/openapi/openapi-3.1.json).
 *
 * Stage-2 codegen migration hub: as handwritten DTOs in src/types/api.ts are
 * replaced by their schema counterparts, their aliases land here and every
 * consumer switches its import source. The schema is the authority; the
 * generated View fields are all optional (springdoc does not emit required
 * for response classes), so consumers must tolerate undefined where the
 * handwritten type declared required fields.
 */

import type { components } from './generated';

export type UsageRecord = components['schemas']['UsageRecordView'];
export type UsageRecordPage = components['schemas']['UsageRecordPage'];
export type RoiReportView = components['schemas']['RoiReportView'];
// webhook deliveries: the backend service record is named DeliveryAttempt
export type WebhookDelivery = components['schemas']['DeliveryAttempt'];
// route rules (F11): #838 gave the nested controller record a unique schema
// name ('McpRouteRuleUpsertRequest'); the alias keeps the domain name consumers use.
export type McpRouteRule = components['schemas']['McpRouteRule'];
export type UpsertMcpRouteRuleRequest = components['schemas']['McpRouteRuleUpsertRequest'];
export type SkillView = components['schemas']['SkillView'];
// skill version management (I14): revision history view (metadata only)
export type SkillRevisionView = components['schemas']['SkillRevisionView'];
export type AgentView = components['schemas']['AgentView'];
export type BudgetView = components['schemas']['BudgetView'];
export type VirtualKeyView = components['schemas']['VirtualKeyView'];
export type CreateVirtualKeyResponse = components['schemas']['CreateVirtualKeyResponse'];
export type ModelApprovalView = components['schemas']['ModelApprovalView'];
export type ModelApprovalPage = components['schemas']['ModelApprovalPage'];
export type QuotaRuleView = components['schemas']['QuotaRuleView'];
export type UsageSummary = components['schemas']['UsageSummary'];
// #634 hourly usage report (admin)
export type HourlyUsageReport = components['schemas']['HourlyUsageReport'];
export type HourlyUsageRow = components['schemas']['HourlyUsageRow'];
// #707 model-side call timeline (#705 endpoint): the phases actually observed
// for one forwarded call, its terminal state, token split and attribution
// chain. `phases` is deliberately partial — a cancelled call records only
// ACCEPTED, and the missing milestones are themselves the diagnosis.
export type ModelCallTimeline = components['schemas']['ModelCallTimelineView'];
export type ModelCallTimelinePhase = components['schemas']['Phase'];
export type ModelCallTimelineAttribution = components['schemas']['Attribution'];
/** The timeline's token block shares the usage-summary `Tokens` schema. */
export type ModelCallTimelineTokens = components['schemas']['Tokens'];
export type PriceSnapshotView = components['schemas']['PriceSnapshotView'];
export type CredentialView = components['schemas']['CredentialView'];
export type CredentialVersionView = components['schemas']['CredentialVersionView'];
export type CredentialDetailView = components['schemas']['CredentialDetailView'];
export type ValidateCredentialResponse = components['schemas']['ValidateCredentialResponse'];
export type SubscriptionView = components['schemas']['SubscriptionView'];
export type SeatView = components['schemas']['SeatView'];
export type AuditEventView = components['schemas']['AuditEventView'];
export type AdminRetentionLogView = components['schemas']['AdminRetentionLogView'];
/** ADR-0014: compliance retention switch + content cap (#688). */
export type RetentionConfigView = components['schemas']['RetentionConfig'];
export type MeGrantsResponse = components['schemas']['MeGrantsResponse'];
export type QuotaDefaultTemplateView = components['schemas']['QuotaDefaultTemplateView'];
export type McpAccessView = components['schemas']['McpAccessView'];
export type Team = components['schemas']['Team'];
export type Project = components['schemas']['Project'];
export type ApiConsumerView = components['schemas']['ApiConsumerView'];
export type Provider = components['schemas']['Provider'];
export type ExportTask = components['schemas']['ExportTask'];
export type WebhookEndpointView = components['schemas']['WebhookEndpointView'];
export type AlertRule = components['schemas']['AlertRule'];
export type InternalServiceView = components['schemas']['InternalService'];
export type ConfigEntryView = components['schemas']['ConfigEntry'];
export type McpServiceView = components['schemas']['McpService'];
/** #685: gateway access URLs + on-demand probe result. */
export type McpServiceAccessView = components['schemas']['McpServiceAccessView'];
export type McpServiceVerifyView = components['schemas']['McpServiceVerifyView'];
export type McpToolView = components['schemas']['McpTool'];
export type McpAccessLogEntry = components['schemas']['McpAccessLogEntry'];
export type McpResiliencePolicy = components['schemas']['McpResiliencePolicy'];
// auth envelope (issue #265): content schemas from springdoc annotations on
// /api/v1/auth — LoginResponse/UserResponse previously had no schema at all.
export type LoginResponse = components['schemas']['LoginResponse'];
export type UserResponse = components['schemas']['UserResponse'];
// admin users (issue: admin list contract modeled as AdminUserView — the
// domain User record minus passwordHash, so no schema advertises it)
export type AdminUser = components['schemas']['AdminUserView'];
export type UserCreatedResponse = components['schemas']['UserCreated'];
// step 2 (issue #278): FE display names alias backend-named schemas.
// MemberView covers both team and project member endpoints (identical shape;
// schema name taken from the team side).
export type McpHeaderCondition = components['schemas']['McpHeaderCondition'];
export type MemberView = components['schemas']['TeamMemberView'];
export type UserProjectMembership = components['schemas']['UserProjectMembershipView'];
export type McpToolRevisionRow = components['schemas']['McpToolRevision'];
export type ModelCatalogRow = components['schemas']['ModelCatalogView'];
// step 3 (issue #284): FE display names alias backend-named schemas.
export type Grant = components['schemas']['ProjectProviderGrant'];
// legacy FE name describes the deletion *task* entity the endpoints return; the
// schema behind it is the metadata-only view — the confirmation token and its
// SHA-256 never leave the server (api-contract §5.6, #1079)
export type UsageDeletionRequest = components['schemas']['UsageDeletionView'];
export type ToolImportSkip = components['schemas']['ImportSkip'];
export type ToolImportResult = components['schemas']['ImportResult'];
// step 4 (issue #286): usage summary nested shapes + consumer create response.
export type UsageCost = components['schemas']['Cost'];
export type UsageRequests = components['schemas']['Requests'];
export type UsageTokens = components['schemas']['Tokens'];
export type UsageGroup = components['schemas']['GroupSummary'];
export type CreateApiConsumerResponse = components['schemas']['CreateApiConsumerResponse'];
// #550 public self-registration switch state (single boolean, anonymous).
// `enabled` is optional in the schema, so consumers compare against `false`.
export type RegistrationStatusResponse = components['schemas']['RegistrationStatusResponse'];

// admin Virtual Key risk inventory (admin session surface, api-contract §5.28)
export type VirtualKeyRiskView = components['schemas']['VirtualKeyRiskView'];
export type KeyRisk = components['schemas']['KeyRisk'];

// #1201 model plaza: usable models with prices + the approvable catalog set
export type MePlazaView = components['schemas']['MePlazaView'];
export type PlazaModel = components['schemas']['PlazaModel'];
export type PlazaPrice = components['schemas']['PlazaPrice'];
export type PlazaKeyRef = components['schemas']['PlazaKeyRef'];
export type RequestableModel = components['schemas']['RequestableModel'];

// ADR-0031 D3: zero-content 4-segment cache-bust profiler
export type ProfiledSessionSummary = components['schemas']['ProfiledSessionSummary'];
export type SessionCacheBustReport = components['schemas']['SessionCacheBustReport'];
export type TurnDiagnosis = components['schemas']['TurnDiagnosis'];

// ADR-0031 D6: opt-in read-only MCP tool cache policy
export type McpToolCachePolicy = components['schemas']['McpToolCachePolicy'];
export type ToolCachePolicyRequest = components['schemas']['ToolCachePolicyRequest'];

// ADR-0031 D7a/D7b: project cache invalidation response
export type ProjectCacheInvalidateView = components['schemas']['ProjectCacheInvalidateView'];
