package com.miqroera.miqrokey.controlplane.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.miqroera.miqrokey.controlplane.service.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Semantics of the global fallback handlers (#412): framework-level client
 * errors and unmapped database conflicts become typed 4xx problem responses —
 * never a bare 500 — and response details never leak SQL or internals.
 */
@DisplayName("Global exception handler")
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
        appender.start();
        logger().addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger().detachAppender(appender);
    }

    private static Logger logger() {
        // An explicit level: the assertion below reaches for a DEBUG record, which
        // the effective (INFO) level would silently drop.
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        logger.setLevel(Level.DEBUG);
        return logger;
    }

    private List<String> messages(Level level) {
        return appender.list.stream().filter(event -> event.getLevel() == level).map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private static Map<String, Object> body(ResponseEntity<Map<String, Object>> response) {
        assertThat(response.getBody()).isNotNull();
        return response.getBody();
    }

    @Test
    @DisplayName("unmapped integrity conflicts are 409 without leaking SQL")
    void integrityConflict() {
        DataIntegrityViolationException e = new DataIntegrityViolationException(
                "ERROR: duplicate key value violates unique constraint \"uq_secret_name\"");
        ResponseEntity<Map<String, Object>> response = handler.handleIntegrity(e, request);
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        Map<String, Object> body = body(response);
        assertThat(body.get("code")).isEqualTo("RESOURCE_CONFLICT");
        assertThat(String.valueOf(body.get("detail"))).doesNotContain("uq_secret_name").doesNotContain("ERROR:");
    }

    @Test
    @DisplayName("deadlocks and lock failures are 409 CONCURRENT_MODIFICATION")
    void concurrencyConflict() {
        ResponseEntity<Map<String, Object>> response = handler
                .handleConcurrency(new ConcurrencyFailureException("deadlock detected"), request);
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(body(response).get("code")).isEqualTo("CONCURRENT_MODIFICATION");
    }

    @Test
    @DisplayName("framework client errors map to 400 / 405 / 415 / 406 / 404")
    void frameworkClientErrors() {
        ResponseEntity<Map<String, Object>> missing = handler
                .handleMissingParam(new MissingServletRequestParameterException("status", "String"), request);
        assertThat(missing.getStatusCode().value()).isEqualTo(400);
        assertThat(body(missing).get("code")).isEqualTo("PARAM_INVALID");

        ResponseEntity<Map<String, Object>> method = handler
                .handleMethodNotSupported(new HttpRequestMethodNotSupportedException("DELETE"), request);
        assertThat(method.getStatusCode().value()).isEqualTo(405);
        assertThat(body(method).get("code")).isEqualTo("METHOD_NOT_ALLOWED");

        ResponseEntity<Map<String, Object>> media = handler
                .handleMediaType(new HttpMediaTypeNotSupportedException("text/plain"), request);
        assertThat(media.getStatusCode().value()).isEqualTo(415);
        assertThat(body(media).get("code")).isEqualTo("UNSUPPORTED_MEDIA_TYPE");

        ResponseEntity<Map<String, Object>> noResource = handler.handleNoResource(
                new NoResourceFoundException(HttpMethod.GET, "/api/v1/nope", "/api/v1/nope"), request);
        assertThat(noResource.getStatusCode().value()).isEqualTo(404);
        assertThat(body(noResource).get("code")).isEqualTo("NOT_FOUND");

        ResponseEntity<Map<String, Object>> notAcceptable = handler
                .handleNotAcceptable(new HttpMediaTypeNotAcceptableException("No acceptable representation"), request);
        assertThat(notAcceptable.getStatusCode().value()).isEqualTo(406);
        assertThat(body(notAcceptable).get("code")).isEqualTo("UNSUPPORTED_ACCEPT");
    }

    @Test
    @DisplayName("#1253: an unacceptable Accept is a WARN, not an ERROR stack trace")
    void notAcceptableIsNotAnInternalError() {
        request.addHeader("X-Request-Id", "ph63-406");

        ResponseEntity<Map<String, Object>> response = handler
                .handleNotAcceptable(new HttpMediaTypeNotAcceptableException("No acceptable representation"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(406);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(messages(Level.WARN)).anySatisfy(line -> assertThat(line).contains("ph63-406"));
        assertThat(messages(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("PH45: a 5xx ApiException leaves a server-side trace carrying its requestId")
    void serverErrorsAreLoggedWithRequestId() {
        request.addHeader("X-Request-Id", "ph45-c1-5xx");

        ResponseEntity<Map<String, Object>> response = handler
                .handleApi(new ApiException(HttpStatus.BAD_GATEWAY, "PRICE_SYNC_FAILED", "价格源返回非 200。"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(messages(Level.ERROR))
                .anySatisfy(line -> assertThat(line).contains("ph45-c1-5xx", "PRICE_SYNC_FAILED"));
    }

    @Test
    @DisplayName("PH45: a 4xx ApiException is traceable at DEBUG without polluting warn/error")
    void clientErrorsAreTraceableWithoutNoise() {
        request.addHeader("X-Request-Id", "ph45-c1-4xx");

        handler.handleApi(new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "参数无效。"), request);

        assertThat(messages(Level.DEBUG)).anySatisfy(line -> assertThat(line).contains("ph45-c1-4xx", "PARAM_INVALID"));
        assertThat(messages(Level.WARN)).isEmpty();
        assertThat(messages(Level.ERROR)).isEmpty();
    }

    /**
     * #1385: the caller-supplied {@code X-Request-Id} header reaches the
     * {@code [key=value, …]} log structures unfiltered, so {@code [ ] , =} from the
     * header close the structure early and read as fields of the event. The
     * envelope must keep echoing the header verbatim, but the log line renders it
     * through the shared flattener — the same rule the billing channel already
     * applies to the same header.
     */
    @Test
    @DisplayName("#1385: a forged X-Request-Id cannot close the [key=value] structure in the ERROR line")
    void forgedRequestIdIsFlattenedInErrorLog() {
        String forged = "x] , code=OK, status=200";
        request.addHeader("X-Request-Id", forged);

        ResponseEntity<Map<String, Object>> response = handler
                .handleApi(new ApiException(HttpStatus.BAD_GATEWAY, "PRICE_SYNC_FAILED", "价格源返回非 200。"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(502);
        // The envelope echoes the caller's value verbatim — only the log line is
        // flattened.
        assertThat(body(response).get("requestId")).isEqualTo(forged);
        assertThat(messages(Level.ERROR)).anySatisfy(line -> {
            assertThat(line).contains("requestId=x? ? code?OK? status?200");
            assertThat(line).doesNotContain(forged);
            // The forged fields must not survive as key=value pairs of the event.
            assertThat(line).doesNotContain("code=OK");
            assertThat(line).doesNotContain("status=200");
            // The real fields of the event are still readable.
            assertThat(line).contains("status=502", "code=PRICE_SYNC_FAILED");
        });
    }

    @Test
    @DisplayName("#1385: the DEBUG rejection line flattens the header too")
    void forgedRequestIdIsFlattenedInDebugLog() {
        String forged = "x] , status=400, code=OK";
        request.addHeader("X-Request-Id", forged);

        handler.handleApi(new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "参数无效。"), request);

        assertThat(messages(Level.DEBUG)).anySatisfy(line -> {
            assertThat(line).contains("requestId=x? ? status?400? code?OK");
            assertThat(line).doesNotContain(forged);
        });
    }

    @Test
    @DisplayName("#1385: control characters and oversized values are flattened and bounded")
    void forgedRequestIdIsFlattenedAndBounded() {
        // U+0085 (NEL) passes Tomcat's RFC 9112 check yet is a line boundary for
        // line-oriented readers; the trailing run turns every rejection into log
        // amplification.
        String forged = "x\u0085FORGED-" + "y".repeat(200);
        request.addHeader("X-Request-Id", forged);

        ResponseEntity<Map<String, Object>> response = handler.handleGeneral(new RuntimeException("boom"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(body(response).get("requestId")).isEqualTo(forged);
        assertThat(messages(Level.ERROR)).anySatisfy(line -> {
            // One physical line: no line boundary survives from the header.
            assertThat(line).doesNotContain("\u0085");
            assertThat(line).contains("requestId=x?FORGED-" + "y".repeat(119) + "…");
            // The unbounded form (200 y's) must not survive.
            assertThat(line).doesNotContain("y".repeat(120));
        });
    }

    @Test
    @DisplayName("#1385: every requestId outlet in this handler flattens the header")
    void allRequestIdOutletsFlatten() {
        String forged = "x] , requestId=spoofed";
        String flat = "requestId=x? ? requestId?spoofed";
        request.addHeader("X-Request-Id", forged);

        handler.handleIntegrity(new DataIntegrityViolationException("dup"), request);
        assertThat(messages(Level.WARN)).anySatisfy(line -> {
            assertThat(line).doesNotContain(forged);
            assertThat(line).contains(flat);
        });
        appender.list.clear();

        handler.handleConcurrency(new ConcurrencyFailureException("deadlock detected"), request);
        assertThat(messages(Level.WARN)).anySatisfy(line -> {
            assertThat(line).doesNotContain(forged);
            assertThat(line).contains(flat);
        });
        appender.list.clear();

        handler.handleNotAcceptable(new HttpMediaTypeNotAcceptableException("No acceptable representation"), request);
        assertThat(messages(Level.WARN)).anySatisfy(line -> {
            assertThat(line).doesNotContain(forged);
            assertThat(line).contains(flat);
        });
        appender.list.clear();

        handler.handleGeneral(new RuntimeException("boom"), request);
        assertThat(messages(Level.ERROR)).anySatisfy(line -> {
            assertThat(line).doesNotContain(forged);
            assertThat(line).contains(flat);
        });
    }
}
