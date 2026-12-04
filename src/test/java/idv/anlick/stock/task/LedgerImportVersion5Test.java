package idv.anlick.stock.task;

import idv.anlick.stock.service.ledger.LedgerFixtures;
import idv.anlick.stock.service.ledger.LedgerImporter;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 匯入工具遇到版本 5 的資料庫（規格階段 4 第 4 節、AC-11）：結束碼 1、訊息含版本 5、位元組不變。全部是虛構資料。 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerImportVersion5Test {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T02:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    @DisplayName("AC-11：user_version 5 → 匯入工具結束碼 1，訊息含版本 5，位元組不變（replace 也一樣）")
    void refusesVersion5(CapturedOutput output) throws Exception {
        Path db = LedgerTestDatabases.copy(LedgerTestDatabases.sample(dir.resolve("sample")),
                dir.resolve("data/portfolio-ledger.db"));
        LedgerTestDatabases.toVersion(db, 5);
        byte[] bytes = Files.readAllBytes(db);
        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        for (boolean replace : List.of(false, true)) {
            int code = new LedgerImportRunner(new LedgerImporter(source.toString(), db.toString(), replace,
                    dir.resolve("reports"), CLOCK), null).execute();
            assertEquals(1, code);
            assertArrayEquals(bytes, Files.readAllBytes(db));
        }
        assertTrue(output.getAll().contains("版本是 5") && output.getAll().contains("不認得"), output.getAll());
    }
}
