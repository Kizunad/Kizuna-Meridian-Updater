package dev.kizuna.meridian.updater.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

/**
 * 只连固定主机：清单所在主机、GitHub 下载（含跳到 *.githubusercontent.com）和 Modrinth CDN。
 * 全程 HTTPS，跳转自己跟，每一跳都核主机；只有本机回环地址（测试用）许可 http。不带任何遥测头。
 *
 * <p>超时：HttpClient 的请求超时只管到收到响应头为止，读正文时不再计时（JDK 拿到头就撤计时器）。
 * 所以读正文另有看门狗：timeout 这么久一个字节都没来，或者小文件整份超过总时限，就关掉流，读的那头抛 IOException。
 */
public final class Fetcher {
    private static final Set<String> HOSTS = Set.of("github.com", "cdn.modrinth.com");
    private static final String GITHUB_CONTENT = ".githubusercontent.com";
    private static final int MAX_REDIRECTS = 5;
    /** 小文件（清单、签名）整份最多读 timeout 的这么多倍，防一点一点地滴。 */
    private static final int SMALL_TOTAL_FACTOR = 3;
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(runnable -> {
        var thread = new Thread(runnable, "kizuna-updater-watchdog");
        thread.setDaemon(true);
        return thread;
    });
    private final HttpClient client;
    private final String manifestHost;

    public Fetcher(URI manifest) {
        this.manifestHost = manifest.getHost() == null ? "" : manifest.getHost().toLowerCase(Locale.ROOT);
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        check(manifest);
    }

    /** 不许的地址抛 IOException，和连不上同样处理。 */
    void check(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean loopback = host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]");
        if (!scheme.equals("https") && !(scheme.equals("http") && loopback)) {
            throw new Refused(Reason.of("fetch.https_only", uri));
        }
        if (!(HOSTS.contains(host) || host.endsWith(GITHUB_CONTENT) || host.equals(manifestHost))) {
            throw new Refused(Reason.of("fetch.host_refused", host));
        }
    }

    /** 小文件（清单、签名）整份读进内存，超过 limit 就丢。 */
    public byte[] get(URI uri, long limit, Duration timeout) throws IOException {
        var out = new ByteArrayOutputStream();
        fetch(uri, limit, timeout, timeout.multipliedBy(SMALL_TOTAL_FACTOR), out, null);
        return out.toByteArray();
    }

    /** 下载到文件，边写边算 SHA-256；返回 SHA-256。长度超过 limit 立刻停；timeout 内一个字节都没来也停。 */
    public String download(URI uri, long limit, Duration timeout, Path target, LongConsumer progress) throws IOException {
        var digest = LocalMod.digest();
        try (OutputStream file = Files.newOutputStream(target)) {
            fetch(uri, limit, timeout, null, new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    digest.update(b, off, len);
                    file.write(b, off, len);
                }
            }, progress);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** idle：多久没收到字节算卡住；total：整份读完的总时限，null 表示不限。 */
    private void fetch(URI uri, long limit, Duration idle, Duration total, OutputStream out, LongConsumer progress)
            throws IOException {
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            try {
                check(current);
            } catch (Refused refused) {
                throw new Reason.Failure(refused.reason(), refused);
            }
            var request = HttpRequest.newBuilder(current).timeout(idle).GET()
                    .header("User-Agent", "Kizuna-Meridian-Updater").build();
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new Reason.Failure(Reason.of("fetch.interrupted"), interrupted);
            }
            int code = response.statusCode();
            if (code >= 300 && code < 400) {
                response.body().close();
                URI from = current;
                String location = response.headers().firstValue("Location")
                        .orElseThrow(() -> new Reason.Failure(Reason.of("fetch.no_location", from)));
                current = current.resolve(location);
                continue;
            }
            if (code != 200) {
                response.body().close();
                throw new Reason.Failure(Reason.of("fetch.http_status", code, current));
            }
            InputStream in = response.body();
            var lastData = new AtomicLong(System.nanoTime());
            var timedOut = new AtomicBoolean();
            long idleNanos = idle.toNanos();
            long deadline = total == null ? Long.MAX_VALUE : System.nanoTime() + total.toNanos();
            long period = Math.clamp(idle.toMillis() / 4, 50, 1000);
            ScheduledFuture<?> watch = WATCHDOG.scheduleAtFixedRate(() -> {
                long now = System.nanoTime();
                if (now - lastData.get() > idleNanos || (total != null && now - deadline > 0)) {
                    timedOut.set(true);
                    try {
                        in.close();
                    } catch (IOException ignored) {
                        // 关不掉也无妨：读的那头会看到 timedOut。
                    }
                }
            }, period, period, TimeUnit.MILLISECONDS);
            long received = 0;
            try (in) {
                byte[] buffer = new byte[1 << 16];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    lastData.set(System.nanoTime());
                    received += n;
                    if (received > limit) {
                        throw new Reason.Failure(Reason.of("fetch.too_large", current));
                    }
                    out.write(buffer, 0, n);
                    if (progress != null) {
                        progress.accept(received);
                    }
                }
            } catch (IOException failure) {
                if (timedOut.get()) {
                    throw new Reason.Failure(Reason.of("fetch.timeout", idle.toSeconds(), current), failure);
                }
                throw failure;
            } finally {
                watch.cancel(false);
            }
            if (timedOut.get()) {
                throw new Reason.Failure(Reason.of("fetch.timeout", idle.toSeconds(), current));
            }
            return;
        }
        throw new Reason.Failure(Reason.of("fetch.too_many_redirects", uri));
    }

    /** 不许连的地址。Updater 把它和连不上一样当作离线。 */
    static final class Refused extends SecurityException implements Reason.Carrier {
        private final Reason reason;

        Refused(Reason reason) {
            super(reason.toString());
            this.reason = reason;
        }

        @Override
        public Reason reason() {
            return reason;
        }
    }
}
