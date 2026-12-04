package idv.anlick.stock.service.ledger;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 匯出的底稿不存在時改用最新的匯出檔（規格階段 4 第 8 節、AC-16）：階段 3 的匯出介面與 Clock。
 * 全部是虛構資料，建立在測試的暫存資料夾。
 */
class LedgerExportBaseFallbackTest {

    private static final List<String> EXPORTS = List.of(
            "portfolio-now-export-20261203-235959-3.xlsx",
            "portfolio-now-export-20261204-090029.xlsx",
            "portfolio-now-export-20261204-090029-2.xlsx");

    @TempDir
    static Path shared;
    private static Path sample;
    /** E1：範例帳本用範本當底稿匯出的檔。 */
    private static Path e1;

    @TempDir
    Path dir;

    @BeforeAll
    static void createE1() throws Exception {
        sample = LedgerTestDatabases.sample(shared.resolve("sample"));
        e1 = new LedgerExportFixture(shared.resolve("e1"), sample).export().file();
    }

    private record Kept(byte[] bytes, FileTime modified) {
    }

    private static Map<String, Kept> kept(Path folder, List<String> names) throws Exception {
        Map<String, Kept> files = new LinkedHashMap<>();
        for (String name : names) {
            Path file = folder.resolve(name);
            files.put(name, new Kept(Files.readAllBytes(file), Files.getLastModifiedTime(file)));
        }
        return files;
    }

    private static void assertKept(Path folder, Map<String, Kept> before) throws Exception {
        for (Map.Entry<String, Kept> entry : before.entrySet()) {
            Path file = folder.resolve(entry.getKey());
            assertArrayEquals(entry.getValue().bytes(), Files.readAllBytes(file), entry.getKey());
            assertEquals(entry.getValue().modified(), Files.getLastModifiedTime(file), entry.getKey());
        }
    }

    @Test
    @DisplayName("AC-16：底稿不存在 → 改用最新的匯出檔（先比時間、再比 N）當底稿，warnings 寫出；新檔內容同 E1，那四個檔不變")
    void usesTheNewestExport() throws Exception {
        LedgerExportFixture fixture = new LedgerExportFixture(dir, sample);
        Files.createDirectories(fixture.reports());
        FileTime old = FileTime.from(Instant.parse("2026-12-01T00:00:00Z"));
        for (String name : EXPORTS) {
            Files.setLastModifiedTime(Files.copy(e1, fixture.reports().resolve(name)), old);
        }
        // 檔名不符合的不看（修改時間最新也一樣）
        Files.copy(e1, fixture.reports().resolve("notes.xlsx"));
        List<String> four = List.of(EXPORTS.get(0), EXPORTS.get(1), EXPORTS.get(2), "notes.xlsx");
        Map<String, Kept> before = kept(fixture.reports(), four);
        Path missing = dir.resolve("gone/portfolio-now.xlsx");

        LedgerExporter.Result result = fixture.export(missing);

        Path chosen = fixture.reports().resolve("portfolio-now-export-20261204-090029-2.xlsx");
        assertEquals(chosen, result.base());
        assertEquals(LedgerExportFixture.FILE_NAME, result.file().getFileName().toString());
        assertEquals("找不到底稿 " + missing + "，改用最新的匯出檔 portfolio-now-export-20261204-090029-2.xlsx 當底稿",
                result.warnings().get(0));
        assertEquals(chosen.toString(), result.json().get("base"));
        assertKept(fixture.reports(), before);
        assertFalse(Files.exists(missing.getParent()));

        try (XSSFWorkbook expected = LedgerExportFixture.open(e1);
             XSSFWorkbook actual = LedgerExportFixture.open(result.file())) {
            assertEquals(LedgerExportFixture.cells(expected, sheet -> false),
                    LedgerExportFixture.cells(actual, sheet -> false));
        }
    }

    @Test
    @DisplayName("AC-16：一個匯出檔都沒有 → 503，訊息含設定的底稿路徑與 LEDGER_EXPORT_BASE_FILE，報表資料夾沒有新檔")
    void noExport() throws Exception {
        LedgerExportFixture fixture = new LedgerExportFixture(dir, sample);
        Files.createDirectories(fixture.reports());
        Files.copy(e1, fixture.reports().resolve("notes.xlsx"));
        Path missing = dir.resolve("gone/portfolio-now.xlsx");
        byte[] db = Files.readAllBytes(fixture.db());

        LedgerExportException e = assertThrows(LedgerExportException.class, () -> fixture.export(missing));

        assertEquals(503, e.status());
        assertTrue(e.getMessage().contains(missing.toString()), e.getMessage());
        assertTrue(e.getMessage().endsWith("也可以把 LEDGER_EXPORT_BASE_FILE 指到一份之前的匯出檔"), e.getMessage());
        assertEquals(List.of("notes.xlsx"), LedgerExportFixture.files(fixture.reports()));
        assertArrayEquals(db, Files.readAllBytes(fixture.db()));

        // 報表資料夾不存在也一樣
        LedgerExportFixture empty = new LedgerExportFixture(dir.resolve("other"), sample);
        assertEquals(503, assertThrows(LedgerExportException.class, () -> empty.export(missing)).status());
        assertFalse(Files.exists(empty.reports()));
    }

    @Test
    @DisplayName("AC-16：底稿存在 → 照階段 3，warnings 沒有「找不到底稿」（報表資料夾有匯出檔也不用）")
    void baseExists() throws Exception {
        LedgerExportFixture fixture = new LedgerExportFixture(dir, sample);
        Files.createDirectories(fixture.reports());
        Files.copy(e1, fixture.reports().resolve(EXPORTS.get(2)));
        LedgerExporter.Result result = fixture.export();
        assertEquals(fixture.base(), result.base());
        assertTrue(result.warnings().stream().noneMatch(warning -> warning.contains("找不到底稿")),
                result.warnings().toString());
    }
}
