package idv.anlick.stock.service.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 並行期的比對（規格階段 4 第 3 節）：portfolio-now.xlsx 和網頁帳本（SQLite）的股票清單、持股與現金餘額，
 * 也就是訊號、關注清單、持股快照、模擬交易開戶真正讀的資料。只有純計算與訊息文字，不讀檔。
 * <ul>
 *   <li>股票清單：兩邊代號的集合（順序不比）。</li>
 *   <li>持有股數：兩邊持有中代號的聯集，不持有的一邊當 0；差超過 1e-6 股。xlsx 的殘股（絕對值 &lt; 1e-8）當 0。</li>
 *   <li>平均成本：兩邊都持有中的代號；差超過 0.01。</li>
 *   <li>現金餘額：差超過 0.01。總資產不比（兩邊的現價時間不同）。</li>
 * </ul>
 * 項目文字給 Telegram、網頁與資料庫用；log 不能印項目（含代號與金額）。
 */
public final class LedgerComparison {

    static final double SHARES_TOLERANCE = 1e-6;
    static final double MONEY_TOLERANCE = 0.01;
    /** 殘股：絕對值小於這個值的持有股數當 0（和 {@link LedgerCalculator} 相同）。 */
    static final double RESIDUAL = LedgerCalculator.SHARE_EPSILON;
    /** Telegram 最多列幾項，其餘寫「…等 N 項」。 */
    static final int MAX_LISTED = 10;
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM/dd");
    private static final DateTimeFormatter IMPORT_TIME = DateTimeFormatter.ofPattern("MM/dd HH:mm");

    /** 一檔持股：代號（大寫、去頭尾空白）、持有股數、平均成本。 */
    public record Position(String ticker, double shares, double averageCost) {
    }

    /**
     * 一邊讀到的內容。
     *
     * @param stockList 股票清單的代號（大寫）
     * @param holdings  持股的每一列（含不持有的）
     * @param cash      現金餘額 (USD)
     */
    public record Side(List<String> stockList, List<Position> holdings, double cash) {
    }

    /** 一筆每日比對紀錄（只有算連續一致次數與網頁顯示要用的欄）。 */
    public record Recorded(LocalDate date, int differences) {
    }

    /** 讀不到 xlsx 那一邊：訊息就是「無法比對」的原因（只有路徑與原因，不含金額、股數、代號）。 */
    public static final class Unavailable extends Exception {
        public Unavailable(String reason) {
            super(reason, null, false, false);
        }
    }

    /** xlsx 那一邊的讀法（task 套件用 PortfolioSheetReader 實作，和訊號的 xlsx 讀法相同）。 */
    @FunctionalInterface
    public interface Workbook {
        Side read(Path file) throws Unavailable;
    }

    private LedgerComparison() {
    }

    /** 不一致的項目，順序與文字見規格 3.1；一致時是空的。 */
    public static List<String> compare(Side xlsx, Side web) {
        List<String> items = new ArrayList<>();

        Set<String> xlsxList = new LinkedHashSet<>(xlsx.stockList());
        Set<String> webList = new LinkedHashSet<>(web.stockList());
        Set<String> listed = new TreeSet<>();
        xlsxList.stream().filter(ticker -> !webList.contains(ticker)).forEach(listed::add);
        webList.stream().filter(ticker -> !xlsxList.contains(ticker)).forEach(listed::add);
        for (String ticker : listed) {
            items.add(ticker + (xlsxList.contains(ticker) ? " 只在 portfolio-now.xlsx 的股票清單" : " 只在網頁帳本的股票清單"));
        }

        Map<String, Position> xlsxHeld = held(xlsx.holdings());
        Map<String, Position> webHeld = held(web.holdings());
        Set<String> tickers = new TreeSet<>(xlsxHeld.keySet());
        tickers.addAll(webHeld.keySet());
        for (String ticker : tickers) {
            Position a = xlsxHeld.get(ticker);
            Position b = webHeld.get(ticker);
            double sharesA = a == null ? 0 : a.shares();
            double sharesB = b == null ? 0 : b.shares();
            if (Math.abs(sharesA - sharesB) > SHARES_TOLERANCE) {
                items.add(ticker + " 持有股數：xlsx " + shares(sharesA) + "、網頁 " + shares(sharesB));
            }
            if (a != null && b != null && Math.abs(a.averageCost() - b.averageCost()) > MONEY_TOLERANCE) {
                items.add(ticker + " 平均成本：xlsx " + cost(a.averageCost()) + "、網頁 " + cost(b.averageCost()));
            }
        }

        if (Math.abs(xlsx.cash() - web.cash()) > MONEY_TOLERANCE) {
            items.add("現金餘額：xlsx " + cash(xlsx.cash()) + "、網頁 " + cash(web.cash()));
        }
        return List.copyOf(items);
    }

