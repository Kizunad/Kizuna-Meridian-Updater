package dev.kizuna.meridian.updater;

import dev.kizuna.meridian.updater.core.Reason;
import net.minecraft.network.chat.Component;

/** 核心层交来的原因翻成玩家语言的一句。 */
public final class Texts {
    private Texts() {
    }

    public static Component of(Reason reason) {
        if (reason == null) {
            return Component.empty();
        }
        return Component.translatable(reason.translationKey(), reason.args().toArray());
    }

    public static Component key(String key, Object... args) {
        return Component.translatable(Reason.PREFIX + key, args);
    }
}
