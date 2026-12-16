package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import com.miqroera.miqrokey.gateway.vkey.AuthContext;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CacheEligibility")
class CacheEligibilityTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private AuthContext contextWithPolicy(String policy) {
        GatewayTestKeys.KeyFixture base = GatewayTestKeys.DEFAULT_KEY;
        RouteSnapshot.KeyRecord rec = base.keyRecord(GatewayTestKeys.TENANT_ID);
        RouteSnapshot.KeyRecord updated = new RouteSnapshot.KeyRecord(rec.keyId(), rec.tenantId(), rec.userId(),
                rec.publicKeyId(), rec.secretDigest(), policy, rec.purpose(), rec.grantId(), rec.expiresAt(),
                rec.cacheInjectionPolicy());
        return new AuthContext(updated, base.bindingRecord(), Set.copyOf(base.models()),
                GatewayTestKeys.snapshot("http://mock.example", base));
    }

    private JsonNode tree(String json) {
        return mapper.readTree(json);
    }

    private static byte[] bytes(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("DISABLED never caches even with opt-in header")
    void disabledNeverCaches() {
        AuthContext ctx = contextWithPolicy(CacheEligibility.POLICY_DISABLED);
        String body = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        assertThat(CacheEligibility.isCacheable(ctx, "1", bytes(body), false, tree(body))).isFalse();
    }

    @Test
    @DisplayName("ENABLED keeps ADR-0009 contract: requires header=1 and no tools")
    void enabledRequiresHeaderAndNoTools() {
        AuthContext ctx = contextWithPolicy(CacheEligibility.POLICY_ENABLED);
        String body = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        assertThat(CacheEligibility.isCacheable(ctx, "1", bytes(body), false, tree(body))).isTrue();
        assertThat(CacheEligibility.isCacheable(ctx, null, bytes(body), false, tree(body))).isFalse();
        assertThat(CacheEligibility.isCacheable(ctx, "1", bytes(body), true, tree(body))).isFalse();
        assertThat(CacheEligibility.isCacheable(ctx, "1", new byte[0], false, null)).isFalse();
    }

    @Test
    @DisplayName("POLICY_EXACT_WITH_TOOLS caches headerless deterministic requests with tools and honors opt-out")
    void exactWithToolsRules() {
        AuthContext ctx = contextWithPolicy(CacheEligibility.POLICY_EXACT_WITH_TOOLS);
        String deterministic = "{\"model\":\"m\",\"tools\":[{\"type\":\"function\"}],\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        String zeroTemp = "{\"model\":\"m\",\"temperature\":0.0,\"tools\":[],\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        String geminiZero = "{\"generationConfig\":{\"temperature\":0},\"tools\":[],\"contents\":[]}";
        String warmTemp = "{\"model\":\"m\",\"temperature\":0.7,\"tools\":[],\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        String warmWithSeed = "{\"model\":\"m\",\"temperature\":0.7,\"seed\":42,\"tools\":[],\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        assertThat(CacheEligibility.isCacheable(ctx, null, bytes(deterministic), true, tree(deterministic))).isTrue();
        assertThat(CacheEligibility.isCacheable(ctx, null, bytes(zeroTemp), true, tree(zeroTemp))).isTrue();
        assertThat(CacheEligibility.isCacheable(ctx, null, bytes(geminiZero), true, tree(geminiZero))).isTrue();
        assertThat(CacheEligibility.isCacheable(ctx, "0", bytes(deterministic), true, tree(deterministic))).isFalse();
        assertThat(CacheEligibility.isCacheable(ctx, null, bytes(warmTemp), true, tree(warmTemp))).isFalse();
        assertThat(CacheEligibility.isCacheable(ctx, null, bytes(warmWithSeed), true, tree(warmWithSeed))).isTrue();
        assertThat(CacheEligibility.isCacheable(ctx, null, "not-json".getBytes(StandardCharsets.UTF_8), false, null))
                .isFalse();
    }
}
