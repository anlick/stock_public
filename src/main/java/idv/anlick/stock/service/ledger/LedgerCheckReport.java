package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCheckResult.DailyLine;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Difference;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Outcome;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Tally;
import idv.anlick.stock.service.ledger.LedgerWorkbook.Warning;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;

/**
 * reports/ledger-check-&lt;台北時間&gt;.xlsx：摘要、不一致、每日增減、警告四個工作表。
 * 數字存成數值儲存格、不限制小數位數，才看得出很小的差額。每次都新開一個檔，不覆寫。
 */
final class LedgerCheckReport {

    static final String SUMMARY = "摘要";
    static final String DIFFERENCES = "不一致";
    static final String DAILY = "每日增減";
    static final String WARNINGS = "警告";
    static final String TOTAL = "合計";
    static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final XSSFWorkbook workbook;
    private final CellStyle header;
    private final CellStyle date;
    private final CellStyle dateTime;

    private LedgerCheckReport(XSSFWorkbook workbook) {
        this.workbook = workbook;
        Font bold = workbook.createFont();
        bold.setBold(true);
        header = workbook.createCellStyle();
        header.setFont(bold);
        date = format("yyyy-mm-dd");
        dateTime = format("yyyy-mm-dd hh:mm:ss");
    }

    private CellStyle format(String pattern) {
        CellStyle style = workbook.createCellStyle();
        style.setDataFormat(workbook.createDataFormat().getFormat(pattern));
        return style;
    }

    /** 寫出新檔並回傳路徑；同名檔已存在時加 -2、-3。寫到一半失敗時不留下檔案。 */
    static Path write(Path dir, Instant now, Path dbFile, LedgerStore.Contents contents, LedgerCheckResult result)
            throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            LedgerCheckReport report = new LedgerCheckReport(workbook);
            report.summary(dbFile, contents, result);
            report.differences(result.differences());
            report.daily(result.dailyLines());
            report.warnings(result.warnings());
            Files.createDirectories(dir);
            Path file = createFile(dir, "ledger-check-" + FILE_TIME.format(now.atZone(TAIPEI)));
            try (OutputStream output = Files.newOutputStream(file, StandardOpenOption.WRITE)) {
                workbook.write(output);
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(file);
                throw e;
            }
            return file;
        }
    }

    private static Path createFile(Path dir, String base) throws IOException {
        for (int i = 1; ; i++) {
            try {
                return Files.createFile(dir.resolve(base + (i == 1 ? "" : "-" + i) + ".xlsx"));
            } catch (FileAlreadyExistsException e) {
                // 換下一個編號
            }
        }
    }

    private void summary(Path dbFile, LedgerStore.Contents contents, LedgerCheckResult result) {
        Sheet sheet = workbook.createSheet(SUMMARY);
        int r = row(sheet, 0, header, "項目", "值");
        r = row(sheet, r, null, "來源檔名", contents.meta().sourceFile());
        r = row(sheet, r, null, "來源最後存檔時間（台北）", taipei(contents.meta().sourceModified()));
        r = row(sheet, r, null, "匯入時間（台北）", taipei(contents.meta().importedAt()));
        r = row(sheet, r, null, "資料庫", dbFile.toString());
        for (LedgerTable table : LedgerTable.values()) {
            r = row(sheet, r, null, table.tableName() + " 筆數", contents.rows().get(table).size());
        }
        r = row(sheet, r + 1, header, "工作表", "類別", "比對格數", "一致", "不一致", "已知差異", "無法比對");
        int[] totals = new int[Outcome.values().length];
        for (Tally tally : result.tallies()) {
            for (Outcome outcome : Outcome.values()) {
                totals[outcome.ordinal()] += tally.count(outcome);
            }
            r = row(sheet, r, null, tally.sheet(), tally.kind(), tally.compared(), tally.count(Outcome.MATCHED),
                    tally.count(Outcome.MISMATCHED), tally.count(Outcome.KNOWN), tally.count(Outcome.UNCOMPARABLE));
        }
        row(sheet, r, header, TOTAL, null, Arrays.stream(totals).sum(), totals[0], totals[1], totals[2], totals[3]);
        widths(sheet, 28, 24, 11, 11, 11, 11, 11);
    }

    private void differences(List<Difference> differences) {
        Sheet sheet = workbook.createSheet(DIFFERENCES);
        int r = row(sheet, 0, header, "工作表", "儲存格", "日期 / Ticker / 標籤", "欄位", "xlsx 存檔值", "Java 計算值", "差額",
                "分類", "備註");
        for (Difference d : differences) {
            r = row(sheet, r, null, d.sheet(), d.cell(), d.key(), d.column(), d.saved(), d.computed(), d.gap(),
                    d.outcome().label(), d.note());
        }
        widths(sheet, 14, 14, 20, 20, 20, 20, 16, 11, 40);
        sheet.createFreezePane(0, 1);
    }

    private void daily(List<DailyLine> lines) {
        Sheet sheet = workbook.createSheet(DAILY);
        int r = row(sheet, 0, header, "日期", "總資產 (USD)", "備註", "xlsx 存檔值", "Java 計算值", "差額");
        for (DailyLine line : lines) {
            r = row(sheet, r, null, line.date(), line.totalUsd(), line.note(), line.saved(), line.computed(),
                    line.gap());
        }
        widths(sheet, 12, 16, 20, 16, 16, 16);
        sheet.createFreezePane(0, 1);
    }

    private void warnings(List<Warning> warnings) {
        Sheet sheet = workbook.createSheet(WARNINGS);
        int r = row(sheet, 0, header, "類別", "工作表", "內容");
        for (Warning warning : warnings) {
            r = row(sheet, r, null, warning.category(), warning.sheet(), warning.message());
        }
        widths(sheet, 18, 16, 100);
        sheet.createFreezePane(0, 1);
    }

    private static LocalDateTime taipei(Instant instant) {
        return LocalDateTime.ofInstant(instant, TAIPEI);
    }

    /** 寫一列，回傳下一列的列號；null 留空白。 */
    private int row(Sheet sheet, int r, CellStyle style, Object... values) {
        Row row = sheet.createRow(r);
        for (int c = 0; c < values.length; c++) {
            Object value = values[c];
            if (value == null) {
                continue;
            }
            Cell cell = row.createCell(c);
            if (value instanceof Number number) {
                cell.setCellValue(number.doubleValue());
            } else if (value instanceof LocalDateTime time) {
                cell.setCellValue(time);
                cell.setCellStyle(dateTime);
            } else if (value instanceof LocalDate day) {
                cell.setCellValue(day);
                cell.setCellStyle(date);
            } else {
                cell.setCellValue(value.toString());
            }
            if (style != null) {
                cell.setCellStyle(style);
            }
        }
        return r + 1;
    }

    private static void widths(Sheet sheet, int... widths) {
        for (int c = 0; c < widths.length; c++) {
            sheet.setColumnWidth(c, widths[c] * 256);
        }
    }
}
