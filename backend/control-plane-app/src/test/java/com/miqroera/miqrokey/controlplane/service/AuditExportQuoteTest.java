package com.miqroera.miqrokey.controlplane.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Formula-injection guard of the audit CSV quoting (#430). The audit columns
 * are JSON-blob-first or server-controlled, so their CSV shape is structurally
 * immune — the guard is defense-in-depth for future summary shapes; structural
 * quoting (comma/quote/newline) is unchanged.
 */
@DisplayName("Audit CSV cell quoting")
class AuditExportQuoteTest {

    @Test
    @DisplayName("formula-leading cells get an apostrophe prefix")
    void formulaLeadingCellsAreNeutralized() {
        assertThat(AuditEventReadService.quote("=cmd|' /C calc'!A0, x")).isEqualTo("\"'=cmd|' /C calc'!A0, x\"");
        assertThat(AuditEventReadService.quote("+1")).isEqualTo("'+1");
        assertThat(AuditEventReadService.quote("-x")).isEqualTo("'-x");
        assertThat(AuditEventReadService.quote("@cmd")).isEqualTo("'@cmd");
        assertThat(AuditEventReadService.quote("\tcmd")).isEqualTo("'\tcmd");
    }

    @Test
    @DisplayName("ordinary cells keep their structural quoting")
    void ordinaryCellsUnchanged() {
        assertThat(AuditEventReadService.quote("plain")).isEqualTo("plain");
        assertThat(AuditEventReadService.quote("has, comma")).isEqualTo("\"has, comma\"");
        assertThat(AuditEventReadService.quote("{\"name\":\"alice\"}")).isEqualTo("\"{\"\"name\"\":\"\"alice\"\"}\"");
        assertThat(AuditEventReadService.quote(null)).isEmpty();
    }

    @Test
    @DisplayName("an oversized change_summary cell is cut and marked, not carried whole")
    void oversizedSummaryIsBounded() {
        // change_summary is jsonb, so its width is whatever an audit caller put
        // there. 50,000 rows of an unbounded cell is enough to exhaust the heap while
        // the CSV StringBuilder grows — the shape the streaming fixes removed
        // elsewhere. The stored row is untouched; only the export cell is cut.
        String huge = "x".repeat(AuditEventReadService.MAX_EXPORT_SUMMARY_CHARS + 5_000);

        String bounded = AuditEventReadService.boundedSummary(huge);

        assertThat(bounded).endsWith("…[truncated]");
        assertThat(bounded.length())
                .isEqualTo(AuditEventReadService.MAX_EXPORT_SUMMARY_CHARS + "…[truncated]".length());
        // A cell that already fits is returned as-is, character for character.
        String small = "{\"name\":\"alice\"}";
        assertThat(AuditEventReadService.boundedSummary(small)).isEqualTo(small);
        assertThat(AuditEventReadService.boundedSummary(null)).isNull();
    }
}
