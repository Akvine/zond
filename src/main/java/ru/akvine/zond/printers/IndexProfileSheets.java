package ru.akvine.zond.printers;

import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import ru.akvine.zond.models.IndexProfile;
import ru.akvine.zond.models.RuleTiming;

import java.util.List;

/** Разбивка длительности не меняет привычные итоговые числа на первом листе. */
public final class IndexProfileSheets {
    private static final double NANOS_PER_MS = 1_000_000.0;
    private static final double BYTES_PER_MIB = 1_048_576.0;

    private IndexProfileSheets() {
    }

    public static void write(Workbook workbook, List<RuleTiming> timings) {
        if (timings.stream().noneMatch(timing -> !timing.indexes().isEmpty())) {
            return;
        }
        CellStyle header = header(workbook);
        CellStyle numeric = workbook.createCellStyle();
        numeric.setDataFormat(workbook.createDataFormat().getFormat("0.000"));
        Sheet rules = sheet(workbook, header, "Профиль правил", "Код", "Правило", "Всего, мс", "Правило, мс",
                "Индексы, мс", "Ожидание, мс", "Всего, МиБ", "Правило, МиБ");
        Sheet indexes = sheet(workbook, header, "Общие индексы", "Код", "Индекс", "Построений", "Работа, мс",
                "Ожидание, мс", "Выделено, МиБ");
        for (RuleTiming timing : timings) {
            Row row = add(rules, timing.code(), timing.name());
            number(row, 2, timing.nanos() / NANOS_PER_MS, numeric);
            number(row, 3, timing.ownNanos() / NANOS_PER_MS, numeric);
            number(row, 4, timing.indexNanos() / NANOS_PER_MS, numeric);
            number(row, 5, timing.waitingNanos() / NANOS_PER_MS, numeric);
            if (timing.allocatedBytes() >= 0) {
                number(row, 6, timing.allocatedBytes() / BYTES_PER_MIB, numeric);
                number(row, 7, timing.ownBytes() / BYTES_PER_MIB, numeric);
            }
            for (IndexProfile.Timing index : timing.indexes()) {
                Row detail = add(indexes, timing.code(), index.name());
                detail.createCell(2).setCellValue(index.builds());
                number(detail, 3, index.nanos() / NANOS_PER_MS, numeric);
                number(detail, 4, index.waitingNanos() / NANOS_PER_MS, numeric);
                if (index.allocatedBytes() >= 0) {
                    number(detail, 5, index.allocatedBytes() / BYTES_PER_MIB, numeric);
                }
            }
        }
        for (Sheet sheet : List.of(rules, indexes)) {
            sheet.setAutoFilter(new CellRangeAddress(0, sheet.getLastRowNum(), 0, sheet.getRow(0).getLastCellNum() - 1));
        }
    }

    private static Row add(Sheet sheet, String code, String label) {
        Row row = sheet.createRow(sheet.getLastRowNum() + 1);
        row.createCell(0).setCellValue(code);
        row.createCell(1).setCellValue(label);
        return row;
    }

    private static void number(Row row, int column, double value, CellStyle numeric) {
        row.createCell(column).setCellValue(value);
        row.getCell(column).setCellStyle(numeric);
    }

    private static Sheet sheet(Workbook workbook, CellStyle style, String title, String... columns) {
        Sheet sheet = workbook.createSheet(title);
        Row row = sheet.createRow(0);
        sheet.createFreezePane(2, 1);
        for (int i = 0; i < columns.length; i++) {
            row.createCell(i).setCellValue(columns[i]);
            row.getCell(i).setCellStyle(style);
            sheet.setColumnWidth(i, (i == 1 ? 56 : 20) * 256);
        }
        return sheet;
    }

    private static CellStyle header(Workbook workbook) {
        Font font = workbook.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.WHITE.getIndex());
        CellStyle style = workbook.createCellStyle();
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
        style.setFont(font);
        return style;
    }
}
