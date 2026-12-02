package idv.anlick.stock.task;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.TradingCalendar;
import idv.anlick.stock.service.backtest.BacktestException;
import idv.anlick.stock.service.backtest.BacktestParams;
import idv.anlick.stock.service.backtest.BacktestService;
import idv.anlick.stock.service.backtest.MarketSignals;
import idv.anlick.stock.service.backtest.SymbolScopes;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回測的執行模式：設定檔、結束碼、只新增報表與快取、各來源的清單範圍（AC-1、AC-3、AC-4、AC-9A）。 */
@ExtendWith(OutputCaptureExtension.class)
class BacktestRunnerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T01:15:30Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    // ---- AC-1 ----

    @SuppressWarnings("unchecked")
    private static Map<String, Object> yaml(String resource) throws Exception {
        try (InputStream input = BacktestRunnerTest.class.getResourceAsStream("/" + resource)) {
            return new Yaml().load(input);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object at(Map<String, Object> root, String path) {
        Object node = root;
        for (String key : path.split("\\.")) {
            node = ((Map<String, Object>) node).get(key);
        }
        return node;
    }

    @Test
    void backtestProfileTurnsEverythingElseOff() throws Exception {
        Map<String, Object> yml = yaml("application-backtest.yml");

        assertEquals("none", at(yml, "spring.main.web-application-type"));
        assertEquals(false, at(yml, "stock.scheduling.enabled"));
        assertEquals(false, at(yml, "stock.paper-trading.enabled"));
        assertEquals(false, at(yml, "stock.briefing.enabled"));
        assertEquals(false, at(yml, "telegram.enabled"));
        assertEquals(true, at(yml, "stock.backtest.run-now"));

        Map<String, String> expected = new HashMap<>();
        expected.put("initial-capital", "${BACKTEST_INITIAL_CAPITAL:30000}");
        expected.put("tuning-start", "${BACKTEST_TUNING_START:2021-01-01}");
        expected.put("tuning-end", "${BACKTEST_TUNING_END:2025-12-31}");
        expected.put("validation-start", "${BACKTEST_VALIDATION_START:2026-01-01}");
        expected.put("validation-end", "${BACKTEST_VALIDATION_END:}");
        expected.put("symbols-file", "${BACKTEST_SYMBOLS_FILE:}");
        expected.put("cache-dir", "${BACKTEST_CACHE_DIR:G:/ws_2026/stock/reports/backtest-cache}");
        expected.put("warmup-calendar-days", "${BACKTEST_WARMUP_CALENDAR_DAYS:700}");
        expected.put("benchmark", "${BACKTEST_BENCHMARK:SPY}");
        expected.put("finnhub-pause", "${BACKTEST_FINNHUB_PAUSE:2s}");
        expected.put("finnhub-retry-delay", "${BACKTEST_FINNHUB_RETRY_DELAY:60s}");
        expected.forEach((key, value) -> assertEquals(value, at(yml, "stock.backtest." + key), key));

        Map<String, Object> main = yaml("application.yml");
        assertEquals(true, at(main, "telegram.enabled"));
        assertTrue(at(main, "yahoo.history-endpoint").toString().contains("period1=%d&period2=%d"));
    }

    // ---- AC-3 ----

    @Test
    void successLogsTheReportPathLastAndReturnsZero(CapturedOutput output) {
        Path report = dir.resolve("backtest-20261202-091530.xlsx");

        int code = new BacktestRunner(() -> report).execute();

        assertEquals(0, code);
        String[] lines = output.getOut().strip().split("\\R");
        assertTrue(lines[lines.length - 1].contains("Backtest report ready: " + report.toAbsolutePath()),
                lines[lines.length - 1]);
    }

    @Test
    void failuresReturnOne(CapturedOutput output) {
        assertEquals(1, new BacktestRunner(() -> {
            throw new BacktestException("設定檔第一組有誤（停利 % 與停利 ×ATR 都有填）");
        }).execute());
        assertTrue(output.getAll().contains("設定檔第一組有誤"));
        assertEquals(1, new BacktestRunner(() -> {
            throw new IllegalStateException("boom");
        }).execute());
    }

    @Test
    void scriptsShowTheResultAndPause() throws Exception {
        String bat = Files.readString(Path.of("backtest.bat"), StandardCharsets.US_ASCII);
        assertTrue(bat.contains("backtest.ps1"));
        assertTrue(bat.contains("pause"));
        String ps1 = Files.readString(Path.of("backtest.ps1"), StandardCharsets.UTF_8);
        assertTrue(ps1.contains("正在回測（第一次執行要下載資料，約需數分鐘）..."));
        assertTrue(ps1.contains("spring-boot.run.profiles=backtest"));
        assertTrue(ps1.contains("完成：") && ps1.contains("-ForegroundColor Green"));
        assertTrue(ps1.contains("失敗（結束碼 $code），請看上面的錯誤訊息。") && ps1.contains("-ForegroundColor Red"));
        assertFalse(ps1.contains("-Dstock.backtest"));
    }

    // ---- AC-9A ----

    private void writeWatchlistFiles() throws Exception {
        Files.writeString(dir.resolve("stock-symbols.txt"), "AAA\n", StandardCharsets.UTF_8);
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet holdings = workbook.createSheet("Holdings");
            Row header = holdings.createRow(4);
            header.createCell(0).setCellValue("Ticker");
            header.createCell(1).setCellValue("持有股數");
            header.createCell(2).setCellValue("平均成本 (USD)");
            Row ddd = holdings.createRow(5);
            ddd.createCell(0).setCellValue("DDD");
            ddd.createCell(1).setCellValue(100);
            ddd.createCell(2).setCellValue(10);
            XSSFSheet settings = workbook.createSheet("Settings");
            Row settingsHeader = settings.createRow(0);
            settingsHeader.createCell(0).setCellValue("Ticker");
            settings.createRow(1).createCell(0).setCellValue("BBB");
            try (OutputStream output = Files.newOutputStream(dir.resolve("portfolio-now.xlsx"))) {
                workbook.write(output);
            }
        }
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("工作表1");
            sheet.createRow(0).createCell(0).setCellValue("CCC");
            sheet.createRow(1).createCell(0).setCellValue(0.005);
            sheet.createRow(2).createCell(0).setCellValue(70);
            try (OutputStream output = Files.newOutputStream(dir.resolve("portfolio.xlsx"))) {
                workbook.write(output);
            }
        }
    }

    private Watchlist watchlist() {
        return new Watchlist(new StockSymbolFileLoader(dir.resolve("stock-symbols.txt").toString()),
                dir.resolve("portfolio.xlsx").toString(), dir.resolve("portfolio-now.xlsx").toString(),
                new BigDecimal("0.005"));
    }

    @Test
    void eachSourceUsesTheSameSymbolsAsTheMainProgram() throws Exception {
        writeWatchlistFiles();

        SymbolScopes scopes = BacktestRunner.scopes(watchlist(), "");

        assertEquals(Set.of("AAA", "BBB", "DDD"), scopes.cheapZone());
        assertEquals(Set.of("AAA", "BBB", "CCC", "DDD"), scopes.close());
        assertEquals(Set.of("BBB"), scopes.candidate());
        assertEquals(new TreeSet<>(Set.of("AAA", "BBB", "CCC", "DDD")), scopes.all());
        assertEquals(SymbolScopes.MAIN_WATCHLIST, scopes.source());
        assertEquals("便宜區、收盤訊號、觀察買點", scopes.sourcesOf("BBB"));

        Path listFile = dir.resolve("backtest symbols.txt");
        Files.writeString(listFile, "aaa\nCCC\n", StandardCharsets.UTF_8);
        SymbolScopes fromFile = BacktestRunner.scopes(watchlist(), listFile.toString());
        assertEquals(Set.of("AAA", "CCC"), fromFile.cheapZone());
        assertEquals(Set.of("AAA", "CCC"), fromFile.close());
        assertEquals(Set.of("AAA", "CCC"), fromFile.candidate());
        assertTrue(fromFile.source().endsWith("backtest symbols.txt"));
    }

    // ---- AC-4 ----

    private static List<DailyBar> walk(long seed, double start) {
        Random random = new Random(seed);
        List<DailyBar> bars = new ArrayList<>();
        double close = start;
        for (LocalDate day = LocalDate.of(2023, 1, 3); !day.isAfter(LocalDate.of(2026, 12, 2));
             day = TradingCalendar.next(day)) {
            double open = close * (1 + random.nextGaussian() * 0.006);
            double next = Math.max(1, close * (1 + random.nextGaussian() * 0.02));
            bars.add(new DailyBar(day, money(open), money(Math.max(open, next) * 1.005),
                    money(Math.min(open, next) * 0.995), money(next), 1_000_000));
            close = next;
        }
        return bars;
    }

    private static BigDecimal money(double value) {
        return BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    /** 和內建預設值相同的 paper-trading-settings.xlsx。 */
    private static void writeSettings(Path file) throws Exception {
        Object[][] rows = {
                {"停利 %", 0.035, null}, {"停利 ×ATR", null, 1.5}, {"停損 %", 0.07, null}, {"停損 ×ATR", null, 2},
                {"每筆占淨值", 0.10, 0.10}, {"單檔上限", 0.16, 0.16}, {"最多檔數", 6, 6}, {"最低強度", 2, 2},
                {"訊號來源", "便宜區、觀察買點", "便宜區、觀察買點"}, {"賣出後不買（交易日）", 3, 3},
                {"財報前不買（天）", 14, 14}, {"時間停損（天）", 28, 28}, {"手續費率", 0.0008, 0.0008}};
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("設定");
            Row header = sheet.createRow(0);
            String[] headers = {"項目", "第一組", "第二組", "說明"};
            for (int i = 0; i < headers.length; i++) {
                header.createCell(i).setCellValue(headers[i]);
            }
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < 3; c++) {
                    Object value = rows[r][c];
                    if (value instanceof Number number) {
                        row.createCell(c).setCellValue(number.doubleValue());
                    } else if (value != null) {
                        row.createCell(c).setCellValue(value.toString());
                    }
                }
            }
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }
    }

    private static Map<Path, byte[]> snapshot(Path dir) throws Exception {
        Map<Path, byte[]> files = new HashMap<>();
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                files.put(path, Files.readAllBytes(path));
            }
        }
        return files;
    }

    @Test
    void onlyTheReportAndTheCacheAreAdded() throws Exception {
        writeWatchlistFiles();
        Path reports = Files.createDirectories(dir.resolve("reports"));
        Files.write(reports.resolve("paper-trading.xlsx"), new byte[]{1, 2, 3});
        Files.write(reports.resolve("signal-log.xlsx"), new byte[]{4, 5, 6});
        Files.writeString(dir.resolve("muted-symbols.txt"), "AAA\n");
        writeSettings(dir.resolve("paper-trading-settings.xlsx"));
        FileTime old = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
        Map<Path, byte[]> before = snapshot(dir);
        for (Path path : before.keySet()) {
            Files.setLastModifiedTime(path, old);
        }

        Map<String, List<DailyBar>> bars = new HashMap<>();
        long seed = 1;
        for (String symbol : List.of("AAA", "BBB", "CCC", "DDD", "SPY")) {
            bars.put(symbol, walk(seed++, 50));
        }
        BacktestParams params = new BacktestParams("30000", "2024-01-01", "2024-06-30", "2024-07-01", "2024-09-30",
                "", reports.resolve("backtest-cache"), 300, "SPY", Duration.ZERO, Duration.ZERO,
                dir.resolve("paper-trading-settings.xlsx"), reports, false,
                new MarketSignals.Rules(CheapZone.Rules.DEFAULT, 20, List.of(20, 50), new BigDecimal("0.25")));
        BacktestService service = new BacktestService(params, BacktestRunner.scopes(watchlist(), ""),
                (symbol, from, to) -> Optional.of(bars.get(symbol).stream()
                        .filter(bar -> !bar.date().isBefore(from) && !bar.date().isAfter(to)).toList()),
                (symbol, from, to) -> Optional.of(List.of()), duration -> {
        }, CLOCK);

        Path first = service.run();
        byte[] firstBytes = Files.readAllBytes(first);
        Path second = service.run();

        assertEquals("backtest-20261202-091530.xlsx", first.getFileName().toString());
        assertEquals("backtest-20261202-091530-2.xlsx", second.getFileName().toString());
        assertArrayEquals(firstBytes, Files.readAllBytes(first));
        for (Map.Entry<Path, byte[]> entry : before.entrySet()) {
            assertArrayEquals(entry.getValue(), Files.readAllBytes(entry.getKey()), entry.getKey().toString());
            assertEquals(old, Files.getLastModifiedTime(entry.getKey()), entry.getKey().toString());
        }
        Set<String> added = new TreeSet<>();
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.filter(Files::isRegularFile).filter(path -> !before.containsKey(path))
                    .forEach(path -> added.add(dir.relativize(path).toString().replace('\\', '/')));
        }
        assertTrue(added.remove("reports/backtest-20261202-091530.xlsx"));
        assertTrue(added.remove("reports/backtest-20261202-091530-2.xlsx"));
        assertTrue(added.stream().allMatch(path -> path.startsWith("reports/backtest-cache/")), added.toString());
        assertTrue(Arrays.asList("AAA", "SPY").stream()
                .allMatch(symbol -> added.contains("reports/backtest-cache/bars/" + symbol + ".csv")));
    }
}
