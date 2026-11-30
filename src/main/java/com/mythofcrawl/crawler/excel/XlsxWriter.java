package com.mythofcrawl.crawler.excel;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Minimal zero-dependency OOXML (.xlsx) writer.
 *
 * <p>Writes inline strings (never formulas, so cell text like {@code =cmd|...} can never execute),
 * numbers, a bold/filled frozen header row with auto-filter, wrapped text, per-cell highlight fills and
 * column widths. Output re-opens in Excel, LibreOffice, Google Sheets and {@link SimpleXlsxReader}.
 */
public final class XlsxWriter {

    /** Cell styles (index into cellXfs). */
    public enum Style {
        NORMAL(0), HEADER(1), WRAP(2), WARN(3), OK(4), DANGER(5), INFO(6), MONO(7), TITLE(8);

        final int xf;

        Style(int xf) {
            this.xf = xf;
        }
    }

    /** One cell value with an optional style. */
    public static final class Cell {
        final Object value;
        final Style style;

        public Cell(Object value, Style style) {
            this.value = value;
            this.style = style != null ? style : Style.NORMAL;
        }
    }

    public static Cell cell(Object value, Style style) {
        return new Cell(value, style);
    }

    /** One worksheet. Rows hold either raw values (String/Number/Boolean) or {@link Cell}s. */
    public static final class Sheet {
        final String name;
        final List<String> headers = new ArrayList<>();
        final List<Integer> widths = new ArrayList<>();
        final List<List<Object>> rows = new ArrayList<>();
        final List<List<Object>> preambleRows = new ArrayList<>();
        Style defaultRowStyle = Style.NORMAL;

        Sheet(String name) {
            this.name = name;
        }

        /** Adds a column with its width in characters. */
        public Sheet column(String header, int widthChars) {
            headers.add(header);
            widths.add(widthChars);
            return this;
        }

        public Sheet row(List<Object> values) {
            rows.add(values);
            return this;
        }

        public Sheet row(Object... values) {
            List<Object> r = new ArrayList<>();
            for (Object v : values) {
                r.add(v);
            }
            rows.add(r);
            return this;
        }

        /** Free-form rows written above the header (title / notes). The header follows them. */
        public Sheet preamble(Object... values) {
            List<Object> r = new ArrayList<>();
            for (Object v : values) {
                r.add(v);
            }
            preambleRows.add(r);
            return this;
        }

        public Sheet wrapByDefault() {
            this.defaultRowStyle = Style.WRAP;
            return this;
        }

        public int rowCount() {
            return rows.size();
        }
    }

    private static final int MAX_CELL_CHARS = 32000;

    private final List<Sheet> sheets = new ArrayList<>();
    private final Set<String> usedNames = new HashSet<>();

    public Sheet addSheet(String rawName) {
        String name = safeSheetName(rawName);
        String base = name;
        int n = 2;
        while (usedNames.contains(name.toLowerCase(Locale.ROOT))) {
            String suffix = " (" + n++ + ")";
            name = base.substring(0, Math.min(base.length(), 31 - suffix.length())) + suffix;
        }
        usedNames.add(name.toLowerCase(Locale.ROOT));
        Sheet s = new Sheet(name);
        sheets.add(s);
        return s;
    }

    public void write(File file) throws IOException {
        try (OutputStream os = Files.newOutputStream(file.toPath())) {
            write(os);
        }
    }

    public void write(OutputStream os) throws IOException {
        if (sheets.isEmpty()) {
            addSheet("Sheet1");
        }
        ZipOutputStream zip = new ZipOutputStream(os, StandardCharsets.UTF_8);
        put(zip, "[Content_Types].xml", contentTypes());
        put(zip, "_rels/.rels",
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>"
                + "<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties\" Target=\"docProps/app.xml\"/>"
                + "</Relationships>");
        put(zip, "docProps/app.xml",
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\">"
                + "<Application>theMythOfCrawl Crawler</Application></Properties>");
        put(zip, "docProps/core.xml",
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                + "<dc:title>API Inventory</dc:title><dc:creator>theMythOfCrawl</dc:creator>"
                + "</cp:coreProperties>");
        put(zip, "xl/workbook.xml", workbook());
        put(zip, "xl/_rels/workbook.xml.rels", workbookRels());
        put(zip, "xl/styles.xml", styles());
        for (int i = 0; i < sheets.size(); i++) {
            put(zip, "xl/worksheets/sheet" + (i + 1) + ".xml", sheetXml(sheets.get(i)));
        }
        zip.finish();
        zip.flush();
    }

