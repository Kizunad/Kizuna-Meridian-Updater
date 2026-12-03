package dev.kizuna.meridian.updater.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 清单里的一个模组：我们的 JAR 或外部依赖。 */
public record ManifestEntry(String id, String name, String file, String version, Side side, String sha256, long size,
                            String url, String repository, String commit, boolean external, List<String> changes) {
    /** 文件名只许是 mods/ 下的一层 JAR 名，挡掉 ../ 之类。 */
    public static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+\\-]{0,200}\\.jar");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern MOD_ID = Pattern.compile("[a-z][a-z0-9_\\-]{0,63}");
    private static final long MAX_SIZE = 512L * 1024 * 1024;
    private static final int MAX_CHANGES = 5;

    static ManifestEntry read(Map<String, Object> map) {
        String id = Json.string(map, "id");
        String file = Json.string(map, "file");
        String sha = Json.string(map, "sha256").toLowerCase(Locale.ROOT);
        long size = Json.number(map, "size");
        if (!MOD_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("mod ID 不合法：" + id);
        }
        if (!FILE_NAME.matcher(file).matches()) {
            throw new IllegalArgumentException("文件名不合法：" + file);
        }
        if (!SHA256.matcher(sha).matches()) {
            throw new IllegalArgumentException(file + " 的 SHA-256 不合法");
        }
        if (size <= 0 || size > MAX_SIZE) {
            throw new IllegalArgumentException(file + " 的字节数不合法：" + size);
        }
        var changes = new ArrayList<String>();
        for (Object line : Json.list(map, "changes")) {
            if (line instanceof String s && changes.size() < MAX_CHANGES) {
                changes.add(s);
            }
        }
        return new ManifestEntry(id, Json.optString(map, "name", id), file, Json.optString(map, "version", ""),
                Side.of(Json.string(map, "side")), sha, size, Json.string(map, "url"),
                Json.optString(map, "repository", ""), Json.optString(map, "commit", ""),
                Json.optBoolean(map, "external", false), List.copyOf(changes));
    }
}
