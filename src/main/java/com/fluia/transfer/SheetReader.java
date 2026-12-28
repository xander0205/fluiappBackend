package com.fluia.transfer;

import com.fluia.shared.ApiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** Convierte un XLSX o CSV en celdas simples. Trabaja sobre una copia en memoria: el original nunca se toca. */
final class SheetReader {
    static final int MAX_ROWS = 10_000, MAX_COLUMNS = 50, MAX_SHEETS = 20;

    /** number solo existe si la celda es numérica; error marca fórmulas con resultado inválido. */
    record Value(String text, BigDecimal number, boolean error) {
        boolean blank() { return text == null || text.isBlank(); }
    }
    record Sheet(String name, List<List<Value>> rows) {}

    private static final Value EMPTY = new Value(null, null, false);

    private SheetReader() {}

    static List<Sheet> read(byte[] bytes) {
        if (bytes.length == 0) throw ApiException.invalid("El archivo está vacío");
        if (bytes.length > 4 && bytes[0] == 'P' && bytes[1] == 'K') return excel(bytes);
        if (bytes.length > 4 && (bytes[0] & 0xff) == 0xd0 && (bytes[1] & 0xff) == 0xcf) throw ApiException.invalid("Es un Excel antiguo (.xls) o protegido con contraseña. Guárdalo como .xlsx sin contraseña.");
        for (byte b : bytes) if (b == 0) throw ApiException.invalid("El archivo no es un Excel (.xlsx) ni un CSV");
        return List.of(new Sheet("CSV", csv(bytes)));
    }

    private static List<Sheet> excel(byte[] bytes) {
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            if (book.getNumberOfSheets() > MAX_SHEETS) throw ApiException.invalid("El archivo tiene demasiadas hojas");
            List<Sheet> sheets = new ArrayList<>();
            for (var sheet : book) {
                if (sheet.getLastRowNum() >= MAX_ROWS) throw ApiException.invalid("La hoja «" + sheet.getSheetName() + "» supera " + MAX_ROWS + " filas");
                List<List<Value>> rows = new ArrayList<>();
                for (int i = 0; i <= sheet.getLastRowNum(); i++) {
                    var row = sheet.getRow(i);
                    List<Value> cells = new ArrayList<>();
                    if (row != null) for (int c = 0; c < Math.min(row.getLastCellNum(), MAX_COLUMNS); c++) cells.add(value(row.getCell(c)));
                    rows.add(cells);
                }
                sheets.add(new Sheet(sheet.getSheetName(), rows));
            }
            return sheets;
        } catch (ApiException e) { throw e;
        } catch (IOException | RuntimeException e) { throw ApiException.invalid("No pudimos leer el Excel. Puede estar dañado o protegido."); }
    }

    private static Value value(Cell cell) {
        if (cell == null) return EMPTY;
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return switch (type) {
            case STRING -> new Value(cell.getStringCellValue().strip(), null, false);
            case NUMERIC -> {
                if (DateUtil.isCellDateFormatted(cell)) yield new Value(cell.getLocalDateTimeCellValue().toLocalDate().toString(), null, false);
                BigDecimal n = BigDecimal.valueOf(cell.getNumericCellValue()).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
                // El texto conserva más decimales: una tasa puede necesitarlos.
                boolean percent = cell.getCellStyle().getDataFormatString() != null && cell.getCellStyle().getDataFormatString().contains("%");
                yield new Value(BigDecimal.valueOf(cell.getNumericCellValue() * (percent ? 100 : 1)).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + (percent ? "%" : ""), n, false);
            }
            case BOOLEAN -> new Value(String.valueOf(cell.getBooleanCellValue()), null, false);
            case ERROR -> new Value("#ERROR", null, true);
            default -> EMPTY;
        };
    }

    private static List<List<Value>> csv(byte[] bytes) {
        String text;
        try { text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException e) { text = new String(bytes, Charset.forName("windows-1252")); }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        String first = text.lines().filter(l -> !l.isBlank()).findFirst().orElse("");
        char delimiter = ',';
        long best = 0;
        for (char c : new char[] {';', '\t', ','}) { long n = first.chars().filter(x -> x == c).count(); if (n > best) { best = n; delimiter = c; } }
        List<List<Value>> rows = new ArrayList<>();
        try (var parser = CSVFormat.DEFAULT.builder().setDelimiter(delimiter).setIgnoreEmptyLines(false).get().parse(new StringReader(text))) {
            for (CSVRecord r : parser) {
                if (rows.size() >= MAX_ROWS) throw ApiException.invalid("El archivo supera " + MAX_ROWS + " filas");
                List<Value> cells = new ArrayList<>();
                for (int c = 0; c < Math.min(r.size(), MAX_COLUMNS); c++) cells.add(new Value(r.get(c).strip(), null, false));
                rows.add(cells);
            }
        } catch (IOException | java.io.UncheckedIOException e) { throw ApiException.invalid("El CSV tiene comillas o filas mal formadas"); }
        return rows;
    }
}
