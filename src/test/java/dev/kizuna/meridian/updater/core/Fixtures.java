package dev.kizuna.meridian.updater.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 测试夹具：现生成的测试密钥（不是官方密钥）、带 fabric.mod.json 的小 JAR、清单。 */
final class Fixtures {
    static final KeyPair KEYS = generate();

    private Fixtures() {
    }

    private static KeyPair generate() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static PublicKey publicKey() {
        byte[] encoded = KEYS.getPublic().getEncoded();
        return Manifest.publicKey(Base64.getEncoder().encodeToString(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length)));
    }

    static String sign(byte[] body) {
        try {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(KEYS.getPrivate());
            signer.update(body);
            return Base64.getEncoder().encodeToString(signer.sign()) + "\n";
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static byte[] jar(String id, String filler) {
        return jar(id, filler, null);
    }

    /** environment 为 null 时 fabric.mod.json 里不写这一项。 */
    static byte[] jar(String id, String filler, String environment) {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("fabric.mod.json"));
                zip.write(("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"name\":\"" + id + " 名\",\"version\":\"0.1.0\""
                        + (environment == null ? "" : ",\"environment\":\"" + environment + "\"") + "}")
                        .getBytes(StandardCharsets.UTF_8));
                zip.putNextEntry(new ZipEntry("filler.txt"));
                zip.write(filler.getBytes(StandardCharsets.UTF_8));
            }
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String sha(byte[] data) {
        return HexFormat.of().formatHex(LocalMod.digest().digest(data));
    }

    static Map<String, Object> entry(String id, String file, String side, byte[] data, String url) {
        var map = new LinkedHashMap<String, Object>();
        map.put("id", id);
        map.put("name", id + " 名");
        map.put("file", file);
        map.put("version", "0.1.0");
        map.put("side", side);
        map.put("sha256", sha(data));
        map.put("size", (long) data.length);
        map.put("url", url);
        map.put("repository", "Repo-" + id);
        map.put("commit", "0123456789abcdef");
        map.put("changes", List.of("改了 " + id));
        return map;
    }

    static byte[] manifest(String published, List<Map<String, Object>> mods, List<String> retired) {
        var map = new LinkedHashMap<String, Object>();
        map.put("format", 1L);
        map.put("release", "0.1.2");
        map.put("published", published);
        map.put("minecraft", "26.2");
        map.put("fabricLoader", "0.20.1");
        map.put("mods", new ArrayList<>(mods));
        map.put("retired", retired);
        return Json.write(map).getBytes(StandardCharsets.UTF_8);
    }

    static void write(Path dir, String file, byte[] data) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve(file), data);
    }
}
