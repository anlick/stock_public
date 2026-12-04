package idv.anlick.stock.task;

import idv.anlick.stock.config.ClockConfig;
import idv.anlick.stock.service.ledger.LedgerFixtures;
import idv.anlick.stock.service.ledger.LedgerImporter;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.yaml.snakeyaml.Yaml;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 帳本匯入的執行模式：結束碼、log、報表、設定檔、不碰其他檔案、空白範本（AC-12、AC-14～AC-16、AC-22～AC-29）。 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerImportRunnerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-03T01:15:30Z"), ZoneOffset.UTC);
    private static final String REPORT = "ledger-check-20261203-091530";

    @TempDir
    Path dir;

    private int execute(String importFile, boolean replace) {
        return new LedgerImportRunner(new LedgerImporter(importFile, dir.resolve("data/portfolio-ledger.db").toString(),
                replace, dir.resolve("reports"), CLOCK), null).execute();
    }

    private int execute(XSSFWorkbook workbook, boolean replace) throws IOException {
        return execute(LedgerFixtures.save(workbook, dir.resolve("portfolio-now.xlsx")).toString(), replace);
    }

    private static String lastLine(String output) {
        String[] lines = output.strip().split("\\R");
        return lines[lines.length - 1];
    }

    private Set<String> files() throws IOException {
        Set<String> names = new TreeSet<>();
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.filter(Files::isRegularFile)
                    .forEach(path -> names.add(dir.relativize(path).toString().replace('\\', '/')));
        }
        return names;
    }

    // ---- 結束碼、log、報表 ----

    @Test
    @DisplayName("AC-15、AC-22：全部一致 → 0；log 最後一行是報表路徑，log 沒有金額、股數、Ticker")
    void cleanImport(CapturedOutput output) throws Exception {
        assertEquals(0, execute(LedgerFixtures.common(), false));

        Path report = dir.resolve("reports/" + REPORT + ".xlsx");
        assertTrue(Files.exists(report));
        String log = output.getAll();
        assertTrue(lastLine(output.getOut()).endsWith("Ledger check report ready: " + report.toAbsolutePath()),
                lastLine(output.getOut()));
        assertTrue(log.contains("Ledger check Transactions: compared=273 mismatched=0 known=0 uncomparable=0"), log);
        for (String secret : List.of("138.56", "8707.849", "10.677", "AAA", "BBB", "CCC")) {
            assertFalse(log.contains(secret), secret);
        }
    }

    @Test
    @DisplayName("AC-16、AC-17A：不一致或無法比對 → 2，資料庫與報表都保留，log 不印 Ticker")
    void differencesReturnTwo(CapturedOutput output) throws Exception {
        XSSFWorkbook wrong = LedgerFixtures.common();
        LedgerFixtures.saved(wrong, LedgerFixtures.TX, "R9", 138.57);
        assertEquals(2, execute(wrong, false));
        assertTrue(files().containsAll(Set.of("data/portfolio-ledger.db", "reports/" + REPORT + ".xlsx")));
        assertTrue(lastLine(output.getOut()).contains("Ledger check report ready: "));

        XSSFWorkbook noResult = LedgerFixtures.common();
        LedgerFixtures.noResult(noResult, LedgerFixtures.HOLDINGS, "H6");
        assertEquals(2, execute(noResult, true));
        assertFalse(output.getAll().contains("AAA"));
    }

    @Test
    @DisplayName("AC-12、AC-14、AC-23：匯入失敗 → 1，訊息寫出原因，不留下檔案")
    void failuresReturnOne(CapturedOutput output) throws Exception {
        assertEquals(1, execute("", false));
        assertTrue(output.getAll().contains("沒有指定要匯入的活頁簿"));
        assertEquals(1, execute(dir.resolve("missing.xlsx").toString(), false));
        assertTrue(output.getAll().contains("找不到要匯入的活頁簿：" + dir.resolve("missing.xlsx")));

        XSSFWorkbook bad = LedgerFixtures.common();
        LedgerFixtures.input(bad, LedgerFixtures.TX, "C8", null);
        LedgerFixtures.input(bad, LedgerFixtures.TX, "F9", "abc");
        LedgerFixtures.noResult(bad, LedgerFixtures.TX, "H10");
        assertEquals(1, execute(bad, false));
        String log = output.getAll();
        assertTrue(log.contains("C8") && log.contains("F9") && log.contains("H10") && log.contains("請用 Calc 開啟並存檔"));
        assertFalse(log.contains("abc"));
        assertEquals(Set.of("portfolio-now.xlsx"), files());

        Files.createDirectories(dir.resolve("data"));
        Files.write(dir.resolve("data/portfolio-ledger.db"), new byte[]{1, 2, 3});
        assertEquals(1, execute(LedgerFixtures.common(), false));
        assertTrue(output.getAll().contains("資料庫已存在：" + dir.resolve("data/portfolio-ledger.db")));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(dir.resolve("data/portfolio-ledger.db")));
    }

    @Test
    @DisplayName("AC-12：IO 錯誤與未預期的例外 → 1；未預期例外的訊息不印出來（可能帶有儲存格內容）")
    void unexpectedFailures(CapturedOutput output) {
        assertEquals(1, new LedgerImportRunner(failing(new IOException("disk full")), null).execute());
        assertTrue(output.getAll().contains("disk full"));
        assertEquals(1, new LedgerImportRunner(failing(new IllegalStateException("cell says 138.56")), null).execute());
        assertTrue(output.getAll().contains("IllegalStateException"));
        assertFalse(output.getAll().contains("138.56"));
    }

    private static LedgerImporter failing(Exception failure) {
        return new LedgerImporter("", "", false, Path.of("."), CLOCK) {
            @Override
            public Completed run() throws IOException {
                if (failure instanceof IOException io) {
                    throw io;
                }
                throw (RuntimeException) failure;
            }
        };
    }

    @Test
    @DisplayName("AC-22：同一秒再跑加 -2，第一個檔不變；四個工作表，數字都是數值儲存格")
    void reportFile() throws Exception {
        XSSFWorkbook workbook = LedgerFixtures.common();
        LedgerFixtures.addDailyAssets(workbook);
        LedgerFixtures.saved(workbook, LedgerFixtures.TX, "R9", 138.57);
        assertEquals(2, execute(workbook, false));
        Path first = dir.resolve("reports/" + REPORT + ".xlsx");
        byte[] bytes = Files.readAllBytes(first);

        assertEquals(0, execute(LedgerFixtures.common(), true));
        assertTrue(Files.exists(dir.resolve("reports/" + REPORT + "-2.xlsx")));
        assertArrayEquals(bytes, Files.readAllBytes(first));

        try (InputStream input = Files.newInputStream(first); XSSFWorkbook report = new XSSFWorkbook(input)) {
            List<String> names = new ArrayList<>();
            report.forEach(sheet -> names.add(sheet.getSheetName()));
            assertEquals(List.of("摘要", "不一致", "每日增減", "警告"), names);

            Row difference = report.getSheet("不一致").getRow(1);
            assertEquals(1, report.getSheet("不一致").getLastRowNum());
            assertEquals("Transactions", difference.getCell(0).getStringCellValue());
            assertEquals("R9", difference.getCell(1).getStringCellValue());
            assertEquals(138.57, difference.getCell(4).getNumericCellValue());
            assertEquals(138.56, difference.getCell(5).getNumericCellValue(), 1e-6);
            assertEquals(0.01, Math.abs(difference.getCell(6).getNumericCellValue()), 1e-6);
            assertEquals("不一致", difference.getCell(7).getStringCellValue());

            Row daily = report.getSheet("每日增減").getRow(2);
            assertEquals(CellType.NUMERIC, daily.getCell(0).getCellType());
            assertEquals(9550, daily.getCell(1).getNumericCellValue());
            assertEquals(-500, daily.getCell(2).getNumericCellValue());
            assertEquals(50, daily.getCell(4).getNumericCellValue(), 1e-6);

            assertSummary(report.getSheet("摘要"));
            assertTrue(report.getSheet("警告").getLastRowNum() > 0);
        }
    }

    /** 每一列「比對格數 = 一致 + 不一致 + 已知差異 + 無法比對」，最後一列是合計；每日增減不計入。 */
    private static void assertSummary(XSSFSheet sheet) {
        Map<String, double[]> rows = new HashMap<>();
        boolean table = false;
        for (Row row : sheet) {
            String name = row.getCell(0).getStringCellValue();
            if (table) {
                double[] counts = new double[5];
                for (int i = 0; i < 5; i++) {
                    Cell cell = row.getCell(i + 2);
                    assertEquals(CellType.NUMERIC, cell.getCellType());
                    counts[i] = cell.getNumericCellValue();
                }
                assertEquals(counts[0], counts[1] + counts[2] + counts[3] + counts[4], name);
                rows.put(name + (row.getCell(1) == null ? "" : "/" + row.getCell(1).getStringCellValue()), counts);
            }
            table |= name.equals("工作表");
        }
        assertEquals(104, rows.get("Transactions/計算結果")[0]);
        assertEquals(1, rows.get("Transactions/計算結果")[2]);
        assertEquals(12, rows.get("Daily Assets/輸入資料")[0]);
        assertFalse(rows.containsKey("Daily Assets/計算結果"));
        double[] total = rows.remove("合計");
        assertEquals(total[0], rows.values().stream().mapToDouble(counts -> counts[0]).sum());
        assertEquals("合計", sheet.getRow(sheet.getLastRowNum()).getCell(0).getStringCellValue());
    }

    // ---- AC-24、AC-26 ----

    @Test
    @DisplayName("AC-24：來源與旁邊的檔案位元組、修改時間都不變，只多出資料庫與一份報表")
    void touchesNothingElse() throws Exception {
        LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        Files.createDirectories(dir.resolve("reports"));
        Files.writeString(dir.resolve("portfolio-now-prices.csv"), "AAA,1\n");
        Files.write(dir.resolve("portfolio.xlsx"), new byte[]{1, 2, 3});
        Files.write(dir.resolve("reports/holdings-snapshot.xlsx"), new byte[]{4, 5, 6});
        FileTime old = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
        Map<String, byte[]> before = new HashMap<>();
        for (String name : files()) {
            before.put(name, Files.readAllBytes(dir.resolve(name)));
            Files.setLastModifiedTime(dir.resolve(name), old);
        }

        assertEquals(0, execute(dir.resolve("portfolio-now.xlsx").toString(), false));

        for (Map.Entry<String, byte[]> entry : before.entrySet()) {
            assertArrayEquals(entry.getValue(), Files.readAllBytes(dir.resolve(entry.getKey())), entry.getKey());
            assertEquals(old, Files.getLastModifiedTime(dir.resolve(entry.getKey())), entry.getKey());
        }
        Set<String> added = files();
        added.removeAll(before.keySet());
        assertEquals(Set.of("data/portfolio-ledger.db", "reports/" + REPORT + ".xlsx"), added);
    }

    @Test
    @DisplayName("AC-26：空白範本 → 0 筆交易、0 檔股票，24 個月都一致，結束碼 0")
    void emptyTemplate(CapturedOutput output) throws Exception {
        Path copy = Files.copy(Path.of("portfolio-now-template.xlsx"), dir.resolve("portfolio-now.xlsx"));

        assertEquals(0, execute(copy.toString(), false), output.getAll());

        String log = output.getAll();
        assertTrue(log.contains("transactions=0, stocks=0"), log);
        assertTrue(log.contains("Ledger check Performance: compared=72 mismatched=0 known=0 uncomparable=0"), log);
        assertTrue(log.contains("Ledger check Cash Flow: compared=192 mismatched=0 known=0 uncomparable=0"), log);
    }

    // ---- 設定檔、主程式不變、文件 ----

    @SuppressWarnings("unchecked")
    private static Object at(Map<String, Object> root, String path) {
        Object node = root;
        for (String key : path.split("\\.")) {
            node = ((Map<String, Object>) node).get(key);
        }
        return node;
    }

    @Test
    @DisplayName("AC-23：profile 關掉其他功能；import-file 沒有預設值，資料庫與報表用相對路徑")
    void profile() throws Exception {
        Map<String, Object> yml;
        try (InputStream input = getClass().getResourceAsStream("/application-ledger-import.yml")) {
            yml = new Yaml().load(input);
        }
        Map<String, Object> expected = new HashMap<>();
        expected.put("spring.main.web-application-type", "none");
        expected.put("spring.main.banner-mode", false);
        expected.put("finnhub.api-key", "${FINNHUB_API_KEY:}");
        expected.put("telegram.enabled", false);
        expected.put("telegram.token", "${TELEGRAM_BOT_TOKEN:}");
        expected.put("telegram.chat-id", "${TELEGRAM_CHAT_ID:}");
        expected.put("logging.file.name", "");
        for (String feature : List.of("scheduling", "paper-trading", "briefing", "quote-outage")) {
            expected.put("stock." + feature + ".enabled", false);
        }
        expected.put("stock.portfolio-now.csv-export-enabled", false);
        expected.put("stock.report.dir", "${REPORT_DIR:./reports}");
        expected.put("stock.ledger.import-now", true);
        expected.put("stock.ledger.import-file", "${LEDGER_IMPORT_FILE:}");
        expected.put("stock.ledger.db-file", "${LEDGER_DB_FILE:./data/portfolio-ledger.db}");
        expected.put("stock.ledger.replace", "${LEDGER_IMPORT_REPLACE:false}");
        expected.forEach((path, value) -> assertEquals(value, at(yml, path), path));
    }

    @EnableAutoConfiguration
    static class AutoConfigured {
    }

    @Test
    @DisplayName("AC-25：沒有 import-now 時沒有 LedgerImportRunner、沒有 DataSource，也不會產生 data/")
    void mainProgramIsUnchanged() throws Exception {
        boolean dataBefore = Files.exists(Path.of("data"));
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(AutoConfigured.class, ClockConfig.class, LedgerImportRunner.class);

        runner.run(context -> {
            assertTrue(context.isRunning());
            assertEquals(0, context.getBeanNamesForType(LedgerImportRunner.class).length);
            assertEquals(0, context.getBeanNamesForType(DataSource.class).length);
        });
        runner.withPropertyValues("stock.ledger.import-now=true").run(context -> {
            assertEquals(1, context.getBeanNamesForType(LedgerImportRunner.class).length);
            assertEquals(0, context.getBeanNamesForType(DataSource.class).length);
        });
        assertEquals(dataBefore, Files.exists(Path.of("data")));

        String pom = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
        String dependency = pom.substring(pom.indexOf("<groupId>org.xerial</groupId>"));
        assertFalse(dependency.substring(0, dependency.indexOf("</dependency>")).contains("<version>"));
        assertFalse(pom.contains("spring-boot-starter-jdbc") || pom.contains("spring-boot-starter-data-jpa"));
    }

    // ---- 階段 2a AC-15、AC-16 ----

    @Test
    @DisplayName("2a AC-15：另一個連線開著舊資料庫 → 1，「資料庫正在使用中」；舊資料庫不變，沒有備份檔與暫存檔")
    void refusesWhileTheDatabaseIsInUse(CapturedOutput output) throws Exception {
        assertEquals(0, execute(LedgerFixtures.common(), false));
        Path db = dir.resolve("data/portfolio-ledger.db");
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db);

        try (Connection other = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement statement = other.createStatement()) {
            statement.executeQuery("SELECT count(*) FROM transactions").close();
            XSSFWorkbook changed = LedgerFixtures.common();
            LedgerFixtures.input(changed, LedgerFixtures.TX, "L6", "第二次");
            assertEquals(1, execute(changed, true));
        }

        String log = output.getAll();
        assertTrue(log.contains("資料庫正在使用中") && log.contains("稍後再試，或先關閉主程式"), log);
        assertEquals(before, LedgerTestDatabases.dump(db));
        assertTrue(files().stream().noneMatch(name -> name.contains(".bak-") || name.contains("importing")),
                files().toString());
    }

    @Test
    @DisplayName("2b AC-18：資料庫有網頁記的帳 → replace 是 true 或 false 都是 1，log 說明原因；資料庫位元組不變，沒有備份檔與暫存檔")
    void refusesWebEditedDatabases(CapturedOutput output) throws Exception {
        assertEquals(0, execute(LedgerFixtures.common(), false));
        Path db = dir.resolve("data/portfolio-ledger.db");
        LedgerTestDatabases.webEdited(db, "2026-12-04T01:00:30Z");
        byte[] bytes = Files.readAllBytes(db);
        Set<String> before = files();

        assertEquals(1, execute(LedgerFixtures.common(), true));
        assertEquals(1, execute(LedgerFixtures.common(), false));

        String log = output.getAll();
        assertTrue(log.contains("資料庫已有網頁記的帳（最後一次是 2026-12-04 09:00:30）") && log.contains("移到別的資料夾"),
                log);
        assertArrayEquals(bytes, Files.readAllBytes(db));
        Set<String> after = files();
        after.remove("portfolio-now.xlsx");
        before.remove("portfolio-now.xlsx");
        assertEquals(before, after);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("2a AC-16：來源檔被其他程式鎖住 → 1，訊息有來源檔路徑；沒有資料庫、暫存檔、核對報表")
    void lockedSource(CapturedOutput output) throws Exception {
        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        try (FileChannel channel = FileChannel.open(source, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            assertEquals(1, execute(source.toString(), false));
        }
        assertTrue(output.getAll().contains(source.toString()), output.getAll());
        assertEquals(Set.of("portfolio-now.xlsx"), files());
    }

    @Test
    @DisplayName("2a AC-16：AAA 持有中、沒有現價 → 2，整段 log 找不到 AAA")
    void missingPriceIsNotLogged(CapturedOutput output) throws Exception {
        XSSFWorkbook workbook = LedgerFixtures.common();
        LedgerFixtures.stock(workbook, 14, "AAA", 0.6, null, null);
        assertEquals(2, execute(workbook, false));
        assertFalse(output.getAll().contains("AAA"));
    }

    @Test
    @DisplayName("2a AC-16：Ticker 是數字、類型是 TRUE、Settings 缺手續費率 → 1，訊息有儲存格位址或項目名稱")
    void refusesBadCells(CapturedOutput output) throws Exception {
        XSSFWorkbook numeric = LedgerFixtures.common();
        LedgerFixtures.input(numeric, LedgerFixtures.TX, "D7", 123);
        assertEquals(1, execute(numeric, false));
        assertTrue(output.getAll().contains("Transactions!D7"), output.getAll());

        XSSFWorkbook logical = LedgerFixtures.common();
        LedgerFixtures.cell(logical, LedgerFixtures.TX, "C7").setCellValue(true);
        assertEquals(1, execute(logical, false));
        assertTrue(output.getAll().contains("Transactions!C7"), output.getAll());

        XSSFWorkbook noFee = LedgerFixtures.common();
        LedgerFixtures.input(noFee, LedgerFixtures.SETTINGS, "A11", null);
        LedgerFixtures.input(noFee, LedgerFixtures.SETTINGS, "B11", null);
        assertEquals(1, execute(noFee, false));
        assertTrue(output.getAll().contains("缺設定項目「手續費率」"), output.getAll());
        assertEquals(Set.of("portfolio-now.xlsx"), files());
    }

    @Test
    @DisplayName("AC-27：資料庫、交易日誌檔與備份都不提交")
    void databasesAreIgnoredByGit() throws Exception {
        assertTrue(Files.readAllLines(Path.of(".gitignore")).containsAll(
                List.of("/data/", "*.db", "*.db-wal", "*.db-shm", "*.db-journal", "*.db.bak-*")));
    }

    @Test
    @DisplayName("AC-28：腳本先複製到暫存資料夾、最後刪除，不讀 .env.local，不用 -D 傳路徑，三種結果訊息")
    void scripts() throws Exception {
        String bat = Files.readString(Path.of("ledger-import.bat"), StandardCharsets.US_ASCII);
        assertTrue(bat.contains("ledger-import.ps1") && bat.contains("pause"));
        byte[] bytes = Files.readAllBytes(Path.of("ledger-import.ps1"));
        assertArrayEquals(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, new byte[]{bytes[0], bytes[1], bytes[2]},
                "Windows PowerShell 5 要有 BOM 才會用 UTF-8 讀中文");
        String ps1 = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(ps1.contains("spring-boot.run.profiles=ledger-import"));
        assertTrue(ps1.contains("GetTempPath()") && ps1.contains("Copy-Item"));
        assertTrue(ps1.indexOf("finally") > 0
                && ps1.indexOf("Remove-Item -LiteralPath $tempDir") > ps1.indexOf("finally"));
        assertTrue(ps1.contains("完成，全部一致：") && ps1.contains("-ForegroundColor Green"));
        assertTrue(ps1.contains("已匯入，但有不一致或無法比對的項目，請看：") && ps1.contains("-ForegroundColor Yellow"));
        assertTrue(ps1.contains("匯入失敗（結束碼 $code），請看上面的錯誤訊息。") && ps1.contains("-ForegroundColor Red"));
        assertFalse(ps1.contains("Get-Content") || ps1.contains("-Dstock."));
    }

    @Test
    @DisplayName("ledger-reimport.bat 帶 -Replace；先問使用者、回答 y 才設 LEDGER_IMPORT_REPLACE；ledger-import.bat 照舊不覆蓋")
    void reimportScript() throws Exception {
        String reimport = Files.readString(Path.of("ledger-reimport.bat"), StandardCharsets.US_ASCII);
        assertTrue(reimport.contains("ledger-import.ps1\" -Replace") && reimport.contains("pause"));
        assertTrue(reimport.contains("\r\n"), "cmd 的批次檔要用 CRLF");
        String bat = Files.readString(Path.of("ledger-import.bat"), StandardCharsets.US_ASCII);
        assertFalse(bat.contains("-Replace") || bat.contains("LEDGER_IMPORT_REPLACE"), "雙擊 ledger-import.bat 不能覆蓋既有的資料庫");

        String ps1 = Files.readString(Path.of("ledger-import.ps1"), StandardCharsets.UTF_8);
        int param = ps1.indexOf("[switch]$Replace");
        int ask = ps1.indexOf("Read-Host");
        int cancel = ps1.indexOf("已取消，資料庫沒有變動。");
        int turnOn = ps1.indexOf("$env:LEDGER_IMPORT_REPLACE = 'true'");
        int run = ps1.indexOf("spring-boot.run.profiles=ledger-import");
        assertTrue(param > 0 && param < ps1.indexOf("$ErrorActionPreference"), "param 要在第一個陳述式");
        assertTrue(ask > 0 && cancel > ask && turnOn > cancel && run > turnOn,
                "先問、取消就結束，回答 y 之後才打開取代，最後才執行匯入");
        assertEquals(1, ps1.split(java.util.regex.Pattern.quote("$env:LEDGER_IMPORT_REPLACE ="), -1).length - 1,
                "只有 -Replace 這一處會打開取代");
        assertTrue(ps1.contains("$answer.Trim() -notin @('y', 'Y')"));
    }
}
