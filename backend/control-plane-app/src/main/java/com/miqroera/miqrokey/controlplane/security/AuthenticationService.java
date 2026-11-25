package com.miqroera.miqrokey.controlplane.security;

import com.miqroera.miqrokey.controlplane.config.AuthProperties;
import com.miqroera.miqrokey.domain.model.User;
import com.miqroera.miqrokey.domain.model.UserRole;
import com.miqroera.miqrokey.domain.model.UserStatus;
import com.miqroera.miqrokey.domain.repository.UserRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import com.miqroera.miqrokey.domain.service.PasswordHasher;
import com.miqroera.miqrokey.controlplane.service.ApiException;
import com.miqroera.miqrokey.controlplane.service.AuditSummaries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Core authentication logic: login, logout, password change, and bootstrap.
 *
 * <p>
 * Login failures are intentionally indistinguishable to prevent account
 * enumeration. The response and timing are identical whether the username does
 * not exist, the password is wrong, or the account is disabled or locked.
 * </p>
 *
 * <p>
 * <b>Transaction design:</b>
 * </p>
 * <ul>
 * <li>{@link #login(String, String, String)} — no class-level transaction. The
 * progressive delay runs entirely outside any transaction. Successful
 * user/session updates and LOGIN audit happen in their own transactions.</li>
 * <li>{@link #bootstrap(String, String, String, String)} — one outer
 * transaction for user insert + session creation + BOOTSTRAP audit event. Audit
 * events use default {@code REQUIRED} propagation and join the bootstrap
 * transaction, avoiding FK-lock self-deadlock between the suspended bootstrap
 * transaction and a separate audit transaction.</li>
 * <li>{@link #recordFailedLogin(User, String)} — {@code REQUIRES_NEW}
 * transaction. The failed-login counter increment, lock transition, and
 * LOGIN_FAILED/ACCOUNT_LOCKED audit events commit atomically. Since audit uses
 * {@code REQUIRED}, it joins this REQUIRES_NEW transaction rather than creating
 * a third nested transaction.</li>
 * <li>{@link #changePassword(User, UUID, String, String, String)} — one outer
 * transaction for hash update + session revocation + PASSWORD_CHANGE audit, all
 * atomic.</li>
 * <li>{@link #logout(User, UUID, String)} — no outer transaction; session
 * revocation and LOGOUT audit each start their own transaction.</li>
 * <li>{@link #logoutOthers(User, UUID, String)} — no outer transaction; session
 * revocation and LOGOUT_OTHERS audit each start their own transaction.</li>
 * </ul>
 */
@Service
public class AuthenticationService {

    private static final Logger LOG = LoggerFactory.getLogger(AuthenticationService.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * Cap on the exponential lockout backoff: {@code 2^10 == 1024} multiples of
     * {@code loginLockBase}, i.e. ~17 hours at the default 1-minute base
     * (documented in {@code api-contract.md}). Bounding the shift keeps
     * {@code 1L << shift} inside the positive long range for every reachable
     * failure count (#1327).
     */
    private static final int MAX_LOCK_MULTIPLIER_SHIFT = 10;

    /**
     * User-facing auth messages are Simplified Chinese — the console language
     * (frontend-design.md). Keep 401 login failures to ONE generic message so the
     * response never reveals which credential was wrong.
     */
    static final String LOGIN_FAILED = "账号或密码不正确。";

    static final String PASSWORD_TOO_COMMON = "该密码过于常见，请更换其他密码。";
    static final String CURRENT_PASSWORD_INCORRECT = "当前密码不正确。";
    static final String PASSWORD_TOO_SHORT = "密码长度不能少于 8 个字符。";
    static final String PASSWORD_TOO_LONG = "密码长度不能超过 128 个字符。";
    static final String PASSWORD_COMPLEXITY = "密码必须包含至少一个大写字母、一个小写字母和一个数字。";

    /** Allowed endpoints when mustChangePassword is true. */
    static final Set<String> PASSWORD_CHANGE_ALLOWED = Set.of("/api/v1/auth/password", "/api/v1/auth/logout",
            "/api/v1/auth/me", "/api/v1/auth/csrf");

    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;
    private final SessionService sessionService;
    private final AuditService auditService;
    private final AuthProperties authProperties;
    private final Environment environment;

    /**
     * Self-injected to access {@code @Transactional(propagation = REQUIRES_NEW)}.
     */
    private AuthenticationService self;

    static final UUID SEED_TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    public AuthenticationService(UserRepository userRepository, PasswordHasher passwordHasher,
            SessionService sessionService, AuditService auditService, AuthProperties authProperties,
            Environment environment) {
        this.userRepository = userRepository;
        this.passwordHasher = passwordHasher;
        this.sessionService = sessionService;
        this.auditService = auditService;
        this.authProperties = authProperties;
        this.environment = environment;
    }

    /** Spring-managed self-injection for {@code REQUIRES_NEW} proxy access. */
    public void setSelf(AuthenticationService self) {
        this.self = self;
    }

    /**
     * Attempt login.
     *
     * <p>
     * No outer {@code @Transactional} — database writes are committed inside
     * {@link #recordFailedLogin} and the session/rehash updates. The progressive
     * delay runs entirely outside any transaction.
     * </p>
     *
     * <p>
     * <b>Timing indistinguishability:</b> Unknown users, DISABLED, and LOCKED
     * accounts all perform identical Argon2 work against a stable pre-computed
     * dummy hash.
     * </p>
     */
    public LoginResult login(String username, String password, String requestId) {
        Optional<User> userOpt = userRepository.findByTenantIdAndUsername(SEED_TENANT_ID, username);
        User user = userOpt.orElse(null);
        Instant now = Instant.now();

        boolean rejectDisabled = user != null && user.status() == UserStatus.DISABLED;
        // #445: null deadline = indefinite admin lock (see SessionFilter).
        boolean rejectLocked = user != null && user.status() == UserStatus.LOCKED
                && (user.lockedUntil() == null || now.isBefore(user.lockedUntil()));

        // Always perform Argon2 work — timing indistinguishable.
        boolean passwordValid;
        if (user != null && !rejectDisabled && !rejectLocked) {
            passwordValid = passwordHasher.verify(password, user.passwordHash());
        } else {
            passwordHasher.verifyAgainstDummy(password);
            passwordValid = false;
        }

        // Estimate fail count for progressive delay (NOT used for persistence).
        // Unknown usernames must observe a delay too, otherwise the timing
        // difference lets attackers enumerate existing accounts: start them
        // at the same floor as a first failed attempt on a known account.
        int estimatedFailCount = (user != null) ? user.failedLoginCount() + 1 : 2;

        // Progressive delay BEFORE any write transaction — never sleep holding a DB
        // connection.
        progressiveDelay(estimatedFailCount);

        if (!passwordValid) {
            if (user != null) {
                if (self != null) {
                    self.recordFailedLogin(user, requestId);
                } else {
                    recordFailedLogin(user, requestId);
                }
            }
            throw new AuthenticationException(LOGIN_FAILED);
        }

        // --- Success ---
        // #1334: the read at the top of this method is a plain snapshot with no row
        // lock.
        // Writing it back with its version predicate made any two logins that
        // overlapped in the
        // Argon2 window collide — the loser's version-guarded UPDATE matched 0 rows and
        // a
        // *correct* password was answered with 409 CONCURRENT_MODIFICATION. Re-read the
        // row
        // FOR UPDATE and write it back in one short transaction, the pattern
        // recordFailedLogin
        // already uses for the failure path. The Argon2 rehash (the slow part) is
        // computed
        // before the lock is taken, so the row is never locked across hashing.
        byte[] validatedHash = user.passwordHash();
        byte[] rehashedHash = passwordHasher.needsRehash(validatedHash) ? passwordHasher.hash(password) : null;
        User afterSuccess = self != null
                ? self.applySuccessfulLogin(user.id(), validatedHash, now, rehashedHash)
                : applySuccessfulLogin(user.id(), validatedHash, now, rehashedHash);
        UserStatus newStatus = afterSuccess.status();

        SessionToken tokens = sessionService.createSession(afterSuccess);
        Instant sessionExpires = now.plus(authProperties.getSessionAbsoluteTimeout());

        auditService.record(user.tenantId(), user.id(), "LOGIN", "USER", user.id(), buildSummary(user.username()),
                requestId);

        // #1313: usernames are caller-supplied free text and reach the log line
        // verbatim otherwise — a JSON "\n" would render a second physical line.
        LOG.info("User {} logged in successfully", LogValues.forLog(user.username()));
        return new LoginResult(enrichWithView(afterSuccess, newStatus), tokens, sessionExpires);
    }

    /**
     * Apply the successful-login bookkeeping — counter reset, lock release and
     * last-login timestamp — against a freshly locked copy of the user row.
     *
     * <p>
     * The caller verified the password against an unlocked snapshot. Writing that
     * snapshot back with its version predicate made concurrent logins mutually
     * exclusive the hard way: the loser's {@code UPDATE ... WHERE version = ?}
     * matched no row and a <em>correct</em> password was answered with 409
     * CONCURRENT_MODIFICATION (#1334). Reading {@code FOR UPDATE} in this short
     * {@code REQUIRES_NEW} transaction serialises them instead.
     * </p>
     *
     * <p>
     * The account gates are re-evaluated on the locked row, so a disable or a fresh
     * lockout that lands while this login was hashing its password cannot be
     * laundered into a session. An expired lock is still cleared, unchanged.
     * </p>
     *
     * @param validatedPasswordHash
     *            the hash the password was verified against before the lock was
     *            taken; a row whose hash no longer equals it was changed under us
     * @param rehashedPassword
     *            the upgraded password hash to write, or {@code null} to keep the
     *            stored one
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public User applySuccessfulLogin(UUID userId, byte[] validatedPasswordHash, Instant now, byte[] rehashedPassword) {
        User fresh = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new IllegalStateException("User disappeared: " + userId));

        boolean stillLocked = fresh.status() == UserStatus.LOCKED
                && (fresh.lockedUntil() == null || now.isBefore(fresh.lockedUntil()));
        if (fresh.status() == UserStatus.DISABLED || stillLocked) {
            throw new AuthenticationException(LOGIN_FAILED);
        }

        // Only upgrade the hash we actually verified the password against. If the
        // stored hash changed while we were hashing (another request rehashed it, or
        // the user changed their password), writing ours would silently revert that
        // change — keep the fresh one and let the next login re-evaluate it.
        byte[] passwordHash = rehashedPassword != null && validatedPasswordHash != null
                && MessageDigest.isEqual(fresh.passwordHash(), validatedPasswordHash)
                        ? rehashedPassword
                        : fresh.passwordHash();

        UserStatus newStatus = fresh.status() == UserStatus.LOCKED ? UserStatus.ACTIVE : fresh.status();
        User updated = new User(fresh.id(), fresh.tenantId(), fresh.username(), fresh.displayName(), passwordHash,
                fresh.role(), newStatus, fresh.mustChangePassword(), 0, null, now, fresh.version() + 1,
                fresh.createdAt(), now);
        userRepository.update(updated);
        return updated;
    }

    /**
     * Atomically increment the failed-login counter and optionally lock the
     * account. Uses a row-level lock ({@code SELECT ... FOR UPDATE}) on the user
     * row to read the fresh counter, compute the increment, and update
     * deterministically under concurrency.
     *
     * <p>
     * Runs in a {@code REQUIRES_NEW} transaction so the caller cannot roll back the
     * audit trail. The counter update, lock transition, and
     * LOGIN_FAILED/ACCOUNT_LOCKED audit events all commit atomically in this single
     * transaction (audit uses default {@code REQUIRED} propagation and joins this
     * transaction).
     * </p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailedLogin(User user, String requestId) {
        User fresh = userRepository.findByIdForUpdate(user.id())
                .orElseThrow(() -> new IllegalStateException("User disappeared: " + user.id()));

        int newFailCount = fresh.failedLoginCount() + 1;
        Instant now = Instant.now();
        Instant lockedUntil = null;
        UserStatus newStatus = fresh.status();

        // A DISABLED account must never be re-typed as LOCKED. Login refuses a
        // disabled user before verifying the password (dummy verify, always false),
        // so every attempt lands here and counts. Turning the row into LOCKED made
        // the lock a *route back in*: applySuccessfulLogin treats an expired LOCKED
        // as ACTIVE, so an admin's disable could be undone by the account owner
        // failing the login five times, waiting out the lock, and logging in again.
        // The failure counter still advances (letting the delay grow), but the
        // status an administrator set is not something a failed login may rewrite.
        if (fresh.status() == UserStatus.DISABLED) {
            User updated = new User(fresh.id(), fresh.tenantId(), fresh.username(), fresh.displayName(),
                    fresh.passwordHash(), fresh.role(), UserStatus.DISABLED, fresh.mustChangePassword(), newFailCount,
                    fresh.lockedUntil(), fresh.lastLoginAt(), fresh.version() + 1, fresh.createdAt(), now);
            userRepository.update(updated);
            auditService.record(fresh.tenantId(), fresh.id(), "LOGIN_FAILED", "USER", fresh.id(),
                    buildSummary(fresh.username()), requestId);
            return;
        }

        if (newFailCount >= authProperties.getLoginMaxFailures()) {
            // #1327: clamp the SHIFT, not just the product. Clamping only the multiplier
            // left
            // the shift free to reach 63 (1L << 63 == Long.MIN_VALUE) at the 68th failure
            // with
            // the default loginMaxFailures=5; the negative value survived Math.min and made
            // Duration.multipliedBy throw, rolling back this REQUIRES_NEW transaction so
            // the
            // counter never advanced past 67 — every later attempt re-overflowed, and the
            // LOGIN_FAILED/ACCOUNT_LOCKED audit rows below were discarded with it. 2^10 is
            // the
            // documented ~17h cap, so behaviour below the cap is unchanged.
            long shift = Math.min(Math.max(0, newFailCount - authProperties.getLoginMaxFailures()),
                    MAX_LOCK_MULTIPLIER_SHIFT);
            long multiplier = 1L << shift;
            Duration lockDuration = authProperties.getLoginLockBase().multipliedBy(multiplier);
            lockedUntil = now.plus(lockDuration);
            newStatus = UserStatus.LOCKED;
            LOG.warn("User {} locked until {} after {} failures", LogValues.forLog(fresh.username()), lockedUntil,
                    newFailCount);
        }

        User updated = new User(fresh.id(), fresh.tenantId(), fresh.username(), fresh.displayName(),
                fresh.passwordHash(), fresh.role(), newStatus, fresh.mustChangePassword(), newFailCount, lockedUntil,
                fresh.lastLoginAt(), fresh.version() + 1, fresh.createdAt(), now);
        userRepository.update(updated);

        // Audit LOGIN_FAILED durably
        auditService.record(fresh.tenantId(), fresh.id(), "LOGIN_FAILED", "USER", fresh.id(),
                buildSummary(fresh.username()), requestId);

        if (newStatus == UserStatus.LOCKED) {
            auditService.record(fresh.tenantId(), fresh.id(), "ACCOUNT_LOCKED", "USER", fresh.id(),
                    "{\"lockedUntil\":\"" + lockedUntil + "\"}", requestId);
        }
    }

    /**
     * Bootstrap the first admin user. Serializes concurrent requests at the DB
     * level by locking the seed tenant row with {@code SELECT ... FOR UPDATE}
     * inside the same transaction, then checking the user count. Exactly one admin
     * is created even under concurrent requests with different usernames.
     */
    @Transactional
    public BootstrapResult bootstrap(String bootstrapSecret, String username, String displayName, String requestId) {
        // Lock the tenant row to serialize bootstrap attempts
        // #995 lock order: the audit chain lock comes before this row lock. Both this
        // method and the audit write path touch the tenant row, and the audit path
        // takes
        // the chain lock first — so this transaction must too, or the two orders form a
        // cycle PostgreSQL resolves by aborting one of us.
        auditService.acquireChainLock();
        userRepository.lockTenantForBootstrap(SEED_TENANT_ID);

        // Now re-check under the lock
        if (userRepository.countByTenantId(SEED_TENANT_ID) > 0) {
            throw new AuthenticationException("Bootstrap unavailable: users already exist.");
        }

        String expectedSecret = loadBootstrapSecret();
        if (expectedSecret == null || !MessageDigest.isEqual(bootstrapSecret.getBytes(StandardCharsets.UTF_8),
                expectedSecret.getBytes(StandardCharsets.UTF_8))) {
            progressiveDelay(5);
            throw new AuthenticationException(LOGIN_FAILED);
        }

        byte[] tempBytes = new byte[16];
        SECURE_RANDOM.nextBytes(tempBytes);
        String temporaryPassword = Base64.getUrlEncoder().withoutPadding().encodeToString(tempBytes);

        byte[] passwordHash = passwordHasher.hash(temporaryPassword);

        Instant now = Instant.now();
        User admin = new User(UUID.randomUUID(), SEED_TENANT_ID, username, displayName, passwordHash,
                UserRole.SYSTEM_ADMIN, UserStatus.ACTIVE, true, 0, null, null, 0, now, now);

        userRepository.insert(admin);

        SessionToken tokens = sessionService.createSession(admin);
        Instant sessionExpires = now.plus(authProperties.getSessionAbsoluteTimeout());

        auditService.record(SEED_TENANT_ID, admin.id(), "BOOTSTRAP", "USER", admin.id(), buildSummary(username),
                requestId);

        LOG.info("Bootstrap admin {} created", LogValues.forLog(username));
        return new BootstrapResult(sanitizeUser(admin), temporaryPassword, tokens, sessionExpires);
    }

    /**
     * Open self-registration (F-REG): anyone may create a USER account when
     * registration is enabled. The tenant row lock serializes concurrent
     * registrations so duplicate usernames resolve deterministically. The caller is
     * authenticated immediately — same cookies as a login.
     */
    @Transactional
    public RegisterResult register(String username, String displayName, String password, String requestId) {
        if (!authProperties.isRegistrationEnabled()) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "REGISTRATION_DISABLED",
                    "自助注册已被配置关闭。");
        }
        if (username == null || username.isBlank() || username.length() > 128) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "USERNAME_INVALID",
                    "用户名必填，且不超过 128 个字符。");
        }
        String normalizedName = displayName == null || displayName.isBlank() ? username : displayName;
        try {
            validatePasswordPolicy(password);
            if (isCommonPassword(password)) {
                throw new AuthenticationException(PASSWORD_TOO_COMMON);
            }
        } catch (AuthenticationException e) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "PASSWORD_INVALID", e.getMessage());
        }

        // #995 lock order: the audit chain lock comes before this row lock. Both this
        // method and the audit write path touch the tenant row, and the audit path
        // takes
        // the chain lock first — so this transaction must too, or the two orders form a
        // cycle PostgreSQL resolves by aborting one of us.
        auditService.acquireChainLock();
        userRepository.lockTenantForBootstrap(SEED_TENANT_ID);
        if (userRepository.findByTenantIdAndUsername(SEED_TENANT_ID, username).isPresent()) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "USERNAME_TAKEN", "用户名已存在。");
        }
        Instant now = Instant.now();
        User user = new User(UUID.randomUUID(), SEED_TENANT_ID, username, normalizedName, passwordHasher.hash(password),
                UserRole.USER, UserStatus.ACTIVE, false, 0, null, null, 0, now, now);
        userRepository.insert(user);
        SessionToken tokens = sessionService.createSession(user);
        Instant sessionExpires = now.plus(authProperties.getSessionAbsoluteTimeout());
        auditService.record(SEED_TENANT_ID, user.id(), "REGISTER", "USER", user.id(), buildSummary(username),
                requestId);
        LOG.info("User {} self-registered", LogValues.forLog(username));
        return new RegisterResult(user, tokens, sessionExpires);
    }

    @Transactional
    public void changePassword(User currentUser, UUID currentSessionId, String currentPassword, String newPassword,
            String requestId) {
        if (!passwordHasher.verify(currentPassword, currentUser.passwordHash())) {
            progressiveDelay(3);
            throw new AuthenticationException(CURRENT_PASSWORD_INCORRECT);
        }

        validatePasswordPolicy(newPassword);

        if (isCommonPassword(newPassword)) {
            throw new AuthenticationException(PASSWORD_TOO_COMMON);
        }

        byte[] newHash = passwordHasher.hash(newPassword);
        Instant now = Instant.now();

        User updated = new User(currentUser.id(), currentUser.tenantId(), currentUser.username(),
                currentUser.displayName(), newHash, currentUser.role(), currentUser.status(), false, 0, null, now,
                currentUser.version() + 1, currentUser.createdAt(), now);
        userRepository.update(updated);

        sessionService.revokeOtherSessions(currentUser.id(), currentSessionId);

        auditService.record(currentUser.tenantId(), currentUser.id(), "PASSWORD_CHANGE", "USER", currentUser.id(),
                "\"password_change:user_initiated\"", requestId);

        LOG.info("User {} changed password and revoked other sessions", LogValues.forLog(currentUser.username()));
    }

    public void logout(User user, UUID sessionId, String requestId) {
        sessionService.revokeSession(sessionId);
        auditService.record(user.tenantId(), user.id(), "LOGOUT", "SESSION", sessionId, buildSummary(user.username()),
                requestId);
        LOG.info("User {} logged out", LogValues.forLog(user.username()));
    }

    /**
     * Self-service "sign out of other sessions": revoke every session of the
     * current user except the calling one (the same revocation the change-password
     * flow performs internally). The current session stays valid, so the caller
     * keeps working without re-authenticating.
     */
    public void logoutOthers(User currentUser, UUID currentSessionId, String requestId) {
        sessionService.revokeOtherSessions(currentUser.id(), currentSessionId);
        auditService.record(currentUser.tenantId(), currentUser.id(), "LOGOUT_OTHERS", "USER", currentUser.id(),
                buildSummary(currentUser.username()), requestId);
        LOG.info("User {} revoked other sessions", LogValues.forLog(currentUser.username()));
    }

    // -----------------------------------------------------------------------
    // Internal helpers
    // -----------------------------------------------------------------------

    void progressiveDelay(int failureCount) {
        if (failureCount <= 1)
            return;
        long delayMs = Math.min(3000, 250L * (1L << Math.min(failureCount - 2, 4)));
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void validatePasswordPolicy(String password) {
        if (password == null || password.length() < 8) {
            throw new AuthenticationException(PASSWORD_TOO_SHORT);
        }
        if (password.length() > 128) {
            throw new AuthenticationException(PASSWORD_TOO_LONG);
        }
        boolean hasUpper = false, hasLower = false, hasDigit = false;
        for (char c : password.toCharArray()) {
            if (Character.isUpperCase(c))
                hasUpper = true;
            if (Character.isLowerCase(c))
                hasLower = true;
            if (Character.isDigit(c))
                hasDigit = true;
        }
        if (!hasUpper || !hasLower || !hasDigit) {
            throw new AuthenticationException(PASSWORD_COMPLEXITY);
        }
    }

    boolean isCommonPassword(String password) {
        return COMMON_PASSWORDS.contains(password.toLowerCase(Locale.ROOT));
    }

    /** Pre-computed set of well-known breached passwords. */
    private static final Set<String> COMMON_PASSWORDS = Set.of("password", "password1", "password123", "admin",
            "admin123", "12345678", "123456789", "qwerty123", "abc123456", "letmein1", "welcome1", "monkey123",
            "dragon123", "master123", "sunshine1", "princess1", "football1", "iloveyou1", "trustno1", "batman123",
            "superman1", "passw0rd", "pa$$w0rd", "p@ssword", "p@ssw0rd1", "changeme", "changeme1", "qwertyuiop",
            "1q2w3e4r", "zxcvbnm1", "miqrokey", "miqrokey1");

    private String loadBootstrapSecret() {
        String filePath = authProperties.getBootstrapSecretFile();
        if (filePath == null || filePath.isBlank()) {
            filePath = environment.getProperty("miqrokey.bootstrap-secret-file");
        }
        if (filePath == null || filePath.isBlank()) {
            filePath = System.getProperty("miqrokey.bootstrap-secret-file");
        }
        if (filePath == null || filePath.isBlank()) {
            filePath = System.getProperty("MIQROKEY_BOOTSTRAP_SECRET_FILE");
        }
        if (filePath == null || filePath.isBlank()) {
            return null;
        }

        Path path = Path.of(filePath);

        if (!Files.exists(path)) {
            LOG.error("Bootstrap secret file does not exist");
            return null;
        }
        if (!Files.isRegularFile(path)) {
            LOG.error("Bootstrap secret path is not a regular file");
            return null;
        }
        if (!Files.isReadable(path)) {
            LOG.error("Bootstrap secret file is not readable");
            return null;
        }

        try {
            byte[] bytes = Files.readAllBytes(path);
            String result = new String(bytes, StandardCharsets.UTF_8).trim();
            Arrays.fill(bytes, (byte) 0);

            if (result.isEmpty()) {
                LOG.error("Bootstrap secret file is empty");
                return null;
            }
            if (result.length() < 16) {
                LOG.error("Bootstrap secret is too short (minimum 16 characters)");
                return null;
            }
            return result;
        } catch (IOException e) {
            LOG.error("Could not read bootstrap secret file");
            return null;
        }
    }

    private static String buildSummary(String username) {
        // jsonb-safe by construction, and the same builder the rest of the audit
        // trail uses — this was the fifth byte-identical copy of escapeJson (#1011).
        return AuditSummaries.summary("username", username);
    }

    private static UserView enrichWithView(User u, UserStatus effectiveStatus) {
        return new UserView(u.id(), u.tenantId(), u.username(), u.displayName(), u.role(), effectiveStatus,
                u.mustChangePassword(), u.failedLoginCount(), u.lockedUntil(), u.lastLoginAt(), u.createdAt(),
                u.updatedAt());
    }

    private static User sanitizeUser(User u) {
        // Return a safe copy — passwordHash excluded by UserView, but
        // BootstrapResult still carries a User reference for the controller.
        // The controller MUST extract only safe fields.
        return u;
    }

    /**
     * Safe user view for API responses — excludes passwordHash and internal fields.
     */
    public record UserView(UUID id, UUID tenantId, String username, String displayName, UserRole role,
            UserStatus status, boolean mustChangePassword, int failedLoginCount, Instant lockedUntil,
            Instant lastLoginAt, Instant createdAt, Instant updatedAt) {
    }

    public record LoginResult(UserView user, SessionToken tokens, Instant sessionExpires) {
    }
    public record BootstrapResult(User user, String temporaryPassword, SessionToken tokens, Instant sessionExpires) {
    }

    /** Result of a successful self-registration: the new user plus live cookies. */
    public record RegisterResult(User user, SessionToken tokens, Instant sessionExpires) {
    }
}
