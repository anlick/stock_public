package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.PaperAccount.SkipReason;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static idv.anlick.stock.service.backtest.BacktestFixtures.CLOCK;
import static idv.anlick.stock.service.backtest.BacktestFixtures.RULES;
import static idv.anlick.stock.service.backtest.BacktestFixtures.day;
import static idv.anlick.stock.service.backtest.BacktestFixtures.defaultTable;
import static idv.anlick.stock.service.backtest.BacktestFixtures.randomWalk;
import static idv.anlick.stock.service.backtest.BacktestFixtures.writeSettings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回測流程與報表：參數、錯誤、資料不足、交易日曆、設定檔、工作表與說明、效能（AC-3、5、6、8～10、17、23～27）。 */
class BacktestServiceTest {

    @TempDir
    Path dir;

    // ---- 假資料來源 ----

    /** 假 Yahoo：回 [from, to + 1 天] 的日 K（含一根今天還沒收完的）。 */
    static final class FakeYahoo implements BarCache.Source {
        final Map<String, List<DailyBar>> bars;
        final List<LocalDate> starts = new ArrayList<>();

        FakeYahoo(Map<String, List<DailyBar>> bars) {
            this.bars = bars;
        }

        @Override
        public Optional<List<DailyBar>> fetch(String symbol, LocalDate from, LocalDate to) {
            starts.add(from);
            List<DailyBar> list = bars.getOrDefault(symbol, List.of()).stream()
                    .filter(bar -> !bar.date().isBefore(from) && !bar.date().isAfter(to.plusDays(1)))
                    .toList();
            return list.isEmpty() ? Optional.empty() : Optional.of(list);
        }
    }

    /** 可以調整的參數（預設：短期間，跑得快）。 */
    final class Options {
        String capital = "30000";
        String tuningStart = "2024-01-01";
        String tuningEnd = "2024-12-31";
        String validationStart = "2025-01-01";
        String validationEnd = "2025-06-30";
        int warmup = 400;
        boolean finnhubKey = false;
        Path settingsFile = dir.resolve("paper-trading-settings.xlsx");
        Set<String> symbols = Set.of("AAA", "NKE");

        BacktestParams params() {
            return new BacktestParams(capital, tuningStart, tuningEnd, validationStart, validationEnd, "",
                    dir.resolve("reports").resolve("backtest-cache"), warmup, "SPY", Duration.ZERO, Duration.ZERO,
                    settingsFile, dir.resolve("reports"), finnhubKey, RULES);
        }

        SymbolScopes scopes() {
            return new SymbolScopes(symbols, symbols, symbols, SymbolScopes.MAIN_WATCHLIST);
        }
    }

    private static Map<String, List<DailyBar>> data(String... symbols) {
        Map<String, List<DailyBar>> bars = new LinkedHashMap<>();
        long seed = 7;
        for (String symbol : symbols) {
            bars.put(symbol, randomWalk(seed++, day(2021, 1, 4), day(2026, 12, 2), 40 + seed));
        }
        bars.put("SPY", randomWalk(1, day(2021, 1, 4), day(2026, 12, 2), 400));
        return bars;
    }

    private Path run(Options options, Map<String, List<DailyBar>> bars) throws Exception {
        return run(options, new FakeYahoo(bars), (symbol, from, to) -> Optional.of(List.of()), CLOCK);
    }

    private Path run(Options options, BarCache.Source yahoo, EarningsHistory.Source finnhub, Clock clock)
            throws Exception {
        return new BacktestService(options.params(), options.scopes(), yahoo, finnhub, duration -> {
        }, clock).run();
    }

    // ---- 讀報表 ----

