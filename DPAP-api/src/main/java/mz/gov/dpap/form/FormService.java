package mz.gov.dpap.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/**
 * Loads the bundled {@code form_schema.json} and re-validates a submission's
 * answers on the server (BRD FR-FORM-4, NFR-9) using the shared {@link Expr}
 * engine — the authoritative check before a submission may advance in the
 * workflow (BR-RT-2). Mirrors {@code schema/src/schema-model.ts validateSubmission}.
 */
@Service
public class FormService {

    /** A field-level validation error. */
    public record FieldError(String id, String var, String code, String messagePt) {
    }

    private static final Set<Integer> SPECIAL_CODES = Set.of(96, 98, 99, -1);

    private final JsonNode schema;

    public FormService(ObjectMapper objectMapper) {
        try {
            this.schema = objectMapper.readTree(
                    new ClassPathResource("form_schema.json").getInputStream());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot load form_schema.json", e);
        }
    }

    public String version() {
        return schema.path("meta").path("version").asText("1.0");
    }

    /** Metadata for one roster, for extraction (BRD §6). */
    public record RosterMeta(String id, String var, boolean networkSource, boolean programmeSource) {
    }

    /** The raw schema JSON (data dictionary, FR-EXP-3). */
    public String schemaJson() {
        return schema.toString();
    }

