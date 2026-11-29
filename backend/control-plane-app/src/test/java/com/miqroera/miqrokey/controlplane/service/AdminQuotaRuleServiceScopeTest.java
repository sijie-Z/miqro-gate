package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.dto.UpsertQuotaRuleRequest;
import com.miqroera.miqrokey.domain.model.QuotaAction;
import com.miqroera.miqrokey.domain.model.QuotaMetric;
import com.miqroera.miqrokey.domain.model.QuotaPeriod;
import com.miqroera.miqrokey.domain.model.QuotaRuleStatus;
import com.miqroera.miqrokey.domain.model.QuotaScopeType;
import com.miqroera.miqrokey.domain.model.VirtualKey;
import com.miqroera.miqrokey.domain.repository.ProjectRepository;
import com.miqroera.miqrokey.domain.repository.QuotaRuleRepository;
import com.miqroera.miqrokey.domain.repository.UserRepository;
import com.miqroera.miqrokey.domain.repository.VirtualKeyRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * VIRTUAL_KEY scope validation (ADR-0029 §4 step 2): a key must exist in the
 * caller's tenant. The same predicate as USER/PROJECT — a foreign tenant's key
 * id is indistinguishable from a missing one (uniform 404, no enumeration).
 */
@DisplayName("VIRTUAL_KEY quota scope validation")
class AdminQuotaRuleServiceScopeTest {

    private static final UUID TENANT = UUID.fromString("1e000000-0000-4000-8000-00000000e085");
    private static final UUID OTHER_TENANT = UUID.fromString("1e000000-0000-4000-8000-00000000e086");
    private static final UUID ADMIN = UUID.fromString("1e000000-0000-4000-8000-00000000a085");

    private final QuotaRuleRepository rules = mock(QuotaRuleRepository.class);
    private final VirtualKeyRepository virtualKeys = mock(VirtualKeyRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final AdminQuotaRuleService service = new AdminQuotaRuleService(rules, mock(UserRepository.class),
            mock(ProjectRepository.class), virtualKeys, mock(QuotaWatermarks.class), audit,
            mock(NamedParameterJdbcTemplate.class));

    @Test
    @DisplayName("a key from another tenant is rejected as SCOPE_NOT_FOUND (no rule write, no audit)")
    void foreignTenantKeyIsRejected() {
        UUID keyId = UUID.randomUUID();
        VirtualKey key = mock(VirtualKey.class);
        when(key.tenantId()).thenReturn(OTHER_TENANT);
        when(virtualKeys.findById(keyId)).thenReturn(Optional.of(key));

        assertThatThrownBy(() -> service.put(TENANT, ADMIN, request(keyId), "adr0029-cross-tenant"))
                .isInstanceOf(ApiException.class).satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(api.getCode()).isEqualTo("SCOPE_NOT_FOUND");
                });
        verifyNoInteractions(rules, audit);
    }

    @Test
    @DisplayName("a missing key id is rejected as SCOPE_NOT_FOUND")
    void missingKeyIsRejected() {
        UUID keyId = UUID.randomUUID();
        when(virtualKeys.findById(keyId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.put(TENANT, ADMIN, request(keyId), "adr0029-missing-key"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("SCOPE_NOT_FOUND"));
        verifyNoInteractions(rules, audit);
    }

    private static UpsertQuotaRuleRequest request(UUID keyId) {
        return new UpsertQuotaRuleRequest(QuotaScopeType.VIRTUAL_KEY, keyId, QuotaMetric.TOKENS, QuotaPeriod.DAILY,
                500L, 80, QuotaRuleStatus.ACTIVE, QuotaAction.REJECT);
    }
}
