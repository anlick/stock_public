package idv.anlick.stock.service.ledger;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 規格階段 4 的共同測試資料：範例帳本（版本 3）、E1（範例帳本用範本當底稿匯出的檔，當作 portfolio-now.xlsx）、
 * 亂碼 xlsx、網頁寫入（2b 的 LedgerEditor，會設定網頁記帳旗標）。全部是虛構資料，建立在測試的暫存資料夾。
 * <p>
 * 範例帳本與 E1 建一次（{@link #originals}），每個測試再複製一份（{@link #LedgerSwitchFixture}）。
 */
public final class LedgerSwitchFixture {

    /** 比對的 AC：美東週一 03:40（台北 16:40）。 */
    public static final Clock COMPARE_CLOCK = Clock.fixed(Instant.parse("2026-12-07T08:40:00Z"), ZoneOffset.UTC);
    /** 訊號的 AC：美東週一 10:00。 */
    public static final Clock SIGNAL_CLOCK = Clock.fixed(Instant.parse("2026-12-07T15:00:00Z"), ZoneOffset.UTC);
    /** 網頁 add BUY（2b AC-5）：之後 AAA 100 股、平均成本 10.69756875、現金餘額 8,597.838。 */
    public static final String BUY =
            "{\"date\":\"2026-01-12\",\"type\":\"buy\",\"ticker\":\" aaa\",\"shares\":10,\"price\":11,\"fee\":0.011}";
    /** 網頁 add SELL：AAA 全部賣出（AC-7 e）。 */
    public static final String SELL_ALL =
            "{\"date\":\"2026-03-10\",\"type\":\"SELL\",\"ticker\":\"AAA\",\"shares\":90,\"price\":13,\"fee\":0}";
    /** b 的 3 項。 */
    public static final List<String> BUY_ITEMS = List.of(
            "AAA 持有股數：xlsx 90、網頁 100",
            "AAA 平均成本：xlsx 10.6773、網頁 10.6976",
            "現金餘額：xlsx 8,707.85、網頁 8,597.84");
    /** log 檢查：log 不能出現這些文字（代號、金額、股數）。 */
    public static final List<String> LOG_FORBIDDEN =
            List.of("AAA", "BBB", "CCC", "8707.849", "8,707.85", "10.6773", "8597.838", "9877.849");

    /** 只建一次的範例帳本與 E1。 */
    public record Originals(Path sample, Path e1) {
    }

    private final Path dir;
    private final Path db;
    private final Path workbook;

    /** 範例帳本（{@link LedgerTestDatabases#sample}）與 E1，建在 dir 底下。 */
    public static Originals originals(Path dir) throws Exception {
        Path sample = LedgerTestDatabases.sample(dir.resolve("sample"));
        LedgerExportFixture export = new LedgerExportFixture(dir.resolve("e1"), sample);
        Path e1 = export.export().file();
        return new Originals(sample, e1);
    }

    /** 範例帳本複製到 dir/data/portfolio-ledger.db，E1 複製成 dir/portfolio-now.xlsx。 */
    public LedgerSwitchFixture(Path dir, Originals originals) throws Exception {
        this.dir = dir;
        this.db = LedgerTestDatabases.copy(originals.sample(), dir.resolve("data/portfolio-ledger.db"));
        this.workbook = dir.resolve("portfolio-now.xlsx");
        Files.copy(originals.e1(), workbook, StandardCopyOption.REPLACE_EXISTING);
    }

    public Path dir() {
        return dir;
    }

    public Path db() {
        return db;
    }

    /** E1 的副本（portfolio-now.xlsx）。 */
    public Path workbook() {
        return workbook;
    }

    public Path backups() {
        return dir.resolve("backups");
    }

    public LedgerDatabase database() {
        return new LedgerDatabase(db.toString());
    }

    // ---- 網頁寫入（2b 的 LedgerEditor）----

    /** 經 LedgerEditor 寫入；row 是 JSON 物件的原文。 */
    public void edit(String table, String action, Integer seq, String row, boolean allowOversell) throws Exception {
        long revision = LedgerStore.read(db).meta().revision();
        StringBuilder body = new StringBuilder("{\"revision\":" + revision + ",\"table\":\"" + table
                + "\",\"action\":\"" + action + "\"");
        if (seq != null) {
            body.append(",\"seq\":").append(seq);
        }
        if (row != null) {
            body.append(",\"row\":").append(row);
        }
        if (allowOversell) {
            body.append(",\"allowOversell\":true");
        }
        LedgerDatabase database = database();
        new LedgerEditor(database, new LedgerBackup(database, backups().toString(), 30, LedgerExportFixture.CLOCK),
                LedgerExportFixture.CLOCK).edit(LedgerExportFixture.JSON.readTree(body.append('}').toString()));
    }

    /** 網頁 add 一筆交易。 */
    public void addTransaction(String row) throws Exception {
        edit("transactions", "add", null, row, false);
    }

    /** 網頁 add BUY（{@link #BUY}）。 */
    public void addBuy() throws Exception {
        addTransaction(BUY);
    }

    /** 網頁新增股票（只填 Ticker）。 */
    public void addStock(String ticker) throws Exception {
        edit("stocks", "add", null, "{\"ticker\":\"" + ticker + "\"}", false);
    }

    /** 網頁刪除股票。 */
    public void deleteStock(String ticker) throws Exception {
        Object seq = LedgerTestDatabases.query(db, "SELECT seq FROM stocks WHERE ticker = '" + ticker + "'");
        edit("stocks", "delete", ((Number) seq).intValue(), null, false);
    }

    public void sql(String... statements) throws Exception {
        LedgerTestDatabases.execute(db, statements);
    }

    // ---- 改 E1 的存檔結果（POI）----

    /** Holdings 那一檔的某一欄（「持有股數」或「平均成本」開頭的表頭）改成 value（公式格改存檔結果）。 */
    public void setHolding(String ticker, String header, double value) throws Exception {
        LedgerExportFixture.changeBase(workbook, book -> holdingCell(book, ticker, header).setCellValue(value));
    }

    /** Holdings 那一檔的某一欄的存檔結果。 */
    public double holding(String ticker, String header) throws Exception {
        try (XSSFWorkbook book = LedgerExportFixture.open(workbook)) {
            return holdingCell(book, ticker, header).getNumericCellValue();
        }
    }

    /** Dashboard「現金餘額 (USD)」下方那一格加上 delta。 */
    public void addCash(double delta) throws Exception {
        LedgerExportFixture.changeBase(workbook, book -> {
            Cell cell = below(book, "現金餘額 (USD)");
            cell.setCellValue(cell.getNumericCellValue() + delta);
        });
    }

    /** Dashboard 的標籤文字改掉。 */
    public void renameDashboardLabel(String from, String to) throws Exception {
        LedgerExportFixture.changeBase(workbook, book -> label(book, from).setCellValue(to));
    }

    private static Cell holdingCell(XSSFWorkbook book, String ticker, String header) {
        XSSFSheet sheet = book.getSheet("Holdings");
        DataFormatter formatter = new DataFormatter();
        for (Row row : sheet) {
            Integer tickerColumn = null;
            Integer column = null;
            for (Cell cell : row) {
                String text = formatter.formatCellValue(cell).strip();
                if ("Ticker".equals(text)) {
                    tickerColumn = cell.getColumnIndex();
                } else if (text.startsWith(header)) {
                    column = cell.getColumnIndex();
                }
            }
            if (tickerColumn == null || column == null) {
                continue;
            }
            for (int r = row.getRowNum() + 1; r <= sheet.getLastRowNum(); r++) {
                Row data = sheet.getRow(r);
                Cell name = data == null ? null : data.getCell(tickerColumn);
                if (name != null && text(name).equalsIgnoreCase(ticker)) {
                    return data.getCell(column);
                }
            }
        }
        throw new IllegalArgumentException("Holdings 找不到 " + ticker + " 的 " + header);
    }

    private static Cell label(XSSFWorkbook book, String text) {
        for (Row row : book.getSheet("Dashboard")) {
            for (Cell cell : row) {
                if (text.equals(text(cell))) {
                    return cell;
                }
            }
        }
        throw new IllegalArgumentException("Dashboard 找不到 " + text);
    }

    private static Cell below(XSSFWorkbook book, String text) {
        Cell label = label(book, text);
        return book.getSheet("Dashboard").getRow(label.getRowIndex() + 1).getCell(label.getColumnIndex());
    }

    private static String text(Cell cell) {
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return type == CellType.STRING ? cell.getStringCellValue().strip() : "";
    }

    // ---- 其他 ----

    /** 亂碼 xlsx：1 KB 隨機位元組。 */
    public static Path garbled(Path file) throws Exception {
        byte[] noise = new byte[1024];
        new Random(20261205L).nextBytes(noise);
        Files.createDirectories(file.toAbsolutePath().getParent());
        return Files.write(file, noise);
    }

    /** log 檢查（規格「共同測試資料」）。 */
    public static void assertLogClean(String log) {
        for (String text : LOG_FORBIDDEN) {
            assertFalse(log.contains(text), "log 不能有 " + text + "：" + log);
        }
    }

    /** 換行統一成 \n（訊息用 System.lineSeparator()）。 */
    public static String lf(String text) {
        return text.replace("\r\n", "\n");
    }
}
