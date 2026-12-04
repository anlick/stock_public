package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerRegionExtender.Region;
import idv.anlick.stock.service.ledger.LedgerRegionExtender.Rules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 範圍延伸規則與複製公式（規格階段 3 AC-17A，4.3.1）：只看公式文字，不用活頁簿。
 */
class LedgerRegionRulesTest {

    private static final String TX = "Transactions";
    private static final String NOTE = "隨手記";

    private static Rules transactions(int newLast) {
        return new Rules(List.of(new Region(TX, TX, 6, 6, 505, newLast)), null, 0);
    }

    /** 公式在 sheet 的第 row 列；沒有改就回原文。 */
    private static String extend(Rules rules, String formula, String sheet, int row) {
        String changed = rules.formula(LedgerRegionExtender.FORMULA, sheet + "!A" + row, formula, sheet, sheet, row);
        return changed == null ? formula : changed;
    }

    @Test
    @DisplayName("AC-17A：公式在其他工作表：起始列 ≤ 起點列、結束列在 L～L′−1 的範圍，結束列改成 L′")
    void otherSheet() {
        Rules rules = transactions(506);
        assertEquals("SUM(Transactions!$T$6:$T$506)", extend(rules, "SUM(Transactions!$T$6:$T$505)", NOTE, 1));
        assertEquals("SUM(Transactions!T6:T506)", extend(rules, "SUM(Transactions!T6:T505)", NOTE, 1));
        assertEquals("SUM(Transactions!$T$5:$T$506)", extend(rules, "SUM(Transactions!$T$5:$T$505)", NOTE, 1));
        assertEquals("SUM(Transactions!$T$6:$T$1000)", extend(rules, "SUM(Transactions!$T$6:$T$1000)", NOTE, 1));
        assertEquals(3, rules.count(TX));
        assertEquals("SUM(Transactions!$T$6:$T$1200)",
                extend(transactions(1200), "SUM(Transactions!$T$6:$T$1000)", NOTE, 1));

        assertEquals("SUM(Transactions!$T$100:$T$505)", extend(rules, "SUM(Transactions!$T$100:$T$505)", NOTE, 1));
        assertEquals(1, rules.notExtended.size());
        assertTrue(rules.notExtended.get(0).contains("隨手記!A1"), rules.notExtended.toString());
        assertTrue(rules.notExtended.get(0).contains("Transactions!$T$100:$T$505"), rules.notExtended.toString());

        for (String same : List.of("Transactions!$T$505", "SUM(Transactions!T:T)", "SUM(Holdings!$H$6:$H$505)",
                "IF(A1=\"Transactions!$T$6:$T$505\",1,0)")) {
            assertNull(rules.formula(LedgerRegionExtender.FORMULA, "隨手記!A1", same, NOTE, NOTE, 1), same);
        }
        assertEquals(3, rules.count(TX));
        assertEquals(1, rules.notExtended.size());
    }

    @Test
    @DisplayName("AC-17A：工作表名稱有引號：引號、$、大小寫都不變")
    void quotedSheet() {
        Rules rules = new Rules(List.of(new Region("Daily Assets", "Daily Assets", 6, 6, 200, 210)), null, 0);
        assertEquals("SUM('Daily Assets'!$B$6:$B$210)", extend(rules, "SUM('Daily Assets'!$B$6:$B$200)", NOTE, 1));
        assertEquals("SUM( 'daily assets'!b6:$B$210 )", extend(rules, "SUM( 'daily assets'!b6:$B$200 )", NOTE, 1));
    }

    @Test
    @DisplayName("AC-17A：公式在 Transactions 自己的第 505 列：逐列的範圍不變，絕對結束列延伸")
    void ownRows() {
        Rules rules = transactions(506);
        assertEquals("SUMIFS($N$6:$N504,$D$6:$D504,D505)", extend(rules, "SUMIFS($N$6:$N504,$D$6:$D504,D505)", TX, 505));
        assertEquals("SUM($Q$6:$Q505)", extend(rules, "SUM($Q$6:$Q505)", TX, 505));
        assertEquals("SUM($F$6:$F$506)", extend(rules, "SUM($F$6:$F$505)", TX, 505));
        assertEquals(1, rules.count(TX));
        assertEquals(List.of(), rules.notExtended);
    }

