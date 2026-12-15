package dev.kizuna.meridian.updater.clienttest;

import com.sun.net.httpserver.HttpServer;
import dev.kizuna.meridian.updater.client.UpdateScreen;
import dev.kizuna.meridian.updater.client.UpdaterClient;
import dev.kizuna.meridian.updater.core.Check;
import dev.kizuna.meridian.updater.core.Json;
import dev.kizuna.meridian.updater.core.LocalMod;
import dev.kizuna.meridian.updater.core.Manifest;
import dev.kizuna.meridian.updater.core.Updater;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.KeyEvent;
import org.lwjgl.glfw.GLFW;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.util.FormattedCharSequence;

/**
 * 客户端验收：本地 HTTP 挂测试签名清单。先是都最新：主菜单仍有不带数字的「模组更新」，清单页「再查一遍」；
 * 换上有更新的清单点「再查一遍」，主菜单出现「模组更新（N）」，打开清单页截图，点「全部更新」下好，
 * 再把清单改一个字节，清单页写「清单签名不对，没有更新」。测试密钥现生成，官方公钥不动。
 */
public final class UpdaterMenuClientTest implements FabricClientGameTest {
    /** 运行目录是 build/<名字>，结果写到 build/ 下固定位置给 kz 判。 */
    private static final Path REPORT = Path.of("..", "updater-clienttest-results.txt");
    private final Map<String, byte[]> served = new ConcurrentHashMap<>();
    private final List<String> notes = new ArrayList<>();

    @Override
    public void runTest(ClientGameTestContext context) {
        try {
            run(context);
            write("success=true");
        } catch (Throwable failure) {
            write("success=false\n" + failure);
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            throw new AssertionError(failure);
        }
    }

