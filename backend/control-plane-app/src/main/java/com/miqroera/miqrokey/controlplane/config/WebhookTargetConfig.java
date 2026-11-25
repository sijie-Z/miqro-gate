package com.miqroera.miqrokey.controlplane.config;

import com.miqroera.miqrokey.domain.security.UpstreamTargetValidator;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * The SSRF gate for tenant-configured webhook endpoints, kept separate from the
 * provider-client gate.
 *
 * <p>
 * The two used to share one {@code UpstreamTargetValidator} bean built from
 * {@code miqrokey.control.provider-client.allowed-cidrs}. That setting exists
 * so an operator can point the control plane at a locally hosted or intranet
 * provider gateway — a deliberate, single-purpose trust decision about
 * <em>provider</em> traffic. Sharing it meant the same setting silently waived
 * the private-address and https checks for <b>every tenant's</b> webhook URL as
 * well, including plain-http {@code localhost} and the cloud metadata address.
 * A webhook target is admin-configured but tenant-visible data, so it keeps its
 * own allowlist and its own defaults: public https only, unchanged.
 * </p>
 */
@Configuration
@ConfigurationProperties(prefix = "miqrokey.control.webhook")
public class WebhookTargetConfig {

    /**
     * Additional CIDRs a webhook target may reach besides public addresses. Default
     * empty = public https only. Separate from
     * {@code miqrokey.control.provider-client.allowed-cidrs} on purpose — widening
     * provider reach must not widen webhook reach.
     */
    private List<String> allowedCidrs = List.of();

    @Bean
    public UpstreamTargetValidator webhookTargetValidator() {
        return new UpstreamTargetValidator(allowedCidrs);
    }

    public List<String> getAllowedCidrs() {
        return allowedCidrs;
    }

    public void setAllowedCidrs(List<String> allowedCidrs) {
        this.allowedCidrs = allowedCidrs == null ? List.of() : List.copyOf(allowedCidrs);
    }
}
