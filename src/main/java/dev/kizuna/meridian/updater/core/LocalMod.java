package dev.kizuna.meridian.updater.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipFile;

/** mods/ 下一个 JAR：文件名、fabric.mod.json 里的 id 和名字、SHA-256、字节数、声明的端（client、server、*）。 */
public record LocalMod(String file, String id, String name, String sha256, long size, String environment) {
    /** 没声明 environment 的 JAR 两端都加载。 */
    public LocalMod(String file, String id, String name, String sha256, long size) {
        this(file, id, name, sha256, size, "*");
    }

    /** Fabric 在这一端（客户端或专用服务器）会不会加载它。 */
    public boolean loadsOn(boolean client) {
        return !environment.equals(client ? "server" : "client");
    }

    /** 扫 mods/ 一层的 JAR（Fabric 也只读这一层）；读不出 fabric.mod.json 的不算模组，跳过。 */
    public static List<LocalMod> scan(Path modsDir) throws IOException {
        var result = new ArrayList<LocalMod>();
        if (!Files.isDirectory(modsDir)) {
            return result;
        }
        try (var stream = Files.list(modsDir)) {
            for (Path path : stream.sorted().toList()) {
                String file = path.getFileName().toString();
                if (!Files.isRegularFile(path) || !file.endsWith(".jar")) {
                    continue;
                }
                Map<String, Object> meta = metadata(path);
                if (meta == null || !(meta.get("id") instanceof String id)) {
                    continue;
                }
                result.add(new LocalMod(file, id, Json.optString(meta, "name", id), sha256(path), Files.size(path),
                        Json.optString(meta, "environment", "*").toLowerCase(Locale.ROOT)));
            }
        }
        return result;
    }

    static Map<String, Object> metadata(Path jar) {
        try (var zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry("fabric.mod.json");
            if (entry == null) {
                return null;
            }
            try (InputStream in = zip.getInputStream(entry)) {
                return Json.object(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException | IllegalArgumentException unreadable) {
            return null;
        }
    }

    public static String sha256(Path path) throws IOException {
        var digest = digest();
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) {
                digest.update(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
