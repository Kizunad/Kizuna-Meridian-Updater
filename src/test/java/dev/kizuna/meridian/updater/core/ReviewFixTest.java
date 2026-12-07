package dev.kizuna.meridian.updater.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 12-04 审查（handoff/reviews/opus-review-updater-20261204.md）中-1 到中-6、轻-1 的回归测试。
 * 本地 HTTP 服务能「发了头就卡住」「慢慢发」「先给一次错签名」。
 */
public class ReviewFixTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();
    private HttpServer server;
    private final Map<String, byte[]> served = new ConcurrentHashMap<>();
    private final Set<String> stalled = ConcurrentHashMap.newKeySet();
    private final Set<String> throttled = ConcurrentHashMap.newKeySet();
    private final AtomicInteger badSignaturesLeft = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private String base;
    private Path mods;

    private final byte[] sameJar = Fixtures.jar("same", "v1");
    private final byte[] changedOld = Fixtures.jar("changed", "v1");
    /** 压不小的内容，慢速发时下载能持续一两秒。 */
    private final byte[] changedNew = Fixtures.jar("changed", "v2-" + randomHex(60_000));
    private final byte[] freshJar = Fixtures.jar("fresh", "v1");
    private final byte[] goneJar = Fixtures.jar("gone", "v1");

    private static String randomHex(int bytes) {
        byte[] data = new byte[bytes];
        new Random(42).nextBytes(data);
        return HexFormat.of().formatHex(data);
    }

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body = served.get(path);
            try {
                if (body == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else if (path.endsWith(".sig") && badSignaturesLeft.getAndDecrement() > 0) {
                    byte[] wrong = Fixtures.sign("别的内容".getBytes(StandardCharsets.UTF_8)).getBytes(StandardCharsets.US_ASCII);
                    exchange.sendResponseHeaders(200, wrong.length);
                    exchange.getResponseBody().write(wrong);
                } else if (stalled.contains(path)) {
                    // 头发了、正文发几个字节就不动了。
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body, 0, 10);
                    exchange.getResponseBody().flush();
                    release.await(60, TimeUnit.SECONDS);
                } else if (throttled.contains(path)) {
                    exchange.sendResponseHeaders(200, body.length);
                    for (int at = 0; at < body.length; at += 1024) {
                        exchange.getResponseBody().write(body, at, Math.min(1024, body.length - at));
                        exchange.getResponseBody().flush();
                        Thread.sleep(20);
                    }
                } else {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException clientGone) {
                // 客户端超时关连接：正常。
            } finally {
                exchange.close();
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        mods = temporary.newFolder("mods").toPath();
        Fixtures.write(mods, "same-0.1.0.jar", sameJar);
        Fixtures.write(mods, "changed-0.1.0.jar", changedOld);
        Fixtures.write(mods, "gone-0.1.0.jar", goneJar);
    }

    @After
    public void stop() {
        release.countDown();
        server.stop(0);
    }

    private void publish() {
        served.put("/jars/changed-0.1.0.jar", changedNew);
        served.put("/jars/fresh-0.1.0.jar", freshJar);
        byte[] body = Fixtures.manifest("2026-12-04T00:00:00Z", List.of(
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

    private static void waitFor(Path file) throws InterruptedException {
        for (int i = 0; i < 250 && !Files.exists(file); i++) {
            Thread.sleep(20);
        }
        assertTrue("没等到 " + file, Files.exists(file));
    }

    // ---------- 中-1：读正文卡住要超时 ----------

    private static String outcome(CompletableFuture<String> work) throws Exception {
        try {
            return work.get(15, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException hung) {
            fail("正文卡住后 15 秒还没返回：读正文没有超时");
            return null;
        }
    }

    @Test
    public void stalledManifestBodyTimesOut() throws Exception {
        publish();
        stalled.add("/index.json");
        URI uri = URI.create(base + "/index.json");
        var fetcher = new Fetcher(uri);
        String result = outcome(CompletableFuture.supplyAsync(() -> {
            try {
                fetcher.get(uri, 1 << 20, Duration.ofSeconds(1));
                return "没出错";
            } catch (IOException expected) {
                return "IOException " + expected.getMessage();
            }
        }));
        System.out.println("清单卡住：" + result);
        assertTrue(result, result.startsWith("IOException"));
    }

    @Test
    public void stalledJarDownloadTimesOut() throws Exception {
        publish();
        stalled.add("/jars/changed-0.1.0.jar");
        URI uri = URI.create(base + "/jars/changed-0.1.0.jar");
        Path target = temporary.newFile("partial.jar").toPath();
        var fetcher = new Fetcher(uri);
        String result = outcome(CompletableFuture.supplyAsync(() -> {
            try {
                fetcher.download(uri, changedNew.length, Duration.ofSeconds(1), target, null);
                return "没出错";
            } catch (IOException expected) {
                return "IOException " + expected.getMessage();
            }
        }));
        System.out.println("JAR 卡住：" + result);
        assertTrue(result, result.startsWith("IOException"));
    }

    @Test
    public void stalledManifestCheckIsOffline() throws Exception {
        publish();
        stalled.add("/index.json");
        Updater updater = updater();
        CompletableFuture<String> work = CompletableFuture.supplyAsync(() -> updater.check().status().name());
        assertEquals(Check.Status.OFFLINE.name(), outcome(work));
    }

    // ---------- 中-2：本机文件名不合清单正则也要能挪走 ----------

    @Test
    public void browserStyleDuplicateIsMovedAside() throws Exception {
        Fixtures.write(mods, "same-0.1.0 (1).jar", Fixtures.jar("same", "old-copy"));
        publish();
        Updater updater = updater();
        Check check = updater.check();
        assertTrue(Updater.describe(check).toString(), check.actionable().stream()
                .anyMatch(item -> item.kind() == Check.Kind.DUPLICATE));
        assertNull(updater.download(check, progress -> { }));
        Map<String, Object> last = new Swapper(updater.dirs(), Duration.ZERO).run();
        System.out.println("重复副本 last.json:\n" + Json.write(last));
        assertEquals("applied", last.get("status"));
        assertTrue(((List<?>) last.get("removed")).contains("same-0.1.0 (1).jar"));
        assertFalse(Files.exists(mods.resolve("same-0.1.0 (1).jar")));
        Path backup = updater.dirs().root().resolve((String) last.get("backup"));
        assertTrue(Files.exists(backup.resolve("same-0.1.0 (1).jar")));
    }

    @Test
    public void removeOutsideModsIsRefused() throws Exception {
        Path outside = mods.resolveSibling("outside.jar");
        Files.write(outside, goneJar);
        var dirs = new UpdateDirs(mods);
        Files.createDirectories(dirs.root());
        Files.writeString(dirs.pending(), "{\"kind\":\"update\",\"install\":[],\"remove\":[\"../outside.jar\"]}");
        Map<String, Object> last = new Swapper(dirs, Duration.ZERO).run();
        assertEquals("failed", last.get("status"));
        assertTrue(Files.exists(outside));
    }

    // ---------- 中-3、中-4：下载中再下载、再排回滚都要拒 ----------

    @Test
    public void secondDownloadWhileFirstRunsIsRefused() throws Exception {
        publish();
        throttled.add("/jars/changed-0.1.0.jar");
        Updater updater = updater();
        Check check = updater.check();
        CompletableFuture<Reason> first = CompletableFuture.supplyAsync(() -> updater.download(check, progress -> { }));
        waitFor(updater.dirs().staging().resolve("changed-0.1.0.jar"));
        Reason second = updater.download(check, progress -> { });
        System.out.println("第二次下载：" + second);
        assertNotNull("下载中再点下载应被拒", second);
        assertEquals("download.busy", second.key());
        assertNull("第一次下载不该被第二次搅坏", first.get(30, TimeUnit.SECONDS));
        assertTrue(updater.pending());
    }

    @Test
    public void rollbackWhileDownloadingIsRefused() throws Exception {
        publish();
        throttled.add("/jars/changed-0.1.0.jar");
        Updater updater = updater();
        // 上一次更新成功、备份还在：本来能回滚。
        Files.createDirectories(updater.dirs().backups().resolve("20261201-000000"));
        Files.writeString(updater.dirs().last(), "{\"status\":\"applied\",\"backup\":\"backup/20261201-000000\","
                + "\"installed\":[],\"removed\":[],\"reported\":true}");
        assertTrue(updater.canRollback());
        Check check = updater.check();
        CompletableFuture<Reason> first = CompletableFuture.supplyAsync(() -> updater.download(check, progress -> { }));
        waitFor(updater.dirs().staging().resolve("changed-0.1.0.jar"));
        try {
            updater.requestRollback();
            fail("下载中排回滚应被拒");
        } catch (IOException expected) {
            System.out.println("下载中排回滚：" + expected.getMessage());
            assertEquals("rollback.downloading", Reason.from(expected).key());
        }
        assertNull(first.get(30, TimeUnit.SECONDS));
        assertTrue(Files.readString(updater.dirs().pending()).contains("\"update\""));
    }

    // ---------- 中-5：换文件进程先核再等，换的时候不许下载、排回滚 ----------

    @Test
    public void swapperRejectsBadStagingWithoutWaitingForGame() throws Exception {
        publish();
        Updater updater = updater();
        Map<String, String> before = snapshot();
        assertNull(updater.download(updater.check(), progress -> { }));
        Path staged = updater.dirs().staging().resolve("changed-0.1.0.jar");
        byte[] bytes = Files.readAllBytes(staged);
        bytes[bytes.length / 2] ^= 1;
        Files.write(staged, bytes);
        Process game = new ProcessBuilder("sleep", "120").start();
        try {
            Process swapper = updater.startSwapper(game.pid());
            assertTrue("staging 不对应当场报，不该先等游戏退出", swapper.waitFor(20, TimeUnit.SECONDS));
            assertTrue(game.isAlive());
            System.out.println("swap.log:\n" + Files.readString(updater.dirs().swapLog()));
            var last = updater.last().orElseThrow();
            assertEquals("failed", last.get("status"));
            // 换之前就核出来了：提示要说 mods 没动，原因是语言键。
            assertEquals(true, last.get("untouched"));
            assertEquals("swap.staging_mismatch", Reason.fromJson(last.get("reason")).key());
            assertEquals(before, snapshot());
        } finally {
            game.destroy();
        }
    }

    @Test
    public void downloadWaitsWhileSwapperRuns() throws Exception {
        publish();
        Updater updater = updater();
        Check check = updater.check();
        assertNull(updater.download(check, progress -> { }));
        Process game = new ProcessBuilder("sleep", "120").start();
        Process swapper = null;
        try {
            swapper = updater.startSwapper(game.pid());
            Thread.sleep(2000);
            assertTrue(swapper.isAlive());
            Reason again = updater.download(check, progress -> { });
            System.out.println("换文件进程在跑时下载：" + again);
            assertNotNull("换文件进程在跑时不该再动 staging", again);
            assertEquals("download.swap_running", again.key());
            assertTrue(updater.pending());
        } finally {
            game.destroy();
        }
        assertTrue(swapper.waitFor(60, TimeUnit.SECONDS));
        System.out.println("swap.log:\n" + Files.readString(updater.dirs().swapLog()));
        assertEquals("applied", updater.last().orElseThrow().get("status"));
    }

    // ---------- 中-6：换回也要重试；换不回时留回滚路 ----------

    private static FileSystemException busy(Path path) {
        return new FileSystemException(path.toString(), null, "被占用（测试）");
    }

    @Test
    public void undoRetriesBrieflyLockedFiles() throws Exception {
        publish();
        Updater updater = updater();
        Map<String, String> before = snapshot();
        assertNull(updater.download(updater.check(), progress -> { }));
        Path staging = updater.dirs().staging();
        AtomicInteger undoFailures = new AtomicInteger(2);
        Swapper.Mover mover = (from, to, options) -> {
            if (from.equals(staging.resolve("fresh-0.1.0.jar"))) {
                throw busy(from);
            }
            // 刚放进 mods/ 的新 JAR 被杀毒扫描短暂锁住：换回时头两次挪不动。
            if (from.equals(mods.resolve("changed-0.1.0.jar")) && to.startsWith(staging)
                    && undoFailures.getAndDecrement() > 0) {
                throw busy(from);
            }
            Files.move(from, to, options);
        };
        Map<String, Object> last = new Swapper(updater.dirs(), Duration.ofSeconds(3), mover).run();
        System.out.println("换回重试 last.json:\n" + Json.write(last));
        assertEquals("failed", last.get("status"));
        assertTrue(String.valueOf(last.get("error")), String.valueOf(last.get("error")).contains("已全部换回"));
        assertEquals(before, snapshot());
    }

    @Test
    public void undoThatCannotFinishLeavesRollback() throws Exception {
        publish();
        Updater updater = updater();
        Map<String, String> before = snapshot();
        assertNull(updater.download(updater.check(), progress -> { }));
        Path staging = updater.dirs().staging();
        Swapper.Mover mover = (from, to, options) -> {
            if (from.equals(staging.resolve("fresh-0.1.0.jar"))) {
                throw busy(from);
            }
            // gone 从备份挪回 mods/ 一直挪不动。
            if (from.getFileName().toString().equals("gone-0.1.0.jar") && to.equals(mods.resolve("gone-0.1.0.jar"))) {
                throw busy(from);
            }
            Files.move(from, to, options);
        };
        Map<String, Object> last = new Swapper(updater.dirs(), Duration.ofSeconds(1), mover).run();
        System.out.println("换不回 last.json:\n" + Json.write(last));
        assertEquals("partial", last.get("status"));
        assertEquals(List.of(), last.get("installed"));
        assertEquals(List.of("gone-0.1.0.jar"), last.get("removed"));
        assertFalse(Files.exists(mods.resolve("gone-0.1.0.jar")));
        assertTrue("换不回时要能回滚", updater.canRollback());
        updater.requestRollback();
        Map<String, Object> rolled = new Swapper(updater.dirs(), Duration.ZERO).run();
        System.out.println("回滚 last.json:\n" + Json.write(rolled));
        assertEquals("rolled-back", rolled.get("status"));
        assertEquals(before, snapshot());
    }

    // ---------- 轻-1：签名一次对不上先重拉 ----------

    @Test
    public void transientBadSignatureIsRetried() throws Exception {
        publish();
        badSignaturesLeft.set(1);
        Check check = updater().check();
        assertEquals(String.valueOf(check.reason()), Check.Status.OK, check.status());
    }
}
