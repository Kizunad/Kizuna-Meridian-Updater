package dev.kizuna.meridian.updater;

import com.mojang.brigadier.CommandDispatcher;
import dev.kizuna.meridian.updater.core.Check;
import dev.kizuna.meridian.updater.core.LocalMod;
import dev.kizuna.meridian.updater.core.Reason;
import dev.kizuna.meridian.updater.core.Updater;
import dev.kizuna.meridian.updater.core.UpdaterConfig;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * 专用服务器：启动时查一遍、结果写日志；OP 命令 /kizuna_update check|apply|rollback，apply 也是停服后再换。
 * 子命令都是字面量，Tab 能补全。
 */
final class ServerUpdater {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static Updater updater;

    private ServerUpdater() {
    }

    static void initialize(UpdaterConfig config, Updater instance) {
        updater = instance;
        updater.warnIfSwapRunning();
        if (updater.pending()) {
            updater.launchSwapperOnExit();
        }
        updater.takeUnreported().ifPresent(last -> Updater.LOG.info("模组更新：上一次结果 {}", last));
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            if (config.checkOnStartup()) {
                async(updater::check).thenAccept(ServerUpdater::log);
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) -> {
            if (environment.includeDedicated) {
                register(dispatcher);
            }
        });
    }

    private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("kizuna_update")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("check").executes(context -> check(context.getSource())))
                .then(Commands.literal("apply").executes(context -> apply(context.getSource())))
                .then(Commands.literal("rollback").executes(context -> rollback(context.getSource()))));
    }

    private static int check(CommandSourceStack source) {
        if (!BUSY.compareAndSet(false, true)) {
            source.sendFailure(Texts.key("command.busy"));
            return 0;
        }
        source.sendSuccess(() -> Texts.key("command.checking"), false);
        async(updater::check).whenComplete((check, error) -> {
            BUSY.set(false);
            source.getServer().execute(() -> report(source, check));
        });
        return 1;
    }

    private static int apply(CommandSourceStack source) {
        if (!BUSY.compareAndSet(false, true)) {
            source.sendFailure(Texts.key("command.busy"));
            return 0;
        }
        source.sendSuccess(() -> Texts.key("command.applying"), true);
        async(() -> {
            Check check = updater.check();
            log(check);
            if (check.status() != Check.Status.OK) {
                return describe(check);
            }
            if (check.actionable().isEmpty()) {
                return Texts.key("command.nothing_to_apply");
            }
            Reason failure = updater.download(check, progress -> { });
            if (failure != null) {
                return Texts.key("command.download_failed", Texts.of(failure));
            }
            updater.launchSwapperOnExit();
            return Texts.key("command.ready", check.actionable().size());
        }).whenComplete((line, error) -> {
            BUSY.set(false);
            Component text = error != null ? Texts.key("command.error", Texts.of(Reason.from(error))) : line;
            source.getServer().execute(() -> source.sendSuccess(() -> text, true));
        });
        return 1;
    }

    private static int rollback(CommandSourceStack source) {
        // 和 apply 互斥：apply 下载到一半时排回滚，下完会用更新计划把回滚计划盖掉（失败时则把它删掉）。
        if (!BUSY.compareAndSet(false, true)) {
            source.sendFailure(Texts.key("command.busy"));
            return 0;
        }
        try {
            updater.requestRollback();
            updater.launchSwapperOnExit();
            source.sendSuccess(() -> Texts.key("command.rollback_queued"), true);
            return 1;
        } catch (IOException refused) {
            source.sendFailure(Texts.key("command.rollback_refused", Texts.of(Reason.from(refused))));
            return 0;
        } finally {
            BUSY.set(false);
        }
    }

    private static void report(CommandSourceStack source, Check check) {
        if (check == null) {
            source.sendFailure(Texts.key("command.check_error"));
            return;
        }
        log(check);
        source.sendSuccess(() -> describe(check), false);
        for (Component line : items(check)) {
            source.sendSuccess(() -> line, false);
        }
    }

    private static Component describe(Check check) {
        return switch (check.status()) {
            case OK -> check.actionable().isEmpty()
                    ? Texts.key("command.current", check.manifest().release())
                    : Texts.key("command.summary", check.manifest().release(), check.actionable().size());
            case OFFLINE -> Texts.key("command.offline", Texts.of(check.reason()));
            case NOT_PUBLISHED -> Texts.key("command.not_published", Texts.of(check.reason()));
            case BAD_SIGNATURE -> Texts.key("command.bad_signature");
            case UNUSABLE -> Texts.key("command.unusable", Texts.of(check.reason()));
        };
    }

    /** 每个要处理的模组一行：类别、mod ID、新文件名，有要挪走的旧文件再列出来。 */
    private static List<Component> items(Check check) {
        var lines = new ArrayList<Component>();
        for (var item : check.actionable()) {
            Component kind = Texts.key("kind." + item.kind().name().toLowerCase(Locale.ROOT));
            String target = item.entry() != null ? item.entry().file() : "";
            String removed = String.join(", ", item.remove().stream().map(LocalMod::file).toList());
            if (item.entry() == null) {
                // 下架、重复：没有新文件，只挪走旧的。
                lines.add(Texts.key("command.item_move_away", kind, item.id(), removed));
            } else if (item.remove().isEmpty()) {
                lines.add(Texts.key("command.item", kind, item.id(), target));
            } else {
                lines.add(Texts.key("command.item_replace", kind, item.id(), target, removed));
            }
        }
        return lines;
    }

    private static void log(Check check) {
        if (check == null) {
            return;
        }
        // 专用服务器上 Fabric 会加载各模组的 en_us，日志里是英文；Updater 自己另有中文日志。
        Updater.LOG.info(describe(check).getString());
        Updater.describe(check).forEach(line -> Updater.LOG.info("  {}", line));
    }

    private static <T> CompletableFuture<T> async(java.util.function.Supplier<T> work) {
        return CompletableFuture.supplyAsync(work, runnable -> {
            var thread = new Thread(runnable, "kizuna-updater");
            thread.setDaemon(true);
            thread.start();
        });
    }
}
