package mz.gov.dpap.dto;

import java.util.List;

/**
 * Outcome of a bulk questionnaire import (one uploaded workbook). {@code rows}
 * reports each interview reference (the filler-assigned "ref") with its status
 * and any problems: {@code errors} block creation (bad codes, unknown ref,
 * duplicate ref); {@code warnings} are schema-validation issues on a row that
 * was still created as a DRAFT, to fix before submitting.
 */
public record ImportResultDto(int total, int created, int rejected, List<Row> rows) {

    public record Row(String ref, String status, String submissionId,
                      List<String> errors, List<String> warnings) {
    }
}