    /** Flattened data dictionary rows for CSV export (FR-EXP-3). */
    public List<String[]> dictionaryRows() {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[] {"module", "id", "var", "name", "label_pt", "type", "required", "options"});
        for (JsonNode module : schema.withArray("modules")) {
            String key = module.path("key").asText();
            for (JsonNode f : module.withArray("fields")) {
                StringBuilder opts = new StringBuilder();
                if (f.has("list")) {
                    opts.append("list:").append(f.get("list").asText());
                } else if (f.has("options")) {
                    for (JsonNode o : f.get("options")) {
                        if (opts.length() > 0) {
                            opts.append("; ");
                        }
                        opts.append(o.path("code").asText()).append("=").append(o.path("label_pt").asText());
                    }
                }
                rows.add(new String[] {
                        key, f.path("id").asText(), f.path("var").asText(), f.path("name").asText(),
                        f.path("label_pt").asText(), f.path("type").asText(), f.path("required").asText(),
                        opts.toString()});
            }
        }
        return rows;
    }

    /**
     * Per-module response statistics across a set of submission answer maps
     * (BRD §9 / dashboards). For each module it reports the field count, how
     * many submissions the module was relevant to, and the completeness % =
     * answered relevant fields / relevant fields over those submissions.
     * Schema-driven: modules, fields and relevance all come from the schema.
     */
    public record ModuleStat(
            String key, String titlePt, int fieldCount, long applicableSubmissions, int completenessPct) {
    }

    public List<ModuleStat> moduleStats(List<Map<String, Object>> submissionAnswers) {
        List<ModuleStat> out = new ArrayList<>();
        for (JsonNode module : schema.withArray("modules")) {
            String key = module.path("key").asText();
            String titlePt = module.path("title_pt").asText(key);
            int fieldCount = module.withArray("fields").size();
            String moduleRelevance = module.path("relevance").asText(null);

            long applicable = 0;
            long answered = 0;
            long relevant = 0;
            for (Map<String, Object> answers : submissionAnswers) {
                if (!Expr.isRelevant(moduleRelevance, answers)) {
                    continue;
                }
                applicable++;
                for (JsonNode f : module.withArray("fields")) {
                    if (!Expr.isRelevant(f.path("relevance").asText(null), answers)) {
                        continue;
                    }
                    relevant++;
                    if (isAnswered(answers.get(f.path("var").asText()))) {
                        answered++;
                    }
                }
            }
            int pct = relevant == 0 ? 0 : (int) Math.round(100.0 * answered / relevant);
            out.add(new ModuleStat(key, titlePt, fieldCount, applicable, pct));
        }
        return out;
    }

    /** Every roster declared in the schema. */
    public List<RosterMeta> rosters() {
        List<RosterMeta> out = new ArrayList<>();
        for (JsonNode module : schema.withArray("modules")) {
            for (JsonNode r : module.withArray("rosters")) {
                String id = r.path("id").asText();
                String var = r.path("var").asText(id);
                out.add(new RosterMeta(
                        id, var,
                        r.path("network_source").asBoolean(false),
                        r.path("programme_source").asBoolean(false)));
            }
        }
        return out;
    }

    /** The variables of every required, currently-relevant field (for QC BR-QC-5). */
    public List<String> requiredRelevantVars(Map<String, Object> answers) {
        List<String> vars = new ArrayList<>();
        for (JsonNode module : schema.withArray("modules")) {
            if (!Expr.isRelevant(module.path("relevance").asText(null), answers)) {
                continue;
            }
            for (JsonNode f : module.withArray("fields")) {
                String required = f.path("required").asText("N");
                if ((required.equals("Y") || required.equals("C"))
                        && Expr.isRelevant(f.path("relevance").asText(null), answers)) {
                    vars.add(f.path("var").asText());
                }
            }
        }
        return vars;
    }

    /** Completeness of a submission: how many required, relevant fields are answered. */
    public record Completeness(int required, int answered, List<String> missingIds,
            List<String> missingLabels) {
        public int percent() {
            return required == 0 ? 100 : (int) Math.round(100.0 * answered / required);
        }
    }

    /**
     * Measure how complete an answer map is, counting only required fields that are
     * currently relevant (and not system-generated). Unlike {@link #validate} this
     * never fails: it is used to <em>flag</em> — not reject — an incomplete
     * questionnaire, so legacy or bulk-imported data collected with a reduced
     * instrument (and no longer re-collectable) still flows through the workflow
     * while its gaps stay visible. Missing answers are reported as field ids +
     * Portuguese labels.
     */
    public Completeness completeness(Map<String, Object> answers) {
        int required = 0;
        int answered = 0;
        List<String> missingIds = new ArrayList<>();
        List<String> missingLabels = new ArrayList<>();
        for (JsonNode module : schema.withArray("modules")) {
            if (!Expr.isRelevant(module.path("relevance").asText(null), answers)) {
                continue;
            }
            for (JsonNode f : module.withArray("fields")) {
                String req = f.path("required").asText("N");
                if (!(req.equals("Y") || req.equals("C"))) {
                    continue;
                }
                if (!Expr.isRelevant(f.path("relevance").asText(null), answers)) {
                    continue;
                }
                if (f.path("system_generated").asBoolean(false)) {
                    continue;
                }
                required++;
                if (isAnswered(answers.get(f.path("var").asText()))) {
                    answered++;
                } else {
                    missingIds.add(f.path("id").asText());
                    missingLabels.add(f.path("label_pt").asText(f.path("var").asText()));
                }
            }
        }
        return new Completeness(required, answered, missingIds, missingLabels);
    }

    /** Validate every relevant field of a submission answer context. */
    public List<FieldError> validate(Map<String, Object> answers) {
        List<FieldError> errors = new ArrayList<>();
        for (JsonNode module : schema.withArray("modules")) {
            if (!Expr.isRelevant(module.path("relevance").asText(null), answers)) {
                continue;
            }
            for (JsonNode field : module.withArray("fields")) {
                validateField(field, answers, errors);
            }
        }
        return errors;
    }

    private void validateField(JsonNode f, Map<String, Object> answers, List<FieldError> errors) {
        String relevance = f.path("relevance").asText(null);
        if (!Expr.isRelevant(relevance, answers)) {
            return;
        }

        String id = f.path("id").asText();
        String var = f.path("var").asText();
        String type = f.path("type").asText();
        String required = f.path("required").asText("N");
        String labelPt = f.path("label_pt").asText(var);
        Object value = answers.get(var);
        boolean systemGenerated = f.path("system_generated").asBoolean(false);

        boolean isRequired = required.equals("Y") || required.equals("C");
        if (isRequired && !isAnswered(value) && !systemGenerated) {
            errors.add(new FieldError(id, var, "required",
                    "O campo \"" + labelPt + "\" é obrigatório."));
        }

        if (type.equals("select_multiple") && value instanceof List<?> list) {
            List<Integer> codes = new ArrayList<>();
            for (Object o : list) {
                Double d = toInt(o);
                if (d != null) {
                    codes.add(d.intValue());
                }
            }
            if (f.has("max_select")) {
                int max = f.get("max_select").asInt();
                long nonSpecial = codes.stream().filter(c -> !SPECIAL_CODES.contains(c)).count();
                if (nonSpecial > max) {
                    errors.add(new FieldError(id, var, "max_select",
                            "Seleccione no máximo " + max + " opções em \"" + labelPt + "\"."));
                }
            }
            if (f.has("exclusive_code")) {
                int exclusive = f.get("exclusive_code").asInt();
                if (codes.contains(exclusive) && codes.size() > 1) {
                    errors.add(new FieldError(id, var, "exclusive",
                            "A opção seleccionada é exclusiva em \"" + labelPt + "\"."));
                }
            }
        }

        String constraint = f.path("constraint").asText(null);
        if (constraint != null && !constraint.isBlank() && isAnswered(value)
                && !Expr.satisfiesConstraint(constraint, answers)) {
            String msg = f.path("constraint_message_pt").asText("Valor inválido em \"" + labelPt + "\".");
            errors.add(new FieldError(id, var, "constraint", msg));
        }
    }

    private static boolean isAnswered(Object v) {
        if (v == null || "".equals(v)) {
            return false;
        }
        if (v instanceof List<?> l) {
            return !l.isEmpty();
        }
        return true;
    }

    private static Double toInt(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    // -----------------------------------------------------------------------
    // Structured schema accessors — shared by the Excel import template
    // generator (ImportTemplateService) and the bulk importer
    // (SubmissionImportService). Both are schema-driven; nothing about the
    // questionnaire is hard-coded in those services.
    // -----------------------------------------------------------------------

    /** One selectable option / code-list item (code + Portuguese label). */
    public record CodeItem(int code, String labelPt) {
        /** The "código — rótulo" presentation used in the template dropdowns. */
        public String display() {
            return code + " — " + labelPt;
        }
    }

    /** A scalar questionnaire field, resolved for template/import use. */
    public record FieldDef(
            String id, String var, String name, String type, String required,
            String labelPt, String relevance, Integer otherCode, List<CodeItem> options) {
        public boolean isCoded() {
            return "select_one".equals(type) || "select_multiple".equals(type) || "yes_no".equals(type);
        }
    }

    /** A roster column. */
    public record ColumnDef(
            String col, String name, String type, String labelPt, String role,
            String calc, boolean readonly, List<CodeItem> options) {
        public boolean isRowKey() {
            return "row_key".equals(role);
        }
        public boolean isCoded() {
            return "select_one".equals(type) || "select_multiple".equals(type) || "yes_no".equals(type);
        }
    }

    /** A fixed-roster row (its stable row-key code + label). */
    public record FixedRow(int code, String labelPt) {
    }

    /** A roster (fixed or repeatable) with its rows and columns. */
    public record RosterDef(
            String id, String var, String kind, String labelPt,
            List<FixedRow> fixedRows, List<ColumnDef> columns) {
        public boolean isFixed() {
            return "fixed".equals(kind);
        }
    }

    /** A questionnaire module with its fields and rosters (schema order). */
    public record ModuleDef(
            String key, String titlePt, String relevance, List<Integer> appliesTo,
            List<FieldDef> fields, List<RosterDef> rosters) {
    }

    /** The special codes (96 Outro / 98 Não sabe / 99 Não respondeu / -1). */
    public List<CodeItem> specialCodes() {
        return resolveList(schema.path("code_lists").path("special"));
    }

    /** The actor-type code list (0.13): the five actor types with their labels. */
    public List<CodeItem> actorTypes() {
        return resolveList(schema.path("code_lists").path("actor_type"));
    }

    /**
     * The values a coded field/column accepts in bulk import, as friendly
     * labels (no numeric codes): the field's own options plus the special
     * answers the capture form offers — "Outro" (when the field has an
     * {@code other_code}), "Não sabe" (98) and "Não respondeu" (99). The user
     * never has to know the numbers; they pick or type the words.
     */
    public List<CodeItem> importOptions(FieldDef f) {
        return augmentSpecials(f.type(), f.options(), f.otherCode());
    }

    /** Import-accepted values for a roster column (friendly labels, with specials). */
    public List<CodeItem> importOptions(ColumnDef c) {
        return augmentSpecials(c.type(), c.options(), null);
    }

    private List<CodeItem> augmentSpecials(String type, List<CodeItem> base, Integer otherCode) {
        boolean coded = "select_one".equals(type) || "select_multiple".equals(type) || "yes_no".equals(type);
        if (!coded) {
            return base;
        }
        List<CodeItem> out = new ArrayList<>(base);
        Map<Integer, String> special = new java.util.LinkedHashMap<>();
        for (CodeItem s : specialCodes()) {
            special.put(s.code(), s.labelPt());
        }
        // "Outro": present as a plain option on most coded fields already; add a
        // friendly entry only when the field expects a specify-other and lacks it.
        if (otherCode != null && out.stream().noneMatch(o -> o.code() == 96)) {
            out.add(new CodeItem(96, "Outro"));
        }
        // "Não sabe" / "Não respondeu" are offered on every coded field.
        addSpecial(out, 98, special.getOrDefault(98, "Não sabe"));
        addSpecial(out, 99, special.getOrDefault(99, "Não respondeu"));
        return out;
    }

    private static void addSpecial(List<CodeItem> out, int code, String label) {
        if (out.stream().noneMatch(o -> o.code() == code)) {
            out.add(new CodeItem(code, label));
        }
    }

    /** The full questionnaire as structured modules, in schema order. */
    public List<ModuleDef> modules() {
        List<ModuleDef> out = new ArrayList<>();
        for (JsonNode m : schema.withArray("modules")) {
            List<FieldDef> fields = new ArrayList<>();
            for (JsonNode f : m.withArray("fields")) {
                fields.add(new FieldDef(
                        f.path("id").asText(), f.path("var").asText(), f.path("name").asText(),
                        f.path("type").asText(), f.path("required").asText("N"),
                        f.path("label_pt").asText(), nullable(f, "relevance"),
                        f.has("other_code") ? f.get("other_code").asInt() : null,
                        resolveOptions(f)));
            }
            List<RosterDef> rosters = new ArrayList<>();
            for (JsonNode r : m.withArray("rosters")) {
                List<FixedRow> fixed = new ArrayList<>();
                for (JsonNode rk : r.withArray("rows")) {
                    fixed.add(new FixedRow(rk.path("code").asInt(), rk.path("label_pt").asText()));
                }
                List<ColumnDef> cols = new ArrayList<>();
                for (JsonNode c : r.withArray("columns")) {
                    cols.add(new ColumnDef(
                            c.path("col").asText(), c.path("name").asText(), c.path("type").asText(),
                            c.path("label_pt").asText(), nullable(c, "role"),
                            nullable(c, "calc"), c.path("readonly").asBoolean(false),
                            resolveOptions(c)));
                }
                rosters.add(new RosterDef(
                        r.path("id").asText(), r.path("var").asText(r.path("id").asText()),
                        r.path("kind").asText("repeatable"), r.path("label_pt").asText(),
                        fixed, cols));
            }
            List<Integer> appliesTo = new ArrayList<>();
            for (JsonNode at : m.withArray("applies_to")) {
                appliesTo.add(at.asInt());
            }
            out.add(new ModuleDef(
                    m.path("key").asText(), m.path("title_pt").asText(), nullable(m, "relevance"),
                    appliesTo, fields, rosters));
        }
        return out;
    }

    /** Resolve a field/column's options: inline `options`, a `list` reference, or yes_no. */
    private List<CodeItem> resolveOptions(JsonNode node) {
        if (node.has("options")) {
            return resolveList(node.get("options"));
        }
        if (node.has("list")) {
            return resolveList(schema.path("code_lists").path(node.get("list").asText()));
        }
        if ("yes_no".equals(node.path("type").asText())) {
            return resolveList(schema.path("code_lists").path("yes_no"));
        }
        return List.of();
    }

    private static List<CodeItem> resolveList(JsonNode arr) {
        List<CodeItem> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode it : arr) {
                out.add(new CodeItem(it.path("code").asInt(), it.path("label_pt").asText()));
            }
        }
        return out;
    }

    private static String nullable(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
