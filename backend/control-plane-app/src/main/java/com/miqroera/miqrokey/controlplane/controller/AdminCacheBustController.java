package com.miqroera.miqrokey.controlplane.controller;

import com.miqroera.miqrokey.controlplane.security.UserContext;
import com.miqroera.miqrokey.controlplane.service.CacheBustDiagnosisService;
import com.miqroera.miqrokey.controlplane.service.CacheBustDiagnosisService.ProfiledSessionSummary;
import com.miqroera.miqrokey.controlplane.service.CacheBustDiagnosisService.SessionCacheBustReport;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Zero-content prompt-cache bust profiler API (ADR-0031 D3). SYSTEM_ADMIN-only
 * under the deny-by-default {@code /api/v1/admin/**} interceptor.
 */
@RestController
@RequestMapping("/api/v1/admin/usage/cache-bust")
public class AdminCacheBustController {

    private final CacheBustDiagnosisService service;
    private final UserContext userContext;

    public AdminCacheBustController(CacheBustDiagnosisService service, UserContext userContext) {
        this.service = service;
        this.userContext = userContext;
    }

    @GetMapping("/sessions")
    public List<ProfiledSessionSummary> sessions(@RequestParam(defaultValue = "20") int limit) {
        return service.listProfiledSessions(userContext.getUser().tenantId(), limit);
    }

    @GetMapping
    public SessionCacheBustReport diagnose(@RequestParam String sessionId) {
        return service.diagnoseSession(userContext.getUser().tenantId(), sessionId);
    }
}
