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
import java.util.function.LongConsumer;

/**
 * 只连固定主机：清单所在主机、GitHub 下载（含跳到 *.githubusercontent.com）和 Modrinth CDN。
 * 全程 HTTPS，跳转自己跟，每一跳都核主机；只有本机回环地址（测试用）许可 http。不带任何遥测头。
 */
public final class Fetcher {
    private static final Set<String> HOSTS = Set.of("github.com", "cdn.modrinth.com");
    private static final String GITHUB_CONTENT = ".githubusercontent.com";
    private static final int MAX_REDIRECTS = 5;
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
            throw new SecurityException("只许 HTTPS：" + uri);
        }
        if (!(HOSTS.contains(host) || host.endsWith(GITHUB_CONTENT) || host.equals(manifestHost))) {
            throw new SecurityException("不许连的主机：" + host);
        }
    }

    /** 小文件（清单、签名）整份读进内存，超过 limit 就丢。 */
    public byte[] get(URI uri, long limit, Duration timeout) throws IOException {
        var out = new ByteArrayOutputStream();
        fetch(uri, limit, timeout, out, null);
        return out.toByteArray();
    }

    /** 下载到文件，边写边算 SHA-256；返回 SHA-256。长度超过 limit 立刻停。 */
    public String download(URI uri, long limit, Duration timeout, Path target, LongConsumer progress) throws IOException {
        var digest = LocalMod.digest();
        try (OutputStream file = Files.newOutputStream(target)) {
            fetch(uri, limit, timeout, new OutputStream() {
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

    private void fetch(URI uri, long limit, Duration timeout, OutputStream out, LongConsumer progress) throws IOException {
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            try {
                check(current);
            } catch (SecurityException refused) {
                throw new IOException(refused.getMessage(), refused);
            }
            var request = HttpRequest.newBuilder(current).timeout(timeout).GET()
                    .header("User-Agent", "Kizuna-Meridian-Updater").build();
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("下载被打断", interrupted);
            }
            int code = response.statusCode();
            if (code >= 300 && code < 400) {
                response.body().close();
                String location = response.headers().firstValue("Location")
                        .orElseThrow(() -> new IOException("跳转没有 Location"));
                current = current.resolve(location);
                continue;
            }
            if (code != 200) {
                response.body().close();
                throw new IOException("HTTP " + code + "：" + current);
            }
            long total = 0;
            try (InputStream in = response.body()) {
                byte[] buffer = new byte[1 << 16];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    total += n;
                    if (total > limit) {
                        throw new IOException("内容比预期大：" + current);
                    }
                    out.write(buffer, 0, n);
                    if (progress != null) {
                        progress.accept(total);
                    }
                }
            }
            return;
        }
        throw new IOException("跳转太多：" + uri);
    }
}
