package dev.kizuna.meridian.updater.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class ManifestTest {
    private static byte[] sample() {
        return Fixtures.manifest("2026-12-03T00:00:00Z", List.of(
                Fixtures.entry("alpha", "alpha-0.1.0.jar", "both", Fixtures.jar("alpha", "1"), "https://github.com/x/alpha.jar"),
                Fixtures.entry("beta", "beta-client-0.1.0.jar", "client", Fixtures.jar("beta", "1"), "https://github.com/x/b.jar"),
                Fixtures.entry("beta", "beta-server-0.1.0.jar", "server", Fixtures.jar("beta", "2"), "https://github.com/x/c.jar")),
                List.of("gone"));
    }

    @Test
    public void verifiesAndParses() throws Exception {
        byte[] body = sample();
        Manifest manifest = Manifest.verifyAndParse(body, Fixtures.sign(body), Fixtures.publicKey());
        assertEquals("0.1.2", manifest.release());
        assertEquals("26.2", manifest.minecraft());
        assertEquals(3, manifest.mods().size());
        assertEquals(List.of("gone"), manifest.retired());
        assertEquals(List.of("改了 alpha"), manifest.mods().getFirst().changes());
    }

    @Test
    public void everySingleByteChangeIsRejected() {
        byte[] body = sample();
        String signature = Fixtures.sign(body);
        // 改任何一个字节都拒收：逐字节试一遍（清单不大）。
        for (int i = 0; i < body.length; i++) {
            byte[] tampered = body.clone();
            tampered[i] ^= 0x01;
            assertThrows("第 " + i + " 字节", Manifest.BadSignature.class,
                    () -> Manifest.verifyAndParse(tampered, signature, Fixtures.publicKey()));
        }
    }

    @Test
    public void tamperedSignatureAndOfficialKeyAreRejected() {
        byte[] body = sample();
        String signature = Fixtures.sign(body);
        char[] chars = signature.trim().toCharArray();
        chars[10] = chars[10] == 'A' ? 'B' : 'A';
        assertThrows(Manifest.BadSignature.class,
                () -> Manifest.verifyAndParse(body, new String(chars), Fixtures.publicKey()));
        assertThrows(Manifest.BadSignature.class, () -> Manifest.verifyAndParse(body, "不是base64", Fixtures.publicKey()));
        // 测试密钥签的清单，官方公钥不认。
        assertThrows(Manifest.BadSignature.class, () -> Manifest.verifyAndParse(body, signature,
                Manifest.publicKey(OfficialKey.ED25519_PUBLIC)));
    }

    @Test
    public void rejectsUnsafeFileNamesAndDoubleEntries() {
        byte[] jar = Fixtures.jar("alpha", "1");
        for (String file : List.of("../alpha.jar", "sub/alpha.jar", "alpha.zip", ".hidden.jar")) {
            byte[] body = Fixtures.manifest("t", List.of(Fixtures.entry("alpha", file, "both", jar, "https://github.com/a")), List.of());
            assertThrows(file, IllegalArgumentException.class, () -> Manifest.parse(new String(body, StandardCharsets.UTF_8)));
        }
        byte[] twice = Fixtures.manifest("t", List.of(
                Fixtures.entry("alpha", "a.jar", "both", jar, "https://github.com/a"),
                Fixtures.entry("alpha", "b.jar", "client", jar, "https://github.com/a")), List.of());
        assertThrows(IllegalArgumentException.class, () -> Manifest.parse(new String(twice, StandardCharsets.UTF_8)));
    }

    @Test
    public void jsonRoundTrips() {
        Map<String, Object> map = Json.object("{\"a\": [1, 2.5, \"x\\n\\u4e2d\", true, null], \"b\": {}}");
        assertEquals(map, Json.object(Json.write(map)));
        assertThrows(IllegalArgumentException.class, () -> Json.object("{\"a\":1,\"a\":2}"));
        assertThrows(IllegalArgumentException.class, () -> Json.object("{\"a\":1} x"));
        assertTrue(Manifest.publicKey(OfficialKey.ED25519_PUBLIC) != null);
    }
}
