package dev.kizuna.meridian.updater.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class LineWrapTest {
    private static final String FILE = "kizuna-meridian-mod-framework-fabric-0.1.0.jar";

    /** 近似游戏字体：半角 6 像素，全角 9 像素。 */
    private static int width(String text) {
        return text.codePoints().map(c -> c < 127 ? 6 : 9).sum();
    }

    private static List<String> wrap(String text) {
        List<String> lines = LineWrap.lines(text, 304, 3, LineWrapTest::width);
        assertTrue(lines.toString(), lines.size() <= 3);
        lines.forEach(line -> assertTrue(line, width(line) <= 304));
        return lines;
    }

    @Test
    public void fileNameMovesDownWhole() {
        // 中文按字断行，所以文件名后面放得下的几个字跟着它走
        assertEquals(List.of("下载失败，mods 文件夹未改动：", FILE + " 的文", "件指纹与清单不符（字节数 428/428）"),
                wrap("下载失败，mods 文件夹未改动：" + FILE + " 的文件指纹与清单不符（字节数 428/428）"));
    }

    @Test
    public void punctuationNeverLeadsALine() {
        for (String line : wrap("已下载的文件没有通过核对，".repeat(6))) {
            assertTrue(line, !line.startsWith("，"));
        }
    }

    @Test
    public void endlessUrlEndsWithEllipsis() {
        List<String> lines = wrap("下载失败：https://example.invalid/" + "a".repeat(400));
        assertEquals(3, lines.size());
        assertTrue(lines.get(2), lines.get(2).endsWith("…"));
    }

    @Test
    public void shortSentenceStaysOnOneLine() {
        assertEquals(List.of("清单签名不对，没有更新"), wrap("清单签名不对，没有更新"));
    }
}
