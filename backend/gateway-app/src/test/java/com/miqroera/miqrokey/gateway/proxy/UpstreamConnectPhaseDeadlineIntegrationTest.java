package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.domain.security.UpstreamTargetValidator;
import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicFixtures;
import io.netty.channel.ChannelOption;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetSocketAddressResolver;
import io.netty.resolver.NameResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.scheduler.Scheduler;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1448: the first-byte deadline has to cover the connect phase.
 *
 * <p>
 * {@code MIQROKEY_UPSTREAM_FIRST_BYTE_TIMEOUT} used to be armed only as
 * reactor-netty's {@code responseTimeout} ({@code ProxyConfig}), which starts
 * counting when the request is written — a blackholed upstream never got that
 * far, so the deadline stayed silent and the client waited the connect phase
 * out at whatever magnitude the transport happens to produce (measured on the
 * demo stack: 12 × connect-timeout = 120.15s, scaled by the resolved-address
 * count and the pre-#1447 retry rounds; #1447 removed the retry round but the
 * per-address multiplication within one round stayed). The branch's judgment
 * experiment confirmed the controller-level overall cap does cover the connect
 * phase — but by default it is PT10M, not a short deadline.
 * </p>
 *
 * <p>
 * The fix arms a controller-level first-byte deadline around the whole
 * connect-and-head phase: one timer, started with the first connection attempt
 * (credential decrypt, DNS and SSRF validation included), disarmed when the
 * upstream response head arrives. It is not reset by the at-most-once retry nor
 * by the address rotation inside one round, so the wait no longer scales with
 * either. Firing is a {@code java.util.concurrent.TimeoutException}, which the
 * existing typed clause (added for #1375) maps to the 502
 * {@code upstream_unavailable} envelope; the lifecycle record keeps classifying
 * the terminal status as {@code TIMEOUT_BEFORE_FIRST_BYTE}.
 * </p>
 *
 * <p>
 * The blackhole is expressed as a test-wired WebClient whose resolver stalls on
 * the bounded scheduler before answering (the connect phase of the issue,
 * reproduced deterministically and offline): the upstream is an ordinary
 * listening stub, but resolution takes longer than the whole first-byte
 * deadline, so only a deadline that covers the connect phase can end the
 * request inside the assertion window. Without the fix nothing bounds the
 * resolve+connect stretch except the PT60S overall cap and the test client's
 * own timeout, so the test fails on both the elapsed bound and the envelope.
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=false", "miqrokey.crypto.enabled=false",
        "spring.main.web-application-type=reactive", "miqrokey.gateway.upstream.connect-timeout=PT30S",
        "miqrokey.gateway.upstream.first-byte-timeout=PT2S", "miqrokey.gateway.upstream.response-timeout=PT60S",
        "miqrokey.gateway.upstream.stream-idle-timeout=PT60S"})
@AutoConfigureWebTestClient(timeout = "15s")
@Import({GatewayAuthTestConfig.class, UpstreamConnectPhaseDeadlineIntegrationTest.BlackholeWiring.class})
@DisplayName("First-byte deadline covers the connect phase (#1448)")
class UpstreamConnectPhaseDeadlineIntegrationTest {

    /** How long the stalled resolver holds each resolve before answering. */
    private static final Duration RESOLVE_STALL = Duration.ofSeconds(6);

    /** The configured first-byte deadline the fix must enforce. */
    private static final Duration FIRST_BYTE_DEADLINE = Duration.ofSeconds(2);

    private static final RawUpstreamStub upstream = startUpstream();

