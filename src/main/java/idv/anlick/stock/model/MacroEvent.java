package idv.anlick.stock.model;

import java.time.LocalDate;

/** 自訂的總經事件，例如 FOMC、CPI、非農。 */
public record MacroEvent(LocalDate date, String description) {
}
