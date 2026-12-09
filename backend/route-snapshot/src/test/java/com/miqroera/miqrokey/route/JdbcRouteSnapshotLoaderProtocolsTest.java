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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The loader reads {@code provider_products.supported_wire_protocols} into the
 * snapshot. An absent/unreadable declaration must never fail the snapshot (or
 * turn into a deny-all): it becomes an empty set, which the gateway reads as
 * "unknown, allow" — the column defaults to {@code '[]'} for products created
 * before the runtime check existed.
 */
@DisplayName("Route snapshot product wire protocol loading")
class JdbcRouteSnapshotLoaderProtocolsTest {

    private static final UUID PRODUCT_ID = UUID.randomUUID();
    private static final UUID PROVIDER_ID = UUID.randomUUID();

    @Test
    @DisplayName("declared protocol families are exposed to the gateway as a set")
    void declaredProtocolsAreLoaded() throws Exception {
        RouteSnapshot snapshot = loadWithProtocolsJson("[\"OPENAI_COMPATIBLE\", \"ANTHROPIC_MESSAGES\"]");

        assertThat(snapshot.productProtocols(PRODUCT_ID)).containsExactlyInAnyOrder("OPENAI_COMPATIBLE",
                "ANTHROPIC_MESSAGES");
    }

    @Test
    @DisplayName("null and empty declarations become an empty set")
    void emptyDeclarationsBecomeEmptySet() throws Exception {
        assertThat(loadWithProtocolsJson(null).productProtocols(PRODUCT_ID)).isEmpty();
        assertThat(loadWithProtocolsJson("[]").productProtocols(PRODUCT_ID)).isEmpty();
    }

    @Test
    @DisplayName("an unreadable declaration is treated as undeclared instead of failing the snapshot")
    void unreadableDeclarationBecomesEmptySet() throws Exception {
        assertThat(loadWithProtocolsJson("{\"not\":\"an array\"}").productProtocols(PRODUCT_ID)).isEmpty();
    }

    private static RouteSnapshot loadWithProtocolsJson(String protocolsJson) throws Exception {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ResultSet row = mock(ResultSet.class);
        when(row.getObject("id")).thenReturn(PRODUCT_ID);
        when(row.getString("product_code")).thenReturn("test-product");
        when(row.getObject("provider_id")).thenReturn(PROVIDER_ID);
        when(row.getString("supported_wire_protocols")).thenReturn(protocolsJson);
        doAnswer((Answer<Void>) invocation -> {
            String sql = invocation.getArgument(0);
            RowCallbackHandler handler = invocation.getArgument(1);
            if (sql.contains("supported_wire_protocols")) {
                handler.processRow(row);
            }
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class));

        return new JdbcRouteSnapshotLoader(jdbc, new ObjectMapper()).load(1L, Instant.EPOCH);
    }
}
