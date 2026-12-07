package dev.kizuna.meridian.updater.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 换文件进程：游戏退出后才换 mods/（Windows 下游戏开着时 JAR 被锁）。
 * 同一个 JAR 里的独立 main，只用 JDK 和本包的类。
 *
 * <pre>java -cp swapper.jar dev.kizuna.meridian.updater.core.Swapper &lt;mods 目录&gt; &lt;游戏进程号&gt;</pre>
 *
 * 更新：旧 JAR 和下架的挪进 backup/&lt;时间&gt;/，新的从 staging/ 放进 mods/。
 * 回滚：把上一次放进来的挪进 trash/&lt;时间&gt;/，备份里的挪回 mods/。
 * 每一步记账，中途失败按相反顺序全部换回（换回也重试，Windows 文件锁）；实在换不回的写 partial，留着回滚的路。结果写 last.json。
 *
 * <p>从启动到换完一直锁着 swap.lock。staging 先核好再等游戏退出：游戏一退就只剩挪文件，
 * 玩家马上重开游戏时撞上换到一半的窗口尽量短。
 */
public final class Swapper {
    public static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final Duration WAIT_FOR_GAME = Duration.ofMinutes(10);
    /** Windows 上进程退出后文件锁偶尔还要一会儿才放，每一步挪文件重试这么久。 */
    private static final Duration MOVE_RETRY = Duration.ofSeconds(20);
    private static final int KEEP_BACKUPS = 3;
    /** 这两种上一次结果都能回滚：成功的更新、换回没换完的更新。 */
    public static final Set<String> ROLLBACK_FROM = Set.of("applied", "partial");
    private final UpdateDirs dirs;
    private final Duration moveRetry;
    private final Mover mover;
    private final Deque<Path[]> done = new ArrayDeque<>();
    /** 换回时挪不回去的步骤（按记账的先后顺序）。 */
    private final List<Path[]> stuck = new ArrayList<>();
    /** precheck 已核过 staging：游戏退出后不再算一遍 SHA-256，只核在不在、大小对不对。 */
    private boolean stagingVerified;

    /** 挪一个文件；测试用它模拟 Windows 上被占用的文件。 */
    interface Mover {
        void move(Path from, Path to, CopyOption... options) throws IOException;
    }

    public Swapper(UpdateDirs dirs, Duration moveRetry) {
        this(dirs, moveRetry, (from, to, options) -> Files.move(from, to, options));
    }

    Swapper(UpdateDirs dirs, Duration moveRetry, Mover mover) {
        this.dirs = dirs;
        this.moveRetry = moveRetry;
        this.mover = mover;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("用法：Swapper <mods 目录> <游戏进程号>");
            System.exit(2);
        }
        var dirs = new UpdateDirs(Path.of(args[0]).toAbsolutePath().normalize());
        long pid = Long.parseLong(args[1]);
        Files.createDirectories(dirs.root());
        try (FileChannel channel = FileChannel.open(dirs.swapLock(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock == null) {
                log("另一个换文件进程正在跑，这次不换");
                System.exit(1);
            }
            var swapper = new Swapper(dirs, MOVE_RETRY);
            Map<String, Object> early = swapper.precheck();
            if (early != null) {
                log("结果：" + early.get("status") + " " + Json.optString(early, "error", ""));
                return;
            }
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
            Map<String, Object> result = swapper.run();
            log("结果：" + result.get("status") + " " + Json.optString(result, "error", ""));
        }
    }

    private static void log(String line) {
        System.out.println(Instant.now() + " " + line);
    }