    private static RawUpstreamStub startUpstream() {
        try {
            return new RawUpstreamStub();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @AfterAll
    static void stopUpstream() {
        upstream.close();
    }

    @Autowired
    private WebTestClient webTestClient;

    @DynamicPropertySource
    static void configureUpstream(DynamicPropertyRegistry registry) {
        registry.add("miqrokey.gateway.upstream.url", upstream::baseUrl);
    }

    @Test
    @DisplayName("blackholed connect phase: the client gets the 502 envelope inside the first-byte deadline")
    void blackholedUpstreamAnswersInsideTheFirstByteDeadline() {
        upstream.respondWith("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n",
                AnthropicFixtures.RESPONSE_BASIC);
        upstream.holdOpen(15_000L);

        long startedAtNanos = System.nanoTime();

        EntityExchangeResult<byte[]> result = webTestClient.post().uri("/v1/messages")
                .bodyValue(AnthropicFixtures.REQUEST_NON_STREAMING).exchange().expectStatus().isEqualTo(502)
                .expectBody().returnResult();

        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAtNanos);
        String body = result.getResponseBody() == null
                ? "<empty>"
                : new String(result.getResponseBody(), StandardCharsets.UTF_8);
        System.out.println("[PH1448-TEST] connect-phase-deadline elapsed=" + elapsed + " status=" + result.getStatus()
                + " body=[" + body + "]");

        assertThat(elapsed).as("the first-byte deadline, not the stalled connect phase, ends the wait")
                .isLessThan(RESOLVE_STALL);
        assertThat(result.getResponseHeaders().getContentType()).hasToString("application/json");
        assertThat(body).as("a gateway-side deadline maps like its transport siblings, not a container 500")
                .contains("\"type\":\"error\"").contains("upstream_unavailable");
        assertThat(result.getResponseHeaders().getFirst("x-miqrokey-request-id"))
                .as("the envelope carries the request id the logs use").isNotBlank();
    }

    /**
     * Test wiring for the blackhole: the production {@code ProxyConfig} shape,
     * except the resolver stalls {@link #RESOLVE_STALL} before answering — the
     * offline stand-in for a SYN-dropping upstream. The upstream stub itself stays
     * reachable; only the connect phase is made to overrun the deadline.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class BlackholeWiring {

        @Bean
        @Primary
        public WebClient blackholeProxyWebClient(ProxyTargetProperties properties,
                UpstreamTargetValidator upstreamTargetValidator, Scheduler credentialDecryptScheduler) {
            ConnectionProvider provider = ConnectionProvider.newConnection();
            AddressResolverGroup<InetSocketAddress> stalledResolver = new StallingResolverGroup(upstreamTargetValidator,
                    credentialDecryptScheduler, RESOLVE_STALL, upstream.port());
            HttpClient httpClient = HttpClient.create(provider).resolver(stalledResolver)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS,
                            Math.toIntExact(properties.connectTimeout().toMillis()))
                    .responseTimeout(properties.firstByteTimeout());
            return WebClient.builder().clientConnector(new ReactorClientHttpConnector(httpClient)).build();
        }
    }

    /**
     * The production {@code ValidatingAddressResolverGroup} behavior (validate at
     * connect time, pin the validated address), with the resolve parked for
     * {@code stall} first. The parking runs on the same bounded scheduler the
     * production hops use, never on a netty event loop.
     */
    private static final class StallingResolverGroup extends AddressResolverGroup<InetSocketAddress> {

        private final UpstreamTargetValidator targetValidator;
        private final Scheduler blockingScheduler;
        private final Duration stall;
        private final int upstreamPort;

        StallingResolverGroup(UpstreamTargetValidator targetValidator, Scheduler blockingScheduler, Duration stall,
                int upstreamPort) {
            this.targetValidator = targetValidator;
            this.blockingScheduler = blockingScheduler;
            this.stall = stall;
            this.upstreamPort = upstreamPort;
        }

        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            return new InetSocketAddressResolver(executor, new NameResolver<InetAddress>() {
                @Override
                public io.netty.util.concurrent.Future<InetAddress> resolve(String host) {
                    io.netty.util.concurrent.Promise<InetAddress> promise = executor.newPromise();
                    resolve(host, promise);
                    return promise;
                }

                @Override
                public io.netty.util.concurrent.Future<InetAddress> resolve(String host, Promise<InetAddress> promise) {
                    blockingScheduler.schedule(() -> {
                        park();
                        try {
                            promise.setSuccess(targetValidator.resolveValidated(host)[0]);
                        } catch (Throwable failure) {
                            promise.setFailure(failure);
                        }
                    });
                    return promise;
                }

                @Override
                public io.netty.util.concurrent.Future<List<InetAddress>> resolveAll(String host) {
                    io.netty.util.concurrent.Promise<List<InetAddress>> promise = executor.newPromise();
                    resolveAll(host, promise);
                    return promise;
                }

                @Override
                public io.netty.util.concurrent.Future<List<InetAddress>> resolveAll(String host,
                        Promise<List<InetAddress>> promise) {
                    blockingScheduler.schedule(() -> {
                        park();
                        try {
                            promise.setSuccess(java.util.Arrays.asList(targetValidator.resolveValidated(host)));
                        } catch (Throwable failure) {
                            promise.setFailure(failure);
                        }
                    });
                    return promise;
                }

                @Override
                public void close() {
                    // nothing to release
                }
            });
        }

        private void park() {
            try {
                Thread.sleep(stall.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