    @Test
    @DisplayName("AC-17A：往下複製：相對列號加列差，絕對列號不變；Holdings 來源列引用 Settings 的列加 k")
    void copyDown() {
        assertEquals("SUMIFS($N$6:$N506,$D$6:$D506,D507)",
                LedgerFormulaText.shift("SUMIFS($N$6:$N504,$D$6:$D504,D505)", 2, 0));
        assertEquals("$A$505+A507", LedgerFormulaText.shift("$A$505+A505", 2, 0));
        assertEquals("IF(\"A1\"=A3,'Daily Assets'!B3,0)",
                LedgerFormulaText.shift("IF(\"A1\"=A1,'Daily Assets'!B1,0)", 2, 0));

        assertEquals("Settings!A64", LedgerFormulaText.shiftHoldings("Settings!A63", "Settings", 1, 2));
        assertEquals("H56*2", LedgerFormulaText.shiftHoldings("H54*2", "Settings", 1, 2));
        assertEquals("IF(Settings!A64=\"\",\"\",H56*Settings!$F$5)",
                LedgerFormulaText.shiftHoldings("IF(Settings!A63=\"\",\"\",H54*Settings!$F$5)", "Settings", 1, 2));
    }

    @Test
    @DisplayName("AC-17A：條件格式、資料驗證的套用範圍：A6:T505 → A6:T506；A100:A505 不變、要提醒")
    void appliedAreas() {
        Rules rules = transactions(506);
        assertEquals("A6:T506", rules.area(LedgerRegionExtender.CONDITIONAL, "Transactions 條件格式", "A6:T505", TX));
        assertNull(rules.area(LedgerRegionExtender.VALIDATION, "Transactions 資料驗證", "A100:A505", TX));
        assertEquals(1, rules.notExtended.size());
        assertTrue(rules.notExtended.get(0).contains("資料驗證"), rules.notExtended.toString());
        assertNull(rules.area(LedgerRegionExtender.TABLE, "Transactions 表格", "A5:U506", TX));
        assertEquals(1, rules.count(TX));
    }

    @Test
    @DisplayName("AC-17A：起點列：Daily Assets 起點列 7（第一個資料列 6）；D7:D496 與 $B$6:$B$496 延伸，$B$8:$B$496 要提醒")
    void startRow() {
        String daily = "Daily Assets";
        Rules rules = new Rules(List.of(new Region(daily, daily, 6, 7, 496, 498)), null, 0);
        assertEquals("D7:D498", rules.area(LedgerRegionExtender.CONDITIONAL, "Daily Assets 條件格式", "D7:D496", daily));
        assertEquals("SUM('Daily Assets'!$B$6:$B$498)", extend(rules, "SUM('Daily Assets'!$B$6:$B$496)", NOTE, 1));
        assertEquals("SUM('Daily Assets'!$B$8:$B$496)", extend(rules, "SUM('Daily Assets'!$B$8:$B$496)", NOTE, 1));
        assertEquals(2, rules.count(daily));
        assertEquals(1, rules.notExtended.size());
    }

    @Test
    @DisplayName("4.4：LivePrices：起始列 ≤ 2、結束列在價格最後一列之前的範圍延伸到價格的最後一列")
    void livePrices() {
        Rules rules = new Rules(List.of(), "LivePrices", 121);
        assertEquals("IFERROR(VLOOKUP(A14,LivePrices!$A$2:$C$121,2,0),\"\")",
                extend(rules, "IFERROR(VLOOKUP(A14,LivePrices!$A$2:$C$109,2,0),\"\")", "Settings", 14));
        assertEquals("VLOOKUP(A1,LivePrices!$A$3:$C$109,2,0)",
                extend(rules, "VLOOKUP(A1,LivePrices!$A$3:$C$109,2,0)", "Settings", 14));
        assertEquals("VLOOKUP(A1,LivePrices!$A$1:$C$200,2,0)",
                extend(rules, "VLOOKUP(A1,LivePrices!$A$1:$C$200,2,0)", "Settings", 14));
        assertEquals(1, rules.count(LedgerExporter.LIVE_PRICES));
        assertEquals(109, rules.liveFrom);
    }
}
