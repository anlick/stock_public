package idv.anlick.stock.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class MessageSplitterTest {

    private static final Pattern MARKER = Pattern.compile("(?s)(.*)\n（(\\d+)/(\\d+)）");

    /** 去掉標記後的內容，順便檢查每段長度與標記。 */
    private static List<String> contents(List<String> segments) {
        List<String> contents = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            String segment = segments.get(i);
            assertTrue(segment.length() <= 4096, "segment " + (i + 1) + " has " + segment.length());
            Matcher matcher = MARKER.matcher(segment);
            assertTrue(matcher.matches(), "no marker in segment " + (i + 1));
            assertEquals(String.valueOf(i + 1), matcher.group(2));
            assertEquals(String.valueOf(segments.size()), matcher.group(3));
            assertFalse(matcher.group(1).isBlank());
            contents.add(matcher.group(1));
        }
        return contents;
    }

    /** lines 行、每行 width 字，每行內容不同。 */
    private static List<String> lines(int lines, int width, String prefix) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < lines; i++) {
            String head = prefix + String.format("%03d", i);
            result.add(head + "x".repeat(width - head.length()));
        }
        return result;
    }

    private static String withoutNewlines(String text) {
        return text.replace("\r", "").replace("\n", "");
    }

    @Test
    void messagesWithinTheLimitAreUnchanged() {
        // AC-19
        String plain = "a".repeat(4096);
        assertEquals(List.of(plain), MessageSplitter.split(plain));

        String windows = ("b".repeat(98) + "\r\n").repeat(40) + "c".repeat(90) + "\r\n \r\n\r";
        assertEquals(4096, windows.length());
        assertEquals(List.of(windows), MessageSplitter.split(windows));

        assertEquals(List.of(""), MessageSplitter.split(""));
        assertEquals(Collections.singletonList(null), MessageSplitter.split(null));
    }

    @Test
    void oneCharacterOverTheLimitMakesTwoSegments() {
        // AC-19
        List<String> segments = MessageSplitter.split("a".repeat(4097));

        assertEquals(List.of("a".repeat(4090) + "\n（1/2）", "a".repeat(7) + "\n（2/2）"), segments);
        assertEquals(4096, segments.get(0).length());
        assertEquals(13, segments.get(1).length());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\r\n", "\n"})
    void blankLinesComeFirst(String newline) {
        // AC-20
        String a = String.join(newline, lines(50, 60 - newline.length(), "a")) + "a".repeat(newline.length());
        String b = String.join(newline, lines(40, 50 - newline.length(), "b")) + "b".repeat(newline.length());
        assertEquals(3000, a.length());
        assertEquals(2000, b.length());
        assertEquals(List.of(a, b), contents(MessageSplitter.split(a + newline + newline + b)));

        String full = "a".repeat(4090);
        List<String> segments = MessageSplitter.split(full + newline + newline + "b".repeat(10));
        assertEquals(List.of(full, "b".repeat(10)), contents(segments));
        assertEquals(4096, segments.get(0).length());
    }

    @Test
    void theLastBlankLineThatFitsIsUsed() {
        String a = "a".repeat(1000);
        String b = "b".repeat(1000);
        String c = "c".repeat(3000);
        // 只有空白的行也算空行；連續的空行一起去掉，下一行行首的全形空白保留
        assertEquals(List.of(a + "\n\n" + b, "　" + c),
                contents(MessageSplitter.split(a + "\n\n" + b + "\r\n  　\r\n\n　" + c)));
    }

    @Test
    void blankLineIsUsedEvenWhenTheNextBlockDoesNotFit() {
        // AC-20（Q3）
        String title = "🔔 收盤訊號｜12/01（一）";
        List<String> lines = lines(100, 50, "");

        List<String> contents = contents(
                MessageSplitter.split(title + "\r\n\r\n" + String.join("\r\n", lines)));

        assertEquals(List.of(title, String.join("\r\n", lines.subList(0, 78)),
                String.join("\r\n", lines.subList(78, 100))), contents);
    }

    @Test
    void newlinesComeSecondAndIndentationIsKept() {
        // AC-21
        List<String> lines = lines(100, 50, "　");
        String text = String.join("\r\n", lines);
        assertEquals(5198, text.length());

        List<String> segments = MessageSplitter.split(text);

        assertEquals(List.of(String.join("\r\n", lines.subList(0, 78)), String.join("\r\n", lines.subList(78, 100))),
                contents(segments));
        assertTrue(segments.get(1).startsWith("　"));
        assertFalse(segments.get(0).contains("\r\n\n"));
        assertFalse(segments.get(0).contains("\r\n（") || segments.get(0).contains("\r\n\n（"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"🟢", "⚠️", "👍🏽", "🇺🇸", "👨‍👩‍👧"})
    void emojiStayInOneSegment(String emoji) {
        // AC-22
        List<String> contents = contents(MessageSplitter.split("a".repeat(4089) + emoji + "b".repeat(100)));

        assertEquals(List.of("a".repeat(4089), emoji + "b".repeat(100)), contents);
    }

    @ParameterizedTest
    @ValueSource(strings = {"🟢", "⚠️", "👍🏽", "🇺🇸", "👨‍👩‍👧"})
    void emojiThatFitsStaysInTheFirstSegment(String emoji) {
        String first = "a".repeat(4090 - emoji.length()) + emoji;

        assertEquals(List.of(first, "b".repeat(100)), contents(MessageSplitter.split(first + "b".repeat(100))));
    }

    @Test
    void oneHugeCharacterEndsAndOnlyProtectsSurrogatePairs() {
        // AC-22
        String combining = "e" + "́".repeat(5000);
        assertEquals(combining, String.join("", contents(MessageSplitter.split(combining))));

        // ZWJ 串起來的單一字元（每 3 個 char 一組）：切點落在代理對中間時往前一格
        String family = "👨‍".repeat(2000) + "👨";
        List<String> contents = contents(MessageSplitter.split(family));
        assertEquals(family, String.join("", contents));
        for (String content : contents) {
            assertFalse(Character.isLowSurrogate(content.charAt(0)));
            assertFalse(Character.isHighSurrogate(content.charAt(content.length() - 1)));
        }
    }

    @Test
    void longMessagesKeepEverythingInOrder() {
        // AC-23：約 50,000 字，含空行、換行與長行
        Random random = new Random(20261203);
        StringBuilder text = new StringBuilder("📋 每日簡報｜12/01（一）\r\n");
        while (text.length() < 50_000) {
            int kind = random.nextInt(20);
            int length = kind == 0 ? 3000 + random.nextInt(6000) : 1 + random.nextInt(120);
            String word = kind % 2 == 0 ? "　・AAA ⚠️ 5 日 🟢 " : "價格 12.34　";
            text.append(word.repeat(length / word.length() + 1)).append(random.nextBoolean() ? "\r\n" : "\n");
            if (random.nextInt(8) == 0) {
                text.append("\r\n");
            }
        }
        text.append("完");

        List<String> segments = MessageSplitter.split(text.toString());
        List<String> contents = contents(segments);

        assertTrue(segments.size() >= 10);
        assertEquals(withoutNewlines(text.toString()), withoutNewlines(String.join("", contents)));
        assertEquals("📋 每日簡報｜12/01（一）", segments.get(0).lines().findFirst().orElseThrow());
    }

    @Test
    void tenOrMoreSegmentsLeaveRoomForLongerMarkers() {
        // 9 段時標記 5 字；10 段以上時「（1/12）」6 字、「（10/12）」7 字
        assertEquals(9, MessageSplitter.split("a".repeat(4090 * 9)).size());

        List<String> segments = MessageSplitter.split("a".repeat(4090 * 9 + 1));
        assertEquals(10, segments.size());
        assertEquals("a".repeat(4089) + "\n（1/10）", segments.get(0));
        assertEquals("a".repeat(4090 * 9 + 1), String.join("", contents(segments)));
    }

    @Test
    void trailingWhitespaceNeverMakesASegment() {
        // AC-23
        assertEquals(List.of("a".repeat(4000)), MessageSplitter.split("a".repeat(4000) + "\n".repeat(200)));
        assertEquals(List.of("a".repeat(4096)), MessageSplitter.split("a".repeat(4096) + "\r\n"));
        assertEquals(List.of("a".repeat(4000)), MessageSplitter.split("a".repeat(4000) + " ".repeat(200)));

        // 兩段：尾端的空行不算一段，標記前也不留空行
        assertEquals(List.of("a".repeat(4090), "b".repeat(10)), contents(MessageSplitter.split(
                "a".repeat(4090) + "\n\n" + "b".repeat(10) + "\r\n".repeat(5000))));
        // 整則都是空白：沒有東西可以送
        assertEquals(List.of(), MessageSplitter.split("\r\n ".repeat(2000)));
    }

    @Test
    void leadingWhitespaceNeverMakesASegment() {
        assertEquals(List.of("　a"), MessageSplitter.split("\r\n".repeat(3000) + "　a"));
        assertEquals(List.of("a"), MessageSplitter.split(" ".repeat(5000) + "a"));
        assertEquals(List.of("\n\n" + "a".repeat(4088), "a".repeat(12)),
                contents(MessageSplitter.split("\n\n" + "a".repeat(4100))));
        // 中間夾著一大段空白
        assertEquals(List.of("a", "b".repeat(4090), "b".repeat(10)),
                contents(MessageSplitter.split("a\n" + " \n".repeat(4000) + "b".repeat(4100))));
    }

    @Test
    void randomMessagesKeepTheCommonProperties() {
        String[] pieces = {"\r\n", "\n", "\r\n\r\n", "\n\n", "a", "　・", "🟢", "⚠️", "👨‍👩‍👧", "🇺🇸", "é"};
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            StringBuilder text = new StringBuilder("標題");
            int target = 4097 + random.nextInt(12_000);
            while (text.length() < target) {
                text.append(pieces[random.nextInt(pieces.length)].repeat(random.nextInt(random.nextInt(50) == 0
                        ? 1500 : 12)));
            }
            text.append("完");
            List<String> segments = MessageSplitter.split(text.toString());
            assertTrue(segments.size() > 1);
            assertEquals(withoutNewlines(text.toString()), withoutNewlines(String.join("", contents(segments))),
                    "seed " + seed);
        }
    }
}
