package com.miqroera.miqrokey.controlplane.security;

import com.miqroera.miqrokey.controlplane.config.AuthProperties;
import com.miqroera.miqrokey.domain.model.User;
import com.miqroera.miqrokey.domain.model.UserRole;
import com.miqroera.miqrokey.domain.model.UserStatus;
import com.miqroera.miqrokey.domain.repository.UserRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import com.miqroera.miqrokey.domain.service.PasswordHasher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AuthenticationService")
class AuthenticationServiceTest {

    @Mock
    UserRepository userRepository;
    @Mock
    PasswordHasher passwordHasher;
    @Mock
    SessionService sessionService;
    @Mock
    AuditService auditService;
    @Mock
    Environment environment;
    AuthProperties authProperties;

    AuthenticationService service;

    static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    static final UUID USER_ID = UUID.randomUUID();
    static final byte[] PASSWORD_HASH = "hashed".getBytes();

    @BeforeEach
    void setUp() {
        authProperties = new AuthProperties();
        authProperties.setLoginMaxFailures(5);
        authProperties.setLoginLockBase(Duration.ofMinutes(1));
        authProperties.setSessionAbsoluteTimeout(Duration.ofHours(12));
        service = new AuthenticationService(userRepository, passwordHasher, sessionService, auditService,
                authProperties, environment);

        // verifyAgainstDummy always returns false; this is lenient so unknown-user
        // tests don't need to explicitly stub it.
        lenient().when(passwordHasher.verifyAgainstDummy(anyString())).thenReturn(false);
    }

    @Nested
    @DisplayName("Login - success")
    class LoginSuccess {
        @Test
        @DisplayName("should authenticate with valid credentials")
        void shouldAuthenticateValidCredentials() {
            User user = buildActiveUser();
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            // #1334: the success path re-reads the row FOR UPDATE before writing it back.
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
            when(sessionService.createSession(any())).thenReturn(new SessionToken("sess", "csrf"));

            var result = service.login("admin", "correct", "req-1");

            assertThat(result).isNotNull();
            assertThat(result.user().username()).isEqualTo("admin");
            verify(userRepository).update(any());
        }

        @Test
        @DisplayName("should reset failed login count on success")
        void shouldResetFailedLoginCount() {
            User user = buildUser(3, null, UserStatus.ACTIVE);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
            when(sessionService.createSession(any())).thenReturn(new SessionToken("sess", "csrf"));

            service.login("admin", "correct", "req-1");

            verify(userRepository).update(any());
        }
    }

    @Nested
    @DisplayName("Login - failure indistinguishability")
    class LoginFailure {
        @Test
        @DisplayName("unknown user returns generic message")
        void unknownUserGeneric() {
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "nobody")).thenReturn(Optional.empty());
            when(passwordHasher.verifyAgainstDummy("password")).thenReturn(false);
            assertThatThrownBy(() -> service.login("nobody", "password", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);
        }

