package mz.gov.dpap.dto;

import java.util.Map;

/**
 * Edit the answers of a correctable submission (DRAFT or RETURNED) — the
 * return-for-correction path (FR-QC-3). {@code version} guards against
 * concurrent edits; the submission keeps its current status (a RETURNED
 * questionnaire is re-submitted afterwards through the normal transition).
 */
public record SubmissionUpdateRequest(
        Map<String, Object> answers,
        Long version) {
}