    /**
     * 等游戏退出之前先核 staging：对不上当场写 failed、清掉计划，返回结果；都对（或不是更新计划）返回 null。
     */
    Map<String, Object> precheck() throws IOException {
        if (!Files.isRegularFile(dirs.pending())) {
            return null;
        }
        Map<String, Object> plan;
        try {
            plan = Json.object(Files.readString(dirs.pending(), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException broken) {
            return null;
        }
        if (!"update".equals(Json.optString(plan, "kind", ""))) {
            return null;
        }
        try {
            verifyStaging(plan, true);
        } catch (IOException | RuntimeException failure) {
            Map<String, Object> result = result("failed", failure.getMessage() + "；mods/ 没动", Reason.from(failure));
            result.put("untouched", true);
            result.put("kind", "update");
            result.put("release", Json.optString(plan, "release", ""));
            result.put("installed", List.of());
            result.put("removed", List.of());
            return finish(result, true);
        }
        stagingVerified = true;
        return null;
    }

    /** 核 staging 里每个要放进来的文件；full 时算 SHA-256，否则只核在不在、字节数。 */
    private List<Map<String, Object>> verifyStaging(Map<String, Object> plan, boolean full) throws IOException {
        var installs = new ArrayList<Map<String, Object>>();
        for (Object item : Json.list(plan, "install")) {
            var install = Json.asObject(item, "install 的一项");
            String file = safeName(Json.string(install, "file"));
            Path staged = dirs.staging().resolve(file);
            if (!Files.isRegularFile(staged) || Files.size(staged) != Json.number(install, "size")
                    || (full && !LocalMod.sha256(staged).equals(Json.string(install, "sha256")))) {
                throw new Reason.Failure(Reason.of("swap.staging_mismatch", file));
            }
            installs.add(install);
        }
        return installs;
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
            return finish(untouched(result("failed", "pending.json 读不出：" + broken.getMessage(), Reason.of("swap.plan_unreadable"))), true);
        }
        String kind = Json.optString(plan, "kind", "");
        return switch (kind) {
            case "update" -> update(plan);
            case "rollback" -> rollback();
            default -> finish(untouched(result("failed", "不认识的计划 " + kind, Reason.of("swap.plan_unknown", kind))), true);
        };
    }

    private Map<String, Object> update(Map<String, Object> plan) throws IOException {
        String stamp = STAMP.format(Instant.now());
        Path backup = unique(dirs.backups().resolve(stamp));
        var installed = new ArrayList<String>();
        var removed = new ArrayList<String>();
        Map<String, Object> result = result("applied", null, null);
        result.put("kind", "update");
        result.put("release", Json.optString(plan, "release", ""));
        result.put("backup", dirs.root().relativize(backup).toString().replace('\\', '/'));
        try {
            // 动手前再核一遍下好的文件：从下载到退出之间可能隔了很久（precheck 核过的这里只核大小）。
            var installs = verifyStaging(plan, !stagingVerified);
            Files.createDirectories(backup);
            for (Object item : Json.list(plan, "remove")) {
                String file = localName(String.valueOf(item));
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
            installed.clear();
            removed.clear();
            if (undo.isEmpty()) {
                result.put("status", "failed");
                result.put("error", failure.getMessage() + "；已全部换回");
                result.put("reason", Reason.from(failure).toJson());
                deleteTree(backup);
            } else {
                // 换不回：照实记下现在 mods/ 里哪些是新放进来的、哪些旧的还在备份里，回滚照这份记录换回更新前。
                for (Path[] step : stuck) {
                    if (step[0].getParent().equals(dirs.staging())) {
                        installed.add(step[1].getFileName().toString());
                    } else if (step[1].getParent().equals(backup)) {
                        removed.add(step[0].getFileName().toString());
                    }
                }
                result.put("status", "partial");
                result.put("error", failure.getMessage() + "；换回时出错：" + undo + "；可以在清单页回滚到更新前");
                result.put("reason", Reason.from(failure).toJson());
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
            return finish(result("rollback-failed", "没有上一次更新的记录", Reason.of("rollback.no_record")), true);
        }
        if (!ROLLBACK_FROM.contains(String.valueOf(last.get("status"))) || !(last.get("backup") instanceof String backupName)) {
            return finish(result("rollback-failed", "上一次不是成功的更新，没东西可回滚", Reason.of("rollback.not_update")), true);
        }
        Path backup = dirs.root().resolve(backupName).normalize();
        if (!backup.startsWith(dirs.backups()) || !Files.isDirectory(backup)) {
            return finish(result("rollback-failed", "备份目录不在了：" + backupName, Reason.of("rollback.backup_missing", backupName)), true);
        }
        Path trash = unique(dirs.trash().resolve(STAMP.format(Instant.now())));
        Map<String, Object> result = result("rolled-back", null, null);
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
                String file = localName(String.valueOf(item));
                Path target = dirs.mods().resolve(file);
                if (Files.exists(target)) {
                    throw new Reason.Failure(Reason.of("rollback.target_exists", file));
                }
                move(backup.resolve(file), target);
            }
        } catch (IOException | RuntimeException failure) {
            String undo = undo();
            result.put("status", "rollback-failed");
            result.put("error", failure.getMessage() + (undo.isEmpty() ? "；已全部换回" : "；换回时出错：" + undo));
            result.put("reason", Reason.from(failure).toJson());
            if (!undo.isEmpty()) {
                // 回滚挪了一半又换不回：mods/ 新旧混着，不能再说「没动」。
                result.put("stuck", true);
            }
            if (undo.isEmpty()) {
                deleteTree(trash);
            }
            return finish(result, true);
        }
        deleteTree(backup);
        return finish(result, true);
    }

    /** error 是写进日志的说明；reason 是玩家看的那句（语言键加参数），游戏读 last.json 时按它翻译。 */
    private Map<String, Object> result(String status, String error, Reason reason) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", status);
        result.put("time", Instant.now().toString());
        if (error != null) {
            result.put("error", error);
        }
        if (reason != null) {
            result.put("reason", reason.toJson());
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
        moveRetrying(from, to);
        done.push(new Path[]{from, to});
    }

    private void moveRetrying(Path from, Path to) throws IOException {
        long sleep = Math.clamp(moveRetry.toMillis() / 4, 1, 500);
        long deadline = System.nanoTime() + moveRetry.toNanos();
        while (true) {
            try {
                try {
                    mover.move(from, to, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException crossDevice) {
                    mover.move(from, to);
                }
                return;
            } catch (IOException busy) {
                if (System.nanoTime() > deadline || !Files.exists(from) || Files.exists(to)) {
                    throw new Reason.Failure(Reason.of("swap.move_blocked", from.getFileName(), busy), busy);
                }
                try {
                    Thread.sleep(sleep);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw busy;
                }
            }
        }
    }

    /** 按相反顺序把记过账的挪回去（同样重试）；返回出错说明，空串表示全换回了。挪不回的步骤记进 stuck。 */
    private String undo() {
        var problems = new ArrayList<String>();
        stuck.clear();
        while (!done.isEmpty()) {
            Path[] step = done.pop();
            try {
                moveRetrying(step[1], step[0]);
            } catch (IOException failure) {
                problems.add(step[1].getFileName() + "：" + failure);
                stuck.addFirst(step);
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

    /**
     * 本机 mods/ 里的文件名：Fabric 只读一层，所以只要求是一层的 .jar 文件名（可以有空格、括号、中文），
     * 挡掉路径分隔、盘符、. 和 ..。清单给的名字仍用更严的 safeName。
     */
    public static String localName(String file) {
        if (file == null || file.isEmpty() || file.length() > 255 || !file.endsWith(".jar")
                || file.indexOf('/') >= 0 || file.indexOf('\\') >= 0 || file.indexOf(':') >= 0 || file.indexOf('\0') >= 0
                || file.equals(".") || file.equals("..")) {
            throw new Reason.Invalid(Reason.of("swap.bad_name", file));
        }
        return file;
    }

    static String safeName(String file) {
        if (!ManifestEntry.FILE_NAME.matcher(file).matches()) {
            throw new Reason.Invalid(Reason.of("swap.bad_name", file));
        }
        return file;
    }

    /** 换文件前就没成：mods/ 一个文件都没动过。 */
    private static Map<String, Object> untouched(Map<String, Object> result) {
        result.put("untouched", true);
        return result;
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
