package idv.anlick.stock.service;

import idv.anlick.stock.model.MacroEvent;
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
import java.util.Comparator;
import java.util.List;

/**
 * 讀取 macro-events.txt：每行「yyyy-MM-dd 說明」，# 開頭為註解。
 * 檔案不存在時視為沒有事件。
 */
@Component
public class MacroEventLoader {

    private static final Logger log = LoggerFactory.getLogger(MacroEventLoader.class);
    private static final char UTF_8_BOM = '﻿';

    private final Path eventsFile;

    public MacroEventLoader(
            @Value("${stock.briefing.macro-events-file:./macro-events.txt}") String eventsFile) {
        this.eventsFile = Path.of(eventsFile).toAbsolutePath().normalize();
    }

    public List<MacroEvent> between(LocalDate from, LocalDate to) {
        return load().stream()
                .filter(event -> !event.date().isBefore(from) && !event.date().isAfter(to))
                .toList();
    }

    List<MacroEvent> load() {
        if (!Files.exists(eventsFile)) {
            return List.of();
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(eventsFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Cannot read macro events from {}: {}", eventsFile, e.getMessage());
            return List.of();
        }

        List<MacroEvent> events = new ArrayList<>();
        for (String line : lines) {
            String value = line.strip();
            if (!value.isEmpty() && value.charAt(0) == UTF_8_BOM) {
                value = value.substring(1).strip();
            }
            if (value.isEmpty() || value.startsWith("#")) {
                continue;
            }
            String[] parts = value.split("\\s+", 2);
            try {
                LocalDate date = LocalDate.parse(parts[0]);
                String description = parts.length > 1 ? parts[1].strip() : "";
                events.add(new MacroEvent(date, description));
            } catch (DateTimeParseException e) {
                log.warn("Skipping malformed line in {}: {}", eventsFile, line);
            }
        }
        events.sort(Comparator.comparing(MacroEvent::date));
        return events;
    }
}
