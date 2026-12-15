package dev.kizuna.meridian.updater.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 集成：本地起 HTTP 服务挂测试清单和 JAR，在一份测试 mods/ 里走
 * 查 → 下载 → 模拟退出 → 换文件进程换好 → last.json → 回滚还原，再加「SHA-256 不对整批作废」「换到一半失败全部换回」。
 */
public class FlowIntegrationTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();
    private HttpServer server;
    private final Map<String, byte[]> served = new ConcurrentHashMap<>();
    private String base;
    private Path mods;

    // 本机原有：same（最新）、changed（旧内容）、gone（已下架）、别人的模组。
    private final byte[] sameJar = Fixtures.jar("same", "v1");
    private final byte[] changedOld = Fixtures.jar("changed", "v1");
    private final byte[] changedNew = Fixtures.jar("changed", "v2-" + "x".repeat(5000));
    private final byte[] freshJar = Fixtures.jar("fresh", "v1");
    private final byte[] goneJar = Fixtures.jar("gone", "v1");
    private final byte[] otherJar = Fixtures.jar("someone_else", "x");

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = served.get(exchange.getRequestURI().getPath());
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        mods = temporary.newFolder("mods").toPath();
        Fixtures.write(mods, "same-0.1.0.jar", sameJar);
        Fixtures.write(mods, "changed-0.1.0.jar", changedOld);
        Fixtures.write(mods, "gone-0.1.0.jar", goneJar);
        Fixtures.write(mods, "someone-else.jar", otherJar);
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private void publish(String published, byte[] servedChanged) {
        served.put("/jars/changed-0.1.0.jar", servedChanged);
        served.put("/jars/fresh-0.1.0.jar", freshJar);
        byte[] body = Fixtures.manifest(published, List.of(
                Fixtures.entry("same", "same-0.1.0.jar", "both", sameJar, base + "/jars/same-0.1.0.jar"),
                Fixtures.entry("changed", "changed-0.1.0.jar", "both", changedNew, base + "/jars/changed-0.1.0.jar"),
                Fixtures.entry("fresh", "fresh-0.1.0.jar", "client", freshJar, base + "/jars/fresh-0.1.0.jar")),
                List.of("gone"));
        served.put("/index.json", body);
        served.put("/index.json.sig", Fixtures.sign(body).getBytes(StandardCharsets.US_ASCII));
    }

    private Updater updater() {
        return new Updater(mods, base + "/index.json", Fixtures.publicKey(), true, "26.2");
    }

    private Map<String, String> snapshot() throws IOException {
        var result = new TreeMap<String, String>();
        try (var stream = Files.list(mods)) {
            for (Path path : stream.filter(Files::isRegularFile).toList()) {
                result.put(path.getFileName().toString(), LocalMod.sha256(path));
            }
        }
        return result;
    }

    /** 真起一个换文件进程：先起一个「游戏」进程，换文件进程要等它退出才动手。 */
    private Map<String, Object> swapAfterGameExits(Updater updater) throws Exception {
        Process game = new ProcessBuilder("sleep", "2").start();
        Process swapper = updater.startSwapper(game.pid());
        Thread.sleep(800);
        assertTrue("游戏还开着时不该换", game.isAlive());
        assertTrue("游戏还开着时 pending.json 应还在", updater.pending());
        assertTrue("换文件进程超时", swapper.waitFor(60, TimeUnit.SECONDS));
        assertFalse(game.isAlive());
        System.out.println("swap.log:\n" + Files.readString(updater.dirs().swapLog()));
        return updater.last().orElseThrow();
    }

    @Test
    public void fullFlowWithRollback() throws Exception {
        publish("2026-12-03T00:00:00Z", changedNew);
        Updater updater = updater();
        Map<String, String> before = snapshot();

        Check check = updater.check();
        assertEquals(Check.Status.OK, check.status());
        System.out.println("分类：" + Updater.describe(check));
        assertEquals(3, check.actionable().size());
        assertEquals(changedNew.length + freshJar.length, check.downloadSize());

        assertNull(updater.download(check, progress -> { }));
        assertTrue(updater.pending());
        assertEquals("下载不动 mods/", before, snapshot());

        Map<String, Object> last = swapAfterGameExits(updater);
        System.out.println("last.json:\n" + Json.write(last));
        assertEquals("applied", last.get("status"));
        assertEquals(List.of("changed-0.1.0.jar", "fresh-0.1.0.jar"), last.get("installed"));
        assertEquals(List.of("changed-0.1.0.jar", "gone-0.1.0.jar"), last.get("removed"));
        assertFalse(updater.pending());
        var after = snapshot();
        assertEquals(Fixtures.sha(changedNew), after.get("changed-0.1.0.jar"));
        assertEquals(Fixtures.sha(freshJar), after.get("fresh-0.1.0.jar"));
        assertFalse(after.containsKey("gone-0.1.0.jar"));
        assertEquals(Fixtures.sha(otherJar), after.get("someone-else.jar"));
        Path backup = updater.dirs().root().resolve((String) last.get("backup"));
        assertEquals(Fixtures.sha(changedOld), LocalMod.sha256(backup.resolve("changed-0.1.0.jar")));
        // 换完再查：全是最新。
        assertTrue(updater.check().actionable().isEmpty());
        // 主菜单报一次，第二次不再报。
        assertTrue(updater.takeUnreported().isPresent());
        assertTrue(updater.takeUnreported().isEmpty());

        assertTrue(updater.canRollback());
        updater.requestRollback();
        Map<String, Object> rolled = swapAfterGameExits(updater);
        System.out.println("回滚后 last.json:\n" + Json.write(rolled));
        assertEquals("rolled-back", rolled.get("status"));
        assertEquals("回滚还原", before, snapshot());
        assertFalse(updater.canRollback());
    }

    @Test
    public void wrongShaDiscardsWholeBatch() throws Exception {
        // 服务器给的 changed 和清单指纹不符（同样大小也不行）。
        byte[] forged = changedNew.clone();
        forged[forged.length / 2] ^= 1;
        publish("2026-12-03T00:00:00Z", forged);
        Updater updater = updater();
        Map<String, String> before = snapshot();
        Check check = updater.check();
        Reason failure = updater.download(check, progress -> { });
        System.out.println("作废原因：" + failure);
        assertNotNull(failure);
        assertFalse(updater.pending());
        assertFalse(Files.exists(updater.dirs().staging()));
        assertEquals(before, snapshot());
    }

    @Test
    public void tamperedManifestIsReported() throws Exception {
        publish("2026-12-03T00:00:00Z", changedNew);
        byte[] body = served.get("/index.json").clone();
        body[body.length / 3] ^= 1;
        served.put("/index.json", body);
        Check check = updater().check();
        assertEquals(Check.Status.BAD_SIGNATURE, check.status());
        assertEquals("bad_signature", check.reason().key());
    }

    @Test
    public void olderManifestIsNotReplayed() throws Exception {
        publish("2026-12-03T00:00:00Z", changedNew);
        assertEquals(Check.Status.OK, updater().check().status());
        publish("2026-11-01T00:00:00Z", changedNew);
        assertEquals(Check.Status.UNUSABLE, updater().check().status());
    }

    @Test
    public void offlineIsQuiet() {
        Check check = new Updater(mods, "http://127.0.0.1:1/index.json", Fixtures.publicKey(), true, "26.2").check();
        assertEquals(Check.Status.OFFLINE, check.status());
        // 非回环的 http、名单外主机都不连。
        assertEquals(Check.Status.OFFLINE,
                new Updater(mods, "http://example.com/index.json", Fixtures.publicKey(), true, "26.2").check().status());
    }

    @Test
    public void missingManifestIsNotReportedAsOffline() {
        // 服务器在，但还没发版：清单 404。
        Check check = updater().check();
        assertEquals(Check.Status.NOT_PUBLISHED, check.status());
        assertEquals("fetch.http_status", check.reason().key());
        // 清单在、签名还没传上去。
        publish("2026-12-03T00:00:00Z", changedNew);
        served.remove("/index.json.sig");
        assertEquals(Check.Status.NOT_PUBLISHED, updater().check().status());
    }

    @Test
    public void serverErrorStaysOffline() {
        server.removeContext("/");
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        assertEquals(Check.Status.OFFLINE, updater().check().status());
    }

    @Test
    public void downloadsOnlyFromAllowedHosts() throws Exception {
        publish("2026-12-03T00:00:00Z", changedNew);
        byte[] body = Fixtures.manifest("2026-12-03T00:00:00Z", List.of(
                Fixtures.entry("changed", "changed-0.1.0.jar", "both", changedNew, "https://evil.example/changed.jar")),
                List.of());
        served.put("/index.json", body);
        served.put("/index.json.sig", Fixtures.sign(body).getBytes(StandardCharsets.US_ASCII));
        Updater updater = updater();
        Check check = updater.check();
        Reason failure = updater.download(check, progress -> { });
        System.out.println("名单外主机：" + failure);
        assertNotNull(failure);
        assertEquals("fetch.host_refused", failure.key());
        assertTrue(failure.toString(), failure.args().contains("evil.example"));
        assertFalse(updater.pending());
    }

    @Test
    public void failureHalfwayRestoresEverything() throws Exception {
        publish("2026-12-03T00:00:00Z", changedNew);
        Updater updater = updater();
        Map<String, String> before = snapshot();
        assertNull(updater.download(updater.check(), progress -> { }));
        // 旧文件挪进备份能成，staging 里的新文件挪不出来：正好卡在「旧的已挪走、新的还没放」中间。
        Path staging = updater.dirs().staging();
        Files.setPosixFilePermissions(staging, PosixFilePermissions.fromString("r-xr-xr-x"));
        Map<String, Object> last;
        try {
            last = new Swapper(updater.dirs(), Duration.ZERO).run();
        } finally {
            Files.setPosixFilePermissions(staging, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        System.out.println("换到一半失败 last.json:\n" + Json.write(last));
        assertEquals("failed", last.get("status"));
        assertTrue(String.valueOf(last.get("error")).contains("已全部换回"));
        // 玩家看的那句存成语言键：新文件挪不出 staging。
        assertEquals("swap.move_blocked", Reason.fromJson(last.get("reason")).key());
        assertEquals("全部换回原样", before, snapshot());
        assertFalse(updater.canRollback());
        assertEquals(new ArrayList<>(), last.get("installed"));
    }
}
