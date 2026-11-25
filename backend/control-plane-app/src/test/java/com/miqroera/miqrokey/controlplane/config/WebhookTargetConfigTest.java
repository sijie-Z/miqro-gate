package com.miqroera.miqrokey.controlplane.config;

import com.miqroera.miqrokey.domain.security.UpstreamTargetValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The webhook SSRF gate must not be the provider-client gate.
 *
 * <p>
 * They used to be one bean built from
 * {@code miqrokey.control.provider-client.allowed-cidrs}. That knob exists so
 * an operator can point the control plane at a local/intranet <em>provider</em>
 * gateway; sharing it meant widening provider reach quietly also let every
 * tenant's webhook target be a plain-http loopback or the cloud metadata
 * address.
 * </p>
 *
 * <p>
 * Constructed directly rather than through a Spring context: the point is the
 * two <em>instances</em> carry separate allowlists, which is a property of how
 * the beans are built, not of the wiring graph.
 * </p>
 */
@DisplayName("Webhook and provider-client SSRF gates are independent")
class WebhookTargetConfigTest {

    @Test
    @DisplayName("a wide provider allowlist still leaves the webhook gate at public-only")
    void providerAllowlistDoesNotWidenWebhook() {
        // Simulate an operator allowlisting loopback/intranet for PROVIDER traffic.
        ProviderClientProperties providerProps = new ProviderClientProperties();
        providerProps.setAllowedCidrs(List.of("127.0.0.0/8", "10.0.0.0/8", "169.254.0.0/16"));
        UpstreamTargetValidator providerGate = new ProviderClientConfig().controlPlaneTargetValidator(providerProps);

        // The webhook gate is built from its OWN allowlist, which defaults to empty.
        WebhookTargetConfig webhookConfig = new WebhookTargetConfig();
        UpstreamTargetValidator webhookGate = webhookConfig.webhookTargetValidator();

        assertThat(webhookGate).isNotSameAs(providerGate);

        // The provider gate accepted loopback (the operator allowlisted it on purpose).
        assertThat(providerGate.validateAndResolve("https://127.0.0.1/hook").allowed())
                .describedAs("provider gate honouring its configured allowlist").isTrue();

        // The webhook gate refused the same URL. Before the split these were the same
        // object built from the provider allowlist, so this assertion could not hold.
        assertThat(webhookGate.validateAndResolve("https://127.0.0.1/hook").allowed())
                .describedAs("loopback must stay blocked for webhooks even when providers may reach it").isFalse();
        // And the metadata address stays blocked too.
        assertThat(webhookGate.validateAndResolve("http://169.254.169.254/latest/meta-data/").allowed()).isFalse();
    }

    @Test
    @DisplayName("the webhook gate still honours its own allowlist when set")
    void webhookAllowlistIsHonoured() {
        WebhookTargetConfig config = new WebhookTargetConfig();
        config.setAllowedCidrs(List.of("127.0.0.0/8"));

        assertThat(config.webhookTargetValidator().validateAndResolve("https://127.0.0.1/hook").allowed())
                .describedAs("an operator can still opt a webhook into loopback via the webhook-specific key").isTrue();
    }
}
