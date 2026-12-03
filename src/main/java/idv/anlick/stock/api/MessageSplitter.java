package idv.anlick.stock.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把超過 Telegram 單則上限的訊息切成多段，每段最後一行是（1/3）這種標記。
 *
 * <p>切點依序找：空行、換行、行中（不切壞 emoji），都取放得下的最後一個。在空行或換行切時只去掉切點上的
 * 換行與空行，其他內容（例如行首的全形空白）不變。
 */
final class MessageSplitter {

    /** Telegram 單則訊息的上限（以 {@link String#length()} 計算）。 */
    static final int MAX_LENGTH = 4096;

    /** 使用者看到的一個字（含 emoji 的變體選擇符、膚色、ZWJ 組合、國旗）；\r\n 也算一個。 */
    private static final Pattern GRAPHEME = Pattern.compile("\\X");

    private final String text;
    /** 最後一個非空白字元之後的位置；整則都是空白時為 0。 */
    private final int lastCharEnd;
    /** 最後一個非空白行的行尾（含這一行尾端的空白，不含換行）。 */
    private final int lastLineEnd;

    private MessageSplitter(String text) {
        this.text = text;
        int end = text.length();
        while (end > 0 && isBlank(text.charAt(end - 1))) {
            end--;
        }
        this.lastCharEnd = end;
        this.lastLineEnd = lineEnd(end);
    }

    /**
     * @return 要送出的各段。沒超過上限（含 null）就是原文一段；超過上限又整則都是空白時為空清單
     */
    static List<String> split(String text) {
        if (text == null || text.length() <= MAX_LENGTH) {
            return Collections.singletonList(text);
        }
        MessageSplitter splitter = new MessageSplitter(text);
        if (splitter.lastCharEnd == 0) {
            return List.of();
        }
        // 去掉尾端的空白就放得下：一段，不加標記
        int end = splitter.tailEnd(0, MAX_LENGTH);
        if (end >= 0) {
            return List.of(text.substring(0, end));
        }
        // 標記的長度和總段數的位數有關：從 1 位數開始試，放不下就多留一位
        List<String> contents = null;
        for (int digits = 1; contents == null; digits++) {
            contents = splitter.contents(digits);
        }
        if (contents.size() == 1) {
            return contents;
        }
        List<String> segments = new ArrayList<>(contents.size());
        for (int i = 0; i < contents.size(); i++) {
            segments.add(contents.get(i) + "\n" + marker(i + 1, contents.size()));
        }
        return segments;
    }

    private static String marker(int index, int total) {
        return "（" + index + "/" + total + "）";
    }

    /** 總段數是 totalDigits 位數時各段的內容（不含標記）；段數超過這個位數時為 null。 */
    private List<String> contents(int totalDigits) {
        List<String> contents = new ArrayList<>();
        int start = 0;
        while (start < lastCharEnd) {
            int indexDigits = String.valueOf(contents.size() + 1).length();
            if (indexDigits > totalDigits) {
                return null;
            }
            // 換行、兩個括號、斜線共 4 字
            int limit = MAX_LENGTH - 4 - indexDigits - totalDigits;
            int tail = tailEnd(start, limit);
            if (tail >= 0) {
                contents.add(text.substring(start, tail));
                return contents;
            }
            int max = start + limit;
            int end = lineCut(start, max);
            int next;
            if (end >= 0) {
                next = skipLineBreaks(end);
            } else {
                end = inlineCut(start, max);
                next = end;
                if (isBlank(start, end)) {
                    // 放得下的範圍內只有空白：去掉這些空白，不產生只有標記的段
                    start = skipBlank(start);
                    continue;
                }
            }
            contents.add(text.substring(start, end));
            start = next;
        }
        return contents;
    }

    /** 剩下的內容一段放得下時的結尾，放不下為 -1。尾端的換行與空行去掉；還是放不下就連最後一行尾端的空白也去掉。 */
    private int tailEnd(int start, int limit) {
        if (lastLineEnd - start <= limit) {
            return lastLineEnd;
        }
        return lastCharEnd - start <= limit ? lastCharEnd : -1;
    }

    /** [start, max] 之間最後一個空行切點，沒有時為最後一個換行切點，都沒有為 -1。切點是非空白行的行尾。 */
    private int lineCut(int start, int max) {
        int blankLineCut = -1;
        int newlineCut = -1;
        int line = start;
        while (line <= max) {
            int end = lineEnd(line);
            if (end > max) {
                break;
            }
            // max 之後一定還有非空白字元，所以這一行後面一定有換行和下一行
            int next = nextLine(line);
            if (!isBlank(line, end)) {
                newlineCut = end;
                if (isBlank(next, lineEnd(next))) {
                    blankLineCut = end;
                }
            }
            line = next;
        }
        return blankLineCut >= 0 ? blankLineCut : newlineCut;
    }

    /** 不超過 max 的最後一個字元邊界；第一個字元本身就超過時，只保護代理對。 */
    private int inlineCut(int start, int max) {
        // 邊界後面的那個字最多 2 個 char，所以只要看到 max + 2
        Matcher matcher = GRAPHEME.matcher(text).region(start, Math.min(text.length(), max + 2));
        int cut = -1;
        while (matcher.find() && matcher.end() <= max) {
            cut = matcher.end();
        }
        if (cut > start) {
            return cut;
        }
        return Character.isHighSurrogate(text.charAt(max - 1)) && Character.isLowSurrogate(text.charAt(max))
                ? max - 1 : max;
    }

    /** 從行尾往後跳過換行與空行，停在下一個非空白行的行首。 */
    private int skipLineBreaks(int lineEnd) {
        int line = nextLine(lineEnd);
        while (isBlank(line, lineEnd(line))) {
            line = nextLine(line);
        }
        return line;
    }

    /** 跳過開頭的空白行；已經在非空白行上時，跳到第一個非空白字元。 */
    private int skipBlank(int start) {
        int first = start;
        while (isBlank(text.charAt(first))) {
            first++;
        }
        int line = text.lastIndexOf('\n', first) + 1;
        return line > start ? line : first;
    }

    /** position 所在那一行的行尾（\r\n 或 \n 之前）。 */
    private int lineEnd(int position) {
        int newline = text.indexOf('\n', position);
        if (newline < 0) {
            return text.length();
        }
        return newline > position && text.charAt(newline - 1) == '\r' ? newline - 1 : newline;
    }

    private int nextLine(int position) {
        return text.indexOf('\n', position) + 1;
    }

    private boolean isBlank(int start, int end) {
        for (int i = start; i < end; i++) {
            if (!isBlank(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBlank(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
