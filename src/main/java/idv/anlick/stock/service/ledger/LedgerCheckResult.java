package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerWorkbook.Warning;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 核對結果：各工作表的格數、不一致的格子、每日增減、警告。 */
public record LedgerCheckResult(List<Tally> tallies, List<Difference> differences, List<DailyLine> dailyLines,
                                List<Warning> warnings) {

    public static final String INPUT = "輸入資料";
    public static final String COMPUTED = "計算結果";

    public enum Outcome {
        MATCHED("一致"), MISMATCHED("不一致"), KNOWN("已知差異"), UNCOMPARABLE("無法比對");

        private final String label;

        Outcome(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 一張工作表的一類比對（輸入資料或計算結果）。 */
    public static final class Tally {

        private final String sheet;
        private final String kind;
        private final int[] counts = new int[Outcome.values().length];

        Tally(String sheet, String kind) {
            this.sheet = sheet;
            this.kind = kind;
        }

        void add(Outcome outcome) {
            counts[outcome.ordinal()]++;
        }

        public String sheet() {
            return sheet;
        }

        public String kind() {
            return kind;
        }

        public int count(Outcome outcome) {
            return counts[outcome.ordinal()];
        }

        public int compared() {
            int total = 0;
            for (int count : counts) {
                total += count;
            }
            return total;
        }
    }

    /**
     * 不一致、已知差異或無法比對的一格。
     *
     * @param key      日期、Ticker、月份或標籤
     * @param saved    xlsx 存檔值
     * @param computed Java 計算值（輸入資料時是資料庫讀回的值）
     * @param gap      計算值 − 存檔值；不是兩個數字時為 null
     */
    public record Difference(String sheet, String cell, String key, String column, Object saved, Object computed,
                             Double gap, Outcome outcome, String note) {
    }

    /** 每日增減的一列；只列出，不計入不一致。 */
    public record DailyLine(LocalDate date, Double totalUsd, Object note, Object saved, Double computed, Double gap) {
    }

    public int count(Outcome outcome) {
        return tallies.stream().mapToInt(tally -> tally.count(outcome)).sum();
    }

    /** 沒有不一致，也沒有無法比對。 */
    public boolean isClean() {
        return count(Outcome.MISMATCHED) == 0 && count(Outcome.UNCOMPARABLE) == 0;
    }

    /** 依工作表把輸入資料與計算結果加總（log 用）。 */
    public List<Tally> bySheet() {
        List<Tally> sheets = new ArrayList<>();
        for (Tally tally : tallies) {
            Tally total = sheets.stream().filter(each -> each.sheet.equals(tally.sheet)).findFirst().orElse(null);
            if (total == null) {
                total = new Tally(tally.sheet, "");
                sheets.add(total);
            }
            for (int i = 0; i < total.counts.length; i++) {
                total.counts[i] += tally.counts[i];
            }
        }
        return sheets;
    }
}
