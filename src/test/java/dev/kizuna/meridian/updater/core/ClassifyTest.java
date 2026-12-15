package dev.kizuna.meridian.updater.core;

import static org.junit.Assert.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ClassifyTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private static LocalMod local(String file, String id, byte[] data) {
        return new LocalMod(file, id, id, Fixtures.sha(data), data.length);
    }

    private static Manifest manifest() {
        return Manifest.parse(new String(Fixtures.manifest("t", List.of(
                Fixtures.entry("same", "same-0.1.0.jar", "both", Fixtures.jar("same", "v1"), "https://github.com/s"),
                // 版本号没变、内容变了：只看 SHA-256。
                Fixtures.entry("changed", "changed-0.1.0.jar", "both", Fixtures.jar("changed", "v2"), "https://github.com/c"),
                Fixtures.entry("fresh", "fresh-0.1.0.jar", "both", Fixtures.jar("fresh", "v1"), "https://github.com/f"),
                Fixtures.entry("ui", "ui-client-0.1.0.jar", "client", Fixtures.jar("ui", "c"), "https://github.com/u"),
                Fixtures.entry("twin", "twin-client-0.1.0.jar", "client", Fixtures.jar("twin", "c"), "https://github.com/tc"),
                Fixtures.entry("twin", "twin-server-0.1.0.jar", "server", Fixtures.jar("twin", "s"), "https://github.com/ts"),
                Fixtures.entry("srv", "srv-0.1.0.jar", "server", Fixtures.jar("srv", "s"), "https://github.com/v")),
                List.of("gone")), StandardCharsets.UTF_8));
    }

    private static Map<String, Check.Kind> kinds(Check check) {
        return check.items().stream().collect(Collectors.toMap(item -> item.id() + (item.kind() == Check.Kind.DUPLICATE ? "+dup" : ""),
                Check.Item::kind));
    }

    @Test
    public void clientSeesBothAndClientOnly() {
        var installed = List.of(
                local("same-0.1.0.jar", "same", Fixtures.jar("same", "v1")),
                local("changed-0.1.0.jar", "changed", Fixtures.jar("changed", "v1")),
                local("gone-0.1.0.jar", "gone", Fixtures.jar("gone", "v1")),
                local("twin-client-0.1.0.jar", "twin", Fixtures.jar("twin", "c")),
                local("someone-else.jar", "someone_else", Fixtures.jar("someone_else", "x")));
        Check check = Check.classify(manifest(), installed, true);
        assertEquals(Map.of("same", Check.Kind.CURRENT, "changed", Check.Kind.UPDATE, "fresh", Check.Kind.NEW,
                "ui", Check.Kind.NEW, "twin", Check.Kind.CURRENT, "gone", Check.Kind.RETIRED), kinds(check));
        // 别人的模组不动；仅服务端的 srv 客户端不管。
        assertEquals(4, check.actionable().size());
        Check.Item changed = check.items().stream().filter(item -> item.id().equals("changed")).findFirst().orElseThrow();
        assertEquals(List.of("changed-0.1.0.jar"), changed.remove().stream().map(LocalMod::file).toList());
    }

    @Test
    public void serverSeesBothAndServerOnly() {
        var installed = List.of(
                local("same-0.1.0.jar", "same", Fixtures.jar("same", "v1")),
                local("changed-0.1.0.jar", "changed", Fixtures.jar("changed", "v2")),
                local("fresh-0.1.0.jar", "fresh", Fixtures.jar("fresh", "v1")),
                // 服务端装了客户端那个同 ID 的包：要换成服务端包。
                local("twin-client-0.1.0.jar", "twin", Fixtures.jar("twin", "c")));
        Check check = Check.classify(manifest(), installed, false);
        assertEquals(Map.of("same", Check.Kind.CURRENT, "changed", Check.Kind.CURRENT, "fresh", Check.Kind.CURRENT,
                "twin", Check.Kind.UPDATE, "srv", Check.Kind.NEW), kinds(check));
    }

    private static LocalMod local(String file, String id, byte[] data, String environment) {
        return new LocalMod(file, id, id, Fixtures.sha(data), data.length, environment);
    }

    @Test
    public void otherSideJarsOfTheSameIdAreIgnored() {
        var installed = List.of(
                local("twin-client-0.1.0.jar", "twin", Fixtures.jar("twin", "c"), "client"),
                local("twin-server-0.1.0.jar", "twin", Fixtures.jar("twin", "s"), "server"));
        for (boolean client : new boolean[]{true, false}) {
            Check check = Check.classify(manifest(), installed, client);
            assertEquals(Check.Kind.CURRENT, kinds(check).get("twin"));
            assertEquals(null, kinds(check).get("twin+dup"));
        }
    }

    @Test
    public void updatingOneSideLeavesTheOtherSideJarAlone() {
        var installed = List.of(
                local("twin-client-old.jar", "twin", Fixtures.jar("twin", "c0"), "client"),
                local("twin-server-old.jar", "twin", Fixtures.jar("twin", "s0"), "server"));
        Check.Item twin = Check.classify(manifest(), installed, true).items().stream()
                .filter(item -> item.id().equals("twin")).findFirst().orElseThrow();
        assertEquals(Check.Kind.UPDATE, twin.kind());
        assertEquals(List.of("twin-client-old.jar"), twin.remove().stream().map(LocalMod::file).toList());
    }

    @Test
    public void onlyTheOtherSideInstalledCountsAsMissing() {
        var installed = List.of(local("twin-server-0.1.0.jar", "twin", Fixtures.jar("twin", "s"), "server"));
        assertEquals(Check.Kind.NEW, kinds(Check.classify(manifest(), installed, true)).get("twin"));
    }

    @Test
    public void listedFingerprintCountsEvenIfTheJarDeclaresTheOtherSide() {
        var installed = List.of(local("ui-client-0.1.0.jar", "ui", Fixtures.jar("ui", "c"), "server"));
        assertEquals(Check.Kind.CURRENT, kinds(Check.classify(manifest(), installed, true)).get("ui"));
    }

    @Test
    public void scanReadsTheDeclaredEnvironment() throws IOException {
        var mods = temporary.newFolder("mods").toPath();
        Fixtures.write(mods, "a.jar", Fixtures.jar("a", "v1", "client"));
        Fixtures.write(mods, "b.jar", Fixtures.jar("b", "v1"));
        assertEquals(List.of("client", "*"), LocalMod.scan(mods).stream().map(LocalMod::environment).toList());
    }

    @Test
    public void duplicatesOfOneIdAreMovedOut() {
        var installed = List.of(
                local("same-0.1.0.jar", "same", Fixtures.jar("same", "v1")),
                local("same-old.jar", "same", Fixtures.jar("same", "v0")));
        Check check = Check.classify(manifest(), installed, true);
        assertEquals(Check.Kind.CURRENT, kinds(check).get("same"));
        assertEquals(Check.Kind.DUPLICATE, kinds(check).get("same+dup"));
    }
}
