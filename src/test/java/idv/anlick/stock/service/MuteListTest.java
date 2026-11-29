package idv.anlick.stock.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MuteListTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 30);

    @TempDir
    Path tempDir;

    @Test
    void parsesWholeSymbolRuleSpecificAndExpiringMutes() {
        MuteList.Rules rules = MuteList.parse(List.of(
                "﻿# 註解",
                "nok",
                "TSM 停損 財報   # 只靜音兩種",
                "SMCI STOP 2026-12-31",
                "AMD 2026-11-29",           // 已過期
                "UBER 突破 until=2026-11-30", // 今天到期，仍有效
                "這不是代號",
                ""), TODAY);

        assertTrue(rules.mutesAll("NOK"));
        assertTrue(rules.mutes("NOK", MuteList.TAKE_PROFIT));

        assertFalse(rules.mutesAll("TSM"));
        assertTrue(rules.mutes("TSM", MuteList.STOP));
        assertTrue(rules.mutes("TSM", MuteList.EARNINGS));
        assertFalse(rules.mutes("TSM", MuteList.TAKE_PROFIT));

        assertTrue(rules.mutes("SMCI", MuteList.STOP));
        assertFalse(rules.mutes("AMD", MuteList.STOP));
        assertTrue(rules.mutes("UBER", MuteList.BREAKOUT));

        assertEquals(Set.of("NOK"), rules.fullyMutedSymbols());
        assertEquals(List.of("NOK（全部）", "SMCI（停損，至 2026-12-31）",
                "TSM（停損、財報）", "UBER（突破，至 2026-11-30）"), rules.describe());
    }

    @Test
    void wholeSymbolLineWinsOverRuleSpecificLine() {
        MuteList.Rules rules = MuteList.parse(List.of("NOK 停損", "NOK"), TODAY);

        assertTrue(rules.mutesAll("NOK"));
    }

    @Test
    void missingFileMeansNothingMutedAndChangesApplyOnNextLoad() throws Exception {
        Path file = tempDir.resolve("muted-symbols.txt");
        MuteList list = new MuteList(file.toString());
        assertTrue(list.load(TODAY).entries().isEmpty());

        Files.writeString(file, "NOK\n", StandardCharsets.UTF_8);
        assertTrue(list.load(TODAY).mutesAll("NOK"));

        Files.writeString(file, "# NOK\n", StandardCharsets.UTF_8);
        assertFalse(list.load(TODAY).mutesAll("NOK"));
    }
}
