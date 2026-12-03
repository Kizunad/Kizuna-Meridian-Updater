package dev.kizuna.meridian.updater.client;

import dev.kizuna.meridian.updater.UpdaterMod;
import dev.kizuna.meridian.updater.core.Check;
import dev.kizuna.meridian.updater.core.Json;
import dev.kizuna.meridian.updater.core.Updater;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;

/**
 * 客户端：进主菜单后台查一次；有要处理的，主菜单右上角放「模组更新（N）」。不自动下载。
 */
public final class UpdaterClient implements ClientModInitializer {
    private static final int BUTTON_WIDTH = 110;
    private static final int BUTTON_HEIGHT = 20;
    private static final int MARGIN = 4;
    private static Updater updater;
    private static volatile Check latest;
    private static CompletableFuture<Check> running;
    private static boolean started;
    /** 本次启动刚报过上一次换文件的结果：主菜单保留入口，好让人回滚。 */
    private static boolean showRollbackEntry;

    @Override
    public void onInitializeClient() {
        var config = UpdaterMod.config();
        updater = UpdaterMod.createUpdater(true, config.manifestUrl());
        if (updater.pending()) {
            // 上次下好了但没换成（比如没正常退出）：这次退出再换。
            updater.launchSwapperOnExit();
        }
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof TitleScreen)) {
                return;
            }
            if (!started) {
                started = true;
                reportLast(client);
                if (config.checkOnStartup()) {
                    recheck();
                }
            }
            addButtonIfNeeded(screen);
            // 查完时人还停在主菜单：下一拍补上按钮。
            ScreenEvents.afterTick(screen).register(UpdaterClient::addButtonIfNeeded);
        });
    }

    /** 后台查一次，5 秒超时；失败静默，只记日志。 */
    public static synchronized CompletableFuture<Check> recheck() {
        if (running != null && !running.isDone()) {
            return running;
        }
        Updater current = updater;
        // 只认最后一次查的结果：换了更新器（测试）后，旧的那次查完不覆盖。
        var future = CompletableFuture.supplyAsync(() -> {
            Check check = current.check();
            synchronized (UpdaterClient.class) {
                if (current == updater) {
                    latest = check;
                }
            }
            return check;
        }, runnable -> {
            var thread = new Thread(runnable, "kizuna-updater-check");
            thread.setDaemon(true);
            thread.start();
        });
        running = future;
        return future;
    }

    public static Updater updater() {
        return updater;
    }

    /** 测试用：换一个指向本地测试服务器、测试密钥、测试 mods/ 的更新器。签名公钥仍不能从配置改。 */
    public static synchronized void useForTesting(Updater testUpdater) {
        updater = testUpdater;
        latest = null;
        running = null;
        started = true;
    }

    public static Check latest() {
        return latest;
    }

    static void setLatest(Check check) {
        latest = check;
    }

    static int count(Check check) {
        return check == null ? 0 : check.actionable().size();
    }

    static Component buttonLabel(Check check) {
        if (check != null && check.status() == Check.Status.BAD_SIGNATURE) {
            return Component.translatable("kizuna_meridian_updater.button.problem");
        }
        int count = count(check);
        return count > 0 ? Component.translatable("kizuna_meridian_updater.button.count", count)
                : Component.translatable("kizuna_meridian_updater.button");
    }

    private static boolean wanted(Check check) {
        boolean problem = check != null && check.status() == Check.Status.BAD_SIGNATURE;
        return count(check) > 0 || problem || showRollbackEntry || updater.pending();
    }

    private static void addButtonIfNeeded(Screen screen) {
        Check check = latest;
        var widgets = Screens.getWidgets(screen);
        Button existing = (Button) widgets.stream()
                .filter(widget -> widget instanceof Button && UpdateEntryMarker.is(widget)).findFirst().orElse(null);
        if (!wanted(check)) {
            if (existing != null) {
                widgets.remove(existing);
            }
            return;
        }
        Component label = buttonLabel(check);
        if (existing != null) {
            existing.setMessage(label);
            return;
        }
        Button button = Button.builder(label, pressed -> Minecraft.getInstance().gui.setScreen(new UpdateScreen(screen)))
                .bounds(screen.width - BUTTON_WIDTH - MARGIN, MARGIN, BUTTON_WIDTH, BUTTON_HEIGHT).build();
        UpdateEntryMarker.mark(button);
        widgets.add(button);
    }

    /** 下次进主菜单报一句上次换文件的结果。 */
    private static void reportLast(Minecraft client) {
        updater.takeUnreported().ifPresent(last -> {
            showRollbackEntry = "applied".equals(last.get("status"));
            SystemToast.add(client.gui.toastManager(), SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                    Component.translatable("kizuna_meridian_updater.title"), resultLine(last));
        });
    }

    static Component resultLine(Map<String, Object> last) {
        String status = Json.optString(last, "status", "");
        int installed = Json.list(last, "installed").size();
        String error = Json.optString(last, "error", "");
        return switch (status) {
            case "applied" -> Component.translatable("kizuna_meridian_updater.result.applied",
                    Json.optString(last, "release", ""), installed);
            case "rolled-back" -> Component.translatable("kizuna_meridian_updater.result.rolled_back");
            case "rollback-failed" -> Component.translatable("kizuna_meridian_updater.result.rollback_failed", error);
            default -> Component.translatable("kizuna_meridian_updater.result.failed", error);
        };
    }
}
