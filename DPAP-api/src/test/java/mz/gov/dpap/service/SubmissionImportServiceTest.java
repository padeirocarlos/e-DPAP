package mz.gov.dpap.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import mz.gov.dpap.form.FormService;
import mz.gov.dpap.form.FormService.CodeItem;
import mz.gov.dpap.form.FormService.FieldDef;
import mz.gov.dpap.form.FormService.ModuleDef;
import mz.gov.dpap.form.ImportTemplateService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/**
 * Round-trip test for the Excel bulk-import feature: generate the template from
 * the schema, fill a few cells as a user would, parse it back, and assert the
 * rebuilt {@code answers} map matches what the capture form would have stored.
 * No database — it exercises only the schema-driven template + parser.
 */
class SubmissionImportServiceTest {

    private static final int DATA_ROW = ImportTemplateService.MACHINE_ROW + 1;

    private final FormService forms = new FormService(new ObjectMapper());
    private final ImportTemplateService template = new ImportTemplateService(forms);
    private final SubmissionImportService importer = new SubmissionImportService(forms, null);

    @Test
    void mapsQ0_06DistrictCodeToTheDbForeignKey() {
        // Regression: the importer must map the schema's integer district code
        // (q0_06) to the 3-letter district.code the submission FK references,
        // not pass the raw integer (which violated submission_district_code_fkey).
        assertEquals("BOA", RegistryService.districtCodeForQ0_06(1));
        assertEquals("MTL", RegistryService.districtCodeForQ0_06(5));   // Matola (V8)
        assertEquals("NAM", RegistryService.districtCodeForQ0_06(8));
        assertEquals("MAG", RegistryService.districtCodeForQ0_06("2"));  // string code
        assertEquals("MAN", RegistryService.districtCodeForQ0_06("MAN")); // already mapped
        assertNull(RegistryService.districtCodeForQ0_06(null));
        assertNull(RegistryService.districtCodeForQ0_06(99));            // unknown → null (FK-safe)
        assertNull(RegistryService.districtCodeForQ0_06("Narnia"));
    }

