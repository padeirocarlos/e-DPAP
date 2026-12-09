package mz.gov.dpap.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mz.gov.dpap.dto.ImportResultDto;
import mz.gov.dpap.dto.SubmissionDto;
import mz.gov.dpap.dto.SubmissionRequest;
import mz.gov.dpap.form.FormService;
import mz.gov.dpap.form.FormService.CodeItem;
import mz.gov.dpap.form.FormService.ColumnDef;
import mz.gov.dpap.form.FormService.FieldDef;
import mz.gov.dpap.form.FormService.ModuleDef;
import mz.gov.dpap.form.FormService.RosterDef;
import mz.gov.dpap.form.ImportTemplateService;
import mz.gov.dpap.form.ImportTemplateService.Keys;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * Parses an uploaded Excel bulk-import workbook (produced by
 * {@link ImportTemplateService}) into submissions and creates them as DRAFTs.
 *
 * <p>It is the exact inverse of the template generator: it reads the hidden
 * machine-key row (row 2) of each sheet to map columns to variables/roster
 * columns, rebuilds the {@code answers} map the way the capture form stores it
 * (scalar {@code qX_YY} values, geopoint {@code {lat,lon}}, rosters as
 * {@code [{__row,col,…}]}), then runs the shared {@link FormService} validation
 * and {@link SubmissionService#create}. Everything is schema-driven; the
 * workbook never dictates the questionnaire.
 */
@Service
public class SubmissionImportService {

    private static final Pattern LEADING_INT = Pattern.compile("^(-?\\d+)");
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private final FormService forms;
    private final SubmissionService submissions;

    public SubmissionImportService(FormService forms, SubmissionService submissions) {
        this.forms = forms;
        this.submissions = submissions;
    }

    /** One parsed interview: its reference, the answer map, and blocking errors. */
    public record ParsedSubmission(String ref, Map<String, Object> answers, List<String> errors) {
    }

    public record ImportParse(List<ParsedSubmission> submissions, List<String> globalWarnings) {
    }

    // ---- public entry points ------------------------------------------------

    public ImportResultDto importWorkbook(byte[] bytes, String filename, Authentication auth) {
        ImportParse parse = parse(bytes);
        List<ImportResultDto.Row> rows = new ArrayList<>();
        int created = 0;
        int updated = 0;
        int rejected = 0;

        if (!parse.globalWarnings().isEmpty()) {
            rows.add(new ImportResultDto.Row("(geral)", "INFO", null, List.of(), parse.globalWarnings()));
        }

        // GPS (geopoint) and photo (image) can't be supplied via bulk import, so
        // don't nag about them — drop their "required" warnings.
        java.util.Set<String> skipVars = nonImportableVars();

        // Provenance + idempotency namespace: the source file. The client UUID is
        // derived from (source file + ref), NOT the ref alone, so two different
        // workbooks that happen to share refs (e.g. several district files all cut
        // from one downloaded template, prefix "E-XXXXX-0001…") each create their
        // own submissions instead of silently overwriting one another. Re-uploading
        // the *same* file stays idempotent (same name + refs → updates in place).
        // The source also goes in device_id (varchar 120); the marker in app_version
        // (varchar 40) — never the filename there, a long name overflows 40 chars.
        String source = (filename == null || filename.isBlank()) ? "import-xlsx" : filename.trim();
        if (source.length() > 120) {
            source = source.substring(0, 120);
        }

        for (ParsedSubmission ps : parse.submissions()) {
            if (!ps.errors().isEmpty()) {
                rejected++;
                rows.add(new ImportResultDto.Row(ps.ref(), "REJECTED", null, ps.errors(), List.of()));
                continue;
            }
            List<String> warnings = forms.validate(ps.answers()).stream()
                    .filter(err -> !skipVars.contains(err.var()))
                    .map(FormService.FieldError::messagePt).toList();
            try {
                // Submit on import (submit = true) so the interview enters the review
                // workflow and gets its QC flags — including the BR-QC-8 completeness
                // flag — instead of stalling in DRAFT. A missing required answer no
                // longer blocks the submit (SubmissionService.revalidate); only
                // genuinely invalid data (bad code / constraint) rejects the row here.
                UUID clientUuid = UUID.nameUUIDFromBytes(
                        ("edpap-import:" + source + ":" + ps.ref()).getBytes(StandardCharsets.UTF_8));
                boolean existed = submissions.existsByClientUuid(clientUuid);
                SubmissionRequest req = new SubmissionRequest(
                        clientUuid, null, forms.version(), districtOf(ps.answers()), ps.answers(),
                        source, "import-xlsx", true);
                SubmissionDto dto = submissions.create(req, auth);
                if (existed) {
                    updated++;
                    rows.add(new ImportResultDto.Row(ps.ref(), "UPDATED", dto.id(), List.of(), warnings));
                } else {
                    created++;
                    rows.add(new ImportResultDto.Row(ps.ref(), "CREATED", dto.id(), List.of(), warnings));
                }
            } catch (RuntimeException e) {
                rejected++;
                rows.add(new ImportResultDto.Row(ps.ref(), "REJECTED", null,
                        List.of(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                        List.of()));
            }
        }
        return new ImportResultDto(parse.submissions().size(), created, updated, rejected, rows);
    }

    /** Pure parse step (testable without a database). */
    public ImportParse parse(byte[] bytes) {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            List<ModuleDef> modules = forms.modules();
            Map<String, FieldDef> fieldByVar = new LinkedHashMap<>();
            List<RosterDef> allRosters = new ArrayList<>();
            for (ModuleDef m : modules) {
                for (FieldDef f : m.fields()) {
                    fieldByVar.put(f.var(), f);
                }
                allRosters.addAll(m.rosters());
            }

            Map<String, Map<String, Object>> byRef = new LinkedHashMap<>();
            Map<String, List<String>> errByRef = new LinkedHashMap<>();
            List<String> globalWarnings = new ArrayList<>();

            parseQuestionnaire(wb, fieldByVar, byRef, errByRef);
            parseRosters(wb, allRosters, byRef, errByRef, globalWarnings);

            List<ParsedSubmission> out = new ArrayList<>();
            for (Map.Entry<String, Map<String, Object>> e : byRef.entrySet()) {
                out.add(new ParsedSubmission(e.getKey(), e.getValue(),
                        errByRef.getOrDefault(e.getKey(), List.of())));
            }
            return new ImportParse(out, globalWarnings);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read import workbook", e);
        }
    }

    // ---- Questionário sheet -------------------------------------------------

    private void parseQuestionnaire(XSSFWorkbook wb, Map<String, FieldDef> fieldByVar,
            Map<String, Map<String, Object>> byRef, Map<String, List<String>> errByRef) {
        Sheet s = wb.getSheet("Questionário");
        if (s == null) {
            return;
        }
        int mr = machineRow(s);
        Map<Integer, String> keys = keyMap(s, mr);
        for (int i = mr + 1; i <= s.getLastRowNum(); i++) {
            Row row = s.getRow(i);
            if (row == null) {
                continue;
            }
            String ref = cellString(row.getCell(0));
            if (ref.isEmpty()) {
                continue;
            }
            Map<String, Object> answers = new LinkedHashMap<>();
            List<String> errs = new ArrayList<>();
            boolean hasInput = false;
            for (Map.Entry<Integer, String> e : keys.entrySet()) {
                int col = e.getKey();
                String key = e.getValue();
                if (col == 0 || key.equals(Keys.REF)) {
                    continue;
                }
                Cell cell = row.getCell(col);
                if (!cellString(cell).isEmpty()) {
                    hasInput = true;
                }
                if (key.endsWith(Keys.LAT) || key.endsWith(Keys.LON)) {
                    String base = key.substring(0, key.length() - 4);
                    Double d = parseDouble(cellString(cell));
                    if (d != null) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> gp = (Map<String, Object>) answers
                                .computeIfAbsent(base, k -> new LinkedHashMap<String, Object>());
                        gp.put(key.endsWith(Keys.LAT) ? "lat" : "lon", d);
                    }
                    continue;
                }
                if (key.endsWith(Keys.OTHER)) {
                    String v = cellString(cell);
                    if (!v.isEmpty()) {
                        answers.put(key, v);
                    }
                    continue;
                }
                FieldDef f = fieldByVar.get(key);
                if (f == null) {
                    continue;
                }
                Object v = parseTyped(f.type(), forms.importOptions(f), cell, f.id() + " · " + f.labelPt(), errs);
                if (v != null) {
                    answers.put(key, v);
                }
            }
            // The ref column is pre-filled on every template row; only turn rows
            // the user actually touched into submissions.
            if (!hasInput) {
                continue;
            }
            if (byRef.containsKey(ref)) {
                errByRef.computeIfAbsent(ref, k -> new ArrayList<>())
                        .add("Referência duplicada \"" + ref + "\" — não altere a coluna de referência gerada.");
                continue;
            }
            byRef.put(ref, answers);
            errByRef.put(ref, errs);
        }
    }

    // ---- roster sheets ------------------------------------------------------

    private void parseRosters(XSSFWorkbook wb, List<RosterDef> rosters,
            Map<String, Map<String, Object>> byRef, Map<String, List<String>> errByRef,
            List<String> globalWarnings) {
        for (RosterDef r : rosters) {
            Sheet s = wb.getSheet(ImportTemplateService.sheetName(r));
            if (s == null) {
                continue;
            }
            Map<String, ColumnDef> colByName = new LinkedHashMap<>();
            for (ColumnDef c : r.columns()) {
                colByName.put(c.name(), c);
            }
            int mr = machineRow(s);
            Map<Integer, String> keys = keyMap(s, mr);

            if (r.isFixed()) {
                // ref → rowCode → {colName: value}
                Map<String, Map<Integer, Map<String, Object>>> acc = new LinkedHashMap<>();
                for (int i = mr + 1; i <= s.getLastRowNum(); i++) {
                    Row row = s.getRow(i);
                    if (row == null) {
                        continue;
                    }
                    String ref = cellString(row.getCell(0));
                    if (ref.isEmpty()) {
                        continue;
                    }
                    if (!byRef.containsKey(ref)) {
                        globalWarnings.add("Tabela " + r.id() + ": ref \"" + ref + "\" não existe no separador Questionário — ignorada.");
                        continue;
                    }
                    List<String> errs = errByRef.get(ref);
                    for (Map.Entry<Integer, String> e : keys.entrySet()) {
                        if (e.getKey() == 0 || e.getValue().equals(Keys.REF)) {
                            continue;
                        }
                        String[] parts = e.getValue().split(":", 2);
                        if (parts.length < 2) {
                            continue;
                        }
                        int rowCode;
                        try {
                            rowCode = Integer.parseInt(parts[0]);
                        } catch (NumberFormatException ex) {
                            continue;
                        }
                        ColumnDef c = colByName.get(parts[1]);
                        if (c == null) {
                            continue;
                        }
                        Object v = parseTyped(c.type(), forms.importOptions(c), row.getCell(e.getKey()),
                                r.id() + "/" + c.labelPt(), errs);
                        if (v != null) {
                            acc.computeIfAbsent(ref, k -> new LinkedHashMap<>())
                                    .computeIfAbsent(rowCode, k -> new LinkedHashMap<>())
                                    .put(parts[1], v);
                        }
                    }
                }
                for (Map.Entry<String, Map<Integer, Map<String, Object>>> e : acc.entrySet()) {
                    List<Map<String, Object>> list = new ArrayList<>();
                    for (Map.Entry<Integer, Map<String, Object>> rc : e.getValue().entrySet()) {
                        Map<String, Object> rowMap = new LinkedHashMap<>();
                        rowMap.put("__row", rc.getKey());
                        rowMap.putAll(rc.getValue());
                        list.add(rowMap);
                    }
                    if (!list.isEmpty()) {
                        byRef.get(e.getKey()).put(r.var(), list);
                    }
                }
            } else {
                Map<String, List<Map<String, Object>>> acc = new LinkedHashMap<>();
                for (int i = mr + 1; i <= s.getLastRowNum(); i++) {
                    Row row = s.getRow(i);
                    if (row == null) {
                        continue;
                    }
                    String ref = cellString(row.getCell(0));
                    if (ref.isEmpty()) {
                        continue;
                    }
                    if (!byRef.containsKey(ref)) {
                        globalWarnings.add("Tabela " + r.id() + ": ref \"" + ref + "\" não existe no separador Questionário — ignorada.");
                        continue;
                    }
                    List<String> errs = errByRef.get(ref);
                    Map<String, Object> rowMap = new LinkedHashMap<>();
                    for (Map.Entry<Integer, String> e : keys.entrySet()) {
                        if (e.getKey() == 0 || e.getValue().equals(Keys.REF)) {
                            continue;
                        }
                        ColumnDef c = colByName.get(e.getValue());
                        if (c == null) {
                            continue;
                        }
                        Object v = parseTyped(c.type(), forms.importOptions(c), row.getCell(e.getKey()),
                                r.id() + "/" + c.labelPt(), errs);
                        if (v != null) {
                            rowMap.put(e.getValue(), v);
                        }
                    }
                    if (!rowMap.isEmpty()) {
                        acc.computeIfAbsent(ref, k -> new ArrayList<>()).add(rowMap);
                    }
                }
                for (Map.Entry<String, List<Map<String, Object>>> e : acc.entrySet()) {
                    byRef.get(e.getKey()).put(r.var(), e.getValue());
                }
            }
        }
    }

    // ---- value parsing ------------------------------------------------------

    private Object parseTyped(String type, List<CodeItem> options, Cell cell, String label, List<String> errs) {
        if (cell == null) {
            return null;
        }
        if ("date".equals(type)) {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate().toString();
            }
            String r = cellString(cell);
            return r.isEmpty() ? null : r;
        }
        if ("time".equals(type)) {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalTime().format(HHMM);
            }
            String r = cellString(cell);
            return r.isEmpty() ? null : r;
        }
        String raw = cellString(cell);
        if (raw.isEmpty()) {
            return null;
        }
        switch (type) {
            case "select_one":
            case "yes_no":
                return parseCode(raw, options, label, errs);
            case "select_multiple": {
                List<Integer> codes = new ArrayList<>();
                for (String part : raw.split("\\s*;\\s*")) {
                    Integer c = parseCode(part, options, label, errs);
                    if (c != null) {
                        codes.add(c);
                    }
                }
                return codes.isEmpty() ? null : codes;
            }
            case "integer": {
                Integer sp = specialWord(raw);
                if (sp != null) {
                    return sp;
                }
                try {
                    return Integer.valueOf(raw);
                } catch (NumberFormatException e) {
                    errs.add("Número inteiro inválido em " + label + ": \"" + raw
                            + "\". Escreva um número inteiro, ou: Não sabe / Não respondeu.");
                    return null;
                }
            }
            case "decimal":
            case "number": {
                Integer sp = specialWord(raw);
                if (sp != null) {
                    return sp;
                }
                try {
                    return Double.valueOf(raw.replace(",", "."));
                } catch (NumberFormatException e) {
                    errs.add("Número inválido em " + label + ": \"" + raw
                            + "\". Escreva um número, ou: Não sabe / Não respondeu.");
                    return null;
                }
            }
            default:
                return raw; // text, phone, email
        }
    }

    private Integer parseCode(String part, List<CodeItem> options, String label, List<String> errs) {
        String t = part.trim();
        if (t.isEmpty()) {
            return null;
        }
        // The friendly label (what the dropdown now shows), case-insensitive.
        for (CodeItem o : options) {
            if (o.labelPt().equalsIgnoreCase(t)) {
                return o.code();
            }
        }
        // A bare code or a legacy "código — rótulo" cell: accept only a code the
        // field actually allows, so a wrong number is reported, not stored.
        Matcher m = LEADING_INT.matcher(t);
        if (m.find()) {
            int code = Integer.parseInt(m.group(1));
            for (CodeItem o : options) {
                if (o.code() == code) {
                    return code;
                }
            }
        }
        errs.add("Valor não reconhecido em " + label + ": \"" + t
                + "\". Valores permitidos: " + allowedLabels(options) + ".");
        return null;
    }

    /** The friendly labels a coded field accepts, for the "not recognised" message. */
    private static String allowedLabels(List<CodeItem> options) {
        StringBuilder b = new StringBuilder();
        for (CodeItem o : options) {
            if (b.length() > 0) {
                b.append("; ");
            }
            b.append(o.labelPt());
        }
        return b.toString();
    }

    /**
     * Maps a friendly status word to its special code so numeric questions can
     * answer "Não sabe" (98) / "Não respondeu" (99) / "Não se aplica" (-1)
     * without the user ever typing a number. Returns {@code null} otherwise.
     */
    private Integer specialWord(String raw) {
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        for (CodeItem s : forms.specialCodes()) {
            if (s.code() != 96 && s.labelPt().equalsIgnoreCase(t)) {
                return s.code();
            }
        }
        return null;
    }

    private static Double parseDouble(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(raw.trim().replace(",", "."));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String districtOf(Map<String, Object> answers) {
        // q0_06 is captured as the schema's integer district code; the
        // submission.district_code column is an FK to district.code (the
        // 3-letter DB codes), so map it the same way the registry does.
        // An unmapped value stays null (the FK column is nullable) rather
        // than violating submission_district_code_fkey.
        return RegistryService.districtCodeForQ0_06(answers.get("q0_06"));
    }

    /** Vars of fields that bulk import can't carry (geopoint GPS, photo image). */
    private java.util.Set<String> nonImportableVars() {
        java.util.Set<String> vars = new java.util.HashSet<>();
        for (ModuleDef m : forms.modules()) {
            for (FieldDef f : m.fields()) {
                if ("geopoint".equals(f.type()) || "image".equals(f.type())) {
                    vars.add(f.var());
                }
            }
        }
        return vars;
    }

    // ---- sheet helpers ------------------------------------------------------

    /** Find the hidden machine-key row (its column A holds {@link Keys#REF}). */
    private int machineRow(Sheet s) {
        for (int i = 0; i <= Math.min(4, s.getLastRowNum()); i++) {
            Row row = s.getRow(i);
            if (row != null && Keys.REF.equals(cellString(row.getCell(0)))) {
                return i;
            }
        }
        return ImportTemplateService.MACHINE_ROW;
    }

    private Map<Integer, String> keyMap(Sheet s, int machineRow) {
        Map<Integer, String> keys = new LinkedHashMap<>();
        Row row = s.getRow(machineRow);
        if (row == null) {
            return keys;
        }
        for (int c = 0; c < row.getLastCellNum(); c++) {
            String k = cellString(row.getCell(c));
            if (!k.isEmpty()) {
                keys.put(c, k);
            }
        }
        return keys;
    }

    private static String cellString(Cell c) {
        if (c == null) {
            return "";
        }
        switch (c.getCellType()) {
            case STRING:
                return c.getStringCellValue().trim();
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(c)) {
                    return c.getLocalDateTimeCellValue().toLocalDate().toString();
                }
                double v = c.getNumericCellValue();
                return v == Math.rint(v) && !Double.isInfinite(v)
                        ? Long.toString((long) v) : Double.toString(v);
            case BOOLEAN:
                return c.getBooleanCellValue() ? "1" : "2";
            case FORMULA:
                try {
                    return c.getStringCellValue().trim();
                } catch (IllegalStateException e) {
                    try {
                        double d = c.getNumericCellValue();
                        return d == Math.rint(d) ? Long.toString((long) d) : Double.toString(d);
                    } catch (RuntimeException e2) {
                        return "";
                    }
                }
            default:
                return "";
        }
    }
}