        @Test
        @DisplayName("wrong password returns same generic message as unknown user")
        void wrongPasswordGeneric() {
            User user = buildActiveUser();
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(passwordHasher.verify("wrong", PASSWORD_HASH)).thenReturn(false);
            // recordFailedLogin uses findByIdForUpdate
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
            assertThatThrownBy(() -> service.login("admin", "wrong", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);
        }

        @Test
        @DisplayName("disabled user returns same generic message")
        void disabledUserGeneric() {
            User user = buildUser(0, null, UserStatus.DISABLED);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(passwordHasher.verifyAgainstDummy("password")).thenReturn(false);
            // recordFailedLogin uses findByIdForUpdate
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
            assertThatThrownBy(() -> service.login("admin", "password", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);
        }

        @Test
        @DisplayName("failed logins on a DISABLED account never re-type it as LOCKED")
        void disabledAccountIsNeverTurnedIntoALockedOne() {
            // The attack this closes: login refuses a disabled user before verifying
            // the password, so every attempt counts as a failure. With no guard those
            // failures flipped the row to LOCKED, and applySuccessfulLogin maps an
            // *expired* LOCKED back to ACTIVE — so the account owner could undo an
            // admin's disable by failing five times, waiting out the lock, and logging
            // in again.
            User disabled = buildUser(4, null, UserStatus.DISABLED);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(disabled));
            when(passwordHasher.verifyAgainstDummy("password")).thenReturn(false);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(disabled));

            assertThatThrownBy(() -> service.login("admin", "password", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);

            ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
            verify(userRepository).update(saved.capture());
            assertThat(saved.getValue().status()).isEqualTo(UserStatus.DISABLED);
            // The counter still advances, so the progressive delay keeps growing.
            assertThat(saved.getValue().failedLoginCount()).isEqualTo(5);
            assertThat(saved.getValue().lockedUntil()).isNull();
        }

        @Test
        @DisplayName("locked account returns same generic message")
        void lockedAccountGeneric() {
            User user = buildUser(5, Instant.now().plus(Duration.ofHours(1)), UserStatus.LOCKED);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(passwordHasher.verifyAgainstDummy("password")).thenReturn(false);
            // recordFailedLogin uses findByIdForUpdate
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
            assertThatThrownBy(() -> service.login("admin", "password", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);
        }
    }

    @Nested
    @DisplayName("Lockout behavior")
    class Lockout {
        @Test
        @DisplayName("should lock after max failures")
        void shouldLockAfterMaxFailures() {
            User user = buildUser(4, null, UserStatus.ACTIVE);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(passwordHasher.verify("wrong", PASSWORD_HASH)).thenReturn(false);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> service.login("admin", "wrong", "req-1"));
            verify(userRepository, atLeastOnce()).update(any());
        }

        @Test
        @DisplayName("should auto-unlock after lock period and allow login")
        void shouldAutoUnlockAfterExpiry() {
            User user = buildUser(5, Instant.now().minus(Duration.ofMinutes(1)), UserStatus.LOCKED);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
            when(sessionService.createSession(any())).thenReturn(new SessionToken("sess", "csrf"));

            var result = service.login("admin", "correct", "req-1");
            assertThat(result).isNotNull();
            assertThat(result.user().status()).isEqualTo(UserStatus.ACTIVE);
        }
    }

    /**
     * #1334: the success path used to write back the <em>snapshot</em> it had read
     * before the Argon2 verification, with that snapshot's version bumping to
     * {@code version + 1}. Any concurrent write in that window made the
     * version-guarded UPDATE match zero rows and a correct password was answered
     * with 409 CONCURRENT_MODIFICATION. The write must now be built from a locked
     * re-read, and the account gates must be re-checked on it.
     */
    @Nested
    @DisplayName("Successful login concurrency (#1334)")
    class SuccessfulLoginConcurrency {

        @Test
        @DisplayName("writes the version of the locked row, not of the stale snapshot")
        void writesVersionOfTheLockedRow() {
            User snapshot = buildUserWithVersion(0, null, UserStatus.ACTIVE, 0);
            // Another login committed in between: the locked row is one version ahead.
            User locked = buildUserWithVersion(0, null, UserStatus.ACTIVE, 1);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(snapshot));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(locked));
            when(sessionService.createSession(any())).thenReturn(new SessionToken("sess", "csrf"));

