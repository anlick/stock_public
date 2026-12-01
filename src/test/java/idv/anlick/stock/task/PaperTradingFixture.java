package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ExcelReportWriter.Column;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.VolatilityService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 模擬交易排程的測試環境：暫存資料夾裡的設定檔（複製專案預設檔）、Dashboard 總資產 30,000 的 portfolio-now.xlsx、
 * 假的 Yahoo / ATR / 財報 / Telegram，以及可以逐步前進的固定時鐘。全部離線。
 */
final class PaperTradingFixture {

    static final ZoneId NEW_YORK = ExtendedHoursQuote.NEW_YORK;

    final Path settingsFile;
    final Path reportsDir;
    final Path portfolioNow;
    final YahooChartApi yahoo = mock(YahooChartApi.class);
    final VolatilityService volatility = mock(VolatilityService.class);
    final EarningsCalendarService earnings = mock(EarningsCalendarService.class);
    final TelegramApi telegram = mock(TelegramApi.class);
    final SteppingClock clock = new SteppingClock(at(12, 1, 9, 0));

    PaperTradingFixture(Path dir) throws Exception {
        settingsFile = dir.resolve("paper-trading-settings.xlsx");
        Files.copy(Path.of("paper-trading-settings.xlsx"), settingsFile);
        reportsDir = dir.resolve("reports");
        portfolioNow = dir.resolve("portfolio-now.xlsx");
        PortfolioSheetReaderTest.writeDashboard(portfolioNow, 30_000);
        atr("NKE", "1.20");
    }

    PaperTradingScheduler scheduler() {
        return new PaperTradingScheduler(yahoo, volatility, earnings, telegram, new ExcelReportWriter(), clock,
                settingsFile.toString(), reportsDir.toString(), "paper-trading.xlsx", portfolioNow.toString());
    }

    Path reportFile() {
        return reportsDir.resolve("paper-trading.xlsx");
    }

    /** 2026 年 month/day hour:minute（美東）。 */
    static Instant at(int month, int day, int hour, int minute) {
        return LocalDateTime.of(2026, month, day, hour, minute).atZone(NEW_YORK).toInstant();
    }

    void now(int month, int day, int hour, int minute) {
        clock.set(at(month, day, hour, minute));
    }

    LocalDate today() {
        return clock.instant().atZone(NEW_YORK).toLocalDate();
    }

    static LocalDate date(int month, int day) {
        return LocalDate.of(2026, month, day);
    }

    static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    static TradeSignal buy(String symbol, String source, String session, int level, String price) {
        return new TradeSignal(symbol, SignalStrength.fixed(SignalStrength.Side.BUY, level, source), source, session,
                d(price));
    }

    static TradeSignal sell(String symbol, String price) {
        return new TradeSignal(symbol, SignalStrength.fixed(SignalStrength.Side.SELL, 3, "停損線"),
                TradeSignal.HOLDING, "盤中", d(price));
    }

    /** 今天（時鐘的日期）這個時段的報價。 */
    void quote(String symbol, MarketSession session, String price) {
        LocalDate today = today();
        LocalTime start = switch (session) {
            case PRE -> LocalTime.of(4, 0);
            case POST -> LocalTime.of(16, 0);
            default -> LocalTime.of(9, 30);
        };
        LocalTime end = switch (session) {
            case PRE -> LocalTime.of(9, 30);
            case POST -> LocalTime.of(20, 0);
            default -> LocalTime.of(16, 0);
        };
        when(yahoo.getQuote(eq(symbol), any())).thenReturn(Optional.of(new ExtendedHoursQuote(symbol, session,
                today.atTime(start).atZone(NEW_YORK).toInstant(), today.atTime(end).atZone(NEW_YORK).toInstant(),
                d("37.00"), price == null ? null : d(price), clock.instant())));
    }

    void regular(String symbol, String price) {
        quote(symbol, MarketSession.REGULAR, price);
    }

    void firstTrade(String symbol, LocalDate date, String price) {
        when(yahoo.getFirstTrade(eq(symbol), eq(date), any())).thenReturn(Optional.of(
                new YahooChartApi.FirstTrade(d(price), date.atTime(4, 7).atZone(NEW_YORK).toInstant())));
    }

    void atr(String symbol, String atr) {
        when(volatility.get(symbol)).thenReturn(Optional.of(new VolatilityStats(symbol, d(atr), null, null,
                d("37.00"), null, null, null, date(11, 30))));
    }

    void earnings(EarningsEvent... events) {
        when(earnings.between(any(), any())).thenReturn(List.of(events));
    }

    void dailyBars(String symbol, List<DailyBar> bars) {
        when(yahoo.getDailyBars(eq(symbol), any(), anyBoolean())).thenReturn(bars);
    }

