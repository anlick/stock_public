package idv.anlick.stock.api;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 把文字裡的機密（bot token、Finnhub 金鑰）換成 ***（只用在 log，送出的內容不變）。 */
final class TokenMask {

    static final String MASK = "***";

    private TokenMask() {
    }

    /**
     * 原樣的 token 和 URL 編碼後的樣子（例如 {@code :} 變成 {@code %3A}，編碼一部分或重複編碼也算）都會換掉。
     * token 是 null 或空字串時原樣傳回。
     */
    static String mask(String token, String text) {
        if (text == null || token == null || token.isEmpty()) {
            return text;
        }
        return pattern(token).matcher(text).replaceAll(Matcher.quoteReplacement(MASK));
    }

    /** 每個字都可以是原樣，或是 %XX。 */
    private static Pattern pattern(String token) {
        StringBuilder regex = new StringBuilder();
        token.codePoints().forEach(codePoint -> {
            String character = Character.toString(codePoint);
            regex.append("(?:").append(Pattern.quote(character)).append("|(?i:");
            for (byte b : character.getBytes(StandardCharsets.UTF_8)) {
                regex.append(String.format("%%(?:25)*%02X", b & 0xFF));
            }
            regex.append(')');
            if (codePoint == ' ') {
                regex.append("|\\+");
            }
            regex.append(')');
        });
        return Pattern.compile(regex.toString());
    }
}