            service.login("admin", "correct", "req-1");

            ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
            verify(userRepository).update(captor.capture());
            assertThat(captor.getValue().version())
                    .as("version written must follow the locked row (1+1), not the snapshot (0+1)").isEqualTo(2);
        }

        @Test
        @DisplayName("refuses the login when the account was disabled while the password was being verified")
        void refusesWhenDisabledMidLogin() {
            User snapshot = buildUser(0, null, UserStatus.ACTIVE);
            User locked = buildUser(0, null, UserStatus.DISABLED);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(snapshot));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(locked));

            assertThatThrownBy(() -> service.login("admin", "correct", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);

            verify(sessionService, never()).createSession(any());
            verify(userRepository, never()).update(any());
        }

        @Test
        @DisplayName("refuses the login when a fresh lock landed while the password was being verified")
        void refusesWhenLockedMidLogin() {
            User snapshot = buildUser(0, null, UserStatus.ACTIVE);
            User locked = buildUser(5, Instant.now().plus(Duration.ofHours(1)), UserStatus.LOCKED);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(snapshot));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(locked));

            assertThatThrownBy(() -> service.login("admin", "correct", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);

            verify(sessionService, never()).createSession(any());
        }

        @Test
        @DisplayName("writes the rehashed password through the same locked read")
        void writesRehashedPasswordThroughTheLockedRead() {
            byte[] upgraded = "upgraded".getBytes();
            User snapshot = buildActiveUser();
            User locked = buildActiveUser();
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(snapshot));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            when(passwordHasher.needsRehash(PASSWORD_HASH)).thenReturn(true);
            when(passwordHasher.hash("correct")).thenReturn(upgraded);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(locked));
            when(sessionService.createSession(any())).thenReturn(new SessionToken("sess", "csrf"));

            service.login("admin", "correct", "req-1");

            ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
            verify(userRepository).update(captor.capture());
            assertThat(captor.getValue().passwordHash()).isEqualTo(upgraded);
        }

        @Test
        @DisplayName("does not revert a password change that landed while the password was being verified")
        void doesNotRevertAPasswordChangeThatLandedMidLogin() {
            byte[] upgraded = "upgraded".getBytes();
            byte[] changedUnderUs = "changed-under-us".getBytes();
            User snapshot = buildActiveUser();
            // The user changed their password after we read the snapshot but before we
            // took the row lock: the rehash we computed against the OLD hash must not
            // overwrite the new one.
            User locked = new User(USER_ID, TENANT_ID, "admin", "Admin User", changedUnderUs, UserRole.SYSTEM_ADMIN,
                    UserStatus.ACTIVE, true, 0, null, null, 1, Instant.now(), Instant.now());
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(snapshot));
            when(passwordHasher.verify("correct", PASSWORD_HASH)).thenReturn(true);
            when(passwordHasher.needsRehash(PASSWORD_HASH)).thenReturn(true);
            when(passwordHasher.hash("correct")).thenReturn(upgraded);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(locked));
            when(sessionService.createSession(any())).thenReturn(new SessionToken("sess", "csrf"));

            service.login("admin", "correct", "req-1");

            ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
            verify(userRepository).update(captor.capture());
            assertThat(captor.getValue().passwordHash())
                    .as("the concurrent password change must survive the login that started before it")
                    .isEqualTo(changedUnderUs);
        }
    }

    /**
     * #1327: the lock-duration multiplier used to be computed as
     * {@code 1L << Math.max(0, newFailCount - loginMaxFailures)} and then passed
     * through {@code Math.min(multiplier, 1024)}. That cap did not protect the
     * shift itself: with the default {@code loginMaxFailures=5} the shift reaches
     * 63 at the 68th consecutive failure, and {@code 1L << 63} is
     * {@code Long.MIN_VALUE}. A negative multiplier survives {@code Math.min} and
     * makes {@code Duration.multipliedBy} throw. The counter keeps incrementing
     * while an account is locked ({@code rejectLocked} only forces
     * {@code passwordValid = false}; the {@code !passwordValid} branch still calls
     * {@code recordFailedLogin}), so the 68th unauthenticated wrong-password
     * request reaches this arithmetic. These tests pin the boundary on both sides
     * of the shift.
     */
    @Nested
    @DisplayName("Lockout multiplier boundary (#1327)")
    class LockoutMultiplierBoundary {

        @Test
        @DisplayName("lock duration is capped at loginLockBase x 1024 below the overflow point")
        void lockDurationIsCappedBelowOverflowPoint() {
            // 63rd failure → shift 58 → 2^58, already capped to 1024 minutes.
            User user = buildUser(62, Instant.now().minus(Duration.ofMinutes(1)), UserStatus.LOCKED);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

            service.recordFailedLogin(user, "req-1");

            ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
            verify(userRepository).update(captor.capture());
            User saved = captor.getValue();
            assertThat(saved.failedLoginCount()).isEqualTo(63);
            assertThat(saved.status()).isEqualTo(UserStatus.LOCKED);
            assertThat(saved.lockedUntil()).isAfter(Instant.now().plus(Duration.ofMinutes(1023)));
        }

        @Test
        @DisplayName("the 68th failure must cap the multiplier, not overflow to Long.MIN_VALUE")
        void recordFailedLoginCapsMultiplierAtOverflowPoint() {
            User user = buildUser(67, Instant.now().minus(Duration.ofMinutes(1)), UserStatus.LOCKED);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

            service.recordFailedLogin(user, "req-1");

            ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
            verify(userRepository).update(captor.capture());
            User saved = captor.getValue();
            assertThat(saved.failedLoginCount()).isEqualTo(68);
            assertThat(saved.status()).isEqualTo(UserStatus.LOCKED);
            assertThat(saved.lockedUntil()).isAfter(Instant.now().plus(Duration.ofMinutes(1023)));
        }

        @Test
        @DisplayName("a wrong password at the boundary is still a 401 AuthenticationException, not a 500")
        void loginStaysAClientErrorAtCounterBoundary() {
            User user = buildUser(67, Instant.now().minus(Duration.ofMinutes(1)), UserStatus.LOCKED);
            when(userRepository.findByTenantIdAndUsername(TENANT_ID, "admin")).thenReturn(Optional.of(user));
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> service.login("admin", "wrong", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);
        }

        @Test
        @DisplayName("the cap holds past the shift wrap point instead of collapsing to 1 minute")
        void lockDurationStaysCappedPastShiftWrapPoint() {
            // Shift 195: without the clamp this would be 1L << 195 == 1L, i.e. a 1-minute
            // lock — the lockout silently getting weaker the harder it is hammered.
            User user = buildUser(200, Instant.now().minus(Duration.ofMinutes(1)), UserStatus.LOCKED);
            when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));

            service.recordFailedLogin(user, "req-1");

            ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
            verify(userRepository).update(captor.capture());
            User saved = captor.getValue();
            assertThat(saved.failedLoginCount()).isEqualTo(201);
            assertThat(saved.status()).isEqualTo(UserStatus.LOCKED);
            assertThat(saved.lockedUntil()).isAfter(Instant.now().plus(Duration.ofMinutes(1023)));
        }
    }

    @Nested
    @DisplayName("Password change")
    class PasswordChange {
        @Test
        @DisplayName("should change password and revoke other sessions")
        void shouldChangePassword() {
            User user = buildActiveUser();
            UUID sessionId = UUID.randomUUID();
            when(passwordHasher.verify("old", PASSWORD_HASH)).thenReturn(true);
            when(passwordHasher.hash("NewPass1!")).thenReturn("new-hash".getBytes());

            service.changePassword(user, sessionId, "old", "NewPass1!", "req-1");

            verify(userRepository).update(any());
            verify(sessionService).revokeOtherSessions(USER_ID, sessionId);
        }

        @Test
        @DisplayName("should reject incorrect current password")
        void shouldRejectWrongCurrentPassword() {
            User user = buildActiveUser();
            when(passwordHasher.verify("wrong", PASSWORD_HASH)).thenReturn(false);

            assertThatThrownBy(() -> service.changePassword(user, UUID.randomUUID(), "wrong", "NewPass1!", "req-1"))
                    .isInstanceOf(AuthenticationException.class);
        }

        @Test
        @DisplayName("should reject too-short password")
        void shouldRejectShortPassword() {
            User user = buildActiveUser();
            when(passwordHasher.verify("old", PASSWORD_HASH)).thenReturn(true);

            assertThatThrownBy(() -> service.changePassword(user, UUID.randomUUID(), "old", "short", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.PASSWORD_TOO_SHORT);
        }

        @Test
        @DisplayName("should reject common password")
        void shouldRejectCommonPassword() {
            User user = buildActiveUser();
            when(passwordHasher.verify("old", PASSWORD_HASH)).thenReturn(true);

            // "Password1" passes uppercase+lowercase+digit policy but is a common password
            assertThatThrownBy(() -> service.changePassword(user, UUID.randomUUID(), "old", "Password1", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.PASSWORD_TOO_COMMON);
        }
    }

    @Nested
    @DisplayName("Bootstrap")
    class BootstrapTest {

        Path tempSecretFile;
        static final String BOOTSTRAP_SECRET = "test-bootstrap-secret-with-min-length-16";

        @BeforeEach
        void setUpBootstrap() throws IOException {
            tempSecretFile = Files.createTempFile("bootstrap-secret", ".txt");
            Files.writeString(tempSecretFile, BOOTSTRAP_SECRET);
            authProperties.setBootstrapSecretFile(tempSecretFile.toAbsolutePath().toString());
        }

        @Test
        @DisplayName("should create admin when no users exist and secret matches")
        void shouldBootstrapWhenEmpty() {
            when(userRepository.countByTenantId(TENANT_ID)).thenReturn(0);
            byte[] hash = "temp-hash".getBytes();
            when(passwordHasher.hash(anyString())).thenReturn(hash);
            SessionToken tokens = new SessionToken("sess", "csrf");
            when(sessionService.createSession(any())).thenReturn(tokens);

            var result = service.bootstrap(BOOTSTRAP_SECRET, "admin", "Administrator", "req-1");

            assertThat(result).isNotNull();
            assertThat(result.user().username()).isEqualTo("admin");
            assertThat(result.temporaryPassword()).isNotEmpty();
            assertThat(result.tokens()).isEqualTo(tokens);
            verify(userRepository).lockTenantForBootstrap(TENANT_ID);
            verify(userRepository).insert(any());
        }

        @Test
        @DisplayName("should reject bootstrap when users already exist")
        void shouldRejectWhenUsersExist() {
            // After lock, count > 0 → reject
            when(userRepository.countByTenantId(TENANT_ID)).thenReturn(1);

            assertThatThrownBy(() -> service.bootstrap(BOOTSTRAP_SECRET, "admin", "Administrator", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessageContaining("Bootstrap unavailable");
        }

        @Test
        @DisplayName("should reject bootstrap with wrong secret")
        void shouldRejectWithWrongSecret() {
            when(userRepository.countByTenantId(TENANT_ID)).thenReturn(0);

            assertThatThrownBy(() -> service.bootstrap("not-the-correct-secret-abc", "admin", "Administrator", "req-1"))
                    .isInstanceOf(AuthenticationException.class).hasMessage(AuthenticationService.LOGIN_FAILED);
        }

        @Test
        @DisplayName("should create user with SYSTEM_ADMIN role")
        void shouldCreateSystemAdmin() {
            when(userRepository.countByTenantId(TENANT_ID)).thenReturn(0);
            byte[] hash = "temp-hash".getBytes();
            when(passwordHasher.hash(anyString())).thenReturn(hash);
            when(sessionService.createSession(any())).thenReturn(new SessionToken("sess", "csrf"));

            var result = service.bootstrap(BOOTSTRAP_SECRET, "admin", "Administrator", "req-1");

            assertThat(result.user().role()).isEqualTo(UserRole.SYSTEM_ADMIN);
            assertThat(result.user().mustChangePassword()).isTrue();
            assertThat(result.user().status()).isEqualTo(UserStatus.ACTIVE);
        }
    }

    @Nested
    @DisplayName("Logout")
    class LogoutTest {
        @Test
        @DisplayName("should revoke session on logout")
        void shouldRevokeSession() {
            User user = buildActiveUser();
            UUID sessionId = UUID.randomUUID();
            service.logout(user, sessionId, "req-1");
            verify(sessionService).revokeSession(sessionId);
        }
    }

    private User buildActiveUser() {
        return buildUser(0, null, UserStatus.ACTIVE);
    }

    private User buildUser(int failedCount, Instant lockedUntil, UserStatus status) {
        return buildUserWithVersion(failedCount, lockedUntil, status, 0);
    }

    private User buildUserWithVersion(int failedCount, Instant lockedUntil, UserStatus status, long version) {
        return new User(USER_ID, TENANT_ID, "admin", "Admin User", PASSWORD_HASH, UserRole.SYSTEM_ADMIN, status, true,
                failedCount, lockedUntil, null, version, Instant.now(), Instant.now());
    }
}
