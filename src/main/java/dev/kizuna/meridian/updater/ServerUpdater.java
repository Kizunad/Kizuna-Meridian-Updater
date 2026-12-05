package dev.kizuna.meridian.updater;

import com.mojang.brigadier.CommandDispatcher;
import dev.kizuna.meridian.updater.core.Check;
import dev.kizuna.meridian.updater.core.Updater;
import dev.kizuna.meridian.updater.core.UpdaterConfig;
import java.io.IOException;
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
            source.sendFailure(Component.literal("模组更新：上一条命令还在跑"));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("模组更新：正在拉清单……"), false);
        async(updater::check).whenComplete((check, error) -> {
            BUSY.set(false);
            source.getServer().execute(() -> report(source, check));
        });
        return 1;
    }

    private static int apply(CommandSourceStack source) {
        if (!BUSY.compareAndSet(false, true)) {
            source.sendFailure(Component.literal("模组更新：上一条命令还在跑"));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("模组更新：拉清单并下载……"), true);
        async(() -> {
            Check check = updater.check();
            log(check);
            if (check.status() != Check.Status.OK) {
                return describe(check);
            }
            if (check.actionable().isEmpty()) {
                return "模组更新：都是最新，不用换";
            }
            String failure = updater.download(check, progress -> { });
            if (failure != null) {
                return "模组更新：下载作废，mods/ 没动：" + failure;
            }
            updater.launchSwapperOnExit();
            return "模组更新：" + check.actionable().size() + " 项已下好并核过，停服后换（/stop）";
        }).whenComplete((line, error) -> {
            BUSY.set(false);
            String text = error != null ? "模组更新：出错 " + error : line;
            source.getServer().execute(() -> source.sendSuccess(() -> Component.literal(text), true));
        });
        return 1;
    }

    private static int rollback(CommandSourceStack source) {
        // 和 apply 互斥：apply 下载到一半时排回滚，下完会用更新计划把回滚计划盖掉（失败时则把它删掉）。
        if (!BUSY.compareAndSet(false, true)) {
            source.sendFailure(Component.literal("模组更新：上一条命令还在跑"));
            return 0;
        }
        try {
            updater.requestRollback();
            updater.launchSwapperOnExit();
            source.sendSuccess(() -> Component.literal("模组更新：已排回滚，停服后换回上一次更新前的模组"), true);
            return 1;
        } catch (IOException refused) {
            source.sendFailure(Component.literal("模组更新：" + refused.getMessage()));
            return 0;
        } finally {
            BUSY.set(false);
        }
    }

    private static void report(CommandSourceStack source, Check check) {
        if (check == null) {
            source.sendFailure(Component.literal("模组更新：检查出错，见日志"));
            return;
        }
        log(check);
        source.sendSuccess(() -> Component.literal(describe(check)), false);
        for (String line : Updater.describe(check)) {
            source.sendSuccess(() -> Component.literal("  " + line), false);
        }
    }

    private static String describe(Check check) {
        return switch (check.status()) {
            case OK -> check.actionable().isEmpty()
                    ? "模组更新：清单 " + check.manifest().release() + "，都是最新"
                    : "模组更新：清单 " + check.manifest().release() + "，" + check.actionable().size()
                            + " 项要处理，/kizuna_update apply 下载，停服后换";
            case OFFLINE -> "模组更新：拉不到清单（" + check.message() + "）";
            case BAD_SIGNATURE -> "模组更新：清单签名不对，没有更新";
            case UNUSABLE -> "模组更新：" + check.message();
        };
    }

    private static void log(Check check) {
        if (check == null) {
            return;
        }
        Updater.LOG.info(describe(check));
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
