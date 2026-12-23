package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.dto.ProjectCacheInvalidateView;
import com.miqroera.miqrokey.controlplane.support.CacheInvalidationNotifier;
import com.miqroera.miqrokey.domain.model.Project;
import com.miqroera.miqrokey.domain.repository.ProjectRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/**
 * Audited per-project cache invalidation (ADR-0031 D7a).
 *
 * <p>
 * Marks active L2 {@code cache_entry} rows expired ({@code expires_at = now()})
 * rather than deleting them so historical
 * {@code cache_hit_event JOIN cache_entry} ROI reports remain intact, records a
 * {@code PROJECT_CACHE_INVALIDATE} audit event, and broadcasts
 * {@code pg_notify} to gateway replicas strictly AFTER_COMMIT.
 * </p>
 */
@Service
public class ProjectCacheInvalidationService {

    private final ProjectRepository projectRepository;
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;
    private final ObjectProvider<CacheInvalidationNotifier> notifierProvider;

    public ProjectCacheInvalidationService(ProjectRepository projectRepository, NamedParameterJdbcTemplate jdbc,
            AuditService auditService, ObjectProvider<CacheInvalidationNotifier> notifierProvider) {
        this.projectRepository = projectRepository;
        this.jdbc = jdbc;
        this.auditService = auditService;
        this.notifierProvider = notifierProvider;
    }

    @Transactional
    public ProjectCacheInvalidateView invalidateProject(UUID tenantId, UUID adminId, UUID projectId, String requestId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "Project not found"));
        if (!project.tenantId().equals(tenantId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "Project not found");
        }

        int expiredEntries = jdbc.update("""
                UPDATE cache_entry
                SET expires_at = now(), updated_at = now()
                WHERE tenant_id = :tenantId AND project_id = :projectId
                  AND (expires_at IS NULL OR expires_at > now())
                """, new MapSqlParameterSource().addValue("tenantId", tenantId).addValue("projectId", projectId));

        auditService.record(tenantId, adminId, "PROJECT_CACHE_INVALIDATE", "PROJECT", projectId,
                AuditSummaries.summary("expiredEntries", expiredEntries), requestId);

        publishAfterCommit(tenantId, projectId);
        return new ProjectCacheInvalidateView(projectId, expiredEntries);
    }

    private void publishAfterCommit(UUID tenantId, UUID projectId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            notifyNow(tenantId, projectId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                notifyNow(tenantId, projectId);
            }
        });
    }

    private void notifyNow(UUID tenantId, UUID projectId) {
        CacheInvalidationNotifier notifier = notifierProvider.getIfAvailable();
        if (notifier != null) {
            notifier.notifyProjectInvalidated(tenantId, projectId);
        }
    }
}
