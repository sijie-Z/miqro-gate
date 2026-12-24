package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for ADR-0031 D6 {@link McpResponseCache}: verifies default-OFF
 * safety, {@code tools/list} session-scoped caching, admin-attested read-only
 * {@code tools/call} canonical-params caching, JSON-RPC {@code id} rewriting,
 * error/SSE/notification bypass, and tenant/service isolation.
 */
@DisplayName("McpResponseCache (ADR-0031 D6)")
class McpResponseCacheTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final UUID tenantA = UUID.randomUUID();
    private final UUID tenantB = UUID.randomUUID();
    private final UUID serviceA = UUID.randomUUID();

    @Test
    void disabledByDefaultReturnsNullPlanAndNeverCaches() {
        McpResponseCache cache = new McpResponseCache(false, Duration.ofSeconds(30), DataSize.ofMegabytes(1),
                DataSize.ofKilobytes(64), mapper, new SimpleMeterRegistry());
        JsonNode req = mapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                """);
        assertThat(cache.isEnabled()).isFalse();
        assertThat(cache.plan(tenantA, serviceA, "s1", req, "tools/list", null, null)).isNull();
    }

    @Test
    void cachesReadOnlyToolCallAndRewritesJsonRpcIdAcrossCanonicalParams() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        McpResponseCache cache = new McpResponseCache(true, Duration.ofSeconds(30), DataSize.ofMegabytes(1),
                DataSize.ofKilobytes(64), mapper, registry);
        RouteSnapshot.McpToolRecord readOnly = new RouteSnapshot.McpToolRecord("get_doc", "ENABLED", null, Set.of(),
                "GET", null, true, 60);
        RouteSnapshot.McpToolRecord writeTool = new RouteSnapshot.McpToolRecord("delete_doc", "ENABLED", null, Set.of(),
                "DELETE", null, false, 0);

        JsonNode req1 = mapper.readTree("""
                {"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"get_doc","arguments":{"b":2,"a":1}}}
                """);
        JsonNode req2 = mapper.readTree(
                """
                        {"jsonrpc":"2.0","id":"req-99","method":"tools/call","params":{"arguments":{"a":1,"b":2},"name":"get_doc"}}
                        """);
        JsonNode writeReq = mapper.readTree("""
                {"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"delete_doc","arguments":{"id":"x"}}}
                """);

        assertThat(cache.plan(tenantA, serviceA, "s1", writeReq, "tools/call", "delete_doc", writeTool)).isNull();

        McpResponseCache.LookupPlan plan1 = cache.plan(tenantA, serviceA, "s1", req1, "tools/call", "get_doc",
                readOnly);
        assertThat(plan1).isNotNull();
        assertThat(cache.get(plan1)).isNull();

        byte[] reply = """
                {"jsonrpc":"2.0","id":10,"result":{"content":[{"type":"text","text":"ok"}]}}
                """.getBytes(StandardCharsets.UTF_8);
        cache.putIfCacheable(plan1, 200, MediaType.APPLICATION_JSON, reply);

        // Tenant isolation: same tool/params under another tenant must miss.
        McpResponseCache.LookupPlan otherTenantPlan = cache.plan(tenantB, serviceA, "s1", req2, "tools/call", "get_doc",
                readOnly);
        assertThat(cache.get(otherTenantPlan)).isNull();

        // Same tenant, reordered JSON keys, different caller id -> hit with rewritten
        // id.
        McpResponseCache.LookupPlan plan2 = cache.plan(tenantA, serviceA, "s1", req2, "tools/call", "get_doc",
                readOnly);
        byte[] hit = cache.get(plan2);
        assertThat(hit).isNotNull();
        JsonNode parsedHit = mapper.readTree(hit);
        assertThat(parsedHit.get("id").asText()).isEqualTo("req-99");
        assertThat(parsedHit.path("result").path("content").get(0).path("text").asText()).isEqualTo("ok");

        assertThat(registry.counter("miqrokey.mcp.cache.requests", "kind", "tools_call", "result", "hit").count())
                .isEqualTo(1.0);
    }

    @Test
    void bypassesErrorsIsErrorSseAndNotifications() {
        McpResponseCache cache = new McpResponseCache(true, Duration.ofSeconds(30), DataSize.ofMegabytes(1),
                DataSize.ofKilobytes(64), mapper, new SimpleMeterRegistry());
        JsonNode listReq = mapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                """);
        JsonNode notification = mapper.readTree("""
                {"jsonrpc":"2.0","method":"tools/list","params":{}}
                """);
        assertThat(cache.plan(tenantA, serviceA, "s1", notification, "tools/list", null, null)).isNull();

        McpResponseCache.LookupPlan plan = cache.plan(tenantA, serviceA, "s1", listReq, "tools/list", null, null);
        // JSON-RPC error object
        cache.putIfCacheable(plan, 200, MediaType.APPLICATION_JSON,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32000,\"message\":\"fail\"}}"
                        .getBytes(StandardCharsets.UTF_8));
        // MCP result.isError == true
        cache.putIfCacheable(plan, 200, MediaType.APPLICATION_JSON,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"isError\":true,\"content\":[]}}"
                        .getBytes(StandardCharsets.UTF_8));
        // SSE stream
        cache.putIfCacheable(plan, 200, MediaType.TEXT_EVENT_STREAM,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[]}}".getBytes(StandardCharsets.UTF_8));

        assertThat(cache.get(plan)).isNull();

        // Session isolation for tools/list
        cache.putIfCacheable(plan, 200, MediaType.APPLICATION_JSON,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[{\"name\":\"a\"}]}}"
                        .getBytes(StandardCharsets.UTF_8));
        McpResponseCache.LookupPlan otherSession = cache.plan(tenantA, serviceA, "s2", listReq, "tools/list", null,
                null);
        assertThat(cache.get(otherSession)).isNull();
        assertThat(cache.get(plan)).isNotNull();
    }
}
