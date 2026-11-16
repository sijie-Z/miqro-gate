package com.miqroera.miqrokey.controlplane.security;

import com.miqroera.miqrokey.domain.model.UserRole;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares that a controller method requires a specific {@link UserRole}.
 * Checked by {@link RoleInterceptor}.
 *
 * <p>
 * <b>Not effective on {@code /api/v1/admin/**} paths</b> (#1292): those are
 * gated earlier by RoleInterceptor's deny-by-default path rule (SYSTEM_ADMIN
 * only), which returns before annotation lookup runs. Annotating an admin
 * controller with this annotation compiles and passes tests but is silently
 * ignored — do not use it there; if per-role access on admin paths is ever
 * needed, the interceptor's ordering must be redesigned first. Currently
 * unused repository-wide ({@code UserRole} has only {@code SYSTEM_ADMIN} and
 * {@code USER}); kept for future role distinction on <b>non-admin</b> paths.
 * </p>
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequireRole {
    UserRole value();
}