    private void run(ClientGameTestContext context) throws Exception {
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] encoded = keys.getPublic().getEncoded();
        var publicKey = Manifest.publicKey(Base64.getEncoder().encodeToString(
                Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length)));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = served.get(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
            if (body != null) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Path mods = Path.of("updater-test-mods").toAbsolutePath();
            deleteTree(mods);
            Files.createDirectories(mods);
            // 本机：铜钱、经脉框架，和第一份清单一致（N=0）。
            Files.write(mods.resolve("kizuna-meridian-currency-addon-0.1.0.jar"), jar("meridian_currency", "铜钱银两", "v1"));
            Files.write(mods.resolve("kizuna-meridian-mod-framework-fabric-0.1.0.jar"), jar("meridian_framework", "经脉框架", "v1"));
            var mods0 = List.of(
                    entry(base, "meridian_currency", "铜钱银两", "kizuna-meridian-currency-addon-0.1.0.jar", "both",
                            jar("meridian_currency", "铜钱银两", "v1"), List.of()),
                    entry(base, "meridian_framework", "经脉框架", "kizuna-meridian-mod-framework-fabric-0.1.0.jar", "both",
                            jar("meridian_framework", "经脉框架", "v1"), List.of()));
            publish(mods0, true);

            var updater = new Updater(mods, base + "/index.json", publicKey, true, "26.2");
            UpdaterClient.useForTesting(updater);
            Check none = UpdaterClient.recheck().join();
            if (none.status() != Check.Status.OK || !none.actionable().isEmpty()) {
                throw new AssertionError("第一份清单应 0 项要处理，实际 " + none.status() + " " + Updater.describe(none));
            }
            context.setScreen(TitleScreen::new);
            context.waitFor(client -> menuButton(client) != null);
            String noneLabel = context.computeOnClient(client -> menuButton(client).getMessage().getString());
            note("N=0 时主菜单按钮：" + noneLabel);
            if (!noneLabel.equals("模组更新")) {
                throw new AssertionError("N=0 时按钮文字是 " + noneLabel);
            }
            context.takeScreenshot(TestScreenshotOptions.of("updater-title-menu-none").disableCounterPrefix());
            context.runOnClient(client -> press(menuButton(client)));
            context.waitForScreen(UpdateScreen.class);
            context.waitTicks(5);
            context.takeScreenshot(TestScreenshotOptions.of("updater-list-none").disableCounterPrefix());

            // 加一个已下架的旧附属，换上第二份清单（经脉框架内容变了、新增经脉界面），点「再查一遍」。
            Files.write(mods.resolve("kizuna-meridian-old-addon-0.1.0.jar"), jar("meridian_old", "旧附属", "v1"));
            var mods1 = List.of(
                    entry(base, "meridian_currency", "铜钱银两", "kizuna-meridian-currency-addon-0.1.0.jar", "both",
                            jar("meridian_currency", "铜钱银两", "v1"), List.of()),
                    entry(base, "meridian_framework", "经脉框架", "kizuna-meridian-mod-framework-fabric-0.1.0.jar", "both",
                            jar("meridian_framework", "经脉框架", "v2" + "x".repeat(40000)),
                            List.of("修复专用服务器上配置重载", "经脉数据页加注释")),
                    entry(base, "meridian_ui", "经脉界面", "kizuna-meridian-ui-addon-client-0.1.0.jar", "client",
                            jar("meridian_ui", "经脉界面", "v1" + "y".repeat(90000)), List.of("新增设置页")),
                    entry(base, "meridian_server_only", "服务端专用", "server-only-0.1.0.jar", "server",
                            jar("meridian_server_only", "服务端专用", "v1"), List.of()));
            publish(mods1, true);
            context.runOnClient(client -> press(screenButton(client, "再查一遍")));
            context.waitFor(client -> !UpdaterClient.checking() && UpdaterClient.latest() != null
                    && UpdaterClient.latest() != none, 20 * 10);
            Check check = context.computeOnClient(client -> UpdaterClient.latest());
            note("点「再查一遍」后分类：" + Updater.describe(check));
            if (check.status() != Check.Status.OK || check.actionable().size() != 3) {
                throw new AssertionError("应有 3 项要处理（更新、新增、下架），实际 " + check.status() + " " + Updater.describe(check));
            }

            context.waitFor(client -> screenButton(client, "全部更新") != null);
            context.runOnClient(client -> press(screenButton(client, "稍后")));
            context.waitForScreen(TitleScreen.class);
            context.waitFor(client -> menuButton(client) != null);
            String label = context.computeOnClient(client -> menuButton(client).getMessage().getString());
            note("主菜单按钮：" + label);
            if (!label.equals("模组更新（3）")) {
                throw new AssertionError("按钮文字是 " + label);
            }
            context.takeScreenshot(TestScreenshotOptions.of("updater-title-menu").disableCounterPrefix());

            context.runOnClient(client -> press(menuButton(client)));
            context.waitForScreen(UpdateScreen.class);
            context.waitTicks(5);
            context.takeScreenshot(TestScreenshotOptions.of("updater-list").disableCounterPrefix());

            context.runOnClient(client -> press(screenButton(client, "全部更新")));
            context.waitFor(client -> updater.pending(), 20 * 60);
            context.waitTicks(5);
            context.takeScreenshot(TestScreenshotOptions.of("updater-ready").disableCounterPrefix());
            var plan = Json.object(Files.readString(updater.dirs().pending()));
            note("pending.json：install " + Json.list(plan, "install").size() + "，remove " + Json.list(plan, "remove"));
            for (Object item : Json.list(plan, "install")) {
                var install = Json.asObject(item, "install");
                Path staged = updater.dirs().staging().resolve(Json.string(install, "file"));
                if (!LocalMod.sha256(staged).equals(Json.string(install, "sha256"))) {
                    throw new AssertionError("staging 指纹不对：" + staged);
                }
            }
            // 不真退出：撤掉计划，免得测试进程退出时换掉测试 mods/。
            updater.cancelPending();

            failedDownload(context, updater);
            rollbackQueued(context, updater);

            // 服务器在、清单回 404（还没发版）：清单页写「没有清单」，不写「连不上」。
            served.remove("/index.json");
            served.remove("/index.json.sig");
            Check unpublished = UpdaterClient.recheck().join();
            if (unpublished.status() != Check.Status.NOT_PUBLISHED) {
                throw new AssertionError("清单 404 应是 NOT_PUBLISHED，实际 " + unpublished.status());
            }
            openList(context);
            context.takeScreenshot(TestScreenshotOptions.of("updater-not-published").disableCounterPrefix());
            note("没有清单页已截图");
            context.runOnClient(client -> press(screenButton(client, "稍后")));
            context.waitForScreen(TitleScreen.class);

            // 清单被改了一个字节：清单页写清楚，不静默。
            publish(mods1, false);
            Check bad = UpdaterClient.recheck().join();
            if (bad.status() != Check.Status.BAD_SIGNATURE) {
                throw new AssertionError("改过的清单应验签失败，实际 " + bad.status());
            }
            context.setScreen(TitleScreen::new);
            context.waitFor(client -> menuButton(client) != null
                    && menuButton(client).getMessage().getString().equals("模组更新（！）"));
            context.runOnClient(client -> press(menuButton(client)));
            context.waitForScreen(UpdateScreen.class);
            context.waitTicks(5);
            context.takeScreenshot(TestScreenshotOptions.of("updater-bad-signature").disableCounterPrefix());
            note("验签失败页已截图");

            // 「稍后」回主菜单（客户端测试框架要求结束时停在主菜单）。
            context.runOnClient(client -> press(screenButton(client, "稍后")));
            context.waitForScreen(TitleScreen.class);
            note("点「稍后」回到主菜单");
        } finally {
            server.stop(0);
        }
    }

    private static String plain(FormattedCharSequence line) {
        var text = new StringBuilder();
        line.accept((index, style, codePoint) -> {
            text.appendCodePoint(codePoint);
            return true;
        });
        return text.toString();
    }

    /** 下到的文件和清单指纹对不上：最长的那句失败提示。1280×720 拍一张，缩到最小 320 宽核换行再拍一张。 */
    private void failedDownload(ClientGameTestContext context, Updater updater) {
        String path = "/jars/kizuna-meridian-mod-framework-fabric-0.1.0.jar";
        byte[] good = served.get(path);
        byte[] wrong = good.clone();
        wrong[wrong.length / 2] ^= 1;
        served.put(path, wrong);
        openList(context);
        context.runOnClient(client -> press(screenButton(client, "全部更新")));
        context.waitFor(client -> client.gui.screen() instanceof UpdateScreen screen
                && !screen.failureLine().getString().isEmpty(), 20 * 60);
        context.waitTicks(5);
        context.takeScreenshot(TestScreenshotOptions.of("updater-failed").disableCounterPrefix());

        context.getInput().resizeWindow(640, 480);
        context.waitTicks(10);
        String report = context.computeOnClient(client -> {
            var screen = (UpdateScreen) client.gui.screen();
            if (screen.width != 320) {
                throw new AssertionError("界面宽应是 320，实际 " + screen.width);
            }
            String full = screen.failureLine().getString();
            if (!full.startsWith("下载失败") || !full.contains("指纹")) {
                throw new AssertionError("应是下载失败 + 指纹不符，实际 " + full);
            }
            var lines = screen.wrap(screen.failureLine());
            var widths = new ArrayList<Integer>();
            var drawn = new StringBuilder();
            for (var line : lines) {
                int width = client.font.width(line);
                if (width > screen.messageWidth() || screen.messageWidth() > screen.width) {
                    throw new AssertionError("这一行宽 " + width + "，可用 " + screen.messageWidth() + "：" + full);
                }
                widths.add(width);
                line.accept((index, style, codePoint) -> {
                    drawn.appendCodePoint(codePoint);
                    return true;
                });
            }
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (lines.stream().noneMatch(line -> plain(line).contains(name))) {
                throw new AssertionError("文件名应整段在同一行：" + full);
            }
            if (lines.size() < 2 || lines.size() > 3) {
                throw new AssertionError("应换成 2 到 3 行，实际 " + lines.size() + "：" + full);
            }
            if (!drawn.toString().replace(" ", "").equals(full.replace(" ", ""))) {
                throw new AssertionError("换行后文字少了：" + drawn);
            }
            return "320 宽失败提示 " + lines.size() + " 行，各宽 " + widths + "，可用 " + screen.messageWidth() + "：" + full;
        });
        note(report);
        context.takeScreenshot(TestScreenshotOptions.of("updater-failed-320").disableCounterPrefix());
        context.getInput().resizeWindow(1280, 720);
        context.waitTicks(10);
        served.put(path, good);
        context.runOnClient(client -> press(screenButton(client, "稍后")));
        context.waitForScreen(TitleScreen.class);
    }

    /** 造一份「上次换过文件」的记录和备份目录，点「回滚到上一次」。 */
    private void rollbackQueued(ClientGameTestContext context, Updater updater) throws IOException {
        Files.createDirectories(updater.dirs().root().resolve("backup/clienttest"));
        Files.writeString(updater.dirs().last(),
                Json.write(Map.of("status", "applied", "backup", "backup/clienttest", "reported", true)));
        openList(context);
        context.waitFor(client -> screenButton(client, "回滚到上一次") != null
                && screenButton(client, "回滚到上一次").active);
        context.runOnClient(client -> press(screenButton(client, "回滚到上一次")));
        context.waitTicks(5);
        if (!updater.pending() || !Files.readString(updater.dirs().pending()).contains("rollback")) {
            throw new AssertionError("点回滚后没有排上回滚计划");
        }
        context.takeScreenshot(TestScreenshotOptions.of("updater-rollback-queued").disableCounterPrefix());
        note("回滚已安排页已截图");
        // 不真回滚：撤掉计划和造出来的记录。
        updater.cancelPending();
        Files.delete(updater.dirs().last());
        context.runOnClient(client -> press(screenButton(client, "稍后")));
        context.waitForScreen(TitleScreen.class);
    }

    private static void openList(ClientGameTestContext context) {
        context.setScreen(TitleScreen::new);
        context.waitFor(client -> menuButton(client) != null);
        context.runOnClient(client -> press(menuButton(client)));
        context.waitForScreen(UpdateScreen.class);
        context.waitTicks(5);
    }

    private static void press(AbstractButton button) {
        if (button == null || !button.active || !button.visible) {
            throw new AssertionError("按钮不在或不能点：" + button);
        }
        button.onPress(new KeyEvent(GLFW.GLFW_KEY_ENTER, 0, 0));
    }

    private static AbstractButton screenButton(Minecraft client, String text) {
        return client.gui.screen().children().stream()
                .filter(child -> child instanceof AbstractButton button && button.getMessage().getString().equals(text))
                .map(AbstractButton.class::cast).findFirst().orElse(null);
    }

    private static Button menuButton(Minecraft client) {
        if (!(client.gui.screen() instanceof TitleScreen screen)) {
            return null;
        }
        return Screens.getWidgets(screen).stream()
                .filter(widget -> widget instanceof Button button
                        && button.getMessage().getString().startsWith("模组更新"))
                .map(Button.class::cast).findFirst().orElse(null);
    }

    private void publish(List<Map<String, Object>> entries, boolean signCorrectly) throws Exception {
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("format", 1L);
        manifest.put("release", "0.1.2");
        manifest.put("published", "2026-12-03T00:00:00Z");
        manifest.put("minecraft", "26.2");
        manifest.put("fabricLoader", "0.20.1");
        manifest.put("mods", entries);
        manifest.put("retired", List.of("meridian_old"));
        byte[] body = Json.write(manifest).getBytes(StandardCharsets.UTF_8);
        byte[] signature = sign(body);
        if (!signCorrectly) {
            body = body.clone();
            body[body.length / 2] ^= 1;
        }
        served.put("/index.json", body);
        served.put("/index.json.sig", (Base64.getEncoder().encodeToString(signature) + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    private KeyPair keys;

    private byte[] sign(byte[] body) throws Exception {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate());
        signer.update(body);
        return signer.sign();
    }

    private Map<String, Object> entry(String base, String id, String name, String file, String side, byte[] data,
                                      List<String> changes) {
        served.put("/jars/" + file, data);
        var map = new LinkedHashMap<String, Object>();
        map.put("id", id);
        map.put("name", name);
        map.put("file", file);
        map.put("version", "0.1.0");
        map.put("side", side);
        map.put("sha256", HexFormat.of().formatHex(sha256(data)));
        map.put("size", (long) data.length);
        map.put("url", base + "/jars/" + file);
        map.put("changes", changes);
        return map;
    }

    private static byte[] sha256(byte[] data) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static byte[] jar(String id, String name, String filler) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(fixed("fabric.mod.json"));
            zip.write(("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"version\":\"0.1.0\"}")
                    .getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(fixed("filler.txt"));
            zip.write(filler.getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    /** 固定时间戳：同样内容不论哪一秒打包，SHA-256 都一样。 */
    private static ZipEntry fixed(String name) {
        var entry = new ZipEntry(name);
        entry.setTime(0L);
        return entry;
    }

    private void note(String line) {
        notes.add(line);
        Updater.LOG.info("[clienttest] {}", line);
    }

    private void write(String head) {
        try {
            Files.writeString(REPORT, head + "\n" + String.join("\n", notes) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // 报告写不了时 kz 会判失败。
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            for (Path path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
