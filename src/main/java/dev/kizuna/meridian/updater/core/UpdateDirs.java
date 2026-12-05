package dev.kizuna.meridian.updater.core;

import java.nio.file.Path;

/** mods/.kizuna-update/ 下的固定位置。Fabric 只读 mods/ 一层，这里面的 JAR 不会被加载。 */
public record UpdateDirs(Path mods) {
    public Path root() {
        return mods.resolve(".kizuna-update");
    }

    public Path staging() {
        return root().resolve("staging");
    }

    public Path backups() {
        return root().resolve("backup");
    }

    public Path trash() {
        return root().resolve("trash");
    }

    /** 下好、核过的待换计划；有它才在退出时拉起换文件进程。 */
    public Path pending() {
        return root().resolve("pending.json");
    }

    /** 上一次换文件或回滚的结果。 */
    public Path last() {
        return root().resolve("last.json");
    }

    /** 见过的最新清单发布时间，挡住拿旧清单回放降级。 */
    public Path state() {
        return root().resolve("state.json");
    }

    /** 换文件进程从启动到换完一直锁着它；锁着时别的进程不动 staging/、pending.json。 */
    public Path swapLock() {
        return root().resolve("swap.lock");
    }

    public Path swapLog() {
        return root().resolve("swap.log");
    }

    /** 换文件进程从这份拷贝启动，免得锁住或换掉 mods/ 里自己那个 JAR。 */
    public Path swapperJar() {
        return root().resolve("swapper.jar");
    }
}
