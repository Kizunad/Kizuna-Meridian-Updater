package dev.kizuna.meridian.updater.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;

/**
 * config/kizuna-meridian-updater.json：能关掉启动检查，能改清单地址（测试用）。
 * 签名公钥不在配置里，改不了。
 */
public record UpdaterConfig(boolean checkOnStartup, String manifestUrl) {
    public static final String OFFICIAL_MANIFEST =
            "https://github.com/Kizunad/Kizuna-Meridian-Releases/releases/latest/download/index.json";
    public static final String FILE = "kizuna-meridian-updater.json";

    public static UpdaterConfig load(Path configDir) {
        Path file = configDir.resolve(FILE);
        var fallback = new UpdaterConfig(true, OFFICIAL_MANIFEST);
        try {
            if (!Files.isRegularFile(file)) {
                Files.createDirectories(configDir);
                var map = new LinkedHashMap<String, Object>();
                map.put("checkOnStartup", true);
                map.put("manifestUrl", OFFICIAL_MANIFEST);
                Files.writeString(file, Json.write(map), StandardCharsets.UTF_8);
                return fallback;
            }
            var map = Json.object(Files.readString(file, StandardCharsets.UTF_8));
            return new UpdaterConfig(Json.optBoolean(map, "checkOnStartup", true),
                    Json.optString(map, "manifestUrl", OFFICIAL_MANIFEST));
        } catch (IOException | IllegalArgumentException broken) {
            return fallback;
        }
    }
}
