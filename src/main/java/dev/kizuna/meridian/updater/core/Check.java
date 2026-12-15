package dev.kizuna.meridian.updater.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 一次检查的结果：每个模组一行，外加没查成时的原因（查成了为 null）。 */
public record Check(Status status, Reason reason, Manifest manifest, List<Item> items) {
    public enum Status {
        /** 查成了（items 里可能全是已是最新）。 */
        OK,
        /** 连不上、超时、服务器出错：静默，只记日志。 */
        OFFLINE,
        /** 服务器连上了，但清单或它的签名回 404（还没发版，或正在上传）：同样不弹提示，清单页换一句话。 */
        NOT_PUBLISHED,
        /** 清单签名不对：清单页要写清楚，不静默。 */
        BAD_SIGNATURE,
        /** 清单签名对，但内容不能用（游戏版本不符、比已见过的旧、格式不对）。 */
        UNUSABLE
    }

    public enum Kind {
        /** 已是最新。 */
        CURRENT,
        /** 要更新：本机装的和清单的 SHA-256 不同。 */
        UPDATE,
        /** 清单里有、本机没装：新增的官方模组。 */
        NEW,
        /** 本机装了、清单里已经下架。 */
        RETIRED,
        /** 同一个 mod ID 装了多份，多出来的挪走。 */
        DUPLICATE
    }

    /** entry 是清单项（下架、重复时为空），remove 是要从 mods/ 挪进备份的本机文件。 */
    public record Item(Kind kind, String id, String name, ManifestEntry entry, List<LocalMod> remove) {
        public boolean actionable() {
            return kind != Kind.CURRENT;
        }

        public long downloadSize() {
            return kind == Kind.UPDATE || kind == Kind.NEW ? entry.size() : 0;
        }
    }

    public static Check failed(Status status, Reason reason) {
        return new Check(status, reason, null, List.of());
    }

    public List<Item> actionable() {
        return items.stream().filter(Item::actionable).toList();
    }

    public long downloadSize() {
        return items.stream().mapToLong(Item::downloadSize).sum();
    }

    /** 按 SHA-256 比：版本号基本不变，不能靠版本号判断。 */
    public static Check classify(Manifest manifest, List<LocalMod> local, boolean client) {
        // 有的模组两端各出一个同 ID 的 JAR，混放在一个 mods/ 里时 Fabric 只加载声明了本端的那个：另一个既不算装了，也不算多装。
        // 指纹正是清单给本端的那份则仍算装了，免得 JAR 里的声明和清单对不上时每次都报新增。
        Set<String> listed = manifest.forSide(client).stream().map(ManifestEntry::sha256).collect(Collectors.toSet());
        Map<String, List<LocalMod>> byId = new LinkedHashMap<>();
        for (LocalMod mod : local) {
            if (mod.loadsOn(client) || listed.contains(mod.sha256())) {
                byId.computeIfAbsent(mod.id(), id -> new ArrayList<>()).add(mod);
            }
        }
        var items = new ArrayList<Item>();
        for (ManifestEntry entry : manifest.forSide(client)) {
            List<LocalMod> installed = byId.getOrDefault(entry.id(), List.of());
            LocalMod same = installed.stream().filter(mod -> mod.sha256().equals(entry.sha256())).findFirst().orElse(null);
            if (installed.isEmpty()) {
                items.add(new Item(Kind.NEW, entry.id(), entry.name(), entry, List.of()));
            } else if (same == null) {
                items.add(new Item(Kind.UPDATE, entry.id(), entry.name(), entry, List.copyOf(installed)));
            } else {
                items.add(new Item(Kind.CURRENT, entry.id(), entry.name(), entry, List.of()));
                var extra = installed.stream().filter(mod -> mod != same).toList();
                if (!extra.isEmpty()) {
                    items.add(new Item(Kind.DUPLICATE, entry.id(), entry.name(), null, extra));
                }
            }
        }
        for (String id : manifest.retired()) {
            List<LocalMod> installed = byId.getOrDefault(id, List.of());
            boolean stillListed = manifest.mods().stream().anyMatch(entry -> entry.id().equals(id));
            if (!installed.isEmpty() && !stillListed) {
                items.add(new Item(Kind.RETIRED, id, installed.getFirst().name(), null, List.copyOf(installed)));
            }
        }
        return new Check(Status.OK, null, manifest, List.copyOf(items));
    }
}
