package mz.gov.dpap.dto;

import java.util.List;

/**
 * Outcome of a bulk questionnaire import (one uploaded workbook). {@code rows}
 * reports each interview reference (the filler-assigned "ref") with its status
 * and any problems: {@code errors} block creation (bad codes, unknown ref,
 * duplicate ref); {@code warnings} are schema-validation issues on a row that
 * was still created, to fix before publishing.
 *
 * <p>A row's status is {@code CREATED} when it inserted a new submission or
 * {@code UPDATED} when it matched an existing one (same source file + ref) and
 * replaced it in place — surfaced so a re-import is visibly an update, not a
 * silent overwrite. {@code created}/{@code updated}/{@code rejected} count the
 * rows in each outcome.
 */
public record ImportResultDto(int total, int created, int updated, int rejected, List<Row> rows) {

    public record Row(String ref, String status, String submissionId,
                      List<String> errors, List<String> warnings) {
    }
}
