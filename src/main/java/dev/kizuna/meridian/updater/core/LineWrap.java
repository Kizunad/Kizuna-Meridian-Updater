package dev.kizuna.meridian.updater.core;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToIntFunction;

/**
 * 界面整句提示的换行。原版只认空格，中文整句没有空格，会把文件名拦腰切开、行首落单字；
 * 这里中文按字断、标点避头尾，文件名和网址这类连续的半角串整段挪到下一行。
 */
public final class LineWrap {
    private LineWrap() {
    }

    /** 每行宽度不超过 maxWidth，最多 maxLines 行；实在放不下时末行写省略号。 */
    public static List<String> lines(String text, int maxWidth, int maxLines, ToIntFunction<String> width) {
        var lines = fill(phrases(text), maxWidth, width);
        if (lines.size() <= maxLines) {
            return lines;
        }
        // 整段挪行放不下时按字塞满，多露一些原文。
        lines = fill(text.codePoints().mapToObj(Character::toString).toList(), maxWidth, width);
        if (lines.size() <= maxLines) {
            return lines;
        }
        var shown = new ArrayList<>(lines.subList(0, maxLines));
        String last = shown.get(maxLines - 1);
        while (!last.isEmpty() && width.applyAsInt(last + "…") > maxWidth) {
            last = last.substring(0, last.offsetByCodePoints(last.length(), -1));
        }
        shown.set(maxLines - 1, last + "…");
        return shown;
    }

    private static List<String> phrases(String text) {
        var iterator = BreakIterator.getLineInstance(Locale.SIMPLIFIED_CHINESE);
        iterator.setText(text);
        var phrases = new ArrayList<String>();
        int start = 0;
        for (int end = iterator.next(); end != BreakIterator.DONE; end = iterator.next()) {
            if (end < text.length() && halfWidth(text.charAt(end - 1)) && halfWidth(text.charAt(end))) {
                continue;
            }
            phrases.add(text.substring(start, end));
            start = end;
        }
        return phrases;
    }

    /** 半角可见字符：两个挨着时不在中间断（文件名的连字符、网址的斜杠）。 */
    private static boolean halfWidth(char c) {
        return c > ' ' && c < 127;
    }

    private static List<String> fill(List<String> pieces, int maxWidth, ToIntFunction<String> width) {
        var lines = new ArrayList<String>();
        var line = new StringBuilder();
        for (String piece : pieces) {
            if (piece.equals("\n")) {
                push(lines, line);
                continue;
            }
            if (width.applyAsInt((line + piece).strip()) <= maxWidth) {
                line.append(piece);
                continue;
            }
            push(lines, line);
            if (width.applyAsInt(piece.strip()) <= maxWidth) {
                line.append(piece);
                continue;
            }
            // 单段比整行还宽（长网址），只能按字切。
            piece.codePoints().forEach(codePoint -> {
                if (width.applyAsInt((line + Character.toString(codePoint)).strip()) > maxWidth) {
                    push(lines, line);
                }
                line.appendCodePoint(codePoint);
            });
        }
        push(lines, line);
        return lines;
    }

    private static void push(List<String> lines, StringBuilder line) {
        String done = line.toString().strip();
        if (!done.isEmpty()) {
            lines.add(done);
        }
        line.setLength(0);
    }
}
