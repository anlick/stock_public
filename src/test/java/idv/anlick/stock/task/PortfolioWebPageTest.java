package idv.anlick.stock.task;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code reports/portfolio-now.html} 會顯示個人帳本，必須是單一檔案、只能向提供網頁的主程式（本機）拿資料。
 * 公式計算不在這裡測：離線檢視每次載入活頁簿都會逐格和存檔結果核對，並把結果顯示在頁首。
 */
class PortfolioWebPageTest {

    private static final Path PAGE = Path.of("reports", "portfolio-now.html");

    private static String page() throws Exception {
        return Files.readString(PAGE, StandardCharsets.UTF_8);
    }

    @Test
    void browserBlocksAllConnections() throws Exception {
        assertTrue(page().contains("http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; "
                + "script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; connect-src 'self'; "
                + "form-action 'none'; base-uri 'none'\""));
    }

    @Test
    void usesNoExternalResourceOrNetworkApi() throws Exception {
        String html = page();
        for (String banned : List.of("<link", "<script src", "@import",
                "XMLHttpRequest", "WebSocket", "EventSource", "sendBeacon")) {
            assertFalse(html.contains(banned), "不應出現：" + banned);
        }
    }

    /** 規格 2b 10.3、階段 3 8.3、排除交易試算 8：method: 只能是寫入、匯出、試算介面那三處 fetch 的 method: 'POST'。 */
    @Test
    void onlyPostsToTheEditApi() throws Exception {
        String html = page();
        List<String> allowed = List.of("fetch('/api/ledger/edit', { method: 'POST'",
                "fetch('/api/ledger/export', { method: 'POST'", "fetch('/api/ledger/what-if', { method: 'POST'");
        Matcher method = Pattern.compile("method:").matcher(html);
        int count = 0;
        while (method.find()) {
            count++;
            int at = method.start();
            assertTrue(allowed.stream().anyMatch(each -> {
                        int start = at - each.indexOf("method:");
                        return start >= 0 && html.startsWith(each, start);
                    }), "method: 只能出現在 " + allowed + " 裡："
                    + html.substring(Math.max(0, method.start() - 40), Math.min(html.length(), method.end() + 20)));
        }
        assertTrue(count >= 3, "由主程式開啟時要向 /api/ledger/edit 送出寫入、向 /api/ledger/export 送出匯出、"
                + "向 /api/ledger/what-if 送出試算");
        assertTrue(html.contains("fetch('/api/ledger/edit', { method: 'POST', headers: { 'Content-Type': "
                + "'application/json' }, body: "), "寫入固定是 POST JSON");
        assertTrue(html.contains("fetch('/api/ledger/export', { method: 'POST', headers: { 'Content-Type': "
                + "'application/json' }, body: '{}' })"), "匯出固定是 POST {}");
        assertTrue(html.contains("fetch('/api/ledger/what-if', { method: 'POST', headers: { 'Content-Type': "
                + "'application/json' }, body: "), "試算固定是 POST JSON");
    }

    /** 排除交易試算 3、8：排除清單只放在網頁的記憶體，網頁不用 localStorage、sessionStorage。 */
    @Test
    void keepsNothingInWebStorage() throws Exception {
        String html = page();
        for (String banned : List.of("localStorage", "sessionStorage")) {
            assertFalse(html.contains(banned), "不應出現：" + banned);
        }
    }

    @Test
    void onlyFetchesTheLedgerApi() throws Exception {
        String html = page();
        Matcher fetch = Pattern.compile("fetch\\(").matcher(html);
        int count = 0;
        while (fetch.find()) {
            count++;
            assertTrue(html.startsWith("'/api/", fetch.end()),
                    "fetch( 的第一個參數要是 '/api/ 開頭的字串：" + html.substring(fetch.start(),
                            Math.min(html.length(), fetch.end() + 40)));
        }
        assertTrue(count > 0, "由主程式開啟時要向 /api/ledger 拿資料");
    }

    @Test
    void linksOnlyToLocalhost() throws Exception {
        // SVG 的命名空間只是識別字串，不會連線；「開啟記帳頁」連到本機的主程式
        String html = page().replace("http://www.w3.org/2000/svg", "").replace("http://localhost:8080/", "");
        assertFalse(html.contains("http://"), "不應有其他 http:// 網址");
        assertFalse(html.contains("https://"), "不應有 https:// 網址");
    }

    @Test
    void onlyReadsFiles() throws Exception {
        String html = page();
        assertFalse(html.contains("createWritable"), "目前是唯讀，不應寫入檔案");
        assertFalse(html.contains("mode: 'readwrite'"), "不應要求寫入權限");
    }

    @Test
    void onlyThePageIsCommittedUnderReports() throws Exception {
        assertTrue(Files.isRegularFile(PAGE), "網頁原始檔在 reports/portfolio-now.html");
        assertFalse(Files.exists(Path.of("portfolio-now.html")), "根目錄不應再有 portfolio-now.html");
        List<String> ignore = Files.readAllLines(Path.of(".gitignore"), StandardCharsets.UTF_8).stream()
                .map(String::strip).toList();
        assertTrue(ignore.contains("/reports/*"), ".gitignore 要排除 reports/ 底下的報表");
        assertTrue(ignore.contains("!/reports/portfolio-now.html"), ".gitignore 要保留網頁原始檔");
        assertFalse(ignore.contains("/reports/"), "/reports/ 會連網頁一起排除，例外就無效");
    }
}
