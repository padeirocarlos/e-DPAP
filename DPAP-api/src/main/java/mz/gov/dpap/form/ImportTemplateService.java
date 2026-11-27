package mz.gov.dpap.form;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import mz.gov.dpap.form.FormService.CodeItem;
import mz.gov.dpap.form.FormService.ColumnDef;
import mz.gov.dpap.form.FormService.FieldDef;
import mz.gov.dpap.form.FormService.FixedRow;
import mz.gov.dpap.form.FormService.ModuleDef;
import mz.gov.dpap.form.FormService.RosterDef;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.ClientAnchor;
import org.apache.poi.ss.usermodel.Comment;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.DataValidation;
import org.apache.poi.ss.usermodel.DataValidationConstraint;
import org.apache.poi.ss.usermodel.DataValidationHelper;
import org.apache.poi.ss.usermodel.Drawing;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

/**
 * Generates the Excel bulk-import template (BRD post-enhancement — speed up
 * questionnaire creation). The workbook is produced <em>from</em>
 * {@code form_schema.json}: a "Questionário" sheet (one row per interview, one
 * column per scalar field, grouped by module), one sheet per roster, a hidden
 * "Listas" sheet backing the "código — rótulo" dropdowns, and an "Instruções"
 * cover. It mirrors how the capture form stores answers, so
 * {@link mz.gov.dpap.service.SubmissionImportService} can reverse it exactly.
 *
 * <p>Row 2 of every data sheet is a hidden <em>machine-key</em> row (see
 * {@link Keys}): it names each column unambiguously and language-independently
 * so the importer never has to parse human headers. Everything below is derived
 * from the schema — nothing about the questionnaire is hard-coded here.
 */
@Service
public class ImportTemplateService {

    /** Machine-key tokens written to the hidden row-2 of each sheet. */
    public static final class Keys {
        private Keys() {
        }
        /** Column A of every sheet: the filler-assigned interview reference. */
        public static final String REF = "__ref";
        /** Suffix for the two geopoint columns (e.g. {@code q0_10.lat}). */
        public static final String LAT = ".lat";
        public static final String LON = ".lon";
        /** Suffix for a field's "Outro (especificar)" free-text companion. */
        public static final String OTHER = "_other";
    }

    static final int BAND_ROW = 0;
    static final int HUMAN_ROW = 1;
    public static final int MACHINE_ROW = 2;
    static final int DATA_START = 3;
    /** Rows pre-provisioned with dropdowns / for data entry. */
    static final int MAX_ROWS = 500;

    private final FormService forms;

    public ImportTemplateService(FormService forms) {
        this.forms = forms;
    }

    /** Sanitise a roster id into a valid, unique Excel sheet name (A.22 → A22). */
    public static String sheetName(RosterDef r) {
        return r.id().replace(".", "");
    }

    /** Cross-sheet range covering the pre-filled interview refs (for roster dropdowns). */
    private static final String REF_RANGE =
            "'Questionário'!$A$" + (DATA_START + 1) + ":$A$" + (DATA_START + MAX_ROWS);

