package dev.kizuna.meridian.updater.core;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 查、下、排换文件、回滚的总入口，客户端和专用服务器共用；不碰 Minecraft 的类，单测直接用。
 */
public final class Updater {
    public static final Logger LOG = LoggerFactory.getLogger("kizuna_meridian_updater");
    private static final Duration MANIFEST_TIMEOUT = Duration.ofSeconds(5);
    /** JAR：等响应头、以及正文多久没来字节算卡住（不是整份的总时限，慢网也能下完）。 */
    private static final Duration JAR_TIMEOUT = Duration.ofSeconds(60);
    /** 清单签名对不上时隔这么久重拉一次：发版时清单和签名不是同一刻换上去的。 */
    private static final Duration SIGNATURE_RETRY = Duration.ofSeconds(2);
    private static final long MANIFEST_LIMIT = 4L * 1024 * 1024;
    private final UpdateDirs dirs;
    private final URI manifestUri;
    private final PublicKey key;
    private final boolean client;
    private final String minecraft;
    private final AtomicBoolean downloading = new AtomicBoolean();
    private volatile Progress downloadProgress;
    private volatile Reason lastDownloadFailure;

    public Updater(Path mods, String manifestUrl, PublicKey key, boolean client, String minecraft) {
        this.dirs = new UpdateDirs(mods.toAbsolutePath().normalize());
        this.manifestUri = URI.create(manifestUrl);
        this.key = key;
        this.client = client;
        this.minecraft = minecraft;
    }

    public UpdateDirs dirs() {
        return dirs;
    }

    /** 拉清单、验签、扫 mods/、逐个比。连不上返回 OFFLINE、服务器上没有清单返回 NOT_PUBLISHED，不抛。 */
    public Check check() {
        Manifest manifest = null;
        for (int attempt = 1; manifest == null; attempt++) {
            byte[] body;
            String signature;
            try {
                var fetcher = new Fetcher(manifestUri);
                body = fetcher.get(manifestUri, MANIFEST_LIMIT, MANIFEST_TIMEOUT);
                signature = new String(fetcher.get(URI.create(manifestUri + ".sig"), 1024, MANIFEST_TIMEOUT),
                        StandardCharsets.US_ASCII);
            } catch (IOException | RuntimeException offline) {
                Reason reason = Reason.from(offline);
                LOG.info("模组更新：拉不到清单（{}），这次不查", offline.toString());
                return Check.failed(notFound(reason) ? Check.Status.NOT_PUBLISHED : Check.Status.OFFLINE, reason);
            }
            try {
                manifest = Manifest.verifyAndParse(body, signature, key);
            } catch (Manifest.BadSignature bad) {
                if (attempt == 1) {
                    // 发版时清单、签名先后换上去，或者两次请求之间 latest 正好换了版：隔一会儿整对重拉一次。
                    LOG.info("模组更新：{}，{} 秒后重拉一次", bad.getMessage(), SIGNATURE_RETRY.toSeconds());
                    if (!pause(SIGNATURE_RETRY)) {
                        return Check.failed(Check.Status.OFFLINE, Reason.of("check.interrupted"));
                    }
                    continue;
                }
                LOG.warn("模组更新：{}，不更新", bad.getMessage());
                return Check.failed(Check.Status.BAD_SIGNATURE, Reason.of("bad_signature"));
            } catch (IllegalArgumentException invalid) {
                LOG.warn("模组更新：清单签名对但内容不能用：{}", invalid.getMessage());
                // 解析报错是给开发看的，只进日志；玩家那里只说清单内容不能用。
                return Check.failed(Check.Status.UNUSABLE, Reason.of("check.unusable_content"));
            }
        }
        if (minecraft != null && !minecraft.equals(manifest.minecraft())) {
            LOG.info("模组更新：清单是 Minecraft {} 的，本机是 {}，不更新", manifest.minecraft(), minecraft);
            return Check.failed(Check.Status.UNUSABLE, Reason.of("check.wrong_minecraft", manifest.minecraft(), minecraft));
        }
        String newest = newestSeen();
        if (newest != null && manifest.published().compareTo(newest) < 0) {
            LOG.warn("模组更新：清单发布时间 {} 比见过的 {} 旧，当作回放，不用", manifest.published(), newest);
            return Check.failed(Check.Status.UNUSABLE, Reason.of("check.older_manifest"));
        }
        remember(manifest.published());
        try {
            Check result = Check.classify(manifest, LocalMod.scan(dirs.mods()), client);
            LOG.info("模组更新：清单 {}，{} 项要处理（{}）", manifest.release(), result.actionable().size(), summary(result));
            return result;
        } catch (IOException unreadable) {
            LOG.warn("模组更新：读不了 mods/：{}", unreadable.toString());
            return Check.failed(Check.Status.UNUSABLE, Reason.of("check.mods_unreadable", unreadable));
        }
    }

    private static boolean notFound(Reason reason) {
        return reason.key().equals("fetch.http_status") && reason.args().getFirst().equals("404");
    }

