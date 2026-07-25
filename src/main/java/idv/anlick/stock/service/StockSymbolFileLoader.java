package idv.anlick.stock.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

@Component
public class StockSymbolFileLoader {

    private static final char UTF_8_BOM = '\uFEFF';

    private final Path symbolsFile;

    public StockSymbolFileLoader(
            @Value("${stock.price.symbols-file:./stock-symbols.txt}") String symbolsFile) {
        this.symbolsFile = Path.of(symbolsFile).toAbsolutePath().normalize();
    }

    public Set<String> load() throws IOException {
        Set<String> symbols = new LinkedHashSet<>();
        for (String line : Files.readAllLines(symbolsFile, StandardCharsets.UTF_8)) {
            String normalized = normalize(line);
            if (normalized != null) {
                symbols.add(normalized);
            }
        }
        return Set.copyOf(symbols);
    }

    public Path getSymbolsFile() {
        return symbolsFile;
    }

    private String normalize(String line) {
        if (line == null) {
            return null;
        }
        String value = line.strip();
        if (!value.isEmpty() && value.charAt(0) == UTF_8_BOM) {
            value = value.substring(1).strip();
        }
        if (value.isEmpty() || value.startsWith("#")) {
            return null;
        }
        return value.toUpperCase(Locale.ROOT);
    }
}