    /** A short, unambiguous (no 0/O/1/I) per-download batch prefix, e.g. "E-K7P2M". */
    private static String batchPrefix() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        java.util.Random r = new java.util.Random();
        StringBuilder b = new StringBuilder("E-");
        for (int i = 0; i < 5; i++) {
            b.append(alphabet.charAt(r.nextInt(alphabet.length())));
        }
        return b.toString();
    }

    /** The system-generated ref for the i-th interview row (0-based). */
    static String refValue(String batchPrefix, int i) {
        return batchPrefix + "-" + String.format("%04d", i + 1);
    }

    public byte[] workbook() {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Styles st = new Styles(wb);
            Listas listas = new Listas(wb.createSheet("Listas"));
            // A per-download batch prefix makes every generated ref unique across
            // workbooks, so two imported batches never collide (the ref drives the
            // idempotent clientUuid). The user never types it.
            String batchPrefix = batchPrefix();

            instructions(wb, st);
            questionnaire(wb, st, listas, batchPrefix);
            for (ModuleDef m : forms.modules()) {
                for (RosterDef r : m.rosters()) {
                    rosterSheet(wb, st, listas, m, r);
                }
            }

            // Hide the dropdown backing sheet and open on the cover.
            wb.setSheetHidden(wb.getSheetIndex("Listas"), true);
            wb.setActiveSheet(wb.getSheetIndex("Instruções"));
            wb.getProperties().getCoreProperties().setTitle(
                    "e-DPAP — Modelo de importação (formulário " + forms.version() + ")");

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot build import template", e);
        }
    }

    // ---- Instruções (cover) -------------------------------------------------

    private void instructions(Workbook wb, Styles st) {
        Sheet s = wb.createSheet("Instruções");
        s.setColumnWidth(0, 256 * 110);
        int r = 0;
        cell(s, r++, 0, "e-DPAP — Modelo de importação de questionários", st.title);
        cell(s, r++, 0, "Versão do formulário: " + forms.version()
                + "  ·  não apague nem altere esta linha nem os cabeçalhos.", st.note);
        r++;
        String[] lines = {
            "Como preencher:",
            "1. Cada linha do separador \"Questionário\" é UMA entrevista. A coluna \"Referência (gerada)\" já",
            "   vem preenchida pelo sistema (coluna cinzenta) — NÃO a altere nem apague. É essa referência que",
            "   liga a entrevista às suas tabelas (rosters) nos outros separadores.",
            "2. Preencha as colunas por módulo (0 a O). Nas células com lista, escolha a opção pelo NOME no menu",
            "   pendente (ex.: \"Magude\") — não precisa de saber nenhum código.",
            "3. Perguntas de escolha múltipla: escreva os nomes das opções separados por ponto-e-vírgula (;),",
            "   ex.: \"Agricultura; Pesca\". (Ver nota na célula de cabeçalho para a lista de opções.)",
            "4. Quando não houver resposta, escreva uma destas palavras em vez de um número:",
            "   \"Outro\" (e especifique no campo \"... Outro (especificar)\" ao lado), \"Não sabe\" ou \"Não respondeu\".",
            "5. Preencha SÓ os módulos que se aplicam ao tipo de actor da entrevista (ver a lista abaixo e a nota",
            "   em cada banda verde). Deixar em branco os módulos que não se aplicam poupa tempo.",
            "6. Tabelas por linha fixa (ex.: força de trabalho) estão espalmadas numa só linha por entrevista.",
            "   Tabelas repetíveis (ex.: culturas, parceiros) têm um separador próprio: uma linha por registo.",
            "   Na coluna \"Entrevista (ref)\" escolha, no menu pendente, a referência da entrevista a que pertence.",
            "7. A fotografia (0.11) não se importa aqui. A localização GPS (Latitude/Longitude, módulo 0) é",
            "   OPCIONAL — deixe em branco se os dados não a tiverem.",
            "8. Guarde o ficheiro em .xlsx e importe-o no sistema. As entrevistas são criadas como RASCUNHO;",
            "   poderá rever e submeter cada uma dentro da aplicação.",
            "",
            "Legenda: cabeçalhos a verde = banda do módulo/tabela; coluna cinzenta = gerada pelo sistema;",
            "* = campo obrigatório.",
        };
        for (String line : lines) {
            cell(s, r++, 0, line, line.endsWith(":") ? st.bold : st.wrap);
        }
        r++;
        cell(s, r++, 0, "Que módulos preencher (por tipo de actor — pergunta 0.13):", st.bold);
        for (ModuleDef m : forms.modules()) {
            cell(s, r++, 0, "Módulo " + m.key() + " — " + m.titlePt() + "  →  " + appliesToText(m), st.wrap);
        }
    }

    // ---- Questionário (scalar fields, one row per interview) ----------------

    private void questionnaire(Workbook wb, Styles st, Listas listas, String batchPrefix) {
        Sheet s = wb.createSheet("Questionário");
        s.createFreezePane(1, DATA_START);
        Drawing<?> draw = s.createDrawingPatriarch();
        CreationHelper help = wb.getCreationHelper();

        questionnaireRefColumn(s, st, draw, help, batchPrefix);
        int col = 1;
        for (ModuleDef m : forms.modules()) {
            int bandStart = col;
            for (FieldDef f : m.fields()) {
                if ("image".equals(f.type())) {
                    continue; // photos are not bulk-fillable
                }
                if ("geopoint".equals(f.type())) {
                    // GPS is optional in bulk import (office data rarely has coordinates).
                    col = scalarColumn(s, st, listas, draw, help, col, f.var() + Keys.LAT, "Latitude (opcional)", "decimal", false, List.of());
                    col = scalarColumn(s, st, listas, draw, help, col, f.var() + Keys.LON, "Longitude (opcional)", "decimal", false, List.of());
                    continue;
                }
                col = scalarColumn(s, st, listas, draw, help, col,
                        f.var(), f.id() + " · " + f.labelPt(), f.type(), isReq(f), forms.importOptions(f));
                if (f.otherCode() != null) {
                    col = scalarColumn(s, st, listas, draw, help, col,
                            f.var() + Keys.OTHER, f.id() + " · Outro (especificar)", "text", false, List.of());
                }
            }
            if (col > bandStart) {
                band(s, st, bandStart, col - 1,
                        "Módulo " + m.key() + " — " + m.titlePt() + " — " + appliesToText(m));
                comment(s, draw, help, BAND_ROW, bandStart, moduleScopeNote(m));
            }
        }
    }

    private static boolean isReq(FieldDef f) {
        return "Y".equals(f.required()) || "C".equals(f.required());
    }

    /** Write one scalar column (header + machine key + dropdown/comment). Returns the next column index. */
    private int scalarColumn(Sheet s, Styles st, Listas listas, Drawing<?> draw, CreationHelper help,
            int col, String machineKey, String human, String type, boolean required, List<CodeItem> options) {
        cell(s, HUMAN_ROW, col, human + (required ? " *" : ""), required ? st.headerReq : st.header);
        cell(s, MACHINE_ROW, col, machineKey, st.machine);
        s.setColumnWidth(col, 256 * 26);
        if ("select_multiple".equals(type)) {
            comment(s, draw, help, HUMAN_ROW, col, allowed(options) + "\nSepare várias opções por ponto-e-vírgula (;).");
        } else if (!options.isEmpty()) {
            listas.dropdown(s, col, DATA_START, DATA_START + MAX_ROWS - 1, options);
        }
        return col + 1;
    }

    // ---- Roster sheets ------------------------------------------------------

    private void rosterSheet(Workbook wb, Styles st, Listas listas, ModuleDef m, RosterDef r) {
        Sheet s = wb.createSheet(sheetName(r));
        s.createFreezePane(1, DATA_START);
        Drawing<?> draw = s.createDrawingPatriarch();
        CreationHelper help = wb.getCreationHelper();
        rosterRefColumn(s, st, draw, help, moduleScopeNote(m));
        int col = 1;
        List<ColumnDef> dataCols = new ArrayList<>();
        for (ColumnDef c : r.columns()) {
            if (c.isRowKey() || c.calc() != null) {
                continue; // row key lives in the band; calc columns are derived
            }
            dataCols.add(c);
        }

        if (r.isFixed() && !r.fixedRows().isEmpty()) {
            // Wide layout: one row per interview; (fixed row × data column) across.
            for (FixedRow fr : r.fixedRows()) {
                int bandStart = col;
                for (ColumnDef c : dataCols) {
                    col = rosterColumn(s, st, listas, draw, help, col, c, fr.code() + ":" + c.name());
                }
                band(s, st, bandStart, col - 1, fr.labelPt());
            }
        } else {
            // Repeatable: one row per record, many per interview.
            band(s, st, 1, Math.max(1, dataCols.size()), r.id() + " — " + r.labelPt());
            for (ColumnDef c : dataCols) {
                col = rosterColumn(s, st, listas, draw, help, col, c, c.name());
            }
        }
    }

    private int rosterColumn(Sheet s, Styles st, Listas listas, Drawing<?> draw, CreationHelper help,
            int col, ColumnDef c, String machineKey) {
        cell(s, HUMAN_ROW, col, c.labelPt(), st.header);
        cell(s, MACHINE_ROW, col, machineKey, st.machine);
        s.setColumnWidth(col, 256 * 22);
        List<CodeItem> options = forms.importOptions(c);
        if ("select_multiple".equals(c.type())) {
            comment(s, draw, help, HUMAN_ROW, col,
                    allowed(options) + "\nSepare várias opções por ponto-e-vírgula (;).");
        } else if (!options.isEmpty()) {
            listas.dropdown(s, col, DATA_START, DATA_START + MAX_ROWS - 1, options);
        }
        return col + 1;
    }

    // ---- shared cell helpers ------------------------------------------------

    /** Column A of the main sheet: the system-generated, pre-filled, read-only ref. */
    private void questionnaireRefColumn(Sheet s, Styles st, Drawing<?> draw, CreationHelper help, String batchPrefix) {
        cell(s, HUMAN_ROW, 0, "Referência (gerada)", st.header);
        cell(s, MACHINE_ROW, 0, Keys.REF, st.machine);
        s.setColumnWidth(0, 256 * 18);
        for (int i = 0; i < MAX_ROWS; i++) {
            cell(s, DATA_START + i, 0, refValue(batchPrefix, i), st.refLocked);
        }
        comment(s, draw, help, HUMAN_ROW, 0,
                "Referência única gerada pelo sistema. Não altere nem apague — é ela que liga a entrevista às suas tabelas.");
        s.getRow(MACHINE_ROW).setZeroHeight(true);
    }

    /** Column A of a roster sheet: pick the parent interview's ref (dropdown of the generated refs). */
    private void rosterRefColumn(Sheet s, Styles st, Drawing<?> draw, CreationHelper help, String scopeNote) {
        cell(s, HUMAN_ROW, 0, "Entrevista (ref) *", st.headerReq);
        cell(s, MACHINE_ROW, 0, Keys.REF, st.machine);
        s.setColumnWidth(0, 256 * 18);
        comment(s, draw, help, HUMAN_ROW, 0,
                "Seleccione a referência da entrevista (separador Questionário) a que esta linha pertence."
                + "\n\n" + scopeNote);
        DataValidationHelper h = s.getDataValidationHelper();
        DataValidationConstraint dc = h.createFormulaListConstraint(REF_RANGE);
        CellRangeAddressList addr = new CellRangeAddressList(DATA_START, DATA_START + MAX_ROWS - 1, 0, 0);
        DataValidation dv = h.createValidation(dc, addr);
        dv.setSuppressDropDownArrow(true);
        dv.setErrorStyle(DataValidation.ErrorStyle.WARNING);
        s.addValidationData(dv);
        s.getRow(MACHINE_ROW).setZeroHeight(true);
    }

    private void band(Sheet s, Styles st, int firstCol, int lastCol, String label) {
        if (lastCol < firstCol) {
            return;
        }
        cell(s, BAND_ROW, firstCol, label, st.band);
        for (int c = firstCol + 1; c <= lastCol; c++) {
            cell(s, BAND_ROW, c, "", st.band);
        }
        if (lastCol > firstCol) {
            s.addMergedRegion(new CellRangeAddress(BAND_ROW, BAND_ROW, firstCol, lastCol));
        }
    }

    // ---- module applicability (which modules apply to which actor type) -----

    /** A short suffix for the module band, e.g. "todos os tipos" or "só: Associação". */
    private String appliesToText(ModuleDef m) {
        List<Integer> at = m.appliesTo();
        if (at.isEmpty() || at.size() >= 5) {
            return "todos os tipos de actor";
        }
        return "só: " + actorLabels(at, true);
    }

    /** The full cell comment explaining when to fill the module (and when to skip it). */
    private String moduleScopeNote(ModuleDef m) {
        StringBuilder b = new StringBuilder();
        List<Integer> at = m.appliesTo();
        if (at.isEmpty() || at.size() >= 5) {
            b.append("Aplica-se a todos os tipos de actor (pergunta 0.13).");
        } else {
            b.append("Aplica-se apenas a estes tipos de actor (0.13): ").append(actorLabels(at, false)).append(".");
            b.append("\nSe a entrevista for de outro tipo, deixe as colunas deste módulo em branco — poupa tempo e evita informação desnecessária.");
        }
        if (m.relevance() != null && m.relevance().contains("qA_15")) {
            b.append("\nPreencha também apenas conforme a(s) actividade(s) principal(ais) indicada(s) em A.15.");
        }
        return b.toString();
    }

    private String actorLabels(List<Integer> codes, boolean shortForm) {
        Map<Integer, String> byCode = new LinkedHashMap<>();
        for (CodeItem c : forms.actorTypes()) {
            byCode.put(c.code(), c.labelPt());
        }
        StringBuilder b = new StringBuilder();
        for (int code : codes) {
            String label = byCode.getOrDefault(code, String.valueOf(code));
            if (shortForm) {
                label = shorten(label);
            }
            if (b.length() > 0) {
                b.append("; ");
            }
            b.append(label);
        }
        return b.toString();
    }

    /** Trim a long actor-type label to its leading phrase for the compact band suffix. */
    private static String shorten(String label) {
        int paren = label.indexOf('(');
        if (paren > 0) {
            label = label.substring(0, paren);
        }
        int comma = label.indexOf(',');
        if (comma > 0) {
            label = label.substring(0, comma);
        }
        return label.trim();
    }

    private static String allowed(List<CodeItem> options) {
        StringBuilder b = new StringBuilder("Opções: ");
        for (int i = 0; i < options.size(); i++) {
            if (i > 0) {
                b.append("; ");
            }
            b.append(options.get(i).labelPt());
        }
        return b.toString();
    }

    private void cell(Sheet s, int row, int col, String value, CellStyle style) {
        Row r = s.getRow(row);
        if (r == null) {
            r = s.createRow(row);
        }
        Cell c = r.getCell(col);
        if (c == null) {
            c = r.createCell(col);
        }
        c.setCellValue(value);
        if (style != null) {
            c.setCellStyle(style);
        }
    }

    private void comment(Sheet s, Drawing<?> draw, CreationHelper help, int row, int col, String text) {
        ClientAnchor anchor = help.createClientAnchor();
        anchor.setCol1(col);
        anchor.setCol2(col + 4);
        anchor.setRow1(row);
        anchor.setRow2(row + 6);
        Comment comment = draw.createCellComment(anchor);
        comment.setString(help.createRichTextString(text));
        Row r = s.getRow(row);
        Cell c = r.getCell(col);
        if (c != null) {
            c.setCellComment(comment);
        }
    }

    // ---- Listas (hidden dropdown source) ------------------------------------

    /** Hidden sheet holding each distinct option set once; backs the dropdowns. */
    private static final class Listas {
        private final Sheet sheet;
        private final Map<String, String> rangeByKey = new LinkedHashMap<>();
        private int nextCol = 0;

        Listas(Sheet sheet) {
            this.sheet = sheet;
        }

        void dropdown(Sheet target, int col, int firstRow, int lastRow, List<CodeItem> options) {
            String range = rangeFor(options);
            DataValidationHelper h = target.getDataValidationHelper();
            DataValidationConstraint dc = h.createFormulaListConstraint(range);
            CellRangeAddressList addr = new CellRangeAddressList(firstRow, lastRow, col, col);
            DataValidation dv = h.createValidation(dc, addr);
            dv.setSuppressDropDownArrow(true);
            dv.setShowErrorBox(true);
            // WARNING (not STOP) so a value can still be typed when needed.
            dv.setErrorStyle(DataValidation.ErrorStyle.WARNING);
            dv.createErrorBox("Valor fora da lista",
                    "Escolha uma opção da lista (inclui: Outro, Não sabe, Não respondeu).");
            target.addValidationData(dv);
        }

        private String rangeFor(List<CodeItem> options) {
            String key = options.stream().map(o -> o.code() + "=" + o.labelPt())
                    .reduce("", (a, b) -> a + "|" + b);
            return rangeByKey.computeIfAbsent(key, k -> {
                int col = nextCol++;
                String letter = CellReference.convertNumToColString(col);
                writeCell(0, col, "lista_" + letter);
                for (int i = 0; i < options.size(); i++) {
                    writeCell(i + 1, col, options.get(i).labelPt());
                }
                return "Listas!$" + letter + "$2:$" + letter + "$" + (options.size() + 1);
            });
        }

        private void writeCell(int row, int col, String value) {
            Row r = sheet.getRow(row);
            if (r == null) {
                r = sheet.createRow(row);
            }
            r.createCell(col).setCellValue(value);
        }
    }

    // ---- styles -------------------------------------------------------------

    private static final class Styles {
        final CellStyle band;
        final CellStyle header;
        final CellStyle headerReq;
        final CellStyle machine;
        final CellStyle refLocked;
        final CellStyle title;
        final CellStyle bold;
        final CellStyle note;
        final CellStyle wrap;

        Styles(XSSFWorkbook wb) {
            XSSFColor green = new XSSFColor(new byte[] {0, (byte) 0x72, (byte) 0x36}, null); // flag green
            XSSFColor light = new XSSFColor(new byte[] {(byte) 0xE9, (byte) 0xF8, (byte) 0xEF}, null);
            XSSFColor lightReq = new XSSFColor(new byte[] {(byte) 0xFF, (byte) 0xF3, (byte) 0xC4}, null);

            Font white = wb.createFont();
            white.setBold(true);
            white.setColor(org.apache.poi.ss.usermodel.IndexedColors.WHITE.getIndex());
            Font boldFont = wb.createFont();
            boldFont.setBold(true);
            Font titleFont = wb.createFont();
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 14);

            band = wb.createCellStyle();
            ((XSSFCellStyle) band).setFillForegroundColor(green);
            band.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            band.setFont(white);
            band.setAlignment(HorizontalAlignment.CENTER);

            header = wb.createCellStyle();
            ((XSSFCellStyle) header).setFillForegroundColor(light);
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            header.setFont(boldFont);
            header.setWrapText(true);
            header.setVerticalAlignment(VerticalAlignment.TOP);

            headerReq = wb.createCellStyle();
            headerReq.cloneStyleFrom(header);
            ((XSSFCellStyle) headerReq).setFillForegroundColor(lightReq);

            machine = wb.createCellStyle();
            Font small = wb.createFont();
            small.setColor(org.apache.poi.ss.usermodel.IndexedColors.GREY_50_PERCENT.getIndex());
            machine.setFont(small);

            // Generated ref cells: greyed + bold to read as read-only.
            XSSFColor grey = new XSSFColor(new byte[] {(byte) 0xEF, (byte) 0xEF, (byte) 0xF1}, null);
            refLocked = wb.createCellStyle();
            ((XSSFCellStyle) refLocked).setFillForegroundColor(grey);
            refLocked.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            refLocked.setFont(boldFont);

            title = wb.createCellStyle();
            title.setFont(titleFont);

            bold = wb.createCellStyle();
            bold.setFont(boldFont);

            note = wb.createCellStyle();
            Font noteFont = wb.createFont();
            noteFont.setItalic(true);
            noteFont.setColor(org.apache.poi.ss.usermodel.IndexedColors.DARK_RED.getIndex());
            note.setFont(noteFont);

            wrap = wb.createCellStyle();
            wrap.setWrapText(true);
        }
    }
}