    private static boolean pause(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static String summary(Check check) {
        var counts = new LinkedHashMap<Check.Kind, Integer>();
        for (var item : check.items()) {
            counts.merge(item.kind(), 1, Integer::sum);
        }
        return counts.toString();
    }

    /** 下载进度：已下字节、总字节、正在下的文件。 */
    public record Progress(long done, long total, String file) {
    }

    /**
     * 把要更新、新增的下到 staging/，逐个核 SHA-256 和字节数；有一个不对就整批作废，不动 mods/。
     * 都对了写 pending.json，返回 null；失败返回原因。
     */
    public Reason download(Check check, Consumer<Progress> progress) {
        if (check.status() != Check.Status.OK || check.actionable().isEmpty()) {
            return Reason.of("download.nothing");
        }
        // 同一时间只许一次下载：清单页关了再开、服务器命令连发，都不能两个线程同时清、写 staging/。
        if (!downloading.compareAndSet(false, true)) {
            return Reason.of("download.busy");
        }
        try {
            if (swapRunning()) {
                lastDownloadFailure = Reason.of("download.swap_running");
                return lastDownloadFailure;
            }
            downloadProgress = new Progress(0, check.downloadSize(), "");
            lastDownloadFailure = null;
            Reason failure = downloadOnce(check, value -> {
                downloadProgress = value;
                progress.accept(value);
            });
            lastDownloadFailure = failure;
            return failure;
        } finally {
            downloading.set(false);
        }
    }

    /** 正在下载（任何线程发起的）。清单页关了再开时据此接着显示进度。 */
    public boolean downloading() {
        return downloading.get();
    }

    public Progress downloadProgress() {
        return downloadProgress;
    }

    /** 上一次下载失败的原因；成功或还没下过为 null。 */
    public Reason lastDownloadFailure() {
        return lastDownloadFailure;
    }

    private Reason downloadOnce(Check check, Consumer<Progress> progress) {
        try {
            Swapper.deleteTree(dirs.staging());
            Files.deleteIfExists(dirs.pending());
            Files.createDirectories(dirs.staging());
            var fetcher = new Fetcher(manifestUri);
            long total = check.downloadSize();
            long[] before = {0};
            var installs = new ArrayList<Map<String, Object>>();
            var removes = new ArrayList<String>();
            for (var item : check.actionable()) {
                for (LocalMod mod : item.remove()) {
                    // 本机文件名不按清单规则核（浏览器存的「x (1).jar」也得能挪走），只挡挪出 mods/ 一层。
                    removes.add(Swapper.localName(mod.file()));
                }
                if (item.downloadSize() == 0) {
                    continue;
                }
                ManifestEntry entry = item.entry();
                Path target = dirs.staging().resolve(entry.file());
                String sha = fetcher.download(URI.create(entry.url()), entry.size(), JAR_TIMEOUT, target,
                        bytes -> progress.accept(new Progress(before[0] + bytes, total, entry.file())));
                long size = Files.size(target);
                if (size != entry.size() || !sha.equals(entry.sha256())) {
                    throw new Reason.Failure(Reason.of("download.fingerprint", entry.file(), size, entry.size()));
                }
                before[0] += size;
                var install = new LinkedHashMap<String, Object>();
                install.put("file", entry.file());
                install.put("id", entry.id());
                install.put("sha256", entry.sha256());
                install.put("size", entry.size());
                installs.add(install);
            }
            var plan = new LinkedHashMap<String, Object>();
            plan.put("kind", "update");
            plan.put("release", check.manifest().release());
            plan.put("created", Instant.now().toString());
            plan.put("install", installs);
            plan.put("remove", removes);
            writeAtomically(dirs.pending(), Json.write(plan));
            LOG.info("模组更新：{} 个文件下好并核过，退出后换，{} 个旧文件进备份", installs.size(), removes.size());
            return null;
        } catch (IOException | RuntimeException failure) {
            LOG.warn("模组更新：下载作废，mods/ 没动：{}", failure.toString());
            try {
                Swapper.deleteTree(dirs.staging());
                Files.deleteIfExists(dirs.pending());
            } catch (IOException ignored) {
                // 下次下载前还会再清一次。
            }
            return Reason.from(failure);
        }
    }

    public boolean pending() {
        return Files.isRegularFile(dirs.pending());
    }

    /** 取消还没换的计划（清单页「稍后」不取消；这里给命令和测试用）。 */
    public void cancelPending() throws IOException {
        Files.deleteIfExists(dirs.pending());
        Swapper.deleteTree(dirs.staging());
    }

    /** 上一次换文件或回滚的结果。 */
    public Optional<Map<String, Object>> last() {
        try {
            return Optional.of(Json.object(Files.readString(dirs.last(), StandardCharsets.UTF_8)));
        } catch (IOException | IllegalArgumentException missing) {
            return Optional.empty();
        }
    }

    /** 主菜单报过一次就不再报。 */
    public Optional<Map<String, Object>> takeUnreported() {
        var last = last();
        if (last.isEmpty() || Json.optBoolean(last.get(), "reported", true)) {
            return Optional.empty();
        }
        var marked = new LinkedHashMap<>(last.get());
        marked.put("reported", true);
        try {
            writeAtomically(dirs.last(), Json.write(marked));
        } catch (IOException unwritable) {
            LOG.warn("模组更新：写不了 last.json：{}", unwritable.toString());
        }
        return last;
    }

    public boolean canRollback() {
        var last = last();
        return last.isPresent() && Swapper.ROLLBACK_FROM.contains(String.valueOf(last.get().get("status")))
                && last.get().get("backup") instanceof String backup && Files.isDirectory(dirs.root().resolve(backup));
    }

    /** 排一次回滚，退出后由换文件进程做。 */
    public void requestRollback() throws IOException {
        if (downloading()) {
            throw new Reason.Failure(Reason.of("rollback.downloading"));
        }
        if (swapRunning()) {
            throw new Reason.Failure(Reason.of("rollback.swap_running"));
        }
        if (!canRollback()) {
            throw new Reason.Failure(Reason.of("rollback.nothing"));
        }
        Swapper.deleteTree(dirs.staging());
        var plan = new LinkedHashMap<String, Object>();
        plan.put("kind", "rollback");
        plan.put("created", Instant.now().toString());
        writeAtomically(dirs.pending(), Json.write(plan));
    }

    /**
     * 换文件进程正在跑（它从启动到换完一直锁着 swap.lock）。这时 staging/ 和 pending.json 归它，下载、排回滚都要等；
     * 游戏启动时碰上，说明这次读到的 mods/ 可能新旧混着。
     */
    public boolean swapRunning() {
        Path lock = dirs.swapLock();
        if (!Files.exists(lock)) {
            return false;
        }
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            FileLock held = channel.tryLock();
            if (held == null) {
                return true;
            }
            held.release();
            return false;
        } catch (OverlappingFileLockException sameJvm) {
            return true;
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** 启动时调：上一次的换文件进程还没换完就提醒一句。 */
    public void warnIfSwapRunning() {
        if (swapRunning()) {
            LOG.warn("模组更新：上一次的换文件进程还在换 mods/，这次启动读到的模组可能新旧混着；等它换完（见 {}）再重启游戏",
                    dirs.swapLog());
        }
    }

    private String newestSeen() {
        try {
            return Json.optString(Json.object(Files.readString(dirs.state(), StandardCharsets.UTF_8)), "newestPublished", null);
        } catch (IOException | IllegalArgumentException missing) {
            return null;
        }
    }

    private void remember(String published) {
        try {
            Files.createDirectories(dirs.root());
            writeAtomically(dirs.state(), Json.write(Map.of("newestPublished", published)));
        } catch (IOException unwritable) {
            LOG.warn("模组更新：写不了 state.json：{}", unwritable.toString());
        }
    }

    private void writeAtomically(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, text, StandardCharsets.UTF_8);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
    }

    // ---------- 退出时拉起换文件进程 ----------

    private static volatile boolean hookInstalled;

    /** 有 pending.json 就在 JVM 退出时拉起换文件进程；重复调用只装一次钩子。 */
    public synchronized void launchSwapperOnExit() {
        if (hookInstalled) {
            return;
        }
        hookInstalled = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!pending()) {
                return;
            }
            try {
                startSwapper(ProcessHandle.current().pid());
            } catch (IOException | RuntimeException failure) {
                LOG.error("模组更新：拉不起换文件进程，下次退出再试", failure);
            }
        }, "kizuna-updater-swap"));
    }

    /** 拉起换文件进程等 pid 退出；返回进程。 */
    public Process startSwapper(long pid) throws IOException {
        Path source = codeSource();
        String classpath;
        if (Files.isRegularFile(source)) {
            // 从拷贝启动：mods/ 里自己的 JAR 也可能要被换掉，Windows 下还会被锁。
            Files.createDirectories(dirs.root());
            Files.copy(source, dirs.swapperJar(), StandardCopyOption.REPLACE_EXISTING);
            classpath = dirs.swapperJar().toString();
        } else {
            classpath = System.getProperty("updater.swapClasspath", source.toString());
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "javaw.exe" : "java");
        var builder = new ProcessBuilder(java.toString(), "-cp", classpath, Swapper.class.getName(),
                dirs.mods().toString(), Long.toString(pid))
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(dirs.swapLog().toFile()));
        builder.redirectInput(ProcessBuilder.Redirect.from(windows ? Path.of("NUL").toFile() : Path.of("/dev/null").toFile()));
        LOG.info("模组更新：拉起换文件进程，等进程 {} 退出", pid);
        return builder.start();
    }

    private static Path codeSource() {
        try {
            return Path.of(Swapper.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception unknown) {
            throw new IllegalStateException("找不到本模组的 JAR", unknown);
        }
    }

    public static List<String> describe(Check check) {
        var lines = new ArrayList<String>();
        for (var item : check.actionable()) {
            lines.add(item.kind() + " " + item.id() + (item.entry() != null ? " → " + item.entry().file() : "")
                    + (item.remove().isEmpty() ? "" : "（挪走 " + item.remove().stream().map(LocalMod::file).toList() + "）"));
        }
        return lines;
    }
}