    // ------------------------------------------------------------------ parts

    private String contentTypes() {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
          .append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">")
          .append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
          .append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>")
          .append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>")
          .append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>")
          .append("<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>")
          .append("<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>");
        for (int i = 0; i < sheets.size(); i++) {
            sb.append("<Override PartName=\"/xl/worksheets/sheet").append(i + 1)
              .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
        }
        sb.append("</Types>");
        return sb.toString();
    }

    private String workbook() {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
          .append("<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" ")
          .append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>");
        for (int i = 0; i < sheets.size(); i++) {
            sb.append("<sheet name=\"").append(xml(sheets.get(i).name)).append("\" sheetId=\"").append(i + 1)
              .append("\" r:id=\"rId").append(i + 1).append("\"/>");
        }
        sb.append("</sheets><definedNames>");
        for (int i = 0; i < sheets.size(); i++) {
            Sheet s = sheets.get(i);
            if (!s.headers.isEmpty()) {
                int headerRow = s.preambleRows.size() + 1;
                int lastRow = Math.max(headerRow, headerRow + s.rows.size());
                sb.append("<definedName name=\"_xlnm._FilterDatabase\" localSheetId=\"").append(i)
                  .append("\" hidden=\"1\">'").append(xml(s.name.replace("'", "''"))).append("'!$A$").append(headerRow)
                  .append(":$").append(colName(s.headers.size() - 1)).append('$').append(lastRow).append("</definedName>");
            }
        }
        sb.append("</definedNames></workbook>");
        return sb.toString().replace("<definedNames></definedNames>", "");
    }

    private String workbookRels() {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
          .append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        for (int i = 0; i < sheets.size(); i++) {
            sb.append("<Relationship Id=\"rId").append(i + 1)
              .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
              .append(i + 1).append(".xml\"/>");
        }
        sb.append("<Relationship Id=\"rId").append(sheets.size() + 1)
          .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>");
        sb.append("</Relationships>");
        return sb.toString();
    }

    private static String styles() {
        // fonts: 0 normal, 1 bold, 2 mono, 3 bold large
        // fills: 0 none, 1 gray125 (required), 2 header blue, 3 warn yellow, 4 ok green, 5 danger red, 6 info blue-light
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
            + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
            + "<fonts count=\"4\">"
            + "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>"
            + "<font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Calibri\"/></font>"
            + "<font><sz val=\"10\"/><name val=\"Consolas\"/></font>"
            + "<font><b/><sz val=\"14\"/><name val=\"Calibri\"/></font>"
            + "</fonts>"
            + "<fills count=\"7\">"
            + "<fill><patternFill patternType=\"none\"/></fill>"
            + "<fill><patternFill patternType=\"gray125\"/></fill>"
            + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF1F4E79\"/><bgColor indexed=\"64\"/></patternFill></fill>"
            + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFFFF2CC\"/><bgColor indexed=\"64\"/></patternFill></fill>"
            + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFE2EFDA\"/><bgColor indexed=\"64\"/></patternFill></fill>"
            + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFF8CBAD\"/><bgColor indexed=\"64\"/></patternFill></fill>"
            + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFDDEBF7\"/><bgColor indexed=\"64\"/></patternFill></fill>"
            + "</fills>"
            + "<borders count=\"2\">"
            + "<border><left/><right/><top/><bottom/><diagonal/></border>"
            + "<border><left style=\"thin\"><color rgb=\"FFBFBFBF\"/></left><right style=\"thin\"><color rgb=\"FFBFBFBF\"/></right>"
            + "<top style=\"thin\"><color rgb=\"FFBFBFBF\"/></top><bottom style=\"thin\"><color rgb=\"FFBFBFBF\"/></bottom><diagonal/></border>"
            + "</borders>"
            + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
            + "<cellXfs count=\"9\">"
            + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\"><alignment vertical=\"top\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"center\" wrapText=\"1\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"3\" borderId=\"1\" xfId=\"0\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"4\" borderId=\"1\" xfId=\"0\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"5\" borderId=\"1\" xfId=\"0\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"6\" borderId=\"1\" xfId=\"0\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
            + "<xf numFmtId=\"0\" fontId=\"3\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyFont=\"1\"/>"
            + "</cellXfs>"
            + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
            + "</styleSheet>";
    }

    private static String sheetXml(Sheet s) {
        StringBuilder sb = new StringBuilder(4096 + s.rows.size() * 256);
        int headerRow = s.preambleRows.size() + 1;
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
          .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" ")
          .append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">");
        if (!s.headers.isEmpty()) {
            sb.append("<sheetViews><sheetView workbookViewId=\"0\"><pane ySplit=\"").append(headerRow)
              .append("\" topLeftCell=\"A").append(headerRow + 1)
              .append("\" activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews>");
        }
        if (!s.widths.isEmpty()) {
            sb.append("<cols>");
            for (int i = 0; i < s.widths.size(); i++) {
                int w = Math.max(4, Math.min(120, s.widths.get(i)));
                sb.append("<col min=\"").append(i + 1).append("\" max=\"").append(i + 1)
                  .append("\" width=\"").append(w).append("\" customWidth=\"1\"/>");
            }
            sb.append("</cols>");
        }
        sb.append("<sheetData>");
        int r = 1;
        for (List<Object> pre : s.preambleRows) {
            appendRow(sb, r++, pre, Style.NORMAL, r == 2 ? Style.TITLE : Style.NORMAL);
        }
        if (!s.headers.isEmpty()) {
            List<Object> hdr = new ArrayList<>(s.headers);
            appendRow(sb, r++, hdr, Style.HEADER, null);
        }
        for (List<Object> row : s.rows) {
            appendRow(sb, r++, row, s.defaultRowStyle, null);
        }
        sb.append("</sheetData>");
        if (!s.headers.isEmpty()) {
            int lastRow = Math.max(headerRow, headerRow + s.rows.size());
            sb.append("<autoFilter ref=\"A").append(headerRow).append(':')
              .append(colName(s.headers.size() - 1)).append(lastRow).append("\"/>");
        }
        sb.append("</worksheet>");
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, int rowNum, List<Object> values, Style defStyle, Style firstCellStyle) {
        sb.append("<row r=\"").append(rowNum).append("\">");
        for (int c = 0; c < values.size(); c++) {
            Object v = values.get(c);
            Style st = defStyle;
            if (c == 0 && firstCellStyle != null) {
                st = firstCellStyle;
            }
            if (v instanceof Cell) {
                st = ((Cell) v).style;
                v = ((Cell) v).value;
            }
            if (v == null) {
                continue;
            }
            String ref = colName(c) + rowNum;
            if (v instanceof Number && !(v instanceof Double && (((Double) v).isNaN() || ((Double) v).isInfinite()))) {
                sb.append("<c r=\"").append(ref).append("\" s=\"").append(st.xf).append("\"><v>")
                  .append(v).append("</v></c>");
            } else {
                String text = String.valueOf(v);
                if (text.isEmpty()) {
                    sb.append("<c r=\"").append(ref).append("\" s=\"").append(st.xf).append("\"/>");
                    continue;
                }
                if (text.length() > MAX_CELL_CHARS) {
                    text = text.substring(0, MAX_CELL_CHARS) + " ...[cắt bớt]";
                }
                sb.append("<c r=\"").append(ref).append("\" s=\"").append(st.xf).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                  .append(xml(text)).append("</t></is></c>");
            }
        }
        sb.append("</row>");
    }

    // ------------------------------------------------------------------ helpers

    static String colName(int idx) {
        StringBuilder sb = new StringBuilder();
        int n = idx + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            sb.insert(0, (char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return sb.toString();
    }

    static String safeSheetName(String raw) {
        String n = raw == null ? "Sheet" : raw.replaceAll("[\\[\\]:*?/\\\\]", " ").trim();
        if (n.startsWith("'")) {
            n = n.substring(1);
        }
        if (n.isEmpty()) {
            n = "Sheet";
        }
        return n.length() > 31 ? n.substring(0, 31) : n;
    }

    /** XML-escapes and drops characters that are illegal in XML 1.0 (control chars except TAB/LF/CR). */
    static String xml(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                default:
                    if (ch == 0x9 || ch == 0xA || ch == 0xD || (ch >= 0x20 && ch <= 0xD7FF)
                        || (ch >= 0xE000 && ch <= 0xFFFD)) {
                        sb.append(ch);
                    } else if (Character.isHighSurrogate(ch) && i + 1 < s.length()
                        && Character.isLowSurrogate(s.charAt(i + 1))) {
                        sb.append(ch).append(s.charAt(++i));
                    }
                    break;
            }
        }
        return sb.toString();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