    @Test
    void templateHasCoverQuestionnaireRostersAndHiddenLists() throws Exception {
        byte[] bytes = template.workbook();
        // Dump for manual inspection during development.
        Files.createDirectories(Path.of("target"));
        Files.write(Path.of("target/modelo-importacao-questionarios.xlsx"), bytes);

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertNotNull(wb.getSheet("Instruções"), "cover sheet");
            assertNotNull(wb.getSheet("Questionário"), "main sheet");
            assertNotNull(wb.getSheet("A22"), "fixed roster A.22 sheet");
            assertNotNull(wb.getSheet("C05"), "repeatable roster C.05 sheet");
            assertTrue(wb.getSheetIndex("Listas") >= 0, "hidden list sheet");
            assertTrue(wb.isSheetHidden(wb.getSheetIndex("Listas")), "Listas must be hidden");
            // Machine-key row of the main sheet names column A "__ref".
            Sheet q = wb.getSheet("Questionário");
            assertEquals(ImportTemplateService.Keys.REF,
                    q.getRow(ImportTemplateService.MACHINE_ROW).getCell(0).getStringCellValue());
        }
    }

    @Test
    void roundTripsScalarsMultiSelectGeopointAndRosters() throws Exception {
        byte[] blank = template.workbook();
        byte[] filled;
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(blank))) {
            Sheet q = wb.getSheet("Questionário");
            setRefRow(q, "ENT-001");
            setByKey(q, "q0_01", "1024");
            setByKey(q, "q0_06", "2 — Magude");        // select_one (district) as "code — label"
            setByKey(q, "q0_10.lat", "-25.9");          // geopoint split columns
            setByKey(q, "q0_10.lon", "32.5");
            setByKey(q, "qA_15", "1 — Agricultura; 3 — Pesca"); // select_multiple, semicolon-separated

            // Repeatable roster C.05 — one crop row for ENT-001.
            Sheet c05 = wb.getSheet("C05");
            setRefRow(c05, "ENT-001");
            setByKey(c05, "crop_code", "1 — Milho");
            setByKey(c05, "area_ha", "2.5");

            // Fixed roster A.22 — the "Permanentes" row (code 1) men/women.
            Sheet a22 = wb.getSheet("A22");
            setRefRow(a22, "ENT-001");
            setByKey(a22, "1:men", "3");
            setByKey(a22, "1:women", "4");

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            filled = out.toByteArray();
        }

        SubmissionImportService.ImportParse parse = importer.parse(filled);
        assertEquals(1, parse.submissions().size());
        SubmissionImportService.ParsedSubmission ps = parse.submissions().get(0);
        assertEquals("ENT-001", ps.ref());
        assertTrue(ps.errors().isEmpty(), "no parse errors: " + ps.errors());

        Map<String, Object> a = ps.answers();
        assertEquals(1024, ((Number) a.get("q0_01")).intValue());
        assertEquals(2, ((Number) a.get("q0_06")).intValue());
        assertEquals(List.of(1, 3), a.get("qA_15"));

        @SuppressWarnings("unchecked")
        Map<String, Object> gps = (Map<String, Object>) a.get("q0_10");
        assertEquals(-25.9, ((Number) gps.get("lat")).doubleValue(), 1e-9);
        assertEquals(32.5, ((Number) gps.get("lon")).doubleValue(), 1e-9);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> crops = (List<Map<String, Object>>) a.get("qC_05");
        assertEquals(1, crops.size());
        assertEquals(1, ((Number) crops.get(0).get("crop_code")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> workforce = (List<Map<String, Object>>) a.get("qA_22");
        assertFalse(workforce.isEmpty());
        Map<String, Object> permanentes = workforce.get(0);
        assertEquals(1, ((Number) permanentes.get("__row")).intValue());
        assertEquals(3, ((Number) permanentes.get("men")).intValue());
        assertEquals(4, ((Number) permanentes.get("women")).intValue());
    }

    @Test
    void reportsUnrecognisedCodeAsError() throws Exception {
        byte[] blank = template.workbook();
        byte[] filled;
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(blank))) {
            Sheet q = wb.getSheet("Questionário");
            setRefRow(q, "ENT-009");
            setByKey(q, "q0_06", "Narnia"); // not a district label/code
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            filled = out.toByteArray();
        }
        SubmissionImportService.ImportParse parse = importer.parse(filled);
        assertFalse(parse.submissions().get(0).errors().isEmpty());
        // The message must now tell the user which values are allowed.
        assertTrue(parse.submissions().get(0).errors().get(0).contains("Valores permitidos"),
                "error should list allowed values: " + parse.submissions().get(0).errors());
        assertTrue(parse.submissions().get(0).errors().get(0).contains("Magude"),
                "allowed values should include the district labels");
    }

    @Test
    void acceptsFriendlyLabelsAndSpecialWordsWithoutCodes() throws Exception {
        byte[] blank = template.workbook();
        byte[] filled;
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(blank))) {
            Sheet q = wb.getSheet("Questionário");
            setRefRow(q, "ENT-050");
            setByKey(q, "q0_06", "Magude");                 // select_one by friendly label, no code
            setByKey(q, "qA_15", "Agricultura; Pesca");     // select_multiple by labels, no codes
            setByKey(q, "q0_15", "Não sabe");               // special word → 98
            setByKey(q, "qA_06", "Não respondeu");          // special word on an integer field → 99
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            filled = out.toByteArray();
        }

        SubmissionImportService.ImportParse parse = importer.parse(filled);
        SubmissionImportService.ParsedSubmission ps = parse.submissions().get(0);
        assertTrue(ps.errors().isEmpty(), "no parse errors: " + ps.errors());
        Map<String, Object> a = ps.answers();
        assertEquals(2, ((Number) a.get("q0_06")).intValue());   // Magude
        assertEquals(List.of(1, 3), a.get("qA_15"));             // Agricultura, Pesca
        assertEquals(98, ((Number) a.get("q0_15")).intValue());  // Não sabe
        assertEquals(99, ((Number) a.get("qA_06")).intValue());  // Não respondeu
    }

    /**
     * Produces a filled example workbook with a few interviews (for manual test
     * imports), then parses it to confirm it is importable. Refs come from the
     * template's own system-generated column; GPS is left blank on purpose to
     * exercise the optional-coordinates case.
     */
    @Test
    void generatesFilledExampleWorkbook() throws Exception {
        byte[] blank = template.workbook();
        byte[] filled;
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(blank))) {
            Sheet q = wb.getSheet("Questionário");
            String[] refs = {
                q.getRow(DATA_ROW).getCell(0).getStringCellValue(),
                q.getRow(DATA_ROW + 1).getCell(0).getStringCellValue(),
                q.getRow(DATA_ROW + 2).getCell(0).getStringCellValue(),
            };

            // Interview 1 — individual producer (Boane), with crops + workforce, no GPS.
            fillCore(q, 0, "1001", "2026-03-10", "09:30", 1 /*Boane*/, 1 /*produtor*/,
                    "Machamba Nova", "Ana Cossa", 2 /*feminino*/, 47, "1; 2", 3 /*distrital*/, 1 /*legal*/);
            addCrop(wb, refs[0], "1 — Milho", "2.5");
            addWorkforce(wb, refs[0], 3, 4);

            // Interview 2 — association (Magude), WITH GPS coordinates, one crop.
            fillCore(q, 1, "1002", "2026-03-11", "10:15", 2 /*Magude*/, 2 /*associação*/,
                    "Associação Txopela", "João Matsinhe", 1 /*masculino*/, 53, "1", 3, 2);
            setByKeyAt(q, "q0_10.lat", DATA_ROW + 1, "-25.70");
            setByKeyAt(q, "q0_10.lon", DATA_ROW + 1, "32.60");
            addCrop(wb, refs[1], "2 — Arroz", "1.0");

            // Interview 3 — organisation (Manhiça), module 0 + A only.
            fillCore(q, 2, "1003", "2026-03-12", "14:40", 3 /*Manhiça*/, 3 /*organização*/,
                    "ONG Terra Viva", "Sara Nhaca", 2, 39, "1; 4", 2 /*provincial*/, 2);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            filled = out.toByteArray();
        }
        Files.createDirectories(Path.of("target"));
        Files.write(Path.of("target/exemplo-importacao-com-dados.xlsx"), filled);

        SubmissionImportService.ImportParse parse = importer.parse(filled);
        assertEquals(3, parse.submissions().size());
        for (SubmissionImportService.ParsedSubmission ps : parse.submissions()) {
            assertTrue(ps.errors().isEmpty(), ps.ref() + " errors: " + ps.errors());
        }
    }

    // ---- helpers ----

    /** Fill the common module-0 + module-A fields of the interview at row offset `i`. */
    private void fillCore(Sheet q, int i, String num, String date, String time, int district,
            int actorType, String name, String respondent, int sex, int age, String subsectors,
            int opLevel, int legal) {
        int r = DATA_ROW + i;
        setByKeyAt(q, "q0_01", r, num);
        setByKeyAt(q, "q0_02", r, date);
        setByKeyAt(q, "q0_03", r, time);
        setByKeyAt(q, "q0_04", r, "Inquiridor INQ-0" + (i + 1));
        setByKeyAt(q, "q0_05", r, "Supervisor DPAP");
        setByKeyAt(q, "q0_06", r, disp("q0_06", district));
        setByKeyAt(q, "q0_07", r, "Posto " + (i + 1));
        setByKeyAt(q, "q0_08", r, "Localidade " + (i + 1));
        setByKeyAt(q, "q0_12", r, disp("q0_12", 1));          // consentimento = Sim
        setByKeyAt(q, "q0_13", r, disp("q0_13", actorType));
        setByKeyAt(q, "q0_15", r, disp("q0_15", 1));          // resultado da entrevista
        setByKeyAt(q, "qA_01", r, name);
        setByKeyAt(q, "qA_03", r, respondent);
        setByKeyAt(q, "qA_04", r, "Responsável");
        setByKeyAt(q, "qA_05", r, disp("qA_05", sex));
        setByKeyAt(q, "qA_06", r, String.valueOf(age));
        setByKeyAt(q, "qA_15", r, subsectors);                // select_multiple "1; 2"
        setByKeyAt(q, "qA_17", r, disp("qA_17", opLevel));
        setByKeyAt(q, "qA_19", r, disp("qA_19", legal));
    }

    private void addCrop(XSSFWorkbook wb, String ref, String cropDisplay, String areaHa) {
        Sheet c05 = wb.getSheet("C05");
        int r = nextRosterRow(c05);
        row(c05, r).createCell(0).setCellValue(ref);
        setByKeyAt(c05, "crop_code", r, cropDisplay);
        setByKeyAt(c05, "area_ha", r, areaHa);
    }

    private void addWorkforce(XSSFWorkbook wb, String ref, int men, int women) {
        Sheet a22 = wb.getSheet("A22");
        int r = nextRosterRow(a22);
        row(a22, r).createCell(0).setCellValue(ref);
        setByKeyAt(a22, "1:men", r, String.valueOf(men));
        setByKeyAt(a22, "1:women", r, String.valueOf(women));
    }

    /** First empty data row (by col A) on a roster sheet. */
    private int nextRosterRow(Sheet s) {
        int r = DATA_ROW;
        while (s.getRow(r) != null && s.getRow(r).getCell(0) != null
                && !s.getRow(r).getCell(0).getStringCellValue().isEmpty()) {
            r++;
        }
        return r;
    }

    private String disp(String var, int code) {
        for (ModuleDef m : forms.modules()) {
            for (FieldDef f : m.fields()) {
                if (f.var().equals(var)) {
                    for (CodeItem o : f.options()) {
                        if (o.code() == code) {
                            return o.display();
                        }
                    }
                }
            }
        }
        return String.valueOf(code);
    }

    private void setRefRow(Sheet s, String ref) {
        row(s, DATA_ROW).createCell(0).setCellValue(ref);
    }

    private void setByKey(Sheet s, String machineKey, String value) {
        setByKeyAt(s, machineKey, DATA_ROW, value);
    }

    private void setByKeyAt(Sheet s, String machineKey, int rowIndex, String value) {
        Row machine = s.getRow(ImportTemplateService.MACHINE_ROW);
        for (int c = 0; c < machine.getLastCellNum(); c++) {
            Cell mc = machine.getCell(c);
            if (mc != null && machineKey.equals(mc.getStringCellValue())) {
                row(s, rowIndex).createCell(c).setCellValue(value);
                return;
            }
        }
        throw new IllegalArgumentException("machine key not found: " + machineKey + " in " + s.getSheetName());
    }

    private Row row(Sheet s, int i) {
        Row r = s.getRow(i);
        return r != null ? r : s.createRow(i);
    }
}
