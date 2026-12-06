package idv.anlick.stock.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * 每個請求先過這裡：
 * <ol>
 *   <li>所有回應都帶 {@code X-Frame-Options: DENY} 與 {@code Content-Security-Policy: frame-ancestors 'none'}：
 *       網頁不能被其他網站內嵌（點擊劫持）。</li>
 *   <li>Host 標頭的主機名稱（去掉埠、不分大小寫）只接受 localhost 與 127.0.0.1，其他回 403。
 *       擋 DNS rebinding：別的網站把自己的網域指到 127.0.0.1 時，瀏覽器送出的 Host 是那個網域。</li>
 *   <li>只開放 {@code /}、{@code /api/ledger}、寫入介面 {@code /api/ledger/edit}、匯出 {@code /api/ledger/export}
 *       與排除交易試算 {@code /api/ledger/what-if}（不解碼、原樣比對），其他一律 404，所以 reports/ 裡的其他檔案與
 *       專案的任何檔案都拿不到。</li>
 *   <li>寫入介面、匯出（會在磁碟上產生檔案）與試算（只讀，但 POST 介面一律同樣檢查）只接受 POST（其他方法 405），
 *       而且在開資料庫之前先檢查：
 *       {@code Origin} 一定要等於 {@code http://} 加上這個請求的 Host（否則 403，擋其他網站送出的請求）；
 *       {@code Content-Type} 要是 {@code application/json}（否則 415，瀏覽器的跨站表單送不出 JSON）。</li>
 * </ol>
 * 回應內容是固定的短訊息，不含網頁或帳本資料；POST 介面的錯誤是 {@code {"error": "..."}}。不設定 CORS。
 */
@Component
@ConditionalOnWebApplication
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LocalOnlyFilter extends OncePerRequestFilter {

    static final Set<String> HOSTS = Set.of("localhost", "127.0.0.1");
    static final String EDIT = "/api/ledger/edit";
    static final String EXPORT = "/api/ledger/export";
    static final String WHAT_IF = "/api/ledger/what-if";
    /** 只接受本機網頁送出的 POST JSON 的介面。 */
    static final Set<String> POSTS = Set.of(EDIT, EXPORT, WHAT_IF);
    static final Set<String> PATHS = Set.of("/", "/api/ledger", EDIT, EXPORT, WHAT_IF);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Content-Security-Policy", "frame-ancestors 'none'");
        String path = request.getRequestURI();
        boolean edit = POSTS.contains(path);
        String host = request.getHeader(HttpHeaders.HOST);
        if (!allowedHost(host)) {
            reject(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden: only localhost is accepted", edit);
            return;
        }
        if (!PATHS.contains(path)) {
            reject(response, HttpServletResponse.SC_NOT_FOUND, "Not Found", false);
            return;
        }
        if (edit) {
            if (!"POST".equals(request.getMethod())) {
                response.setHeader(HttpHeaders.ALLOW, "POST");
                reject(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Method Not Allowed: only POST", true);
                return;
            }
            if (!sameOrigin(request.getHeader(HttpHeaders.ORIGIN), host)) {
                reject(response, HttpServletResponse.SC_FORBIDDEN,
                        "Forbidden: only this page on localhost can write", true);
                return;
            }
            if (!json(request.getHeader(HttpHeaders.CONTENT_TYPE))) {
                reject(response, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                        "Unsupported Media Type: send application/json", true);
                return;
            }
        }
        chain.doFilter(request, response);
    }

    /** 主機名稱是 localhost 或 127.0.0.1；埠不限，但要是數字。沒有 Host、IPv6 位址都不接受。 */
    static boolean allowedHost(String host) {
        if (host == null) {
            return false;
        }
        String name = host.strip();
        int colon = name.lastIndexOf(':');
        if (colon >= 0) {
            if (!name.substring(colon + 1).chars().allMatch(Character::isDigit)) {
                return false;
            }
            name = name.substring(0, colon);
        }
        return HOSTS.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * Origin 等於 {@code http://} 加上 Host（主機名稱不分大小寫，埠要相同）。沒有 Origin、{@code null}、https、
     * 其他網站、其他埠、localhost 與 127.0.0.1 互換都不行。Host 已經先檢查過只會是 localhost 或 127.0.0.1。
     */
    static boolean sameOrigin(String origin, String host) {
        if (origin == null || host == null) {
            return false;
        }
        return origin.strip().toLowerCase(Locale.ROOT).equals("http://" + host.strip().toLowerCase(Locale.ROOT));
    }

    /** 媒體類型是 application/json（可以帶 charset 等參數）。 */
    static boolean json(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        try {
            MediaType type = MediaType.parseMediaType(contentType);
            return "application".equalsIgnoreCase(type.getType()) && "json".equalsIgnoreCase(type.getSubtype());
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    private static void reject(HttpServletResponse response, int status, String message, boolean json)
            throws IOException {
        response.setStatus(status);
        byte[] body;
        if (json) {
            response.setContentType("application/json");
            body = ("{\"error\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8);
        } else {
            response.setContentType("text/plain;charset=UTF-8");
            body = message.getBytes(StandardCharsets.UTF_8);
        }
        response.getOutputStream().write(body);
    }
}
