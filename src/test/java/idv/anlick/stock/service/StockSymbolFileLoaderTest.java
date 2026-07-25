package idv.anlick.stock.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StockSymbolFileLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsNormalizedUniqueSymbolsAndIgnoresComments() throws Exception {
        Path symbolsFile = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbolsFile,
                "\uFEFF# watched symbols\n smci \n\nGLW\nsmci\n",
                StandardCharsets.UTF_8);

        StockSymbolFileLoader loader = new StockSymbolFileLoader(symbolsFile.toString());

        assertEquals(Set.of("SMCI", "GLW"), loader.load());
    }
}
