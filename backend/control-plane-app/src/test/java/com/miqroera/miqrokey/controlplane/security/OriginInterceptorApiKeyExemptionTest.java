package com.miqroera.miqrokey.controlplane.security;

import com.miqroera.miqrokey.controlplane.config.AuthProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * In production the Origin check is what stands in for CSRF on a browser
 * session. It must not also stand in front of machine clients: a request
 * authenticated by an admin API key carries a bearer digest and no cookie, and
 * scripted callers on the open admin surface send no {@code Origin} at all.
 * Rejecting those made every scripted write fail with 403 in production — the
 * surface's whole reason to exist.
 */
@DisplayName("OriginInterceptor machine-surface exemption")
class OriginInterceptorApiKeyExemptionTest {

    private OriginInterceptor interceptor;

    @BeforeEach
    void setUp() {
        AuthProperties props = new AuthProperties();
        props.setProduction(true);
        interceptor = new OriginInterceptor(props);
    }

    private static MockHttpServletRequest post(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setRequestURI(path);
        request.setServletPath(path);
        return request;
    }

    @Test
    @DisplayName("an API-key call on the open admin surface needs no Origin header")
    void apiKeyCallWithoutOriginPasses() throws Exception {
        MockHttpServletRequest request = post("/api/v1/admin-api/alert-rules");
        request.setAttribute(AdminApiKeyAuthFilter.KEY_ATTR, "some-key");

        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), new Object())).isTrue();
    }

    @Test
    @DisplayName("a browser session on the same path still needs Origin")
    void sessionCallWithoutOriginStillRejected() throws Exception {
        // No KEY_ATTR: this is a cookie-authenticated call, and CSRF protection
        // depends on the Origin check firing.
        MockHttpServletRequest request = post("/api/v1/admin-api/alert-rules");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("the exemption is scoped to the open admin surface, not the whole API")
    void cookieSurfaceWithoutOriginStillRejected() throws Exception {
        MockHttpServletRequest request = post("/api/v1/admin/virtual-keys");
        request.setAttribute(AdminApiKeyAuthFilter.KEY_ATTR, "some-key");
        MockHttpServletResponse response = new MockHttpServletResponse();

        // A key attribute on a non-open path must not waive the Origin check.
        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
    }
}