    /** 工作表的標題列（第一列）→ 每一列的「標題 → 儲存格」。 */
    static List<Map<String, Cell>> table(Path file, String sheetName) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            return table(workbook.getSheet(sheetName), 0);
        }
    }

    static List<Map<String, Cell>> table(Sheet sheet, int headerRow) {
        Row header = sheet.getRow(headerRow);
        List<Map<String, Cell>> rows = new ArrayList<>();
        for (int r = headerRow + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null || row.getCell(0) == null) {
                break;
            }
            Map<String, Cell> values = new LinkedHashMap<>();
            for (Cell cell : header) {
                values.put(cell.getStringCellValue(), row.getCell(cell.getColumnIndex()));
            }
            rows.add(values);
        }
        return rows;
    }

    static List<String> notes(Path file) throws Exception {
        return table(file, BacktestReport.NOTES).stream()
                .map(row -> row.get(BacktestReport.NOTES).getStringCellValue()).toList();
    }

    static String text(Cell cell) {
        return cell == null ? null : cell.getStringCellValue();
    }

    static double number(Cell cell) {
        assertEquals(CellType.NUMERIC, cell.getCellType());
        return cell.getNumericCellValue();
    }

    static LocalDate date(Cell cell) {
        assertEquals(CellType.NUMERIC, cell.getCellType());
        assertTrue(DateUtil.isCellDateFormatted(cell));
        return cell.getLocalDateTimeCellValue().toLocalDate();
    }

    /** 設定工作表「項目｜值」裡某個項目的值。 */
    static Cell settingValue(Path file, String item) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            Sheet sheet = workbook.getSheet(BacktestReport.SETTINGS);
            for (Row row : sheet) {
                Cell first = row.getCell(0);
                if (first != null && first.getCellType() == CellType.STRING && first.getStringCellValue().equals(item)) {
                    return row.getCell(1);
                }
            }
        }
        return null;
    }

    private static boolean anyContains(List<String> lines, String text) {
        return lines.stream().anyMatch(line -> line.contains(text));
    }

    // ---- AC-23、24、25、26：工作表、說明、設定檔 ----

    @Test
    void reportHasSixSheetsWithNumericCellsAndBalancedBooks() throws Exception {
        writeSettings(dir.resolve("paper-trading-settings.xlsx"), defaultTable());
        byte[] settingsBefore = Files.readAllBytes(dir.resolve("paper-trading-settings.xlsx"));

        Path file = run(new Options(), data("AAA", "NKE"));

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            assertEquals(List.of("摘要", "交易明細", "每日淨值", "略過統計", "設定", "說明"),
                    List.of(workbook.getSheetName(0), workbook.getSheetName(1), workbook.getSheetName(2),
                            workbook.getSheetName(3), workbook.getSheetName(4), workbook.getSheetName(5)));
        }

        // 摘要：2 段期間 × 4 列；帳是平的
        List<Map<String, Cell>> summary = table(file, BacktestReport.SUMMARY);
        assertEquals(8, summary.size());
        assertEquals(List.of("第一組", "第二組", "SPY 買進持有", "等權重買進持有"),
                summary.subList(0, 4).stream().map(row -> text(row.get("組別"))).toList());
        for (Map<String, Cell> row : summary) {
            double expected = number(row.get("起始資金")) + number(row.get("已實現損益（未扣手續費）"))
                    + number(row.get("未實現損益（未扣手續費）")) - number(row.get("手續費合計"));
            assertEquals(number(row.get("期末淨值")), expected, 0.001, text(row.get("組別")));
            assertEquals("0.00%", row.get("總報酬").getCellStyle().getDataFormatString());
            date(row.get("起日"));
        }
        assertEquals(day(2024, 1, 2), date(summary.get(0).get("起日")));
        assertEquals(day(2024, 12, 31), date(summary.get(0).get("迄日")));
        assertEquals(day(2025, 6, 30), date(summary.get(4).get("迄日")));

        // 交易明細的欄位
        List<String> tradeHeaders = BacktestReport.TRADE_COLUMNS.stream().map(BacktestReport.Column::header).toList();
        assertEquals(List.of("期間", "日期", "組別", "代號", "動作", "股數", "成交價", "金額", "手續費", "現金餘額",
                "平均成本", "來源", "強度", "訊號日期", "訊號價", "成交方式", "近似", "出場原因", "損益", "報酬率",
                "持有天數"), tradeHeaders);
        List<Map<String, Cell>> trades = table(file, BacktestReport.TRADES);
        assertFalse(trades.isEmpty());
        for (Map<String, Cell> trade : trades) {
            date(trade.get("日期"));
            number(trade.get("成交價"));
        }

        // 每日淨值：每個交易日一列，四個淨值、四個累計報酬
        List<Map<String, Cell>> navs = table(file, BacktestReport.NAV);
        long tradingDays = Period.of("x", day(2024, 1, 1), day(2025, 6, 30)).days().size();
        assertEquals(tradingDays, navs.size());
        assertEquals(List.of("日期", "期間", "第一組", "第二組", "SPY 買進持有", "等權重買進持有", "第一組累計報酬",
                "第二組累計報酬", "SPY 累計報酬", "等權重累計報酬"), List.copyOf(navs.get(0).keySet()));
        number(navs.get(0).get("第一組"));
        number(navs.get(0).get("等權重買進持有"));
        assertEquals("0.00%", navs.get(0).get("第一組累計報酬").getCellStyle().getDataFormatString());

        // 略過統計的恆等式
        List<Map<String, Cell>> skips = table(file, BacktestReport.SKIPS);
        assertEquals(4, skips.size());
        for (Map<String, Cell> row : skips) {
            double reasons = number(row.get("無當日 K 線")) + number(row.get("期末未成交"));
            for (SkipReason reason : SkipReason.values()) {
                reasons += number(row.get(reason.label()));
            }
            assertEquals(number(row.get("買進訊號數")),
                    number(row.get("來源不符")) + number(row.get("強度不足")) + number(row.get("候選")));
            assertEquals(number(row.get("候選")), number(row.get("成交")) + reasons);
        }

        // 說明：第 1～9 項
        List<String> notes = notes(file);
        assertTrue(anyContains(notes, "隔一個交易日的開盤價"));
        assertTrue(anyContains(notes, "max(開盤, H20)"));
        assertTrue(anyContains(notes, "min(開盤, L)"));
        assertTrue(anyContains(notes, "兩條線都碰到時當作停損"));
        assertTrue(anyContains(notes, "先處理出場，再處理觀察買點"));
        assertTrue(anyContains(notes, "觀察買點成交當天不檢查出場"));
        assertTrue(anyContains(notes, "盤前扣分"));
        assertTrue(anyContains(notes, "不含股息"));
        assertTrue(anyContains(notes, "靜音清單"));
        assertTrue(anyContains(notes, "不排除真實持股"));
        assertTrue(anyContains(notes, "財報日用的是事後"));
        assertTrue(anyContains(notes, "選股偏差"));
        assertTrue(anyContains(notes, "過度最佳化"));

        // 設定工作表
        assertEquals(day(2024, 1, 2), date(settingValue(file, "調參數期實際起日")));
        assertEquals("SPY", text(settingValue(file, "benchmark")));
        assertEquals(400.0, number(settingValue(file, "warmup-calendar-days")));
        assertNotNull(settingValue(file, "執行時間（台北）"));
        assertEquals(0.25, number(settingValue(file, "stock.portfolio-signal.pullback-atr")));
        // 設定檔只讀
        assertTrue(java.util.Arrays.equals(settingsBefore, Files.readAllBytes(dir.resolve("paper-trading-settings.xlsx"))));
    }

    @Test
    void missingSettingsFileUsesBuiltInDefaults() throws Exception {
        Path file = run(new Options(), data("AAA"));

        assertTrue(anyContains(notes(file), "找不到設定檔"));
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            List<Map<String, Cell>> groups = table(workbook.getSheet(BacktestReport.SETTINGS), 1);
            assertEquals(2, groups.size());
            assertEquals(BacktestReport.BUILT_IN, text(groups.get(0).get("設定檔")));
            assertEquals(0.035, number(groups.get(0).get("停利 %")), 1e-9);
            assertEquals(1.5, number(groups.get(1).get("停利 ×ATR")), 1e-9);
        }
    }

    @Test
    void priceTargetSourceIsNotBacktested() throws Exception {
        Map<String, Object[]> table = defaultTable();
        table.put("訊號來源", new Object[]{"便宜區、portfolio.xlsx 價位", "便宜區、觀察買點"});
        writeSettings(dir.resolve("paper-trading-settings.xlsx"), table);

        Path file = run(new Options(), data("AAA"));

        assertTrue(anyContains(notes(file), "第一組的訊號來源有「portfolio.xlsx 價位」"));
        assertTrue(table(file, BacktestReport.TRADES).stream()
                .filter(row -> text(row.get("組別")).equals("第一組"))
                .allMatch(row -> text(row.get("來源")).equals("便宜區")));
    }

    // ---- AC-3：錯誤 ----

    private static boolean noReport(Path dir) throws Exception {
        Path reports = dir.resolve("reports");
        if (!Files.exists(reports)) {
            return true;
        }
        try (Stream<Path> files = Files.list(reports)) {
            return files.noneMatch(file -> file.getFileName().toString().endsWith(".xlsx"));
        }
    }

    @Test
    void invalidFirstGroupStopsBeforeAnyReport() throws Exception {
        Map<String, Object[]> table = defaultTable();
        table.put("停利 ×ATR", new Object[]{1.5, 1.5}); // 第一組 % 與 ×ATR 都有填
        writeSettings(dir.resolve("paper-trading-settings.xlsx"), table);

        BacktestException error = assertThrows(BacktestException.class, () -> run(new Options(), data("AAA")));

        assertTrue(error.getMessage().contains("設定檔第一組有誤"), error.getMessage());
        assertTrue(noReport(dir));
    }

    @Test
    void badPeriodsAndMissingDataAreErrors() throws Exception {
        Options reversed = new Options();
        reversed.tuningStart = "2025-01-01";
        reversed.tuningEnd = "2024-01-01";
        assertTrue(assertThrows(BacktestException.class, () -> run(reversed, data("AAA"))).getMessage()
                .contains("tuning-start"));

        Options badDate = new Options();
        badDate.validationStart = "2025/01/01";
        assertTrue(assertThrows(BacktestException.class, () -> run(badDate, data("AAA"))).getMessage()
                .contains("stock.backtest.validation-start"));

        Options badCapital = new Options();
        badCapital.capital = "abc";
        assertTrue(assertThrows(BacktestException.class, () -> run(badCapital, data("AAA"))).getMessage()
                .contains("initial-capital"));

        BacktestException noData = assertThrows(BacktestException.class, () -> run(new Options(), Map.of()));
        assertTrue(noData.getMessage().contains("所有代號都抓不到日 K"));
        assertTrue(noReport(dir));
    }

    // ---- AC-4（檔名）、AC-5：參數 ----

    @Test
    void fileNameUsesTaipeiTimeAndNeverOverwrites() throws Exception {
        Map<String, List<DailyBar>> bars = data("AAA");
        Path first = run(new Options(), bars);
        byte[] firstBytes = Files.readAllBytes(first);
        Path second = run(new Options(), bars);

        assertEquals("backtest-20261202-091530.xlsx", first.getFileName().toString());
        assertEquals("backtest-20261202-091530-2.xlsx", second.getFileName().toString());
        assertTrue(java.util.Arrays.equals(firstBytes, Files.readAllBytes(first)));
    }

    @Test
    void initialCapitalAppliesToAllFourRows() throws Exception {
        Options options = new Options();
        options.capital = "50000";

        Path file = run(options, data("AAA"));

        for (Map<String, Cell> row : table(file, BacktestReport.SUMMARY)) {
            assertEquals(50000.0, number(row.get("起始資金")), text(row.get("組別")));
        }
        assertEquals(50000.0, number(settingValue(file, "起始資金")));
    }

    @Test
    void periodsStartOnTheFirstTradingDayAndEndNoLaterThanTheLastCompleteDay() throws Exception {
        Options options = new Options();
        options.tuningStart = "2022-01-01";
        options.tuningEnd = "2022-03-31";
        options.validationStart = "2026-10-01";
        options.validationEnd = "2027-06-30";
        options.warmup = 150;

        Path file = run(options, data("AAA"));

        assertEquals(day(2022, 1, 3), date(settingValue(file, "調參數期實際起日")));
        assertEquals("2022-01-01", text(settingValue(file, "調參數期設定起日")));
        assertEquals(day(2026, 12, 1), date(settingValue(file, "驗證期實際迄日")));
        assertTrue(anyContains(notes(file), "2027-06-30"));
        assertEquals(day(2022, 1, 3), date(table(file, BacktestReport.SUMMARY).get(0).get("起日")));
    }

    @Test
    void lastCompleteTradingDayDependsOnTheClock() {
        assertEquals(day(2026, 12, 1), BacktestService.lastCompleteTradingDay(
                Clock.fixed(Instant.parse("2026-12-02T15:00:00Z"), ZoneOffset.UTC))); // 12/02 10:00 美東
        assertEquals(day(2026, 12, 1), BacktestService.lastCompleteTradingDay(
                Clock.fixed(Instant.parse("2026-12-01T22:00:00Z"), ZoneOffset.UTC))); // 12/01 17:00 美東
        assertEquals(day(2026, 11, 27), BacktestService.lastCompleteTradingDay(
                Clock.fixed(Instant.parse("2026-11-28T17:00:00Z"), ZoneOffset.UTC))); // 週六
    }

    @Test
    void blankValidationStartSkipsTheValidationPeriod() throws Exception {
        Options options = new Options();
        options.validationStart = "";

        Path file = run(options, data("AAA"));

        assertEquals(4, table(file, BacktestReport.SUMMARY).size());
    }

    // ---- AC-8、AC-10、AC-17：資料不足、晚上市、日曆不一致、靜音清單 ----

    @Test
    void shortHistoriesAreSkippedPerPeriodAndCalendarGapsAreListed() throws Exception {
        Map<String, List<DailyBar>> bars = data("AAA", "NKE");
        // YYY：調參數期結束前只有 30 根，驗證期結束前超過 50 根
        List<LocalDate> days = Period.of("x", day(2024, 9, 3), day(2024, 12, 31)).days();
        LocalDate yyyStart = days.get(days.size() - 30);
        bars.put("YYY", randomWalk(99, yyyStart, day(2026, 12, 2), 30));
        // ZZZ：2024-06-03 才上市
        bars.put("ZZZ", randomWalk(98, day(2024, 6, 3), day(2026, 12, 2), 25));
        // SPY 少了 2025-03-12
        bars.put("SPY", bars.get("SPY").stream().filter(bar -> !bar.date().equals(day(2025, 3, 12))).toList());
        // muted-symbols.txt 寫了 NKE：回測不讀
        Files.writeString(dir.resolve("muted-symbols.txt"), "NKE\n");
        Options options = new Options();
        options.symbols = Set.of("AAA", "NKE", "YYY", "ZZZ");

        Path file = run(options, bars);

        List<String> notes = notes(file);
        assertTrue(anyContains(notes, "YYY：調參數期略過，資料不足（30 根）"), notes.toString());
        assertTrue(anyContains(notes, "ZZZ：第一根日 K 是 2024-06-03"), notes.toString());
        assertTrue(anyContains(notes, "2025-03-12"), notes.toString());
        assertTrue(anyContains(notes, "靜音清單（muted-symbols.txt）不套用"));

        List<Map<String, Cell>> summary = table(file, BacktestReport.SUMMARY);
        // 等權重：調參數期 AAA、NKE、ZZZ 三檔（YYY 略過），驗證期四檔
        assertEquals(3.0, number(summary.get(3).get("期末持有檔數")));
        assertEquals(4.0, number(summary.get(7).get("期末持有檔數")));
        // NKE 照常交易
        assertTrue(table(file, BacktestReport.TRADES).stream().anyMatch(row -> text(row.get("代號")).equals("NKE")));
    }

    @Test
    void calendarOutsideTheHolidayListIsNoted() throws Exception {
        Options options = new Options();
        options.tuningStart = "2020-01-01";
        options.tuningEnd = "2021-03-31";
        options.validationStart = "";
        options.warmup = 100;
        Map<String, List<DailyBar>> bars = new HashMap<>();
        bars.put("AAA", randomWalk(3, day(2019, 6, 3), day(2026, 12, 2), 50));
        bars.put("SPY", randomWalk(4, day(2019, 6, 3), day(2026, 12, 2), 300));

        Path file = run(options, bars);

        assertTrue(anyContains(notes(file), "調參數期 2020-01-01～2020-12-31：這段期間的休市日沒有涵蓋，只排除週末"));
    }

    // ---- AC-9：財報 ----

    @Test
    void withoutApiKeyFinnhubIsNeverCalled() throws Exception {
        List<String> calls = new ArrayList<>();
        Path file = run(new Options(), new FakeYahoo(data("AAA")), (symbol, from, to) -> {
            calls.add(symbol);
            return Optional.of(List.of());
        }, CLOCK);

        assertTrue(calls.isEmpty());
        assertTrue(anyContains(notes(file), "沒有設定 FINNHUB_API_KEY"));
    }

    @Test
    void earningsGapsAreListedWhenQueried() throws Exception {
        Options options = new Options();
        options.finnhubKey = true;
        List<String> calls = new ArrayList<>();
        Path file = run(options, new FakeYahoo(data("AAA")), (symbol, from, to) -> {
            calls.add(symbol + " " + from + " " + to);
            return Optional.of(from.getYear() == 2024
                    ? List.of(new EarningsEvent(symbol, day(2024, 2, 8), "amc", null),
                    new EarningsEvent(symbol, day(2024, 5, 9), "amc", null),
                    new EarningsEvent(symbol, day(2024, 8, 8), "amc", null),
                    new EarningsEvent(symbol, day(2024, 11, 7), "amc", null))
                    : List.of());
        }, CLOCK);

        // 抓取範圍 2022～2026 年，再加上 2027 年；SPY 只是對照組，不查
        assertTrue(calls.contains("AAA 2022-01-01 2022-12-31"), calls.toString());
        assertTrue(calls.contains("AAA 2027-01-01 2027-12-31"));
        assertTrue(calls.stream().noneMatch(call -> call.startsWith("SPY")));
        assertTrue(anyContains(notes(file), "AAA：2025-01-01～2025-06-30 無財報資料"), notes(file).toString());
    }

    // ---- AC-6、AC-27：預設期間、效能 ----

    @Test
    void thirtySymbolsOverBothDefaultPeriodsWithinAMinute() throws Exception {
        Map<String, List<DailyBar>> bars = new LinkedHashMap<>();
        for (int i = 0; i < 30; i++) {
            bars.put("S" + (char) ('A' + i / 10) + i % 10, randomWalk(1000 + i, day(2019, 2, 1), day(2026, 12, 2),
                    20 + i * 5));
        }
        bars.put("SPY", randomWalk(1, day(2019, 2, 1), day(2026, 12, 2), 270));
        Options options = new Options();
        options.tuningStart = "2021-01-01";
        options.tuningEnd = "2025-12-31";
        options.validationStart = "2026-01-01";
        options.validationEnd = "";
        options.warmup = 700;
        options.symbols = Set.copyOf(bars.keySet().stream().filter(symbol -> !symbol.equals("SPY")).toList());
        FakeYahoo yahoo = new FakeYahoo(bars);

        long started = System.nanoTime();
        Path file = run(options, yahoo, (symbol, from, to) -> Optional.of(List.of()), CLOCK);
        double seconds = (System.nanoTime() - started) / 1e9;

        assertTrue(seconds <= 60, "took " + seconds + " s");
        // AC-6：向 Yahoo 要的起日 ≤ 2019-02-01
        assertTrue(yahoo.starts.stream().allMatch(start -> !start.isAfter(day(2019, 2, 1))), yahoo.starts.toString());
        List<Map<String, Cell>> summary = table(file, BacktestReport.SUMMARY);
        assertEquals(8, summary.size());
        assertEquals(day(2021, 1, 4), date(summary.get(0).get("起日")));
        assertEquals(day(2026, 12, 1), date(summary.get(4).get("迄日")));
        assertNull(settingValue(file, "不存在的項目"));
        // 第二次執行：快取已經到 12/01，不再發請求
        FakeYahoo again = new FakeYahoo(bars);
        run(options, again, (symbol, from, to) -> Optional.of(List.of()), CLOCK);
        assertTrue(again.starts.isEmpty());
        System.out.println("Backtest performance: 30 symbols, two periods in " + seconds + " s");
    }
}
