package com.miqroera.miqrokey.route;

import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Quota scope dispatch is three-way and fails closed (ADR-0029 §4 step 3): an
 * unknown {@code scope_type} must be skipped, never fall into the projects map.
 *
 * <p>
 * The schema CHECK currently makes such a row impossible, but the fallback is
 * exactly what turns a future enum widening (or a rolled-back application
 * version) into a cross-scope block: a UUID key id would be read as a project
 * id. The loader's default branch is therefore tested directly rather than
 * assumed.
 * </p>
 */
@DisplayName("Route snapshot quota scope dispatch fails closed")
class JdbcRouteSnapshotLoaderQuotaScopeTest {

    @Test
    @DisplayName("an unknown scope_type is skipped and does not land in users/projects/keys")
    void unknownScopeTypeIsSkipped() throws Exception {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        UUID scopeId = UUID.randomUUID();
        OffsetDateTime windowEnd = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1);
        ResultSet row = mock(ResultSet.class);
        when(row.getString("scope_type")).thenReturn("TEAM");
        when(row.getObject("scope_id")).thenReturn(scopeId);
        when(row.getObject("window_end", OffsetDateTime.class)).thenReturn(windowEnd);
        doAnswer((Answer<Void>) invocation -> {
            String sql = invocation.getArgument(0);
            RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("FROM quota_enforcement")) {
                handler.processRow(row);
            }
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class));

        RouteSnapshot snapshot = new JdbcRouteSnapshotLoader(jdbc, new ObjectMapper()).load(1L, Instant.now());

        assertThat(snapshot.quotaBlockedUserUntil(scopeId)).isNull();
        assertThat(snapshot.quotaBlockedProjectUntil(scopeId)).isNull();
        assertThat(snapshot.quotaBlockedKeyUntil(scopeId)).isNull();
    }
}
