package dev.kizuna.meridian.updater.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * 发版是中英双语：玩家看得到的句子（清单页、主菜单提示、服务器命令回话）一律走语言键，不许在 Java 里写死中文。
 * 只进日志的句子不管。这里扫源码核两件事：用到的键两份语言文件都有；送给玩家的地方没有写死的中文。
 */
public class LangKeyTest {
    private static final Path LANG = Path.of("src/main/resources/assets/kizuna_meridian_updater/lang");
    private static final List<Path> SOURCES = List.of(Path.of("src/main/java"), Path.of("src/client/java"));
    /** Reason.of("键"、Texts.key("键"，以及写全的 "kizuna_meridian_updater.键"（以 . 结尾的是拼接前缀，跳过）。 */
    private static final Pattern KEY_USE = Pattern.compile(
            "(?:Reason\\.of|Texts\\.key)\\(\"([a-z0-9_.]*[a-z0-9_])\"|\"kizuna_meridian_updater\\.([a-z0-9_.]*[a-z0-9_])\"");
    /** 送给玩家的调用：括号里同一行出现中文就算写死。 */
    private static final Pattern PLAYER_CALL = Pattern.compile(
            "(?:Component\\.literal|Texts\\.key|Reason\\.of|sendSuccess|sendFailure|SystemToast\\.add)\\(.*\\p{IsHan}");
    private static final Pattern HAN = Pattern.compile("\"[^\"]*\\p{IsHan}");

    private static Map<String, Object> lang(String name) throws IOException {
        return Json.object(Files.readString(LANG.resolve(name), StandardCharsets.UTF_8));
    }

    private static List<Path> javaFiles() throws IOException {
        var files = new ArrayList<Path>();
        for (Path root : SOURCES) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(path -> path.toString().endsWith(".java")).forEach(files::add);
            }
        }
        return files;
    }

    /** 去掉行尾注释和整行注释，只看代码。 */
    private static String code(String line) {
        String trimmed = line.trim();
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
            return "";
        }
        int comment = line.indexOf("// ");
        return comment >= 0 ? line.substring(0, comment) : line;
    }

    @Test
    public void bothLanguagesHaveTheSameKeys() throws IOException {
        assertEquals(new TreeSet<>(lang("zh_cn.json").keySet()), new TreeSet<>(lang("en_us.json").keySet()));
    }

    @Test
    public void everyKeyUsedInCodeExists() throws IOException {
        var zh = lang("zh_cn.json").keySet();
        var en = lang("en_us.json").keySet();
        var missing = new TreeSet<String>();
        int seen = 0;
        for (Path file : javaFiles()) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                var matcher = KEY_USE.matcher(code(line));
                while (matcher.find()) {
                    String key = Reason.PREFIX + (matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
                    seen++;
                    if (!zh.contains(key) || !en.contains(key)) {
                        missing.add(key + "（" + file.getFileName() + "）");
                    }
                }
            }
        }
        assertTrue("扫到的键太少，正则可能失效：" + seen, seen > 40);
        assertTrue("语言文件里缺：" + missing, missing.isEmpty());
    }

    @Test
    public void noHardCodedChineseReachesPlayers() throws IOException {
        var found = new ArrayList<String>();
        for (Path file : javaFiles()) {
            boolean client = file.startsWith(SOURCES.get(1));
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String code = code(lines.get(i));
                // 客户端源码里没有日志以外的中文句子；共用的源码只查送给玩家的调用。
                boolean hit = client ? HAN.matcher(code).find() && !code.contains("LOG.") : PLAYER_CALL.matcher(code).find();
                if (hit) {
                    found.add(file.getFileName() + ":" + (i + 1) + " " + lines.get(i).trim());
                }
            }
        }
        assertTrue("写死给玩家的中文：\n" + String.join("\n", found), found.isEmpty());
    }

    @Test
    public void reasonSurvivesLastJson() {
        Reason reason = Reason.of("swap.move_blocked", "a.jar", "java.nio.file.AccessDeniedException: a.jar");
        Map<String, Object> written = Json.object(Json.write(Map.of("reason", reason.toJson())));
        assertEquals(reason, Reason.fromJson(written.get("reason")));
        // 旧版 last.json 没有 reason：读出 null，主菜单照原文显示 error。
        assertEquals(null, Reason.fromJson(null));
    }

    @Test
    public void failuresWithoutKeysAreShownAsSystemErrors() {
        Reason reason = Reason.from(new java.nio.file.NoSuchFileException("mods/x.jar"));
        assertEquals("error.system", reason.key());
        assertTrue(reason.args().getFirst().contains("mods/x.jar"));
    }
}
