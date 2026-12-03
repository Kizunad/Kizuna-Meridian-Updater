package dev.kizuna.meridian.updater.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 换文件进程：游戏退出后才换 mods/（Windows 下游戏开着时 JAR 被锁）。
 * 同一个 JAR 里的独立 main，只用 JDK 和本包的类。
 *
 * <pre>java -cp swapper.jar dev.kizuna.meridian.updater.core.Swapper &lt;mods 目录&gt; &lt;游戏进程号&gt;</pre>
 *
 * 更新：旧 JAR 和下架的挪进 backup/&lt;时间&gt;/，新的从 staging/ 放进 mods/。
 * 回滚：把上一次放进来的挪进 trash/&lt;时间&gt;/，备份里的挪回 mods/。
 * 每一步记账，中途失败按相反顺序全部换回，不留半新半旧的 mods/。结果写 last.json。
 */
public final class Swapper {
    public static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final Duration WAIT_FOR_GAME = Duration.ofMinutes(10);
    /** Windows 上进程退出后文件锁偶尔还要一会儿才放，每一步挪文件重试这么久。 */
    private static final Duration MOVE_RETRY = Duration.ofSeconds(20);
    private static final int KEEP_BACKUPS = 3;
    private final UpdateDirs dirs;
    private final Duration moveRetry;
    private final Deque<Path[]> done = new ArrayDeque<>();

    public Swapper(UpdateDirs dirs, Duration moveRetry) {
        this.dirs = dirs;
        this.moveRetry = moveRetry;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("用法：Swapper <mods 目录> <游戏进程号>");
            System.exit(2);
        }
        var dirs = new UpdateDirs(Path.of(args[0]).toAbsolutePath());
        long pid = Long.parseLong(args[1]);
        log("等游戏进程 " + pid + " 退出");
        var game = ProcessHandle.of(pid);
        if (game.isPresent()) {
            try {
                game.get().onExit().get(WAIT_FOR_GAME.toSeconds(), TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException stillRunning) {
                log("游戏进程 " + WAIT_FOR_GAME.toMinutes() + " 分钟还没退，这次不换，留到下次退出");
                System.exit(1);
            }
        }
        Map<String, Object> result = new Swapper(dirs, MOVE_RETRY).run();
        log("结果：" + result.get("status") + " " + Json.optString(result, "error", ""));
    }

    private static void log(String line) {
        System.out.println(Instant.now() + " " + line);
    }

