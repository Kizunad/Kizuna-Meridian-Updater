package dev.kizuna.meridian.updater.client;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.client.gui.components.AbstractWidget;

/** 认出主菜单上我们自己加的按钮（不按文字认，文字随数目变）。 */
final class UpdateEntryMarker {
    private static final Set<AbstractWidget> MARKED = Collections.newSetFromMap(new WeakHashMap<>());

    private UpdateEntryMarker() {
    }

    static void mark(AbstractWidget widget) {
        MARKED.add(widget);
    }

    static boolean is(AbstractWidget widget) {
        return MARKED.contains(widget);
    }
}
