package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.security.SessionService;
import com.miqroera.miqrokey.domain.model.Project;
import com.miqroera.miqrokey.domain.model.ProjectMembership;
import com.miqroera.miqrokey.domain.model.ProjectProviderGrant;
import com.miqroera.miqrokey.domain.model.GrantStatus;
import com.miqroera.miqrokey.domain.model.ProjectStatus;
import com.miqroera.miqrokey.domain.model.Team;
import com.miqroera.miqrokey.domain.model.TeamStatus;
import com.miqroera.miqrokey.domain.model.User;
import com.miqroera.miqrokey.domain.model.UserRole;
import com.miqroera.miqrokey.domain.model.UserStatus;
import com.miqroera.miqrokey.domain.repository.ProjectMembershipRepository;
import com.miqroera.miqrokey.domain.repository.ProjectProviderGrantRepository;
import com.miqroera.miqrokey.domain.repository.ProviderProductRepository;
import com.miqroera.miqrokey.domain.repository.ProjectRepository;
import com.miqroera.miqrokey.domain.repository.TeamRepository;
import com.miqroera.miqrokey.domain.repository.UpstreamCredentialRepository;
import com.miqroera.miqrokey.domain.repository.UserRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import com.miqroera.miqrokey.domain.service.PasswordHasher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Admin organization operations (G5.2, api-contract §5): users (create /
 * disable / reset-password / revoke sessions), teams + members, projects, and
 * project grants with model scopes. All operations are SYSTEM_ADMIN-only via
 * the deny-by-default {@code /api/v1/admin/**} interceptor; temporary passwords
 * are returned exactly once and never persisted in plaintext.
 */
@Service
public class AdminOrgService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository userRepository;
    private final TeamRepository teamRepository;
    private final ProjectRepository projectRepository;
    private final ProjectMembershipRepository projectMembershipRepository;
    private final ProjectProviderGrantRepository grantRepository;
    private final ProviderProductRepository productRepository;
    private final UpstreamCredentialRepository credentialRepository;
    private final PasswordHasher passwordHasher;
    private final SessionService sessionService;
    private final AuditService auditService;
    private final AdminQuotaDefaultTemplateService quotaDefaultTemplateService;
    private final NamedParameterJdbcTemplate jdbc;
    private final RouteRefreshPublisher routeRefreshPublisher;

    public AdminOrgService(UserRepository userRepository, TeamRepository teamRepository,
            ProjectRepository projectRepository, ProjectMembershipRepository projectMembershipRepository,
            ProjectProviderGrantRepository grantRepository, UpstreamCredentialRepository credentialRepository,
            ProviderProductRepository productRepository, PasswordHasher passwordHasher, SessionService sessionService,
            AuditService auditService, AdminQuotaDefaultTemplateService quotaDefaultTemplateService,
            NamedParameterJdbcTemplate jdbc, RouteRefreshPublisher routeRefreshPublisher) {
        this.userRepository = userRepository;
        this.teamRepository = teamRepository;
        this.projectRepository = projectRepository;
        this.projectMembershipRepository = projectMembershipRepository;
        this.grantRepository = grantRepository;
        this.productRepository = productRepository;
        this.credentialRepository = credentialRepository;
        this.passwordHasher = passwordHasher;
        this.sessionService = sessionService;
        this.auditService = auditService;
        this.quotaDefaultTemplateService = quotaDefaultTemplateService;
        this.jdbc = jdbc;
        this.routeRefreshPublisher = routeRefreshPublisher;
    }

    // ------------------------------------------------------------------
    // users
    // ------------------------------------------------------------------

    public List<AdminUserView> listUsers(UUID tenantId) {
        return userRepository.findAllByTenantId(tenantId).stream().map(AdminUserView::from).toList();
    }

    /** Creates a user and returns the one-time temporary password. */
    @Transactional
    public UserCreated createUser(UUID tenantId, UUID adminId, String username, String displayName, UserRole role) {
        if (username == null || username.isBlank() || username.length() > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "USERNAME_INVALID", "username is required (<= 128 chars)");
        }
        if (userRepository.findByTenantIdAndUsername(tenantId, username).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "USERNAME_TAKEN", "username already exists");
        }
        // display_name is varchar(200): without this the first signal was a 409
        // RESOURCE_CONFLICT from the JDBC translation ("duplicate or referenced"),
        // which names neither the field nor the real reason. Blank stays legal here —
        // it means "use the username" (updateUser, by contrast, rejects blank).
        if (displayName != null && displayName.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DISPLAY_NAME_INVALID", "显示名长度不超过 200 个字符。");
        }
        String temporaryPassword = generateTemporaryPassword();
        User user = new User(UUID.randomUUID(), tenantId, username,
                displayName != null && !displayName.isBlank() ? displayName : username,
                passwordHasher.hash(temporaryPassword), role != null ? role : UserRole.USER, UserStatus.ACTIVE, true, 0,
                null, null, 0L, Instant.now(), Instant.now());
        userRepository.insert(user);
        auditService.record(tenantId, adminId, "USER_CREATE", "USER", user.id(),
                AuditSummaries.summary("username", AuditSummaries.sanitize(username), "role", user.role().name()),
                null);
        quotaDefaultTemplateService.applyToNewUser(tenantId, adminId, user.id());
        return new UserCreated(AdminUserView.from(user), temporaryPassword);
    }

    /**
     * Updates display name and/or status (#614). An empty update (both null) is a
     * 400 — before #614 a request carrying only an unknown field such as
     * displayName reached this method with a null status and surfaced as a 500 (NOT
     * NULL violation on users.status).
     */
    public AdminUserView updateUser(UUID tenantId, UUID adminId, UUID userId, String displayName, UserStatus status) {
        if (displayName == null && status == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "USER_UPDATE_EMPTY", "请至少提供 displayName 或 status 中的一项。");
        }
        User user = requireUser(tenantId, userId);
        String newDisplayName = user.displayName();
        if (displayName != null) {
            if (displayName.isBlank() || displayName.length() > 200) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "DISPLAY_NAME_INVALID", "显示名不能为空白，且长度不超过 200 个字符。");
            }
            newDisplayName = displayName;
        }
        UserStatus newStatus = status != null ? status : user.status();
        if (user.role() == UserRole.SYSTEM_ADMIN && newStatus == UserStatus.DISABLED) {
            throw new ApiException(HttpStatus.CONFLICT, "ADMIN_NOT_DISABLEABLE", "system admins cannot be disabled");
        }
        // #445: unlocking clears any stale lock deadline; a manual LOCKED keeps
        // it (null = indefinite — enforced at the session/login gates) and cuts
        // every existing session exactly like DISABLED does.
        Instant lockedUntil = newStatus == UserStatus.ACTIVE ? null : user.lockedUntil();
        User updated = new User(user.id(), user.tenantId(), user.username(), newDisplayName, user.passwordHash(),
                user.role(), newStatus, user.mustChangePassword(), user.failedLoginCount(), lockedUntil,
                user.lastLoginAt(), user.version() + 1, user.createdAt(), Instant.now());
        userRepository.update(updated);
        if (status == UserStatus.DISABLED || status == UserStatus.LOCKED) {
            sessionService.revokeOtherSessions(userId, null);
            // The gateway snapshot only carries keys whose owner is ACTIVE, so a
            // disabled or locked account stops routing at the next refresh. Ask for
            // that refresh now: until the snapshot turns over, the revoked user's
            // Virtual Keys still spend money.
            routeRefreshPublisher.publishChanged();
        }
        auditService.record(tenantId, adminId, "USER_UPDATE", "USER", userId, AuditSummaries.summary("displayName",
                AuditSummaries.sanitize(newDisplayName), "status", newStatus.name()), null);
        return AdminUserView.from(updated);
    }

    /**
     * Resets the password and revokes all sessions; returns the new temporary
     * password once.
     */
    @Transactional
    public UserPasswordReset resetPassword(UUID tenantId, UUID adminId, UUID userId) {
        User user = requireUser(tenantId, userId);
        String temporaryPassword = generateTemporaryPassword();
        User updated = new User(user.id(), user.tenantId(), user.username(), user.displayName(),
                passwordHasher.hash(temporaryPassword), user.role(), user.status(), true, 0, null, null,
                user.version() + 1, user.createdAt(), Instant.now());
        userRepository.update(updated);
        sessionService.revokeOtherSessions(userId, null);
        auditService.record(tenantId, adminId, "USER_PASSWORD_RESET", "USER", userId, "{}", null);
        return new UserPasswordReset(AdminUserView.from(updated), temporaryPassword);
    }

    public void revokeSessions(UUID tenantId, UUID adminId, UUID userId) {
        requireUser(tenantId, userId);
        sessionService.revokeOtherSessions(userId, null);
        auditService.record(tenantId, adminId, "USER_SESSIONS_REVOKED", "USER", userId, "{}", null);
    }

    // ------------------------------------------------------------------
    // teams + members
    // ------------------------------------------------------------------

    public List<Team> listTeams(UUID tenantId) {
        return teamRepository.findAllByTenantId(tenantId);
    }

    @Transactional
    public Team createTeam(UUID tenantId, UUID adminId, String name, String description) {
        Team team = new Team(UUID.randomUUID(), tenantId, name, description, TeamStatus.ACTIVE, 0, Instant.now(),
                Instant.now());
        teamRepository.insert(team);
        auditService.record(tenantId, adminId, "TEAM_CREATE", "TEAM", team.id(),
                AuditSummaries.summary("name", AuditSummaries.sanitize(name)), null);
        return team;
    }

    public Team updateTeam(UUID tenantId, UUID adminId, UUID teamId, String name, String description,
            TeamStatus status) {
        Team team = requireTeam(tenantId, teamId);
        Team updated = new Team(team.id(), team.tenantId(), name != null ? name : team.name(),
                description != null ? description : team.description(), status != null ? status : team.status(),
                team.version() + 1, team.createdAt(), Instant.now());
        teamRepository.update(updated);
        auditService.record(tenantId, adminId, "TEAM_UPDATE", "TEAM", teamId, "{}", null);
        return updated;
    }

    /** Team members (flattened: member rows + user display names). */
    public List<TeamMemberView> teamMembers(UUID tenantId, UUID teamId) {
        requireTeam(tenantId, teamId);
        return jdbc.query("""
                SELECT tm.team_id, tm.user_id, tm.created_by, tm.created_at, u.username, u.display_name
                FROM team_memberships tm
                JOIN users u ON u.id = tm.user_id AND u.tenant_id = tm.tenant_id
                WHERE tm.tenant_id = :tenantId AND tm.team_id = :teamId
                ORDER BY u.username
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("teamId", teamId),
                (rs, rowNum) -> new TeamMemberView((UUID) rs.getObject("user_id"), rs.getString("username"),
                        rs.getString("display_name"), rs.getTimestamp("created_at").toInstant()));
    }

    @Transactional
    public void addTeamMember(UUID tenantId, UUID adminId, UUID teamId, UUID userId) {
        requireTeam(tenantId, teamId);
        requireUser(tenantId, userId);
        jdbc.update("""
                INSERT INTO team_memberships (tenant_id, team_id, user_id, created_by, created_at)
                VALUES (:tenantId, :teamId, :userId, :createdBy, now())
                ON CONFLICT (team_id, user_id) DO NOTHING
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("teamId", teamId)
                .addValue("userId", userId).addValue("createdBy", adminId));
        auditService.record(tenantId, adminId, "TEAM_MEMBER_ADD", "TEAM", teamId, "{\"userId\":\"" + userId + "\"}",
                null);
    }

    @Transactional
    public void removeTeamMember(UUID tenantId, UUID adminId, UUID teamId, UUID userId) {
        requireTeam(tenantId, teamId);
        jdbc.update(
                "DELETE FROM team_memberships WHERE tenant_id = :tenantId AND team_id = :teamId"
                        + " AND user_id = :userId",
                new MapSqlParameterSource("tenantId", tenantId).addValue("teamId", teamId).addValue("userId", userId));
        auditService.record(tenantId, adminId, "TEAM_MEMBER_REMOVE", "TEAM", teamId, "{\"userId\":\"" + userId + "\"}",
                null);
    }

    // ------------------------------------------------------------------
    // projects + members
    // ------------------------------------------------------------------

    public List<Project> listProjects(UUID tenantId) {
        return projectRepository.findAllByTenantId(tenantId);
    }

    @Transactional
    public Project createProject(UUID tenantId, UUID adminId, String code, String name, String projectTag) {
        // #1166: the UNATTRIBUTED code is reserved for the per-tenant bucket
        // project (system=true, lazily created by UnattributedPolicyService on
        // configuration). A regular project claiming it first used to be silently
        // adopted as the bucket — with system=false, defeating the
        // PROJECT_NOT_SELECTABLE guard — so the claim is refused up front. Exact
        // match only: adoption matches the code verbatim too, and lower-case codes
        // stay untouched.
        if (UnattributedPolicyService.BUCKET_CODE.equals(code)) {
            throw new ApiException(HttpStatus.CONFLICT, "PROJECT_CODE_RESERVED",
                    "「" + code + "」是未归属桶项目（系统项目）的保留 code，不能用于普通项目；请改用其它 code（桶项目会在首次配置未归属策略时自动建立）。");
        }
        requireValidProjectTag(projectTag);
        if (code == null || code.isBlank() || projectRepository.existsByTenantIdAndCode(tenantId, code)) {
            throw new ApiException(HttpStatus.CONFLICT, "PROJECT_CODE_TAKEN",
                    "project code is required and must be unique");
        }
        // ADR-0018: an omitted tag is derived from the code — administrators no
        // longer have to invent a slug; the value only needs tenant uniqueness.
        String tag = (projectTag == null || projectTag.isBlank()) ? generateProjectTag(tenantId, code) : projectTag;
        Project project = new Project(UUID.randomUUID(), tenantId, code, name, name, null, ProjectStatus.ACTIVE, tag, 0,
                Instant.now(), Instant.now());
        projectRepository.insert(project);
        auditService.record(tenantId, adminId, "PROJECT_CREATE", "PROJECT", project.id(),
                AuditSummaries.summary("code", AuditSummaries.sanitize(code)), null);
        return project;
    }

    @Transactional
    public Project updateProject(UUID tenantId, UUID adminId, UUID projectId, String name, String projectTag,
            ProjectStatus status) {
        requireValidProjectTag(projectTag);
        Project project = requireProject(tenantId, projectId);
        // ADR-0018: a tag referenced by key bindings is immutable — every issued
        // key string froze the old label, so changing it would orphan them all.
        if (projectTag != null && !projectTag.isBlank() && !projectTag.equals(project.projectTag())) {
            Long bound = jdbc.queryForObject("""
                    SELECT count(*) FROM key_project_binding
                    WHERE tenant_id = :tenantId AND project_id = :projectId
                    """, new MapSqlParameterSource("tenantId", tenantId).addValue("projectId", projectId), Long.class);
            if (bound != null && bound > 0) {
                throw new ApiException(HttpStatus.CONFLICT, "PROJECT_TAG_IN_USE",
                        "该项目路由标签已被 " + bound + " 条密钥绑定引用；历史绑定不随密钥轮换解除，" + "因此标签不可修改。如确需更换标签，请评估密钥迁移方案，或保留当前标签。");
            }
        }
        // Carry `system` through from the row we just read (#1150). The 11-arg
        // convenience constructor means "an ordinary project", so rebuilding with it
        // turned a bucket project into system=false on the way out: the update
        // response contradicted both the row and the list endpoint. The column
        // itself is not writable through this path (ProjectRepositoryImpl.update
        // never sets it), and it must not become writable here — this only stops the
        // copy from losing it.
        Project updated = new Project(project.id(), project.tenantId(), project.code(),
                name != null ? name : project.name(), project.description(), project.costCenter(),
                status != null ? status : project.status(), projectTag != null ? projectTag : project.projectTag(),
                project.version() + 1, project.createdAt(), Instant.now(), project.system());
        projectRepository.update(updated);
        auditService.record(tenantId, adminId, "PROJECT_UPDATE", "PROJECT", projectId, "{}", null);
        return updated;
    }

    public List<ProjectMemberView> projectMembers(UUID tenantId, UUID projectId) {
        requireProject(tenantId, projectId);
        return jdbc.query("""
                SELECT pm.user_id, pm.created_by, pm.created_at, u.username, u.display_name
                FROM project_memberships pm
                JOIN users u ON u.id = pm.user_id AND u.tenant_id = pm.tenant_id
                WHERE pm.tenant_id = :tenantId AND pm.project_id = :projectId
                ORDER BY u.username
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("projectId", projectId),
                (rs, rowNum) -> new ProjectMemberView((UUID) rs.getObject("user_id"), rs.getString("username"),
                        rs.getString("display_name"), rs.getTimestamp("created_at").toInstant()));
    }

    /** Projects a user is a member of (quick-join entry point, F-REG loop). */
    public List<UserProjectMembershipView> userProjectMemberships(UUID tenantId, UUID userId) {
        requireUser(tenantId, userId);
        return jdbc.query("""
                SELECT p.id, p.code, p.name, p.status, pm.created_at AS joined_at
                FROM project_memberships pm
                JOIN projects p ON p.id = pm.project_id AND p.tenant_id = pm.tenant_id
                WHERE pm.tenant_id = :tenantId AND pm.user_id = :userId
                ORDER BY p.code
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("userId", userId),
                (rs, rowNum) -> new UserProjectMembershipView((UUID) rs.getObject("id"), rs.getString("code"),
                        rs.getString("name"), rs.getString("status"), rs.getTimestamp("joined_at").toInstant()));
    }

    @Transactional
    public void addProjectMember(UUID tenantId, UUID adminId, UUID projectId, UUID userId) {
        requireProject(tenantId, projectId);
        requireUser(tenantId, userId);
        ProjectMembership membership = new ProjectMembership(tenantId, projectId, userId, adminId, Instant.now());
        projectMembershipRepository.insert(membership);
        auditService.record(tenantId, adminId, "PROJECT_MEMBER_ADD", "PROJECT", projectId,
                "{\"userId\":\"" + userId + "\"}", null);
    }

    @Transactional
    public void removeProjectMember(UUID tenantId, UUID adminId, UUID projectId, UUID userId) {
        requireProject(tenantId, projectId);
        projectMembershipRepository.delete(projectId, userId);
        // ADR-0018: the member's keys immediately lose THIS project's route
        // (other bound projects keep working). A key left without any ACTIVE
        // binding is revoked — the documented "member removed -> the project's
        // keys stop working" contract, now actually implemented.
        //
        // The key's own status must NOT narrow this: a DISABLED key is only
        // parked (#582), and re-enabling it is self-service, so skipping it here
        // would leave its binding ACTIVE and let the removed member restore the
        // project route with one POST /me/virtual-keys/{id}/enable.
        List<UUID> affectedKeyIds = jdbc.queryForList("""
                SELECT DISTINCT b.virtual_key_id
                FROM key_project_binding b
                JOIN virtual_keys vk ON vk.id = b.virtual_key_id AND vk.tenant_id = b.tenant_id
                WHERE b.tenant_id = :tenantId AND b.project_id = :projectId AND vk.user_id = :userId
                  AND b.status = 'ACTIVE'
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("projectId", projectId).addValue("userId",
                userId), UUID.class);
        int disabled = 0;
        int revoked = 0;
        for (UUID keyId : affectedKeyIds) {
            disabled += jdbc.update("""
                    UPDATE key_project_binding SET status = 'DISABLED', version = version + 1, updated_at = now()
                    WHERE tenant_id = :tenantId AND virtual_key_id = :keyId AND project_id = :projectId
                      AND status = 'ACTIVE'
                    """, new MapSqlParameterSource("tenantId", tenantId).addValue("keyId", keyId).addValue("projectId",
                    projectId));
            Long remaining = jdbc.queryForObject("""
                    SELECT count(*) FROM key_project_binding
                    WHERE tenant_id = :tenantId AND virtual_key_id = :keyId AND status = 'ACTIVE'
                    """, new MapSqlParameterSource("tenantId", tenantId).addValue("keyId", keyId), Long.class);
            if (remaining != null && remaining == 0) {
                revoked += jdbc.update("""
                        UPDATE virtual_keys SET status = 'REVOKED', revoked_at = now(),
                            version = version + 1
                        WHERE tenant_id = :tenantId AND id = :keyId AND status IN ('ACTIVE', 'ROTATING')
                        """, new MapSqlParameterSource("tenantId", tenantId).addValue("keyId", keyId));
            }
        }
        if (!affectedKeyIds.isEmpty()) {
            routeRefreshPublisher.publishChanged();
        }
        auditService.record(tenantId, adminId, "PROJECT_MEMBER_REMOVE", "PROJECT", projectId,
                "{\"userId\":\"" + userId + "\",\"bindingsDisabled\":" + disabled + ",\"keysRevoked\":" + revoked + "}",
                null);
    }

    // ------------------------------------------------------------------
    // grants + model scopes
    // ------------------------------------------------------------------

    public List<ProjectProviderGrant> listGrants(UUID tenantId) {
        return jdbc.query("""
                SELECT * FROM project_provider_grants WHERE tenant_id = :tenantId ORDER BY created_at
                """, new MapSqlParameterSource("tenantId", tenantId), GRANT_ROW_MAPPER);
    }

    /** Creates a grant (project × product × credential) with its model scope. */
    @Transactional
    public ProjectProviderGrant createGrant(UUID tenantId, UUID adminId, UUID projectId, UUID providerProductId,
            UUID credentialId, List<String> models) {
        requireProject(tenantId, projectId);
        var credential = credentialRepository.findById(credentialId).filter(c -> c.tenantId().equals(tenantId))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND",
                        "Credential not found or not visible"));
        if (providerProductId != null) {
            productRepository.findById(providerProductId).orElseThrow(
                    () -> new ApiException(HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "Provider product not found"));
            // Cross-entity consistency (#498): the credential's subscription must
            // belong to the declared product. Backstopped by the DB trigger
            // check_grant_credential_product_consistency; checked here so the API
            // answers with a clean 400 instead of a 500 from the trigger.
            UUID subscriptionProduct = jdbc.queryForObject("""
                    SELECT provider_product_id FROM upstream_subscriptions
                    WHERE tenant_id = :tenantId AND id = :subscriptionId
                    """, new MapSqlParameterSource("tenantId", tenantId).addValue("subscriptionId",
                    credential.subscriptionId()), UUID.class);
            if (!providerProductId.equals(subscriptionProduct)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "GRANT_CREDENTIAL_PRODUCT_MISMATCH",
                        "The credential's subscription belongs to a different provider product");
            }
        }
        requireCatalogModels(providerProductId, models);
        if (grantRepository.existsByProjectIdAndProductIdAndCredentialId(projectId, providerProductId, credentialId)) {
            throw new ApiException(HttpStatus.CONFLICT, "GRANT_EXISTS", "该项目已存在相同凭证与产品组合的授权（含已停用），不可重复创建。");
        }
        ProjectProviderGrant grant = new ProjectProviderGrant(UUID.randomUUID(), tenantId, projectId, providerProductId,
                credentialId, GrantStatus.ACTIVE, adminId, 0, Instant.now(), Instant.now());
        grantRepository.insert(grant);
        replaceModels(tenantId, grant.id(), models);
        auditService.record(tenantId, adminId, "GRANT_CREATE", "GRANT", grant.id(),
                "{\"projectId\":\"" + projectId + "\",\"productId\":\"" + providerProductId + "\"}", null);
        // #619: grants participate in the gateway snapshot — without this the
        // gateway only picked the change up via its 30s scheduled refresh.
        routeRefreshPublisher.publishChanged();
        return grant;
    }

    @Transactional
    public ProjectProviderGrant updateGrantModels(UUID tenantId, UUID adminId, UUID grantId, List<String> models) {
        ProjectProviderGrant grant = requireGrant(tenantId, grantId);
        requireCatalogModels(grant.providerProductId(), models);
        replaceModels(tenantId, grantId, models);
        auditService.record(tenantId, adminId, "GRANT_MODELS", "GRANT", grantId, "{}", null);
        // #619: shrinking the scope must revoke the models for existing keys
        // promptly — the gateway enforces grant ∩ key models at request time.
        routeRefreshPublisher.publishChanged();
        return grant;
    }

    @Transactional
    public void disableGrant(UUID tenantId, UUID adminId, UUID grantId) {
        ProjectProviderGrant grant = requireGrant(tenantId, grantId);
        ProjectProviderGrant updated = new ProjectProviderGrant(grant.id(), grant.tenantId(), grant.projectId(),
                grant.providerProductId(), grant.upstreamCredentialId(), GrantStatus.DISABLED, grant.createdBy(),
                grant.version() + 1, grant.createdAt(), Instant.now());
        grantRepository.update(updated);
        auditService.record(tenantId, adminId, "GRANT_DISABLE", "GRANT", grantId, "{}", null);
        // #619: a disabled grant must drop out of the gateway snapshot promptly.
        routeRefreshPublisher.publishChanged();
    }

    /** Models granted to a grant (for the edit view). */
    public List<String> grantModels(UUID tenantId, UUID grantId) {
        requireGrant(tenantId, grantId);
        return jdbc.queryForList("""
                SELECT model_id FROM project_provider_grant_models
                WHERE tenant_id = :tenantId AND grant_id = :grantId ORDER BY model_id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", grantId), String.class);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void replaceModels(UUID tenantId, UUID grantId, List<String> models) {
        jdbc.update("DELETE FROM project_provider_grant_models WHERE tenant_id = :tenantId AND grant_id = :grantId",
                new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", grantId));
        if (models != null) {
            for (String model : models) {
                if (model != null && !model.isBlank()) {
                    jdbc.update("""
                            INSERT INTO project_provider_grant_models (tenant_id, grant_id, model_id)
                            VALUES (:tenantId, :grantId, :model)
                            """, new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", grantId)
                            .addValue("model", model.trim()));
                }
            }
        }
    }

    /**
     * Grant model scopes must reference the product's catalog (#498): an unknown
     * model id would otherwise flow into Virtual Key snapshots and the route
     * snapshot as bad data, surfacing only at call time. The catalog acts as an
     * allowlist only once it has data for the product — deployments whose catalog
     * has not been synced yet (offline/private installs) keep today's behavior.
     * Legacy grants without a product scope skip the check. Called before any
     * write, inside the caller's transaction.
     */
    private void requireCatalogModels(UUID providerProductId, List<String> models) {
        if (providerProductId == null || models == null) {
            return;
        }
        Integer catalogSize = jdbc.queryForObject(
                "SELECT count(*) FROM model_catalog WHERE provider_product_id = :providerProductId",
                new MapSqlParameterSource("providerProductId", providerProductId), Integer.class);
        if (catalogSize == null || catalogSize == 0) {
            return;
        }
        for (String model : models) {
            if (model == null || model.isBlank()) {
                continue;
            }
            String trimmed = model.trim();
            Integer known = jdbc.queryForObject("""
                    SELECT count(*) FROM model_catalog
                    WHERE provider_product_id = :providerProductId AND model_id = :modelId
                    """, new MapSqlParameterSource("providerProductId", providerProductId).addValue("modelId", trimmed),
                    Integer.class);
            if (known == null || known == 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "MODEL_NOT_IN_CATALOG",
                        "Model is not in the product catalog: " + trimmed);
            }
        }
    }

    /**
     * The tag becomes the Virtual Key's dot-suffix (VirtualKeyParser): it must
     * match the same pattern, otherwise the generated keys are unparseable and
     * permanently dead.
     */
    private void requireValidProjectTag(String projectTag) {
        if (projectTag != null && !java.util.regex.Pattern.matches("^[A-Za-z0-9_-]{1,64}$", projectTag)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PROJECT_TAG_INVALID",
                    "projectTag must match [A-Za-z0-9_-]{1,64}");
        }
    }

    /**
     * Derives a routing tag for a new project (ADR-0018): slugified code when free,
     * else a {@code proj-<uuid12>} fallback; unique per tenant.
     */
    private String generateProjectTag(UUID tenantId, String code) {
        Set<String> taken = projectRepository.findAllByTenantId(tenantId).stream().map(Project::projectTag)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        String slug = code.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-").replaceAll("^-+|-+$", "");
        if (slug.length() > 64) {
            slug = slug.substring(0, 64);
        }
        if (!slug.isBlank() && !taken.contains(slug)) {
            return slug;
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            String candidate = "proj-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
        return "proj-" + UUID.randomUUID().toString().replace("-", "");
    }

    private User requireUser(UUID tenantId, UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
        if (!user.tenantId().equals(tenantId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found");
        }
        return user;
    }

    private Team requireTeam(UUID tenantId, UUID teamId) {
        Team team = teamRepository.findById(teamId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TEAM_NOT_FOUND", "Team not found"));
        if (!team.tenantId().equals(tenantId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TEAM_NOT_FOUND", "Team not found");
        }
        return team;
    }

    private Project requireProject(UUID tenantId, UUID projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "Project not found"));
        if (!project.tenantId().equals(tenantId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "Project not found");
        }
        return project;
    }

    // -------------------------------------------------------------------
    // CAA Project Registry (V56, Spec v1.1 §7.4): repo → project mappings
    // -------------------------------------------------------------------

    /** Canonical repo key shape: host/owner/repo, lowercase. */
    private static final java.util.regex.Pattern REPO_KEY_PATTERN = java.util.regex.Pattern
            .compile("^[a-z0-9][a-z0-9.-]*\\.[a-z]{2,}/[a-z0-9_.-]+/[a-z0-9_.-]+$");

    public record ProjectRepoMappingView(UUID id, UUID projectId, String repoKey, Instant createdAt) {
    }

    /**
     * Normalize a submitted repository reference: accepts
     * {@code github.com/owner/repo}, {@code https://github.com/owner/repo},
     * {@code git@github.com:owner/repo.git} and bare {@code owner/repo} (host
     * defaults to github.com); everything becomes lowercase
     * {@code host/owner/repo}.
     */
    static String normalizeRepoKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "REPO_KEY_INVALID",
                    "repoKey 不能为空（示例：github.com/acme/rocket）");
        }
        String key = raw.trim().toLowerCase(Locale.ROOT);
        key = key.replaceFirst("^https?://", "");
        key = key.replaceFirst("^git@([^:/]+):", "$1/");
        key = key.replaceFirst("\\.git$", "");
        key = key.replaceFirst("/+$", "");
        if (!key.contains("/") || key.split("/").length == 2) {
            key = "github.com/" + key;
        }
        if (!REPO_KEY_PATTERN.matcher(key).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "REPO_KEY_INVALID",
                    "repoKey 格式无效：应为 host/owner/repo（示例：github.com/acme/rocket）");
        }
        return key;
    }

    public List<ProjectRepoMappingView> projectRepositories(UUID tenantId, UUID projectId) {
        requireProject(tenantId, projectId);
        return jdbc.query("""
                SELECT id, project_id, repo_key, created_at FROM project_repositories
                WHERE tenant_id = :tenantId AND project_id = :projectId
                ORDER BY repo_key
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("projectId", projectId),
                (rs, rowNum) -> new ProjectRepoMappingView((UUID) rs.getObject("id"), (UUID) rs.getObject("project_id"),
                        rs.getString("repo_key"), rs.getTimestamp("created_at").toInstant()));
    }

    public ProjectRepoMappingView addProjectRepository(UUID tenantId, UUID adminId, UUID projectId, String rawRepoKey) {
        requireProject(tenantId, projectId);
        String repoKey = normalizeRepoKey(rawRepoKey);
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO project_repositories (id, tenant_id, project_id, repo_key, created_by)
                    VALUES (:id, :tenantId, :projectId, :repoKey, :createdBy)
                    """, new MapSqlParameterSource("id", id).addValue("tenantId", tenantId)
                    .addValue("projectId", projectId).addValue("repoKey", repoKey).addValue("createdBy", adminId));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "REPO_KEY_TAKEN", "该仓库已映射到本租户的某个项目（含其他项目）；请先解除原映射");
        }
        auditService.record(tenantId, adminId, "REPOSITORY_ADD", "PROJECT", projectId,
                AuditSummaries.summary("repoKey", AuditSummaries.sanitize(repoKey)), null);
        return new ProjectRepoMappingView(id, projectId, repoKey, Instant.now());
    }

    public void removeProjectRepository(UUID tenantId, UUID adminId, UUID projectId, UUID mappingId) {
        requireProject(tenantId, projectId);
        String repoKey = jdbc.query("""
                SELECT repo_key FROM project_repositories
                WHERE id = :id AND tenant_id = :tenantId AND project_id = :projectId
                """, new MapSqlParameterSource("id", mappingId).addValue("tenantId", tenantId).addValue("projectId",
                projectId), rs -> rs.next() ? rs.getString("repo_key") : null);
        if (repoKey == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "REPOSITORY_NOT_FOUND", "映射不存在或不属于该项目");
        }
        jdbc.update("DELETE FROM project_repositories WHERE id = :id AND tenant_id = :tenantId",
                new MapSqlParameterSource("id", mappingId).addValue("tenantId", tenantId));
        auditService.record(tenantId, adminId, "REPOSITORY_REMOVE", "PROJECT", projectId,
                AuditSummaries.summary("repoKey", AuditSummaries.sanitize(repoKey)), null);
    }

    private ProjectProviderGrant requireGrant(UUID tenantId, UUID grantId) {
        ProjectProviderGrant grant = grantRepository.findById(grantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "GRANT_NOT_FOUND", "Grant not found"));
        if (!grant.tenantId().equals(tenantId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "GRANT_NOT_FOUND", "Grant not found");
        }
        return grant;
    }

    /** The temporary password contains no look-alike characters. */
    private static String generateTemporaryPassword() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        StringBuilder sb = new StringBuilder(14);
        for (int i = 0; i < 14; i++) {
            sb.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    /**
     * Admin-facing user view — the domain {@link User} record minus its password
     * hash. The response contract must never advertise {@code passwordHash}, so
     * admin user endpoints serialize this view, not the domain row (the Jackson
     * mixin stays as a second line of defense).
     */
    public record AdminUserView(UUID id, UUID tenantId, String username, String displayName, UserRole role,
            UserStatus status, boolean mustChangePassword, int failedLoginCount, Instant lockedUntil,
            Instant lastLoginAt, long version, Instant createdAt, Instant updatedAt) {

        static AdminUserView from(User user) {
            return new AdminUserView(user.id(), user.tenantId(), user.username(), user.displayName(), user.role(),
                    user.status(), user.mustChangePassword(), user.failedLoginCount(), user.lockedUntil(),
                    user.lastLoginAt(), user.version(), user.createdAt(), user.updatedAt());
        }
    }

    public record UserCreated(AdminUserView user, String temporaryPassword) {
    }

    public record UserPasswordReset(AdminUserView user, String temporaryPassword) {
    }

    public record TeamMemberView(UUID userId, String username, String displayName, Instant createdAt) {
    }

    public record ProjectMemberView(UUID userId, String username, String displayName, Instant createdAt) {
    }

    public record UserProjectMembershipView(UUID projectId, String projectCode, String projectName,
            String projectStatus, Instant joinedAt) {
    }

    private static final RowMapper<ProjectProviderGrant> GRANT_ROW_MAPPER = (rs, rowNum) -> new ProjectProviderGrant(
            (UUID) rs.getObject("id"), (UUID) rs.getObject("tenant_id"), (UUID) rs.getObject("project_id"),
            (UUID) rs.getObject("provider_product_id"), (UUID) rs.getObject("upstream_credential_id"),
            GrantStatus.valueOf(rs.getString("status")), (UUID) rs.getObject("created_by"), rs.getLong("version"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at").toInstant() : null);
}
