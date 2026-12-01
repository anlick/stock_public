package idv.anlick.stock.task;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ExcelReportWriter.Column;
import idv.anlick.stock.service.ExcelReportWriter.SheetUpdate;
import idv.anlick.stock.service.ExcelReportWriter.Type;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.TradeSignalListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 訊號紀錄：每一則送出的 🟢 買進 / 🔴 賣出訊號寫成 Excel 的一列，收盤後再補上 5、10、20 個交易日後的漲跌，
 * 累積一段時間後就能檢查「強」的訊號是否真的比「弱」的好。
 *
 * <p>同一天、同一檔、同方向、同規則、同來源只記第一次（例如盤中價位告警冷卻後再響，不會重複記錄）。
 * 寫入失敗只記 log，不影響 Telegram 訊息。
 *
 * <p>所有實際送出的訊號都會經過 {@link #record}，所以也在這裡轉交給 {@link TradeSignalListener}
 * （模擬交易）。轉交不受 stock.report.enabled 影響，也不做上面的同日去重。
 */
@Component
public class SignalLog {

    private static final Logger log = LoggerFactory.getLogger(SignalLog.class);

    static final String SHEET = "訊號紀錄";
    static final int[] HORIZONS = {5, 10, 20};
    static final List<Column> COLUMNS = List.of(
            new Column("日期", Type.DATE), new Column("時間（美東）", Type.DATETIME, 17),
            new Column("代號", Type.TEXT, 8), new Column("方向", Type.TEXT, 7),
            new Column("強度", Type.INTEGER, 7), new Column("強度標示", Type.TEXT, 9),
            new Column("規則", Type.TEXT, 22), new Column("來源", Type.TEXT, 18),
            new Column("時段", Type.TEXT, 7), new Column("訊號價", Type.DECIMAL),
            new Column("依據", Type.TEXT, 40),
            new Column("5 日後漲跌", Type.PERCENT), new Column("10 日後漲跌", Type.PERCENT),
            new Column("20 日後漲跌", Type.PERCENT),
            new Column("成因", Type.TEXT, 16));
    private static final int DATE = 0;
    private static final int SYMBOL = 2;
    private static final int SIDE = 3;
    private static final int RULE = 6;
    private static final int SOURCE = 7;
    private static final int PRICE = 9;
    private static final int FIRST_RETURN = 11;

    private final ExcelReportWriter writer;
    private final boolean enabled;
    private final Path file;
    private volatile List<TradeSignalListener> listeners = List.of();

    public SignalLog(
            ExcelReportWriter writer,
            @Value("${stock.report.enabled:true}") boolean enabled,
            @Value("${stock.report.dir:./reports}") String dir,
            @Value("${stock.report.signal-log-file:signal-log.xlsx}") String fileName) {
        this.writer = writer;
        this.enabled = enabled;
        this.file = Path.of(dir).resolve(fileName);
    }

    /** 要轉交實際送出訊號的對象（模擬交易）；沒有時為空清單。 */
    @Autowired(required = false)
    public void setListeners(List<TradeSignalListener> listeners) {
        this.listeners = List.copyOf(listeners);
    }

    /** 記錄這一輪送出的買賣訊號；now 為送出時間。 */
    public void record(List<TradeSignal> signals, Instant now) {
        forward(signals, now);
        if (!enabled || signals.isEmpty()) {
            return;
        }
        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        try {
            writer.update(file, today, List.of(new SheetUpdate(SHEET, COLUMNS,
                    existing -> append(existing, signals, now))));
        } catch (Exception e) {
            log.warn("Cannot write signal log {}: {}", file.toAbsolutePath(), e.toString());
        }
    }

    /** 轉交失敗只記 log，不影響 Telegram 訊息與訊號紀錄。 */
    private void forward(List<TradeSignal> signals, Instant now) {
        if (signals.isEmpty()) {
            return;
        }
        for (TradeSignalListener listener : listeners) {
            try {
                listener.onSignals(signals, now);
            } catch (Exception e) {
                log.warn("Cannot forward {} signal(s) to {}: {}", signals.size(),
                        listener.getClass().getSimpleName(), e.toString());
            }
        }
    }

    /**
     * 補上還沒算的 N 日後漲跌：訊號日之後第 N 根日 K 的收盤 ÷ 訊號價 − 1。
     *
     * @param barsFor 代號 → 日 K（舊到新，可含今天已收盤的日 K）
     */
    public void updateReturns(Function<String, List<DailyBar>> barsFor, LocalDate today) {
        if (!enabled || !java.nio.file.Files.exists(file)) {
            return;
        }
        try {
            writer.update(file, today, List.of(new SheetUpdate(SHEET, COLUMNS,
                    existing -> fillReturns(existing, barsFor))));
        } catch (Exception e) {
            log.warn("Cannot update returns in {}: {}", file.toAbsolutePath(), e.toString());
        }
    }

    static List<List<Object>> append(List<List<Object>> existing, List<TradeSignal> signals, Instant now) {
        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        List<List<Object>> rows = new ArrayList<>(existing);
        Set<String> seen = new HashSet<>();
        for (List<Object> row : existing) {
            seen.add(key(row.get(DATE), row.get(SYMBOL), row.get(SIDE), row.get(RULE), row.get(SOURCE)));
        }
        for (TradeSignal signal : signals) {
            SignalStrength.Result strength = signal.strength();
            String side = strength.side().label();
            if (!seen.add(key(today, signal.symbol(), side, strength.rule(), signal.source()))) {
                continue;
            }
            List<Object> row = new ArrayList<>(List.of(today,
                    now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDateTime().truncatedTo(ChronoUnit.SECONDS),
                    signal.symbol(), side, strength.level(), strength.levelLabel(), strength.rule(),
                    signal.source(), signal.session()));
            row.add(signal.price());
            row.add(strength.shortReasons());
            for (int ignored : HORIZONS) {
                row.add(null);
            }
            row.add(signal.cause());
            rows.add(row);
        }
        return rows;
    }

    static List<List<Object>> fillReturns(List<List<Object>> rows, Function<String, List<DailyBar>> barsFor) {
        Map<String, List<DailyBar>> cache = new HashMap<>();
        int filled = 0;
        for (List<Object> row : rows) {
            if (!(row.get(DATE) instanceof LocalDate date) || !(row.get(PRICE) instanceof Number number)
                    || !(row.get(SYMBOL) instanceof String symbol) || number.doubleValue() <= 0) {
                continue;
            }
            boolean missing = false;
            for (int i = 0; i < HORIZONS.length; i++) {
                missing |= row.get(FIRST_RETURN + i) == null;
            }
            if (!missing) {
                continue;
            }
            List<DailyBar> after = cache.computeIfAbsent(symbol, barsFor).stream()
                    .filter(bar -> bar.date().isAfter(date))
                    .toList();
            BigDecimal price = new BigDecimal(number.toString());
            for (int i = 0; i < HORIZONS.length; i++) {
                int horizon = HORIZONS[i];
                if (row.get(FIRST_RETURN + i) == null && after.size() >= horizon) {
                    BigDecimal close = after.get(horizon - 1).close();
                    row.set(FIRST_RETURN + i, close.divide(price, MathContext.DECIMAL64).subtract(BigDecimal.ONE));
                    filled++;
                }
            }
        }
        if (filled > 0) {
            log.info("Signal log: filled {} forward return(s)", filled);
        }
        return rows;
    }

    private static String key(Object date, Object symbol, Object side, Object rule, Object source) {
        return date + "|" + symbol + "|" + side + "|" + rule + "|" + source;
    }
}
