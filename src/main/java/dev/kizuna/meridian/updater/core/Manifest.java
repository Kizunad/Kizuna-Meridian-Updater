package dev.kizuna.meridian.updater.core;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 官方清单 index.json：发版号、Minecraft 和 Fabric Loader 版本、每个模组一项、已下架的 mod ID。
 * 只认签名对得上的原始字节：先验签，再解析。
 */
public record Manifest(String release, String published, String minecraft, String fabricLoader,
                       List<ManifestEntry> mods, List<String> retired) {
    public static final int FORMAT = 1;
    /** ed25519 公钥的 X.509 头，后面跟 32 字节原始公钥。 */
    private static final byte[] ED25519_X509_PREFIX = {0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00};

    /** 验签不过时抛这个：清单页要写清「清单签名不对」，和连不上分开。 */
    public static final class BadSignature extends Exception {
        public BadSignature(String message) {
            super(message);
        }
    }

    public static PublicKey publicKey(String rawBase64) {
        byte[] raw = Base64.getDecoder().decode(rawBase64.trim());
        if (raw.length != 32) {
            throw new IllegalArgumentException("ed25519 公钥要 32 字节");
        }
        byte[] encoded = new byte[ED25519_X509_PREFIX.length + raw.length];
        System.arraycopy(ED25519_X509_PREFIX, 0, encoded, 0, ED25519_X509_PREFIX.length);
        System.arraycopy(raw, 0, encoded, ED25519_X509_PREFIX.length, raw.length);
        try {
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** 验签后解析。signatureText 是 index.json.sig 的内容（一行 base64）。 */
    public static Manifest verifyAndParse(byte[] body, String signatureText, PublicKey key) throws BadSignature {
        byte[] signature;
        try {
            signature = Base64.getDecoder().decode(signatureText.trim());
        } catch (IllegalArgumentException invalid) {
            throw new BadSignature("签名不是 base64");
        }
        try {
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(body);
            if (signature.length != 64 || !verifier.verify(signature)) {
                throw new BadSignature("清单签名不对");
            }
        } catch (GeneralSecurityException invalid) {
            throw new BadSignature("清单签名不对：" + invalid.getMessage());
        }
        return parse(new String(body, StandardCharsets.UTF_8));
    }

    /** 只解析不验签；生产路径一律走 verifyAndParse。 */
    static Manifest parse(String text) {
        Map<String, Object> root = Json.object(text);
        if (Json.number(root, "format") != FORMAT) {
            throw new IllegalArgumentException("清单格式版本不是 " + FORMAT);
        }
        var mods = new ArrayList<ManifestEntry>();
        var keys = new HashSet<String>();
        var files = new HashSet<String>();
        for (Object item : Json.list(root, "mods")) {
            var entry = ManifestEntry.read(Json.asObject(item, "mods 的一项"));
            // 同一个 mod ID 可以有两项（两端各一个包），但同一端不能有两项，文件名也不能重。
            for (Side side : List.of(Side.CLIENT, Side.SERVER)) {
                if (entry.side().appliesTo(side == Side.CLIENT) && !keys.add(entry.id() + "@" + side.key())) {
                    throw new IllegalArgumentException(entry.id() + " 在" + side.key() + "端有两项");
                }
            }
            if (!files.add(entry.file())) {
                throw new IllegalArgumentException("文件名重复：" + entry.file());
            }
            mods.add(entry);
        }
        var retired = new ArrayList<String>();
        for (Object id : Json.list(root, "retired")) {
            retired.add(String.valueOf(id));
        }
        return new Manifest(Json.string(root, "release"), Json.string(root, "published"),
                Json.string(root, "minecraft"), Json.optString(root, "fabricLoader", ""),
                List.copyOf(mods), List.copyOf(retired));
    }

    /** 这台机器该装的项。 */
    public List<ManifestEntry> forSide(boolean client) {
        return mods.stream().filter(entry -> entry.side().appliesTo(client)).toList();
    }
}
