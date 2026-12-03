package idv.anlick.stock.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * 每個請求先過這裡：
 * <ol>
 *   <li>Host 標頭的主機名稱（去掉埠、不分大小寫）只接受 localhost 與 127.0.0.1，其他回 403。
 *       擋 DNS rebinding：別的網站把自己的網域指到 127.0.0.1 時，瀏覽器送出的 Host 是那個網域。</li>
 *   <li>只開放 {@code /} 與 {@code /api/ledger}（不解碼、原樣比對），其他一律 404，
 *       所以 reports/ 裡的其他檔案與專案的任何檔案都拿不到。</li>
 * </ol>
 * 回應內容是固定的短訊息，不含網頁或帳本資料。
 */
@Component
@ConditionalOnWebApplication
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LocalOnlyFilter extends OncePerRequestFilter {

    static final Set<String> HOSTS = Set.of("localhost", "127.0.0.1");
    static final Set<String> PATHS = Set.of("/", "/api/ledger");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (!allowedHost(request.getHeader(HttpHeaders.HOST))) {
            reject(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden: only localhost is accepted");
            return;
        }
        if (!PATHS.contains(request.getRequestURI())) {
            reject(response, HttpServletResponse.SC_NOT_FOUND, "Not Found");
            return;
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

    private static void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.getOutputStream().write(message.getBytes(StandardCharsets.UTF_8));
    }
}
