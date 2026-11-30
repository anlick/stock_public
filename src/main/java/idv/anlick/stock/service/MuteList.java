package idv.anlick.stock.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 讀取 muted-symbols.txt，讓單一股票不再提醒。每次呼叫都重新讀檔，存檔後下一輪就生效。
 *
 * <pre>
 * NOK                    整檔靜音：所有警示都不再通知（每日簡報仍會列出）
 * NOK 停損               只靜音持股停損提醒，其他提醒照常
 * NOK 停損 財報          靜音多種提醒
 * NOK 2026-12-31         靜音到 2026-12-31（含，紐約日期），之後自動恢復
 * NOK 停損 2026-12-31    以上可以組合
 * # 開頭為註解
 * </pre>
 * 可指定的提醒：停損、停利、跌破（20 日低點）、財報、突破、回檔、便宜區，也可用英文代碼
 * STOP、TAKE_PROFIT、BREAK_LOW、EARNINGS、BREAKOUT、PULLBACK、CHEAP。
 * 只有「整檔靜音」會同時關掉盤前盤後分級警示、收盤訊號與 portfolio.xlsx 的買入 / 賣出告警。
 */
@Component
public class MuteList {

    private static final Logger log = LoggerFactory.getLogger(MuteList.class);
    private static final char UTF_8_BOM = '﻿';
    private static final Pattern TICKER = Pattern.compile("[A-Za-z][A-Za-z0-9.\\-]{0,9}");

    public static final String STOP = "STOP";
    public static final String TAKE_PROFIT = "TAKE_PROFIT";
    public static final String BREAK_LOW = "BREAK_LOW";
    public static final String EARNINGS = "EARNINGS";
    public static final String BREAKOUT = "BREAKOUT";
    public static final String PULLBACK = "PULLBACK";
    public static final String CHEAP = "CHEAP";

    private static final Map<String, String> RULE_ALIASES = Map.ofEntries(
            Map.entry("停損", STOP), Map.entry(STOP, STOP),
            Map.entry("停利", TAKE_PROFIT), Map.entry(TAKE_PROFIT, TAKE_PROFIT),
            Map.entry("跌破", BREAK_LOW), Map.entry(BREAK_LOW, BREAK_LOW),
            Map.entry("財報", EARNINGS), Map.entry(EARNINGS, EARNINGS),
            Map.entry("突破", BREAKOUT), Map.entry(BREAKOUT, BREAKOUT),
            Map.entry("回檔", PULLBACK), Map.entry(PULLBACK, PULLBACK),
            Map.entry("便宜區", CHEAP), Map.entry("便宜", CHEAP), Map.entry(CHEAP, CHEAP));

    private static final Map<String, String> RULE_LABELS = Map.of(
            STOP, "停損", TAKE_PROFIT, "停利", BREAK_LOW, "跌破", EARNINGS, "財報",
            BREAKOUT, "突破", PULLBACK, "回檔", CHEAP, "便宜區");

    private final Path muteFile;
    private volatile Rules lastKnown = Rules.EMPTY;
    private volatile boolean readWarningLogged;

    public MuteList(@Value("${stock.mute-file:./muted-symbols.txt}") String muteFile) {
        this.muteFile = Path.of(muteFile).toAbsolutePath().normalize();
    }

    /** 今天（紐約日期）仍有效的靜音設定；檔案不存在時為空，讀取失敗時沿用上一次的內容。 */
    public Rules load(LocalDate today) {
        if (!Files.exists(muteFile)) {
            lastKnown = Rules.EMPTY;
            return Rules.EMPTY;
        }
        try {
            Rules rules = parse(Files.readAllLines(muteFile, StandardCharsets.UTF_8), today);
            lastKnown = rules;
            readWarningLogged = false;
            return rules;
        } catch (IOException e) {
            if (!readWarningLogged) {
                readWarningLogged = true;
                log.warn("Cannot read {}; using the last known mutes: {}", muteFile, e.getMessage());
            }
            return lastKnown;
        }
    }

