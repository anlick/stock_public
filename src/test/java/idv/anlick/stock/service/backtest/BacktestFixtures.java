package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.TradingCalendar;
import idv.anlick.stock.service.backtest.BacktestEngine.BuySignal;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** 回測測試共用的假資料：手刻日 K、假訊號、設定檔。全部離線。 */
final class BacktestFixtures {

    /** 2026-12-02 09:15:30 台北 = 2026-12-01 20:15:30 美東：最後一個完整交易日是 2026-12-01。 */
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T01:15:30Z"), ZoneOffset.UTC);
    static final BigDecimal CAPITAL = new BigDecimal("30000");
    static final MarketSignals.Rules RULES = new MarketSignals.Rules(
            new CheapZone.Rules(new BigDecimal("1.0"), 35, new BigDecimal("0.25"), 2, 5), 20, List.of(20, 50),
            new BigDecimal("0.25"));

    private BacktestFixtures() {
    }

    static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    static BigDecimal d(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP);
    }

    static LocalDate day(int year, int month, int dayOfMonth) {
        return LocalDate.of(year, month, dayOfMonth);
    }

    static Map<PaperGroup, PaperSettings> defaults() {
        Map<PaperGroup, PaperSettings> settings = new EnumMap<>(PaperGroup.class);
        for (PaperGroup group : PaperGroup.values()) {
            settings.put(group, PaperSettings.defaults(group));
        }
        return settings;
    }

    /** 預設設定，只把第一組換成 first。 */
    static Map<PaperGroup, PaperSettings> withFirst(PaperSettings first) {
        Map<PaperGroup, PaperSettings> settings = defaults();
        settings.put(PaperGroup.FIRST, first);
        return settings;
    }

    /** 兩組都用同一個設定。 */
    static Map<PaperGroup, PaperSettings> both(PaperSettings settings) {
        Map<PaperGroup, PaperSettings> map = new EnumMap<>(PaperGroup.class);
        map.put(PaperGroup.FIRST, settings);
        map.put(PaperGroup.SECOND, settings);
        return map;
    }

    static PaperSettings settings(String takeProfitPercent, String stopPercent, String positionSize,
                                  String maxPosition, int maxHoldings, int minStrength, List<String> sources,
                                  String feeRate) {
        return new PaperSettings(takeProfitPercent == null ? null : d(takeProfitPercent), null,
                stopPercent == null ? null : d(stopPercent), null, d(positionSize), d(maxPosition), maxHoldings,
                minStrength, sources, 3, 14, 28, d(feeRate));
    }

    // ---- 日 K ----

    /** 一根日 K。 */
    static DailyBar bar(LocalDate date, String open, String high, String low, String close, long volume) {
        return new DailyBar(date, d(open), d(high), d(low), d(close), volume);
    }

    /** from～to 每個交易日一根：開 = 收 = price，高低 = price ± halfRange，量 1,000,000。 */
    static List<DailyBar> flat(LocalDate from, LocalDate to, String price, String halfRange) {
        BigDecimal p = d(price);
        BigDecimal h = d(halfRange);
        List<DailyBar> bars = new ArrayList<>();
        for (LocalDate day = TradingCalendar.onOrAfter(from); !day.isAfter(to); day = TradingCalendar.next(day)) {
            bars.add(new DailyBar(day, p, p.add(h), p.subtract(h), p, 1_000_000));
        }
        return bars;
    }

    /** 換掉（或加上）某一天的日 K。 */
    static List<DailyBar> with(List<DailyBar> bars, DailyBar replacement) {
        List<DailyBar> result = new ArrayList<>(bars.stream()
                .filter(bar -> !bar.date().equals(replacement.date()))
                .toList());
        result.add(replacement);
        result.sort(java.util.Comparator.comparing(DailyBar::date));
        return result;
    }

    /** 拿掉某一天的日 K。 */
    static List<DailyBar> without(List<DailyBar> bars, LocalDate date) {
        return bars.stream().filter(bar -> !bar.date().equals(date)).toList();
    }

    /**
     * 隨機漫步的日 K（固定種子，可重現）：每天漲跌約 ±2%，開盤在前收附近，高低包住開收。
     * 交易日依 TradingCalendar（2021 年以前只排除週末）。
     */
    static List<DailyBar> randomWalk(long seed, LocalDate from, LocalDate to, double startPrice) {
        Random random = new Random(seed);
        List<DailyBar> bars = new ArrayList<>();
        double close = startPrice;
        for (LocalDate day = TradingCalendar.onOrAfter(from); !day.isAfter(to); day = TradingCalendar.next(day)) {
            double open = close * (1 + random.nextGaussian() * 0.006);
            double next = Math.max(1, close * (1 + random.nextGaussian() * 0.02 + 0.0003));
            double high = Math.max(open, next) * (1 + Math.abs(random.nextGaussian()) * 0.008);
            double low = Math.min(open, next) * (1 - Math.abs(random.nextGaussian()) * 0.008);
            long volume = 1_000_000 + (long) (random.nextDouble() * 2_000_000);
            bars.add(new DailyBar(day, d(open), d(high), d(low), d(next), volume));
            close = next;
        }
        return bars;
    }

    static MarketData market(Map<String, List<DailyBar>> bars) {
        Map<String, BarSeries> series = new HashMap<>();
        bars.forEach((symbol, list) -> series.put(symbol, new BarSeries(symbol, list)));
        return new MarketData(series);
    }

    // ---- 假訊號 ----

    /** 依日期給定的假訊號（不看日 K）。 */
    static final class FakeSignals implements BacktestEngine.SignalSource {

        final Map<LocalDate, List<BuySignal>> afterClose = new HashMap<>();
        final Map<LocalDate, List<BuySignal>> intraday = new HashMap<>();

        /** 收盤後的便宜區訊號（16:31），訊號價 = price。 */
        FakeSignals cheapZone(LocalDate date, String symbol, int strength, String price) {
            return close(date, symbol, TradeSignal.CHEAP_ZONE, strength, price, 16, 31);
        }

        FakeSignals closeSignal(LocalDate date, String symbol, int strength, String price) {
            return close(date, symbol, TradeSignal.CLOSE, strength, price, 16, 30);
        }

        private FakeSignals close(LocalDate date, String symbol, String source, int strength, String price,
                                  int hour, int minute) {
            afterClose.computeIfAbsent(date, key -> new ArrayList<>()).add(new BuySignal(symbol,
                    new SignalInfo(source, strength, "收盤", date.atTime(hour, minute), d(price)), null, null));
            return this;
        }

        /** 觀察買點，以 price 成交。 */
        FakeSignals candidate(LocalDate date, String symbol, int strength, String price, String method) {
            intraday.computeIfAbsent(date, key -> new ArrayList<>()).add(new BuySignal(symbol,
                    new SignalInfo(TradeSignal.CANDIDATE, strength, "盤中", date.atTime(9, 30), d(price)), d(price),
                    method));
            return this;
        }

        @Override
        public List<BuySignal> afterClose(LocalDate day) {
            return afterClose.getOrDefault(day, List.of());
        }

        @Override
        public List<BuySignal> intraday(LocalDate day) {
            return intraday.getOrDefault(day, List.of());
        }
    }

    // ---- 設定檔 ----

    /** 預設表：項目 → {第一組, 第二組}。 */
    static Map<String, Object[]> defaultTable() {
        Map<String, Object[]> rows = new LinkedHashMap<>();
        rows.put("停利 %", new Object[]{0.035, null});
        rows.put("停利 ×ATR", new Object[]{null, 1.5});
        rows.put("停損 %", new Object[]{0.07, null});
        rows.put("停損 ×ATR", new Object[]{null, 2});
        rows.put("每筆占淨值", new Object[]{0.10, 0.10});
        rows.put("單檔上限", new Object[]{0.16, 0.16});
        rows.put("最多檔數", new Object[]{6, 6});
        rows.put("最低強度", new Object[]{2, 2});
        rows.put("訊號來源", new Object[]{"便宜區、觀察買點", "便宜區、觀察買點"});
        rows.put("賣出後不買（交易日）", new Object[]{3, 3});
        rows.put("財報前不買（天）", new Object[]{14, 14});
        rows.put("時間停損（天）", new Object[]{28, 28});
        rows.put("手續費率", new Object[]{0.0008, 0.0008});
        return rows;
    }

    static void writeSettings(Path file, Map<String, Object[]> table) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("設定");
            Row header = sheet.createRow(0);
            String[] headers = {"項目", "第一組", "第二組", "說明"};
            for (int i = 0; i < headers.length; i++) {
                header.createCell(i).setCellValue(headers[i]);
            }
            int r = 1;
            for (Map.Entry<String, Object[]> entry : table.entrySet()) {
                Row row = sheet.createRow(r++);
                row.createCell(0).setCellValue(entry.getKey());
                for (int i = 0; i < entry.getValue().length; i++) {
                    Object value = entry.getValue()[i];
                    if (value instanceof Number number) {
                        row.createCell(1 + i).setCellValue(number.doubleValue());
                    } else if (value != null) {
                        row.createCell(1 + i).setCellValue(value.toString());
                    }
                }
            }
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }
    }
}
