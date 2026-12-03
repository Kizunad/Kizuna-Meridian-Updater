package dev.kizuna.meridian.updater.core;

/**
 * 官方清单签名公钥（ed25519，32 字节原始公钥 base64），写死在这里，配置改不了。
 * 私钥只在 orch 机的 ~/.config/kizuna/release-signing/ed25519.pem（orch 12-03 生成并给出公钥）。
 */
public final class OfficialKey {
    public static final String ED25519_PUBLIC = "MGH3GrzFGadv+4vOssajQswHiblerbg4bLjicPAFHsQ=";

    private OfficialKey() {
    }
}
