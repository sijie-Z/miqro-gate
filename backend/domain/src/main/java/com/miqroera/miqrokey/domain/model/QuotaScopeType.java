package com.miqroera.miqrokey.domain.model;

/**
 * Who a quota rule applies to: an individual user ({@code USER}), a whole
 * project ({@code PROJECT}), or one Virtual Key ({@code VIRTUAL_KEY},
 * ADR-0029). Mirrors the budget scope semantics (project) plus the
 * Tencent/Aliyun consumer-quota user dimension. A {@code VIRTUAL_KEY} rule's
 * scope id is {@code virtual_keys.id}; it constrains that one key's usage,
 * never a wider or narrower set.
 */
public enum QuotaScopeType {
    USER, PROJECT, VIRTUAL_KEY
}