    /** 读 pending.json 照做，写 last.json，返回写进去的结果。没有 pending.json 时什么都不做。 */
    public Map<String, Object> run() throws IOException {
        if (!Files.isRegularFile(dirs.pending())) {
            return Map.of("status", "nothing");
        }
        Map<String, Object> plan;
        try {
            plan = Json.object(Files.readString(dirs.pending(), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException broken) {
            return finish(result("failed", "pending.json 读不出：" + broken.getMessage()), true);
        }
        String kind = Json.optString(plan, "kind", "");
        return switch (kind) {
            case "update" -> update(plan);
            case "rollback" -> rollback();
            default -> finish(result("failed", "不认识的计划 " + kind), true);
        };
    }

    private Map<String, Object> update(Map<String, Object> plan) throws IOException {
        String stamp = STAMP.format(Instant.now());
        Path backup = unique(dirs.backups().resolve(stamp));
        var installed = new ArrayList<String>();
        var removed = new ArrayList<String>();
        Map<String, Object> result = result("applied", null);
        result.put("kind", "update");
        result.put("release", Json.optString(plan, "release", ""));
        result.put("backup", dirs.root().relativize(backup).toString().replace('\\', '/'));
        try {
            // 动手前再核一遍下好的文件：从下载到退出之间可能隔了很久。
            var installs = new ArrayList<Map<String, Object>>();
            for (Object item : Json.list(plan, "install")) {
                var install = Json.asObject(item, "install 的一项");
                String file = safeName(Json.string(install, "file"));
                Path staged = dirs.staging().resolve(file);
                if (!Files.isRegularFile(staged) || Files.size(staged) != Json.number(install, "size")
                        || !LocalMod.sha256(staged).equals(Json.string(install, "sha256"))) {
                    throw new IOException("staging 里的 " + file + " 和计划对不上");
                }
                installs.add(install);
            }
            Files.createDirectories(backup);
            for (Object item : Json.list(plan, "remove")) {
                String file = safeName(String.valueOf(item));
                Path current = dirs.mods().resolve(file);
                if (Files.exists(current)) {
                    move(current, backup.resolve(file));
                    removed.add(file);
                }
            }
            for (var install : installs) {
                String file = Json.string(install, "file");
                Path target = dirs.mods().resolve(file);
                if (Files.exists(target)) {
                    // 计划外同名文件也先进备份，不覆盖。
                    move(target, backup.resolve(file));
                    removed.add(file);
                }
                move(dirs.staging().resolve(file), target);
                installed.add(file);
            }
        } catch (IOException | RuntimeException failure) {
            String undo = undo();
            result.put("status", "failed");
            result.put("error", failure.getMessage() + (undo.isEmpty() ? "；已全部换回" : "；换回时出错：" + undo));
            installed.clear();
            removed.clear();
            if (undo.isEmpty()) {
                deleteTree(backup);
            }
        }
        result.put("installed", installed);
        result.put("removed", removed);
        if ("applied".equals(result.get("status"))) {
            pruneBackups();
        }
        return finish(result, true);
    }

    private Map<String, Object> rollback() throws IOException {
        Map<String, Object> last;
        try {
            last = Json.object(Files.readString(dirs.last(), StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException missing) {
            return finish(result("rollback-failed", "没有上一次更新的记录"), true);
        }
        if (!"applied".equals(last.get("status")) || !(last.get("backup") instanceof String backupName)) {
            return finish(result("rollback-failed", "上一次不是成功的更新，没东西可回滚"), true);
        }
        Path backup = dirs.root().resolve(backupName).normalize();
        if (!backup.startsWith(dirs.backups()) || !Files.isDirectory(backup)) {
            return finish(result("rollback-failed", "备份目录不在了：" + backupName), true);
        }
        Path trash = unique(dirs.trash().resolve(STAMP.format(Instant.now())));
        Map<String, Object> result = result("rolled-back", null);
        result.put("kind", "rollback");
        result.put("release", Json.optString(last, "release", ""));
        result.put("undid", last.get("installed"));
        try {
            Files.createDirectories(trash);
            for (Object item : Json.list(last, "installed")) {
                String file = safeName(String.valueOf(item));
                Path current = dirs.mods().resolve(file);
                if (Files.exists(current)) {
                    move(current, trash.resolve(file));
                }
            }
            for (Object item : Json.list(last, "removed")) {
                String file = safeName(String.valueOf(item));
                Path target = dirs.mods().resolve(file);
                if (Files.exists(target)) {
                    throw new IOException("mods/ 里已经有 " + file + "，不覆盖");
                }
                move(backup.resolve(file), target);
            }
        } catch (IOException | RuntimeException failure) {
            String undo = undo();
            result.put("status", "rollback-failed");
            result.put("error", failure.getMessage() + (undo.isEmpty() ? "；已全部换回" : "；换回时出错：" + undo));
            if (undo.isEmpty()) {
                deleteTree(trash);
            }
            return finish(result, true);
        }
        deleteTree(backup);
        return finish(result, true);
    }

    private Map<String, Object> result(String status, String error) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", status);
        result.put("time", Instant.now().toString());
        if (error != null) {
            result.put("error", error);
        }
        result.put("reported", false);
        return result;
    }

    private Map<String, Object> finish(Map<String, Object> result, boolean clearPlan) throws IOException {
        Files.createDirectories(dirs.root());
        Path temporary = dirs.root().resolve("last.json.tmp");
        Files.writeString(temporary, Json.write(result), StandardCharsets.UTF_8);
        Files.move(temporary, dirs.last(), StandardCopyOption.REPLACE_EXISTING);
        if (clearPlan) {
            Files.deleteIfExists(dirs.pending());
            try {
                deleteTree(dirs.staging());
            } catch (IOException leftover) {
                // staging 删不掉不影响结果，下次下载前会再清。
            }
        }
        return result;
    }

    /** 挪一个文件并记账；被占用时重试一会儿（Windows 文件锁）。 */
    private void move(Path from, Path to) throws IOException {
        long deadline = System.nanoTime() + moveRetry.toNanos();
        while (true) {
            try {
                try {
                    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException crossDevice) {
                    Files.move(from, to);
                }
                done.push(new Path[]{from, to});
                return;
            } catch (IOException busy) {
                if (System.nanoTime() > deadline || !Files.exists(from) || Files.exists(to)) {
                    throw new IOException("挪不动 " + from.getFileName() + "：" + busy, busy);
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw busy;
                }
            }
        }
    }

    /** 按相反顺序把记过账的挪回去；返回出错说明，空串表示全换回了。 */
    private String undo() {
        var problems = new ArrayList<String>();
        while (!done.isEmpty()) {
            Path[] step = done.pop();
            try {
                Files.move(step[1], step[0]);
            } catch (IOException failure) {
                problems.add(step[1].getFileName() + "：" + failure);
            }
        }
        return String.join("；", problems);
    }

    private void pruneBackups() throws IOException {
        if (!Files.isDirectory(dirs.backups())) {
            return;
        }
        List<Path> all;
        try (var stream = Files.list(dirs.backups())) {
            all = stream.filter(Files::isDirectory).sorted(Comparator.comparing(Path::toString).reversed()).toList();
        }
        for (Path old : all.subList(Math.min(KEEP_BACKUPS, all.size()), all.size())) {
            deleteTree(old);
        }
    }

    private static Path unique(Path base) {
        Path candidate = base;
        for (int i = 1; Files.exists(candidate); i++) {
            candidate = base.resolveSibling(base.getFileName() + "-" + i);
        }
        return candidate;
    }

    static String safeName(String file) {
        if (!ManifestEntry.FILE_NAME.matcher(file).matches()) {
            throw new IllegalArgumentException("文件名不合法：" + file);
        }
        return file;
    }

    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
