package com.fluia.transfer;

import com.fluia.transfer.Template.Column;
import com.fluia.transfer.Template.Kind;
import com.fluia.transfer.Template.Source;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** Escribe los Excel que la persona llena: una hoja por plantilla, las instrucciones y las listas para elegir. */
final class TemplateWriter {
    static final int ROWS = 500;
    static final String LISTS = "Opciones";

    private TemplateWriter() {}

    /** filled: filas que ya trae la hoja, como las categorías del hogar. */
    static byte[] write(List<Template> templates, Map<Template, List<List<Object>>> filled, Map<Source, List<String>> values, Map<String, String> categories, boolean samples, LocalDate today) throws IOException {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            CellStyle required = header(book, IndexedColors.DARK_TEAL), optional = header(book, IndexedColors.GREY_50_PERCENT);
            CellStyle money = format(book, "#,##0.00"), date = format(book, "dd/mm/yyyy"), rate = format(book, "0.####"), text = format(book, "@"), wrap = book.createCellStyle();
            wrap.setWrapText(true);
            List<XSSFSheet> sheets = templates.stream().map(t -> book.createSheet(t.sheet)).toList();
            var help = book.createSheet("Instrucciones");
            var lists = book.createSheet(LISTS);
            Map<List<String>, String> written = new LinkedHashMap<>();
            for (int s = 0; s < templates.size(); s++) {
                Template t = templates.get(s);
                XSSFSheet sheet = sheets.get(s);
                var head = sheet.createRow(0);
                sheet.createFreezePane(1, 1);
                for (int c = 0; c < t.columns.size(); c++) {
                    Column column = t.columns.get(c);
                    var cell = head.createCell(c);
                    cell.setCellValue(column.header());
                    cell.setCellStyle(column.required() ? required : optional);
                    sheet.setColumnWidth(c, Math.clamp(column.header().length() + 4, 15, 34) * 256);
                    CellStyle style = style(column.kind(), money, date, rate, text);
                    if (style != null) sheet.setDefaultColumnStyle(c, style);
                    List<String> options = column.choices() != null ? List.copyOf(column.choices().keySet()) : column.source() != null ? values.getOrDefault(column.source(), List.of()) : List.of();
                    if (!options.isEmpty()) validate(sheet, c, lists, written, options, column);
                }
                List<List<Object>> content = new ArrayList<>(filled.getOrDefault(t, List.of()));
                if (samples) content.addAll(t.samples(today));
                for (List<Object> sample : content) {
                    var row = sheet.createRow(sheet.getLastRowNum() + 1);
                    for (int c = 0; c < sample.size(); c++) {
                        if (sample.get(c) == null) continue;
                        var cell = row.createCell(c);
                        CellStyle style = style(t.columns.get(c).kind(), money, date, rate, text);
                        if (style != null) cell.setCellStyle(style);
                        switch (sample.get(c)) {
                            case Number n -> cell.setCellValue(n.doubleValue());
                            case LocalDate d -> cell.setCellValue(d);
                            case Object o -> cell.setCellValue(o.toString().startsWith("@") ? categories.getOrDefault(o.toString().substring(1), "") : o.toString());
                        }
                    }
                }
            }
            instructions(help, templates, required, wrap, samples);
            int at = 0;
            for (var list : written.entrySet()) {
                cell(lists, 0, at, list.getValue()).setCellStyle(required);
                for (int r = 0; r < list.getKey().size(); r++) cell(lists, r + 1, at, list.getKey().get(r));
                lists.setColumnWidth(at++, 32 * 256);
            }
            lists.createFreezePane(0, 1);
            book.write(out);
            return out.toByteArray();
        }
    }

    private static Cell cell(XSSFSheet sheet, int row, int column, String value) {
        var cell = (sheet.getRow(row) == null ? sheet.createRow(row) : sheet.getRow(row)).createCell(column);
        cell.setCellValue(value);
        return cell;
    }

    private static CellStyle style(Kind kind, CellStyle money, CellStyle date, CellStyle rate, CellStyle text) {
        return switch (kind) { case MONEY, SIGNED -> money; case DATE, PAST -> date; case RATE -> rate; case DIGITS, TEXT -> text; default -> null; };
    }

    private static void validate(XSSFSheet sheet, int column, XSSFSheet lists, Map<List<String>, String> written, List<String> options, Column definition) {
        written.putIfAbsent(options, definition.name());
        int at = List.copyOf(written.keySet()).indexOf(options);
        String letter = CellReference.convertNumToColString(at);
        var helper = sheet.getDataValidationHelper();
        var rule = helper.createValidation(helper.createFormulaListConstraint(LISTS + "!$" + letter + "$2:$" + letter + "$" + (options.size() + 1)), new CellRangeAddressList(1, ROWS, column, column));
        rule.setSuppressDropDownArrow(true); // en .xlsx, POI muestra la flecha con este valor
        // Las listas del hogar solo sugieren: el nombre puede venir en otra hoja del mismo archivo.
        rule.setShowErrorBox(definition.choices() != null);
        rule.createErrorBox("FLUIA", "Elige un valor de la lista");
        sheet.addValidationData(rule);
    }

    private static void instructions(XSSFSheet sheet, List<Template> templates, CellStyle head, CellStyle wrap, boolean samples) {
        List<String> intro = new ArrayList<>(List.of("Llena una fila por registro. Las columnas con * son obligatorias; las demás pueden quedar vacías.", "No cambies los títulos de las columnas. Escribe las fechas como día/mes/año.",
                "La hoja Opciones muestra lo que puedes elegir hoy en tu FLUIA: tipos, entidades, cuentas y categorías con sus subcategorías.",
                "Guarda el archivo y súbelo en FLUIA, en Importar. Antes de guardar verás cada fila y sus errores."));
        if (samples) intro.add("Las filas con «" + Template.SAMPLE + "» son ficticias. Bórralas antes de cargar tus datos.");
        int r = 0;
        for (String line : intro) sheet.createRow(r++).createCell(0).setCellValue(line);
        for (Template t : templates) {
            sheet.createRow(++r).createCell(0).setCellValue(t.sheet + ": " + t.purpose);
            var row = sheet.createRow(++r);
            String[] titles = {"Columna", "¿Obligatoria?", "Qué escribir"};
            for (int c = 0; c < titles.length; c++) { row.createCell(c).setCellValue(titles[c]); row.getCell(c).setCellStyle(head); }
            for (Column c : t.columns) {
                row = sheet.createRow(++r);
                row.createCell(0).setCellValue(c.name());
                row.createCell(1).setCellValue(c.required() ? "Sí" : "No");
                row.createCell(2).setCellValue(c.help() + (c.kind() == Kind.CHOICE ? ". Opciones: " + String.join("; ", c.choices().keySet()) : ""));
                row.getCell(2).setCellStyle(wrap);
            }
            r++;
        }
        sheet.setColumnWidth(0, 32 * 256); sheet.setColumnWidth(1, 14 * 256); sheet.setColumnWidth(2, 90 * 256);
    }

    private static CellStyle header(XSSFWorkbook book, IndexedColors color) {
        var font = book.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.WHITE.getIndex());
        var style = book.createCellStyle();
        style.setFont(font);
        style.setFillForegroundColor(color.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return style;
    }

    private static CellStyle format(XSSFWorkbook book, String pattern) {
        var style = book.createCellStyle();
        style.setDataFormat(book.createDataFormat().getFormat(pattern));
        return style;
    }
}
