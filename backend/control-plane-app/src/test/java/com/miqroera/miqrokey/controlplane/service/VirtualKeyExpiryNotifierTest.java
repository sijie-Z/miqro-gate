package com.miqroera.miqrokey.controlplane.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The notifier's two decisions: which keys are "expiring", and whether it stays
 * inert when no rule of its type exists.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("VirtualKeyExpiryNotifier")
class VirtualKeyExpiryNotifierTest {

    private static final UUID TENANT = UUID.randomUUID();

    @Mock
    private NamedParameterJdbcTemplate jdbc;
    @Mock
    private AlertEventDispatcher dispatcher;

    private VirtualKeyExpiryNotifier notifier;

    @BeforeEach
    void setUp() {
        notifier = new VirtualKeyExpiryNotifier(jdbc, dispatcher);
    }

    @Test
    @DisplayName("stays inert when no VIRTUAL_KEY_EXPIRING rule exists")
    void inertWithoutAnEnabledRule() {
        lenient().when(jdbc.queryForList(anyString(), any(MapSqlParameterSource.class), eq(UUID.class)))
                .thenReturn(List.of());

        notifier.checkNow();

        // Opt-in by construction: no rule means no scan, no events.
        verify(dispatcher, never()).notifyVirtualKeyExpiring(any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("reports keys still in use whose expiry falls inside the look-ahead window")
    void reportsKeysInsideTheWindow() throws Exception {
        UUID keyId = UUID.randomUUID();
        Instant expiresAt = Instant.now().plus(3, ChronoUnit.DAYS);
        when(jdbc.queryForList(anyString(), any(MapSqlParameterSource.class), eq(UUID.class)))
                .thenReturn(List.of(TENANT));
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            RowMapper<Object> mapper = inv.getArgument(2);
            var rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
            org.mockito.Mockito.when(rs.getObject("id")).thenReturn(keyId);
            org.mockito.Mockito.when(rs.getString("name")).thenReturn("ci-key");
            org.mockito.Mockito.when(rs.getTimestamp("expires_at")).thenReturn(java.sql.Timestamp.from(expiresAt));
            return List.of(mapper.mapRow(rs, 0));
        }).when(jdbc).query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class));

        notifier.checkNow();

        verify(dispatcher).notifyVirtualKeyExpiring(eq(TENANT), eq(keyId.toString()), eq("ci-key"), eq(expiresAt));
    }

    private static <T> org.mockito.stubbing.OngoingStubbing<T> when(T methodCall) {
        return org.mockito.Mockito.when(methodCall);
    }
}
