package idv.anlick.stock.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.ledger.LedgerComparison;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerReadSettings;
import idv.anlick.stock.service.ledger.LedgerSwitchFixture;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 並行期的每日比對排程（規格階段 4 第 3.2 節、AC-9）：範例帳本 ＋ E1，比對的 Clock（美東 2026-12-07 03:40），
 * Telegram 是替身。全部是虛構資料，建立在測試的暫存資料夾，不連網。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerCompareSchedulerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = LedgerSwitchFixture.COMPARE_CLOCK.instant();
    private static final String DAY = "2026-12-07";

    @TempDir
    static Path shared;
    private static LedgerSwitchFixture.Originals originals;

    @TempDir
    Path dir;
    private LedgerSwitchFixture f;
    private final TelegramApi telegram = mock(TelegramApi.class);

    @BeforeAll
    static void createOriginals() throws Exception {
        originals = LedgerSwitchFixture.originals(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        f = new LedgerSwitchFixture(dir.resolve("ledger"), originals);
    }

    private LedgerCompareScheduler scheduler(String readFrom, Path workbook, Path db, Clock clock) {
        LedgerReadSettings settings = new LedgerReadSettings(readFrom, workbook.toString(), db.toString(), true,
                "0 40 3 * * MON-FRI", "America/New_York", 10);
        return new LedgerCompareScheduler(settings, new LedgerDatabase(db.toString()), new PortfolioWorkbookSide(),
                telegram, clock);
    }

    private LedgerCompareScheduler scheduler(Clock clock) {
        return scheduler("xlsx", f.workbook(), f.db(), clock);
    }

    private LedgerCompareScheduler scheduler() {
        return scheduler(LedgerSwitchFixture.COMPARE_CLOCK);
    }

    private static Clock at(String instant) {
        return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
    }

    /** parallel_checks 的全部列（版本 3 時沒有這張表 → 空的）。 */
    private List<List<Object>> checks() throws Exception {
        return LedgerTestDatabases.dump(f.db()).getOrDefault("parallel_checks", List.of());
    }

    private List<Object> check(String date) throws Exception {
        return checks().stream().filter(row -> date.equals(row.get(0))).findFirst().orElseThrow();
    }

    /** 事先放好的每日比對紀錄（經 writeCheck，版本 3 會升到 4）。 */
    private void recorded(String date, int differences) throws Exception {
        List<String> items = IntStream.range(0, differences).mapToObj(i -> "項目 " + i).toList();
        f.database().writeCheck(LocalDate.parse(date), Instant.parse(date + "T08:40:00Z"), null, items);
    }

    private List<String> sent() {
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(telegram, atLeast(0)).sendMessage(captor.capture());
        verify(telegram, never()).sendSilentMessage(anyString());
        return captor.getAllValues().stream().map(LedgerSwitchFixture::lf).toList();
    }

    private static long lines(CapturedOutput output, String level, String text) {
        return output.getAll().lines().filter(line -> line.contains(level) && line.contains(text)).count();
    }

    private static Set<String> files(Path folder) throws Exception {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> paths = Files.list(folder)) {
                paths.forEach(path -> names.add(path.getFileName().toString()));
            }
        }
        return names;
    }

    private Object meta(String name) throws Exception {
        return LedgerTestDatabases.query(f.db(), "SELECT value FROM meta WHERE name = '" + name + "'");
    }

    // ---- 一致、不一致 ----

    @Test
    @DisplayName("AC-9 一致：存一列（0 項、[]、比對時間、xlsx 存檔時間），升到版本 4，不改 revision 與旗標，不備份，沒有 Telegram，INFO 一行")
    void consistent(CapturedOutput output) throws Exception {
        assertDoesNotThrow(scheduler()::compare);

        List<List<Object>> rows = checks();
        assertEquals(1, rows.size());
        List<Object> row = rows.get(0);
        assertEquals(DAY, row.get(0));
        assertEquals("2026-12-07T08:40:00Z", row.get(1));
        assertEquals(Files.getLastModifiedTime(f.workbook()).toInstant().toString(), row.get(2));
        assertEquals(0, ((Number) row.get(3)).intValue());
        assertEquals("[]", row.get(4));
        assertEquals(4, ((Number) LedgerTestDatabases.query(f.db(), "PRAGMA user_version")).intValue());
        assertEquals("0", meta("revision"));
        assertNull(meta("web_edited_at"));
        assertFalse(Files.exists(f.backups()));
        assertEquals(Set.of("portfolio-ledger.db"), files(f.db().getParent()));
        verifyNoInteractions(telegram);
        assertEquals(1, lines(output, "INFO", "Ledger compare"), output.getAll());
        assertTrue(output.getAll().contains("Ledger compare for 2026-12-07: consistent, 0 item(s), streak 1"),
                output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("AC-9 不一致（b）：3 項，Telegram 剛好一則、全文等於 3.2 的範例，不是買賣訊號（依 silent-non-signal 靜音）")
    void mismatch(CapturedOutput output) throws Exception {
        f.addBuy();
        String revision = (String) meta("revision");
        Set<String> backups = files(f.backups());
        assertDoesNotThrow(scheduler()::compare);

        assertEquals(3, ((Number) check(DAY).get(3)).intValue());
        assertEquals(LedgerSwitchFixture.BUY_ITEMS, List.of(JSON.readValue((String) check(DAY).get(4), String[].class)));
        List<String> sent = sent();
        assertEquals(1, sent.size());
        assertEquals("""
                📒 帳本比對不一致｜美東 12/07
                portfolio-now.xlsx 和網頁帳本（SQLite）有 3 項不同：
                ・AAA 持有股數：xlsx 90、網頁 100
                ・AAA 平均成本：xlsx 10.6773、網頁 10.6976
                ・現金餘額：xlsx 8,707.85、網頁 8,597.84
                兩邊記的帳不同：把記錯的那一邊改好（Calc 要存檔），網頁頁首會馬上顯示新的比對結果
                買賣訊號仍讀 portfolio-now.xlsx。每日比對已連續一致 0 次（建議 10 次後再切換）""", sent.get(0));
        assertFalse(SignalStrength.containsTradeSignal(sent.get(0)), "不是買賣訊號 → silent-non-signal 時靜音");
        assertEquals(revision, meta("revision"));
        assertEquals(backups, files(f.backups()));
        assertTrue(output.getAll().contains("Ledger compare for 2026-12-07: mismatch, 3 item(s), streak 0"),
                output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("AC-9 沒有網頁記帳旗標（E1 的 AAA 改 95）：提示是「網頁帳本是台北 12/03 09:15 匯入的…」")
    void mismatchWithoutWebEdits(CapturedOutput output) throws Exception {
        f.setHolding("AAA", "持有股數", 95);
        scheduler().compare();
        List<String> sent = sent();
        assertEquals(1, sent.size());
        List<String> lines = sent.get(0).lines().toList();
        assertEquals("・AAA 持有股數：xlsx 95、網頁 90", lines.get(2));
        assertEquals("網頁帳本是台北 12/03 09:15 匯入的：在 Calc 改過帳本，就用 ledger-reimport.bat 重新匯入",
                lines.get(lines.size() - 2));
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("AC-9 超過 10 項（j）：Telegram 列 C01～C10，接著「・…等 5 項」；資料庫的 items 有 15 項")
    void manyItems(CapturedOutput output) throws Exception {
        for (int i = 1; i <= 12; i++) {
            f.addStock(String.format("C%02d", i));
        }
        f.addBuy();
        scheduler().compare();

        List<String> sent = sent();
        assertEquals(1, sent.size());
        List<String> lines = sent.get(0).lines().toList();
        assertEquals(IntStream.rangeClosed(1, 10).mapToObj(i -> String.format("・C%02d 只在網頁帳本的股票清單", i)).toList(),
                lines.subList(2, 12));
        assertEquals("・…等 5 項", lines.get(12));
        assertEquals(15, JSON.readValue((String) check(DAY).get(4), String[].class).length);
        assertEquals(15, ((Number) check(DAY).get(3)).intValue());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    // ---- 連續一致次數 ----

    @Test
    @DisplayName("AC-9 連續一致：先放 9 列 → 這一輪 streak 10，剛好一則「可以切換」；隔天 streak 11，不再發")
    void ready(CapturedOutput output) throws Exception {
        for (String date : List.of("2026-11-23", "2026-11-24", "2026-11-25", "2026-11-27", "2026-11-30",
                "2026-12-01", "2026-12-02", "2026-12-03", "2026-12-04")) {
            recorded(date, 0);
        }
        scheduler().compare();
        List<String> sent = sent();
        assertEquals(List.of("""
                📒 帳本比對已連續 10 次一致
                portfolio-now.xlsx 和網頁帳本（SQLite）的股票清單、持股與現金餘額，最近 10 次每日比對都一致。
                可以切換成讀網頁帳本：在 .env.local 加 LEDGER_READ_FROM=sqlite，重新啟動主程式（TRADING_GUIDE §2.14）"""),
                sent);
        assertFalse(SignalStrength.containsTradeSignal(sent.get(0)));
        assertTrue(output.getAll().contains("streak 10"), output.getAll());

        scheduler(at("2026-12-08T08:40:00Z")).compare();
        assertEquals(1, sent().size());
        assertEquals(11, checks().size());
        assertEquals(11, LedgerComparison.streak(checks().stream()
                .map(row -> new LedgerComparison.Recorded(LocalDate.parse((String) row.get(0)),
                        ((Number) row.get(3)).intValue())).toList()));
        assertTrue(output.getAll().contains("Ledger compare for 2026-12-08: consistent, 0 item(s), streak 11"),
                output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("AC-9 中間有不一致：streak 4、沒有 Telegram；同一天先不一致再重跑一致 → 只有一列（取代），0 項")
    void interrupted(CapturedOutput output) throws Exception {
        for (String date : List.of("2026-11-23", "2026-11-24", "2026-11-25", "2026-11-27", "2026-11-30")) {
            recorded(date, 0);
        }
        recorded("2026-12-01", 2);
        for (String date : List.of("2026-12-02", "2026-12-03", "2026-12-04")) {
            recorded(date, 0);
        }
        scheduler().compare();
        verifyNoInteractions(telegram);
        assertTrue(output.getAll().contains("Ledger compare for 2026-12-07: consistent, 0 item(s), streak 4"),
                output.getAll());

        recorded(DAY, 1);
        assertEquals(1, ((Number) check(DAY).get(3)).intValue());
        scheduler().compare();
        assertEquals(1, checks().stream().filter(row -> DAY.equals(row.get(0))).count());
        assertEquals(0, ((Number) check(DAY).get(3)).intValue());
        assertEquals("[]", check(DAY).get(4));
        verifyNoInteractions(telegram);
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    // ---- 不做事的情況 ----

    @Test
    @DisplayName("AC-9：休市（12/25）、週六（12/05）→ 沒有新列、沒有 Telegram；sqlite 模式 ＋ 亂碼 xlsx → 沒有新列，log 沒提到 xlsx")
    void skips(CapturedOutput output) throws Exception {
        f.addBuy();
        byte[] bytes = Files.readAllBytes(f.db());
        assertDoesNotThrow(scheduler(at("2026-12-25T08:40:00Z"))::compare);
        assertDoesNotThrow(scheduler(at("2026-12-05T08:40:00Z"))::compare);
        assertEquals(List.of(), checks());

        Path garbled = LedgerSwitchFixture.garbled(dir.resolve("garbled-xlsx/portfolio-now.xlsx"));
        assertDoesNotThrow(scheduler("sqlite", garbled, f.db(), LedgerSwitchFixture.COMPARE_CLOCK)::compare);
        assertEquals(List.of(), checks());
        assertArrayEquals(bytes, Files.readAllBytes(f.db()));
        verifyNoInteractions(telegram);
        assertFalse(output.getAll().contains("garbled-xlsx"), output.getAll());
        assertFalse(output.getAll().contains("portfolio-now.xlsx"), output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    // ---- 讀不到時 ----

    @Test
    @DisplayName("AC-9：資料庫不存在 → 不建立任何檔案，兩輪 INFO 只有一行，沒有 Telegram")
    void missingDatabase(CapturedOutput output) throws Exception {
        Path missing = dir.resolve("none/portfolio-ledger.db");
        LedgerCompareScheduler scheduler = scheduler("xlsx", f.workbook(), missing, LedgerSwitchFixture.COMPARE_CLOCK);
        assertDoesNotThrow(scheduler::compare);
        assertDoesNotThrow(scheduler::compare);
        assertFalse(Files.exists(missing.getParent()));
        verifyNoInteractions(telegram);
        assertEquals(1, lines(output, "INFO", "Ledger compare"), output.getAll());
        assertEquals(1, lines(output, "INFO", "result unavailable"), output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("AC-9：亂碼 xlsx → 沒有新列、沒有 Telegram，兩輪 WARN 只有一行")
    void garbledWorkbook(CapturedOutput output) throws Exception {
        Path garbled = LedgerSwitchFixture.garbled(dir.resolve("garbled-xlsx/portfolio-now.xlsx"));
        byte[] bytes = Files.readAllBytes(f.db());
        LedgerCompareScheduler scheduler = scheduler("xlsx", garbled, f.db(), LedgerSwitchFixture.COMPARE_CLOCK);
        assertDoesNotThrow(scheduler::compare);
        assertDoesNotThrow(scheduler::compare);
        assertArrayEquals(bytes, Files.readAllBytes(f.db()));
        verifyNoInteractions(telegram);
        assertEquals(1, lines(output, "WARN", "Ledger compare failed: result unavailable"), output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("AC-9：user_version 5 → 檔案不變，兩輪 WARN 只有一行，沒有 Telegram")
    void unknownVersion(CapturedOutput output) throws Exception {
        LedgerTestDatabases.toVersion(f.db(), 5);
        byte[] bytes = Files.readAllBytes(f.db());
        LedgerCompareScheduler scheduler = scheduler();
        assertDoesNotThrow(scheduler::compare);
        assertDoesNotThrow(scheduler::compare);
        assertArrayEquals(bytes, Files.readAllBytes(f.db()));
        assertEquals(Set.of("portfolio-ledger.db"), files(f.db().getParent()));
        verifyNoInteractions(telegram);
        assertEquals(1, lines(output, "WARN", "Ledger compare failed"), output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("3.2：寫入資料庫失敗時不一致照樣發（連續一致次數 0），例外不傳出排程方法")
    void writeFailureStillSends(CapturedOutput output) throws Exception {
        f.addBuy();
        recorded("2026-12-04", 0);
        // 讀得到、寫不進去：parallel_checks 的觸發器拒絕新增
        f.sql("CREATE TRIGGER refuse BEFORE INSERT ON parallel_checks BEGIN SELECT RAISE(ABORT, 'refused'); END");
        assertDoesNotThrow(scheduler()::compare);
        assertEquals(1, sent().size());
        assertTrue(sent().get(0).endsWith("每日比對已連續一致 0 次（建議 10 次後再切換）"));
        assertTrue(output.getAll().contains("streak unknown (not recorded)"), output.getAll());
        assertEquals(1, lines(output, "WARN", "Ledger compare record failed"), output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    @Test
    @DisplayName("3.2：比對的 xlsx 讀法每一輪重讀（Calc 存檔後下一輪就用到）")
    void rereadsTheWorkbook() throws Exception {
        scheduler().compare();
        f.setHolding("AAA", "持有股數", 95);
        scheduler(at("2026-12-08T08:40:00Z")).compare();
        Map<String, Integer> differences = checks().stream().collect(Collectors.toMap(row -> (String) row.get(0),
                row -> ((Number) row.get(3)).intValue()));
        assertEquals(Map.of(DAY, 0, "2026-12-08", 1), differences);
    }
}
