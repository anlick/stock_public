package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCheckResult.Difference;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Outcome;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Tally;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static idv.anlick.stock.service.ledger.LedgerFixtures.DAILY;
import static idv.anlick.stock.service.ledger.LedgerFixtures.PERFORMANCE;
import static idv.anlick.stock.service.ledger.LedgerFixtures.SETTINGS;
import static idv.anlick.stock.service.ledger.LedgerFixtures.TX;
import static idv.anlick.stock.service.ledger.LedgerFixtures.cell;
import static idv.anlick.stock.service.ledger.LedgerFixtures.error;
import static idv.anlick.stock.service.ledger.LedgerFixtures.input;
import static idv.anlick.stock.service.ledger.LedgerFixtures.noResult;
import static idv.anlick.stock.service.ledger.LedgerFixtures.saved;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 匯入與儲存（AC-9～AC-14、AC-20）。全部離線，用程式產生的虛構帳本。 */
class LedgerImporterTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-03T01:15:30Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    private Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    private LedgerImporter importer(XSSFWorkbook workbook, boolean replace) throws IOException {
        Path source = LedgerFixtures.save(workbook, dir.resolve("portfolio-now.xlsx"));
        return new LedgerImporter(source.toString(), db().toString(), replace, dir.resolve("reports"), CLOCK);
    }

    private LedgerImporter.Completed run(Consumer<XSSFWorkbook> change) throws Exception {
        XSSFWorkbook workbook = LedgerFixtures.common();
        change.accept(workbook);
        return importer(workbook, false).run();
    }

    private Map<LedgerTable, List<List<Object>>> stored() throws SQLException {
        return LedgerStore.read(db()).rows();
    }

    /** 匯入失敗：回傳全部問題，並確認沒有資料庫、暫存檔、核對報表。 */
    private String failure(Consumer<XSSFWorkbook> change) throws Exception {
        XSSFWorkbook workbook = LedgerFixtures.common();
        change.accept(workbook);
        LedgerImporter importer = importer(workbook, false);
        LedgerImportException e = assertThrows(LedgerImportException.class, importer::run);
        assertEquals(Set.of("portfolio-now.xlsx"), files());
        return e.getMessage();
    }

    private Set<String> files() throws IOException {
        Set<String> names = new TreeSet<>();
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.filter(Files::isRegularFile)
                    .forEach(path -> names.add(dir.relativize(path).toString().replace('\\', '/')));
        }
        return names;
    }

    private static List<String> messages(LedgerImporter.Completed completed, String category) {
        return completed.result().warnings().stream().filter(warning -> warning.category().equals(category))
                .map(warning -> warning.sheet() + "：" + warning.message()).toList();
    }

    private static int compared(LedgerImporter.Completed completed, String sheet, String kind) {
        return completed.result().tallies().stream()
                .filter(tally -> tally.sheet().equals(sheet) && tally.kind().equals(kind))
                .mapToInt(Tally::compared).sum();
    }

    // ---- AC-9～AC-11 ----

    @Test
    @DisplayName("AC-9：筆數、順序、double 完全相等、空白是 null、型別不變、沒有計算欄")
    void storesTheInputsExactly() throws Exception {
        double odd = 0.1 + 0.2;
        LedgerImporter.Completed completed = run(workbook -> {
            LedgerFixtures.addDailyAssets(workbook);
            input(workbook, TX, "M7", "00123");
            input(workbook, TX, "K7", odd);
            input(workbook, TX, "B7", "帳戶一");
        });
        assertTrue(completed.result().isClean());
        assertEquals(Map.of("transactions", 13, "stocks", 2, "settings", 6, "daily_assets", 3, "monthly_assets", 2),
                completed.counts());

        Map<LedgerTable, List<List<Object>>> rows = stored();
        List<List<Object>> transactions = rows.get(LedgerTable.TRANSACTIONS);
        assertEquals(List.of("DEPOSIT", "BUY", "BUY", "SELL", "DIVIDEND", "BUY", "WITHDRAW", "FEE", "TAX", "INTEREST",
                "BUY", "SELL", "SELL"), transactions.stream().map(row -> row.get(2)).toList());
        List<Object> second = transactions.get(1);
        assertEquals(LocalDate.of(2026, 1, 5), second.get(0));
        assertEquals("帳戶一", second.get(1));
        assertEquals(100.0, second.get(5));
        assertTrue((double) second.get(10) == odd);
        assertEquals("00123", second.get(12));
        assertNull(second.get(7));
        assertNull(second.get(9));
        assertNull(transactions.get(0).get(5));

        List<List<Object>> daily = rows.get(LedgerTable.DAILY_ASSETS);
        assertNull(daily.get(0).get(3));
        assertEquals(-500.0, daily.get(1).get(3));
        assertEquals("加碼", daily.get(2).get(3));
        assertEquals(List.of(YearMonth.of(2026, 1), 10200.0), rows.get(LedgerTable.MONTHLY_ASSETS).get(0));
        LedgerStore.Meta meta = LedgerStore.read(db()).meta();
        assertEquals(CLOCK.instant(), meta.importedAt());
        assertEquals("portfolio-now.xlsx", meta.sourceFile());

        try (Connection connection = LedgerStore.open(db()); Statement statement = connection.createStatement()) {
            try (ResultSet version = statement.executeQuery("PRAGMA user_version")) {
                assertEquals(4, version.getInt(1));
            }
            List<String> columns = new ArrayList<>();
            try (ResultSet info = statement.executeQuery("SELECT name FROM pragma_table_info('transactions')")) {
                while (info.next()) {
                    columns.add(info.getString(1));
                }
            }
            assertEquals(List.of("seq", "trade_date", "account", "type", "ticker", "exchange", "shares", "price",
                    "amount", "fee", "tax", "fx_rate", "note", "order_id"), columns);
            try (ResultSet types = statement.executeQuery("SELECT typeof(trade_date), trade_date, typeof(shares), "
                    + "typeof(amount), typeof(order_id) FROM transactions WHERE seq = 2")) {
                assertEquals("text", types.getString(1));
                assertEquals("2026-01-05", types.getString(2));
                assertEquals("real", types.getString(3));
                assertEquals("null", types.getString(4));
                assertEquals("text", types.getString(5));
            }
        }
    }

    @Test
    @DisplayName("AC-10：輸入格是公式時存存檔結果；改費率不影響過去的手續費")
    void storesTheSavedResultOfInputFormulas() throws Exception {
        run(workbook -> {
            saved(workbook, TX, "H12", 500);
            cell(workbook, TX, "H12").setCellFormula("700-200");
            cell(workbook, TX, "H12").setCellValue(500);
            saved(workbook, TX, "I9", 0.78);
        });

        Map<LedgerTable, List<List<Object>>> rows = stored();
        assertEquals(500.0, rows.get(LedgerTable.TRANSACTIONS).get(6).get(7));
        assertEquals(0.78, rows.get(LedgerTable.TRANSACTIONS).get(3).get(8));

        for (List<Object> setting : rows.get(LedgerTable.SETTINGS)) {
            if (setting.get(0).toString().contains("手續費率")) {
                setting.set(1, 0.002);
            }
        }
        LedgerData data = LedgerData.of(rows);
        LedgerCalculator.Result result = LedgerCalculator.calculate(data, Map.of("AAA", 13.0));
        assertEquals(0.78, data.transactions().get(3).fee());
        assertEquals(138.56, result.transactions().get(3).realized(), 1e-6);
        assertEquals(206.70, result.holdings().get(0).netUnrealized(), 1e-6);
    }

    @Test
    @DisplayName("AC-11：600 筆交易，中間的空白列跳過，預先填好公式的空白列不算")
    void readsToTheLastRow() throws Exception {
        XSSFWorkbook workbook = LedgerFixtures.withoutTransactions();
        for (int i = 0; i < 600; i++) {
            // 第 10 列留空，之後的往下移一列
            int row = 6 + i + (i >= 4 ? 1 : 0);
            LedgerFixtures.transaction(workbook, row, "2026-01-05", "DEPOSIT", null, null, null, i + 1, null, null);
        }
        LedgerFixtures.emptyTransaction(workbook, 10);
        for (int r = 607; r <= 620; r++) {
            LedgerFixtures.emptyTransaction(workbook, r);
        }
        LedgerImporter.Completed completed = importer(workbook, false).run();

        assertEquals(600, completed.counts().get("transactions"));
        List<List<Object>> rows = stored().get(LedgerTable.TRANSACTIONS);
        for (int i = 0; i < 600; i++) {
            assertEquals((double) (i + 1), rows.get(i).get(7));
        }
        assertTrue(messages(completed, "沒有匯入的列").isEmpty());
    }

    // ---- AC-12 ----

    @Test
    @DisplayName("AC-12：一次列出全部問題與位址，不寫內容，不留下任何檔案")
    void listsEveryProblem() throws Exception {
        String message = failure(workbook -> {
            input(workbook, TX, "C8", null);
            input(workbook, TX, "F9", "abc");
            noResult(workbook, TX, "H10");
        });

        assertTrue(message.contains("Transactions!C8：缺類型"), message);
        assertTrue(message.contains("Transactions!F9："), message);
        assertFalse(message.contains("abc"), message);
        assertTrue(message.lines().anyMatch(line -> line.contains("Transactions!H10")
                && line.contains("請用 Calc 開啟並存檔")), message);
    }

    @Test
    @DisplayName("AC-12：各種有問題的資料都中止，並指出位置")
    void refusesBadData() throws Exception {
        assertTrue(failure(workbook -> workbook.removeSheetAt(workbook.getSheetIndex("Holdings")))
                .contains("缺工作表：Holdings"));
        String header = failure(workbook -> input(workbook, TX, "G5", "單價"));
        assertTrue(header.contains("Transactions 第 5 列：缺表頭「成交價 (USD)」"), header);
        assertTrue(failure(workbook -> input(workbook, TX, "A7", "2026/1/5")).contains("Transactions!A7："));
        assertTrue(failure(workbook -> input(workbook, TX, "A7", 46027.5)).contains("Transactions!A7：日期帶有時間"));
        assertTrue(failure(workbook -> error(workbook, TX, "G7", FormulaError.REF)).contains("Transactions!G7："));
        String ticker = failure(workbook -> LedgerFixtures.stock(workbook, 16, " aaa ", 0.1, 1, null));
        assertTrue(ticker.contains("Settings!A16：Ticker 和 A14 重複"), ticker);
        String day = failure(workbook -> {
            LedgerFixtures.addDailyAssets(workbook);
            LedgerFixtures.daily(workbook, 9, "2026-02-13", 1, null, null);
        });
        assertTrue(day.contains("Daily Assets!A9：日期和 A6 重複"), day);
        String amountOnly = failure(workbook -> input(workbook, TX, "H20", 1));
        assertTrue(amountOnly.contains("Transactions!A20：缺日期") && amountOnly.contains("Transactions!C20：缺類型"),
                amountOnly);
        assertTrue(failure(workbook -> LedgerFixtures.daily(workbook, 6, null, 1, null, null))
                .contains("Daily Assets!A6：缺日期"));
        assertTrue(failure(workbook -> input(workbook, "Dashboard", "D4", "現金")).contains("缺標籤「現金餘額 (USD)」"));
    }

    @Test
    @DisplayName("AC-12：期末總資產不知道月份時中止，不會匯入 1899 年的月份")
    void refusesEndingAssetsWithoutMonth() throws Exception {
        Consumer<XSSFWorkbook> blankStart = workbook -> {
            input(workbook, SETTINGS, "B10", null);
            input(workbook, PERFORMANCE, "B7", null);
        };
        String message = failure(blankStart);
        assertTrue(message.contains("Performance!B6") && message.contains("請在 Settings 填績效起始月份"), message);

        // 1899-12-30 的序號是 0
        String old = failure(blankStart.andThen(workbook -> saved(workbook, PERFORMANCE, "A6", 0)));
        assertTrue(old.contains("請在 Settings 填績效起始月份"), old);

        // 有起始月份，但這一列的「月份」不能用，或月份重複
        assertTrue(failure(workbook -> saved(workbook, PERFORMANCE, "A6", 0)).contains("請在 Settings 填績效起始月份"));
        assertTrue(failure(workbook -> saved(workbook, PERFORMANCE, "A7", LocalDate.of(2026, 1, 1)))
                .contains("Performance!A7：月份和 A6 重複"));
    }

    @Test
    @DisplayName("AC-12：報表寫出後換檔失敗，資料庫、暫存檔、這次的報表都不存在；舊資料庫改回原位")
    void cleansUpWhenTheFinalMoveFails() throws Exception {
        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        List<String> before = new ArrayList<>();
        LedgerImporter failing = new LedgerImporter(source.toString(), db().toString(), true, dir.resolve("reports"),
                CLOCK) {
            @Override
            void move(Path temp, Path target) throws IOException {
                before.addAll(files());
                throw new IOException("simulated");
            }
        };

        assertThrows(IOException.class, failing::run);
        assertTrue(before.contains("reports/ledger-check-20261203-091530.xlsx"), before.toString());
        assertEquals(Set.of("portfolio-now.xlsx"), files());

        Files.write(db(), new byte[]{1, 2, 3});
        assertThrows(IOException.class, failing::run);
        assertEquals(Set.of("portfolio-now.xlsx", "data/portfolio-ledger.db"), files());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(db()));
    }

    // ---- AC-13 ----

    @Test
    @DisplayName("AC-13：未知類型、不在清單的 Ticker、沒有表頭的工作表只列進警告")
    void warnsWithoutStopping() throws Exception {
        LedgerImporter.Completed completed = run(workbook -> {
            input(workbook, TX, "C15", "SPLIT");
            workbook.createSheet("隨手記").createRow(0).createCell(0).setCellValue("自己的筆記");
        });

        assertEquals(0, LedgerCalculator.calculate(LedgerData.of(stored()), Map.of()).transactions().get(9).cashFlow());
        assertEquals(1, messages(completed, "未知類型").size());
        assertTrue(messages(completed, "未知類型").get(0).contains("第 15 列：類型「SPLIT」"));
        assertEquals(1, messages(completed, "不在股票清單").size());
        assertTrue(messages(completed, "不在股票清單").get(0).contains("CCC（2 筆交易）"));
        assertEquals(List.of("LivePrices：整張工作表沒有匯入", "隨手記：整張工作表沒有匯入"),
                messages(completed, "沒有匯入的工作表"));
    }

    @Test
    @DisplayName("AC-13：類型不分大小寫，但後面多一個空白是未知類型")
    void typeCase() throws Exception {
        LedgerImporter.Completed lower = run(workbook -> input(workbook, TX, "C7", "buy"));
        assertTrue(lower.result().isClean());
        assertTrue(messages(lower, "未知類型").isEmpty());

        Files.delete(db());
        LedgerImporter.Completed space = run(workbook -> input(workbook, TX, "C7", "BUY "));
        assertEquals(1, messages(space, "未知類型").size());
        LedgerCalculator.TransactionResult result =
                LedgerCalculator.calculate(LedgerData.of(stored()), Map.of()).transactions().get(1);
        assertEquals(0, result.sharesChange());
        assertEquals(0, result.cashFlow());
    }

    @Test
    @DisplayName("AC-13：超賣、只有備註的每日總資產、沒有 Ticker 的股票列、只有備註的交易列")
    void warnsAboutRowsNotImported() throws Exception {
        LedgerImporter.Completed completed = run(workbook -> {
            LedgerFixtures.addDailyAssets(workbook);
            saved(workbook, DAILY, "F20", -500);
            input(workbook, SETTINGS, "E20", "觀察");
            input(workbook, TX, "L25", "備忘");
            input(workbook, TX, "F17", 11);
        });

        assertEquals(3, completed.counts().get("daily_assets"));
        assertEquals(2, completed.counts().get("stocks"));
        assertEquals(13, completed.counts().get("transactions"));
        List<String> rows = messages(completed, "沒有匯入的列");
        assertEquals(3, rows.size(), rows.toString());
        assertTrue(rows.stream().anyMatch(row -> row.startsWith("Daily Assets：第 20 列")));
        assertTrue(rows.stream().anyMatch(row -> row.startsWith("Settings：第 20 列")));
        assertTrue(rows.stream().anyMatch(row -> row.startsWith("Transactions：第 25 列")));
        assertEquals(1, messages(completed, "超賣").size());
    }

    @Test
    @DisplayName("AC-13：起始月份與期末總資產都空白時，不比對 Cash Flow 與 Performance")
    void skipsMonthsWithoutStart() throws Exception {
        LedgerImporter.Completed completed = run(workbook -> {
            input(workbook, SETTINGS, "B10", null);
            input(workbook, PERFORMANCE, "B6", null);
            input(workbook, PERFORMANCE, "B7", null);
        });

        assertEquals(1, messages(completed, "沒有起始月份").size());
        assertEquals(0, compared(completed, "Cash Flow", LedgerCheckResult.COMPUTED));
        assertEquals(0, compared(completed, "Performance", LedgerCheckResult.COMPUTED));
        assertTrue(completed.result().isClean());
    }

    // ---- AC-14 ----

    @Test
    @DisplayName("AC-14：資料庫已存在時預設拒絕；replace=true 先備份再換；匯入失敗時舊檔不動")
    void existingDatabase() throws Exception {
        run(workbook -> {
        });
        byte[] old = Files.readAllBytes(db());

        LedgerImporter refused = importer(LedgerFixtures.common(), false);
        String message = assertThrows(LedgerImportException.class, refused::run).getMessage();
        assertTrue(message.contains("資料庫已存在") && message.contains(db().toString()), message);
        assertArrayEquals(old, Files.readAllBytes(db()));

        XSSFWorkbook bad = LedgerFixtures.common();
        input(bad, TX, "C8", null);
        LedgerImporter failing = importer(bad, true);
        assertThrows(LedgerImportException.class, failing::run);
        assertArrayEquals(old, Files.readAllBytes(db()));
        assertTrue(files().stream().noneMatch(name -> name.contains(".bak-")), files().toString());

        XSSFWorkbook changed = LedgerFixtures.common();
        input(changed, TX, "L6", "第二次");
        importer(changed, true).run();
        assertArrayEquals(old, Files.readAllBytes(dir.resolve("data/portfolio-ledger.db.bak-20261203-091530")));
        assertEquals("第二次", stored().get(LedgerTable.TRANSACTIONS).get(0).get(11));
        assertTrue(files().stream().noneMatch(name -> name.contains("importing")), files().toString());
    }

    // ---- AC-20 ----

    @Test
    @DisplayName("AC-20：核對用的是資料庫讀回的資料")
    void checksWhatTheDatabaseReturns() throws Exception {
        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        LedgerCheckResult result = new LedgerImporter(source.toString(), db().toString(), false,
                dir.resolve("reports"), CLOCK) {
            @Override
            void imported(Path temp) throws SQLException {
                try (Connection connection = LedgerStore.open(temp);
                     Statement statement = connection.createStatement()) {
                    assertEquals(1, statement.executeUpdate("UPDATE transactions SET shares = 101 WHERE seq = 2"));
                }
            }
        }.run().result();

        assertFalse(result.isClean());
        Difference input = result.differences().get(0);
        assertEquals("F7", input.cell());
        assertEquals(100.0, input.saved());
        assertEquals(101.0, input.computed());
        assertEquals(Outcome.MISMATCHED, input.outcome());
        assertTrue(result.differences().stream().anyMatch(d -> d.sheet().equals(TX) && d.column().equals("交易後股數")));
    }

    // ---- 階段 2a AC-15：重新匯入與 -wal、-shm ----

    private static Set<String> names(Path folder) throws IOException {
        Set<String> names = new TreeSet<>();
        try (Stream<Path> paths = Files.list(folder)) {
            paths.forEach(path -> names.add(path.getFileName().toString()));
        }
        return names;
    }

    private static int count(Path db, String sql) throws SQLException {
        return ((Number) LedgerTestDatabases.query(db, sql)).intValue();
    }

    @Test
    @DisplayName("2a AC-15：取代時先把舊資料庫 -wal 裡的資料寫回主檔；資料夾只剩新資料庫與備份，備份單獨開啟就有全部舊資料")
    void replaceKeepsWhatWasOnlyInTheWal() throws Exception {
        run(workbook -> {
        });
        Path data = db().getParent();
        Path crash = Files.createDirectories(dir.resolve("crash"));
        List<String> suffixes = List.of("", "-wal", "-shm");
        try (Connection connection = LedgerStore.open(db()); Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA wal_autocheckpoint = 0");
            statement.executeUpdate("INSERT INTO prices VALUES ('ZZZ', 1.5, NULL)");
            // 連線還開著：那一筆已 commit，但只在 -wal 裡；把三個檔複製出來，模擬當機後的狀態
            for (String suffix : suffixes) {
                Files.copy(Path.of(db() + suffix), crash.resolve("portfolio-ledger.db" + suffix));
            }
        }
        for (String suffix : suffixes) {
            Files.copy(crash.resolve("portfolio-ledger.db" + suffix), Path.of(db() + suffix),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        Path mainOnly = Files.createDirectories(dir.resolve("main-only")).resolve("old.db");
        Files.copy(db(), mainOnly);
        assertEquals(0, count(mainOnly, "SELECT count(*) FROM prices"), "前提：主檔裡還沒有那一筆");

        XSSFWorkbook changed = LedgerFixtures.common();
        input(changed, TX, "L6", "第二次");
        importer(changed, true).run();

        assertEquals(Set.of("portfolio-ledger.db", "portfolio-ledger.db.bak-20261203-091530"), names(data));
        assertEquals("第二次", stored().get(LedgerTable.TRANSACTIONS).get(0).get(11));
        assertEquals(0, count(db(), "SELECT count(*) FROM prices"));
        Path backup = Files.createDirectories(dir.resolve("backup-alone")).resolve("backup.db");
        Files.copy(data.resolve("portfolio-ledger.db.bak-20261203-091530"), backup);
        assertEquals(1, count(backup, "SELECT count(*) FROM prices WHERE ticker = 'ZZZ'"));
        assertNull(LedgerStore.read(backup).rows().get(LedgerTable.TRANSACTIONS).get(0).get(11));
    }

    @Test
    @DisplayName("2a AC-15：匯入失敗時，暫存檔與它的 -wal、-shm 都不留下，舊資料庫不變")
    void failedImportLeavesNoTempFiles() throws Exception {
        run(workbook -> {
        });
        byte[] old = Files.readAllBytes(db());

        XSSFWorkbook bad = LedgerFixtures.common();
        input(bad, TX, "C8", null);
        assertThrows(LedgerImportException.class, importer(bad, true)::run);
        assertEquals(Set.of("portfolio-ledger.db"), names(db().getParent()));
        assertArrayEquals(old, Files.readAllBytes(db()));

        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        LedgerImporter failing = new LedgerImporter(source.toString(), db().toString(), true, dir.resolve("reports"),
                CLOCK) {
            @Override
            void imported(Path temp) throws SQLException {
                try {
                    // 模擬暫存資料庫還有交易日誌時出錯
                    Files.write(Path.of(temp + "-wal"), new byte[]{1});
                    Files.write(Path.of(temp + "-shm"), new byte[]{2});
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                throw new SQLException("simulated");
            }
        };
        assertThrows(SQLException.class, failing::run);
        assertEquals(Set.of("portfolio-ledger.db"), names(db().getParent()));
        assertArrayEquals(old, Files.readAllBytes(db()));
    }

    // ---- 階段 2a AC-16：欄位順序 ----

    /** 一格的內容（公式與存檔結果、或輸入值）。 */
    private record Content(String formula, CellType type, Object value, CellStyle style) {
    }

    private static Content take(Row row, int column) {
        Cell cell = row.getCell(column);
        if (cell == null) {
            return null;
        }
        String formula = cell.getCellType() == CellType.FORMULA ? cell.getCellFormula() : null;
        CellType type = formula == null ? cell.getCellType() : cell.getCachedFormulaResultType();
        Object value = switch (type) {
            case NUMERIC -> cell.getNumericCellValue();
            case STRING -> cell.getStringCellValue();
            case BOOLEAN -> cell.getBooleanCellValue();
            case ERROR -> cell.getErrorCellValue();
            default -> null;
        };
        return new Content(formula, type, value, cell.getCellStyle());
    }

    private static void put(Row row, int column, Content content) {
        Cell old = row.getCell(column);
        if (old != null) {
            row.removeCell(old);
        }
        if (content == null) {
            return;
        }
        Cell cell = row.createCell(column);
        cell.setCellStyle(content.style());
        if (content.formula() != null) {
            cell.setCellFormula(content.formula());
        }
        switch (content.type()) {
            case NUMERIC -> cell.setCellValue((double) content.value());
            case STRING -> cell.setCellValue((String) content.value());
            case BOOLEAN -> cell.setCellValue((boolean) content.value());
            case ERROR -> cell.setCellErrorValue((byte) content.value());
            default -> {
            }
        }
    }

    /** 從 fromRow（從 1 起算）往下，把兩欄的內容整欄對調。 */
    private static void swap(XSSFWorkbook workbook, String sheet, int fromRow, String a, String b) {
        int first = CellReference.convertColStringToIndex(a);
        int second = CellReference.convertColStringToIndex(b);
        for (Row row : workbook.getSheet(sheet)) {
            if (row.getRowNum() + 1 >= fromRow) {
                Content left = take(row, first);
                Content right = take(row, second);
                put(row, first, right);
                put(row, second, left);
            }
        }
    }

    @Test
    @DisplayName("2a AC-16：Transactions、股票清單、Holdings 的欄位順序打亂後仍能匯入，而且全部一致")
    void columnOrderDoesNotMatter() throws Exception {
        LedgerImporter.Completed completed = run(workbook -> {
            LedgerFixtures.addDailyAssets(workbook);
            // Ticker 移到第一欄、備註移到日期前面、計算欄互換
            swap(workbook, TX, 1, "A", "D");
            swap(workbook, TX, 1, "B", "L");
            swap(workbook, TX, 1, "N", "T");
            // 股票清單（第 13 列起）：Ticker 與備註、目標配置與名稱/分類
            swap(workbook, SETTINGS, 13, "A", "J");
            swap(workbook, SETTINGS, 13, "D", "F");
            // Holdings：Ticker 與備註、持有股數與市值
            swap(workbook, LedgerFixtures.HOLDINGS, 1, "A", "T");
            swap(workbook, LedgerFixtures.HOLDINGS, 1, "D", "H");
        });

        assertTrue(completed.result().isClean(), completed.result().differences().toString());
        assertEquals(104, compared(completed, "Transactions", LedgerCheckResult.COMPUTED));
        for (Tally tally : completed.result().tallies()) {
            assertEquals(0, tally.count(Outcome.MISMATCHED), tally.toString());
            assertEquals(0, tally.count(Outcome.UNCOMPARABLE), tally.toString());
        }
        Map<LedgerTable, List<List<Object>>> rows = stored();
        assertEquals("AAA", rows.get(LedgerTable.TRANSACTIONS).get(1).get(3));
        assertEquals(LocalDate.of(2026, 1, 5), rows.get(LedgerTable.TRANSACTIONS).get(1).get(0));
        assertEquals(List.of("AAA", "BBB"), rows.get(LedgerTable.STOCKS).stream().map(row -> row.get(0)).toList());
        assertEquals(0.6, rows.get(LedgerTable.STOCKS).get(0).get(4));
    }
}