    /** 送出的 🧪 訊息（依順序）；確認沒有任何一則走一般（可能響鈴）的發送。 */
    List<String> messages() {
        verify(telegram, never()).sendMessage(anyString());
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(telegram, atLeast(0)).sendSilentMessage(captor.capture());
        return captor.getAllValues();
    }

    /** 報表五個工作表的資料列。 */
    Map<String, List<List<Object>>> report() throws Exception {
        return report(reportFile());
    }

    static Map<String, List<List<Object>>> report(Path file) throws Exception {
        Map<String, List<Column>> sheets = new LinkedHashMap<>();
        sheets.put(PaperTradingReport.SETTINGS, PaperTradingReport.SETTINGS_COLUMNS);
        sheets.put(PaperTradingReport.TRADES, PaperTradingReport.TRADE_COLUMNS);
        sheets.put(PaperTradingReport.HOLDINGS, PaperTradingReport.HOLDING_COLUMNS);
        sheets.put(PaperTradingReport.NAV, PaperTradingReport.NAV_COLUMNS);
        sheets.put(PaperTradingReport.PENDING, PaperTradingReport.PENDING_COLUMNS);
        return ExcelReportWriter.read(file, sheets);
    }

    /** 某一欄在報表中的位置（依 PaperTradingReport 的欄位）。 */
    static int column(List<Column> columns, String header) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).header().equals(header)) {
                return i;
            }
        }
        throw new IllegalArgumentException(header);
    }

    /** 把程式建好的帳戶寫成報表（模擬上一次執行留下的檔案）。 */
    void seed(PaperAccount account, LocalDate today) throws Exception {
        Map<PaperGroup, PaperSettings> settings = account.latestSettings();
        new ExcelReportWriter().update(reportFile(), today, PaperTradingReport.updates(account, today, settings,
                new PaperTradingReport.Market() {
                    @Override
                    public BigDecimal atr(String symbol) {
                        return null;
                    }

                    @Override
                    public EarningsEvent nextEarnings(String symbol) {
                        return null;
                    }
                }));
    }

    /** 開戶（含「開戶」快照）的帳戶。 */
    static PaperAccount openAccount(LocalDate openDate) {
        PaperAccount account = PaperAccount.open(d("30000"), openDate);
        account.addSnapshot(new PaperAccount.SettingsSnapshot(openDate, openDate.atTime(9, 0), defaults(), "開戶"));
        return account;
    }

    static Map<PaperGroup, PaperSettings> defaults() {
        Map<PaperGroup, PaperSettings> settings = new EnumMap<>(PaperGroup.class);
        for (PaperGroup group : PaperGroup.values()) {
            settings.put(group, PaperSettings.defaults(group));
        }
        return settings;
    }

    /** 這一組以 price 買進 symbol（照預設規則算股數）。 */
    static PaperAccount.Trade buyInto(PaperAccount account, PaperGroup group, String symbol, String price,
                                      LocalDate date) {
        PaperSettings settings = PaperSettings.defaults(group);
        PaperAccount.Decision decision = account.decide(group, settings, symbol, date, d(price),
                account.nav(group, Map.of()), null, d("1.20"));
        if (decision.skip() != null) {
            throw new IllegalStateException(decision.skip().label());
        }
        return account.buy(group, symbol, decision, d(price), date, date.atTime(11, 0),
                new PaperAccount.SignalInfo("觀察買點", 2, "盤中", date.atTime(11, 0), d(price)));
    }

    /** 改設定檔某一格（column 1 = 第一組、2 = 第二組）：Number → 數值、String → 文字、null → 清空。 */
    void editSettings(String item, int column, Object value) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(settingsFile)))) {
            Sheet sheet = workbook.getSheet("設定");
            for (Row row : sheet) {
                Cell name = row.getCell(0);
                if (name == null || !item.equals(name.getStringCellValue())) {
                    continue;
                }
                Cell cell = row.getCell(column);
                if (cell == null) {
                    cell = row.createCell(column);
                }
                if (value instanceof Number number) {
                    cell.setCellValue(number.doubleValue());
                } else if (value != null) {
                    cell.setCellValue(value.toString());
                } else {
                    row.removeCell(cell);
                }
            }
            try (OutputStream output = Files.newOutputStream(settingsFile)) {
                workbook.write(output);
            }
        }
    }

    /** 可以逐步前進的時鐘：每一步都是一個 {@link Clock#fixed}。 */
    static final class SteppingClock extends Clock {
        private Clock current;

        SteppingClock(Instant start) {
            set(start);
        }

        void set(Instant instant) {
            current = Clock.fixed(instant, ZoneOffset.UTC);
        }

        @Override
        public ZoneId getZone() {
            return current.getZone();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return current.withZone(zone);
        }

        @Override
        public Instant instant() {
            return current.instant();
        }
    }
}