    /** 持有中（殘股當 0 之後持有股數 &gt; 0）的代號 → 第一次出現的那一列。 */
    private static Map<String, Position> held(List<Position> holdings) {
        Map<String, Position> held = new LinkedHashMap<>();
        for (Position position : holdings) {
            if (isHeld(position.shares())) {
                held.putIfAbsent(position.ticker(), position);
            }
        }
        return held;
    }

    /** 持有中：殘股（絕對值 &lt; 1e-8）當 0 之後 &gt; 0；負數（超賣）不算。 */
    public static boolean isHeld(double shares) {
        return !(Math.abs(shares) < RESIDUAL) && shares > 0;
    }

    /** 連續一致次數：依日期由新到舊數，遇到第一筆不一致就停。 */
    public static int streak(Collection<Recorded> records) {
        List<Recorded> sorted = new ArrayList<>(records);
        sorted.sort(Comparator.comparing(Recorded::date).reversed());
        int streak = 0;
        for (Recorded record : sorted) {
            if (record.differences() != 0) {
                break;
            }
            streak++;
        }
        return streak;
    }

    /** 日期最新的一筆；沒有紀錄時為 null。 */
    public static Recorded latest(Collection<Recorded> records) {
        return records.stream().max(Comparator.comparing(Recorded::date)).orElse(null);
    }

    // ---- Telegram 訊息 ----

    /**
     * 不一致的訊息（規格 3.2）。項目最多列 {@value #MAX_LISTED} 項。
     *
     * @param webEdited    網頁記帳旗標：決定倒數第二行的提示
     * @param importedAt   資料庫的匯入時間（沒有網頁記帳旗標時的提示用）
     * @param streak       連續一致次數（不一致時一定是 0）
     * @param requiredDays 建議連續一致幾次後再切換
     */
    public static String mismatchMessage(LocalDate date, List<String> items, boolean webEdited, Instant importedAt,
                                         int streak, int requiredDays) {
        String newline = System.lineSeparator();
        StringBuilder text = new StringBuilder("📒 帳本比對不一致｜美東 ").append(MONTH_DAY.format(date)).append(newline)
                .append("portfolio-now.xlsx 和網頁帳本（SQLite）有 ").append(items.size()).append(" 項不同：");
        for (int i = 0; i < Math.min(MAX_LISTED, items.size()); i++) {
            text.append(newline).append("・").append(items.get(i));
        }
        if (items.size() > MAX_LISTED) {
            text.append(newline).append("・…等 ").append(items.size() - MAX_LISTED).append(" 項");
        }
        return text.append(newline).append(hint(webEdited, importedAt)).append(newline)
                .append("買賣訊號仍讀 portfolio-now.xlsx。每日比對已連續一致 ").append(streak).append(" 次（建議 ")
                .append(requiredDays).append(" 次後再切換）").toString();
    }

    /** 不一致時的提示：有網頁記帳旗標時改記錯的一邊，沒有時重新匯入。 */
    public static String hint(boolean webEdited, Instant importedAt) {
        if (webEdited) {
            return "兩邊記的帳不同：把記錯的那一邊改好（Calc 要存檔），網頁頁首會馬上顯示新的比對結果";
        }
        return "網頁帳本是台北 " + IMPORT_TIME.format(importedAt.atZone(LedgerCheckReport.TAIPEI))
                + " 匯入的：在 Calc 改過帳本，就用 ledger-reimport.bat 重新匯入";
    }

    /** 連續一致次數剛好達到建議次數時的訊息（規格 3.2）。 */
    public static String readyMessage(int requiredDays) {
        String newline = System.lineSeparator();
        return "📒 帳本比對已連續 " + requiredDays + " 次一致" + newline
                + "portfolio-now.xlsx 和網頁帳本（SQLite）的股票清單、持股與現金餘額，最近 " + requiredDays
                + " 次每日比對都一致。" + newline
                + "可以切換成讀網頁帳本：在 .env.local 加 LEDGER_READ_FROM=sqlite，重新啟動主程式（TRADING_GUIDE §2.14）";
    }

    // ---- 數字格式（四捨五入 HALF_UP，千分位逗號，負號在前）----

    /** 股數：最多 6 位小數，去掉尾端的 0。 */
    static String shares(double value) {
        return format(value, 6, "#,##0.######");
    }

    /** 平均成本：4 位小數。 */
    static String cost(double value) {
        return format(value, 4, "#,##0.0000");
    }

    /** 現金：2 位小數。 */
    static String cash(double value) {
        return format(value, 2, "#,##0.00");
    }

    private static String format(double value, int scale, String pattern) {
        BigDecimal rounded = BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP);
        if (rounded.signum() == 0) {
            // 不顯示 -0
            rounded = rounded.abs();
        }
        DecimalFormat format = new DecimalFormat(pattern, DecimalFormatSymbols.getInstance(Locale.ROOT));
        format.setRoundingMode(RoundingMode.HALF_UP);
        return format.format(rounded);
    }
}