    public static Rules parse(List<String> lines, LocalDate today) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (String raw : lines) {
            String line = raw.strip();
            if (!line.isEmpty() && line.charAt(0) == UTF_8_BOM) {
                line = line.substring(1).strip();
            }
            int comment = line.indexOf('#');
            if (comment >= 0) {
                line = line.substring(0, comment).strip();
            }
            if (line.isEmpty()) {
                continue;
            }
            String[] tokens = line.split("[\\s,，、]+");
            if (!TICKER.matcher(tokens[0]).matches()) {
                log.warn("Skipping mute line with an invalid ticker: {}", raw);
                continue;
            }
            String symbol = tokens[0].toUpperCase(Locale.ROOT);
            Set<String> rules = new LinkedHashSet<>();
            LocalDate until = null;
            for (int i = 1; i < tokens.length; i++) {
                String token = tokens[i];
                String rule = RULE_ALIASES.get(token.toUpperCase(Locale.ROOT));
                if (rule == null) {
                    rule = RULE_ALIASES.get(token);
                }
                if (rule != null) {
                    rules.add(rule);
                    continue;
                }
                try {
                    until = LocalDate.parse(token.startsWith("until=") ? token.substring(6) : token);
                } catch (DateTimeParseException e) {
                    log.warn("Ignoring unknown mute option '{}' in line: {}", token, raw);
                }
            }
            if (until != null && until.isBefore(today)) {
                continue;
            }
            Entry previous = entries.get(symbol);
            entries.put(symbol, previous == null ? new Entry(symbol, Set.copyOf(rules), until)
                    : previous.merge(rules, until));
        }
        return new Rules(Map.copyOf(entries));
    }

    /** @param rules 空集合代表整檔靜音；until 為 null 代表不會自動解除 */
    public record Entry(String symbol, Set<String> rules, LocalDate until) {

        boolean mutesAll() {
            return rules.isEmpty();
        }

        Entry merge(Set<String> moreRules, LocalDate moreUntil) {
            Set<String> merged;
            if (mutesAll() || moreRules.isEmpty()) {
                merged = Set.of();
            } else {
                Set<String> union = new LinkedHashSet<>(rules);
                union.addAll(moreRules);
                merged = Set.copyOf(union);
            }
            LocalDate later = until == null || moreUntil == null ? null
                    : (until.isAfter(moreUntil) ? until : moreUntil);
            return new Entry(symbol, merged, later);
        }

        String describe() {
            String what = mutesAll() ? "全部" : String.join("、", rules.stream()
                    .map(rule -> RULE_LABELS.getOrDefault(rule, rule)).sorted().toList());
            return symbol + "（" + what + (until == null ? "" : "，至 " + until) + "）";
        }
    }

    public record Rules(Map<String, Entry> entries) {

        public static final Rules EMPTY = new Rules(Map.of());

        /** 整檔靜音：所有警示都不通知。 */
        public boolean mutesAll(String symbol) {
            Entry entry = entries.get(symbol.toUpperCase(Locale.ROOT));
            return entry != null && entry.mutesAll();
        }

        /** 這檔股票的這種提醒是否被靜音（整檔靜音也算）。 */
        public boolean mutes(String symbol, String rule) {
            Entry entry = entries.get(symbol.toUpperCase(Locale.ROOT));
            return entry != null && (entry.mutesAll() || entry.rules().contains(rule));
        }

        public Set<String> fullyMutedSymbols() {
            Set<String> symbols = new LinkedHashSet<>();
            entries.values().stream().filter(Entry::mutesAll).forEach(entry -> symbols.add(entry.symbol()));
            return symbols;
        }

        /** 例如「NOK（停損，至 2026-12-31）」，依代號排序。 */
        public List<String> describe() {
            List<String> lines = new ArrayList<>();
            entries.values().stream()
                    .sorted((a, b) -> a.symbol().compareTo(b.symbol()))
                    .forEach(entry -> lines.add(entry.describe()));
            return lines;
        }
    }
}
