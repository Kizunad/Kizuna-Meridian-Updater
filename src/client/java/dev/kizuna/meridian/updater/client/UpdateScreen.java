package dev.kizuna.meridian.updater.client;

import dev.kizuna.meridian.updater.Texts;
import dev.kizuna.meridian.updater.core.Check;
import dev.kizuna.meridian.updater.core.Reason;
import dev.kizuna.meridian.updater.core.Updater;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * 模组更新清单页：每行模组名、本机状态、要下载的大小，底下「全部更新」「回滚到上一次」「稍后」。
 * 没有要处理的（都是最新、连不上、验签不过）时，「全部更新」换成「再查一遍」。
 * 照原版中性风格：原版菜单底、原版按钮、白字灰字，不加自己的颜色和框。
 */
public final class UpdateScreen extends Screen {
    private static final int WHITE = 0xFFFFFFFF;
    private static final int GRAY = 0xFFA0A0A0;
    private static final int ROW_HEIGHT = 24;
    private static final int TOP = 36;
    private static final int FOOTER = 36;
    private static final int LIST_WIDTH = 360;
    private final Screen parent;
    private State state = State.LIST;
    /** FAILED 时底部那一句。 */
    private Component failureLine = Component.empty();
    /** 这一页发起的下载；关页前别的页发起的看 updater.downloading()。 */
    private CompletableFuture<Reason> job;
    private int scroll;
    private Button updateButton;
    private Button rollbackButton;
    private Button laterButton;
    private Button quitButton;

    enum State { LIST, DOWNLOADING, READY, FAILED, ROLLBACK_QUEUED }

    public UpdateScreen(Screen parent) {
        super(Component.translatable("kizuna_meridian_updater.title"));
        this.parent = parent;
        if (UpdaterClient.updater().downloading()) {
            // 下载中按 Esc 关了页又打开：接着显示进度，不许再点一次下载。
            state = State.DOWNLOADING;
        } else if (UpdaterClient.updater().pending()) {
            state = State.READY;
        }
    }

    @Override
    protected void init() {
        int y = height - FOOTER + 8;
        int buttonWidth = 100;
        int gap = 6;
        int left = width / 2 - (buttonWidth * 3 + gap * 2) / 2;
        updateButton = addRenderableWidget(Button.builder(Component.translatable("kizuna_meridian_updater.update_all"),
                pressed -> updateOrRecheck()).bounds(left, y, buttonWidth, 20).build());
        rollbackButton = addRenderableWidget(Button.builder(Component.translatable("kizuna_meridian_updater.rollback"),
                pressed -> queueRollback()).bounds(left + buttonWidth + gap, y, buttonWidth, 20).build());
        laterButton = addRenderableWidget(Button.builder(Component.translatable("kizuna_meridian_updater.later"),
                pressed -> onClose()).bounds(left + (buttonWidth + gap) * 2, y, buttonWidth, 20).build());
        quitButton = addRenderableWidget(Button.builder(Component.translatable("kizuna_meridian_updater.quit"),
                pressed -> Minecraft.getInstance().stop()).bounds(left, y, buttonWidth, 20).build());
        refreshButtons();
    }

    private void refreshButtons() {
        Check check = UpdaterClient.latest();
        boolean listing = state == State.LIST || state == State.FAILED;
        boolean anything = UpdaterClient.count(check) > 0;
        updateButton.setMessage(Component.translatable(anything
                ? "kizuna_meridian_updater.update_all" : "kizuna_meridian_updater.recheck"));
        updateButton.visible = listing;
        updateButton.active = listing && !UpdaterClient.checking();
        rollbackButton.visible = listing;
        rollbackButton.active = listing && UpdaterClient.updater().canRollback();
        quitButton.visible = state == State.READY || state == State.ROLLBACK_QUEUED;
        laterButton.active = state != State.DOWNLOADING;
    }

    @Override
    public void tick() {
        Updater updater = UpdaterClient.updater();
        if (state == State.DOWNLOADING && !updater.downloading() && (job == null || job.isDone())) {
            // 下载在后台线程里结束了（这一页发起的也好、关页前发起的也好），照结果换状态。
            Reason failure = job != null ? job.join() : updater.lastDownloadFailure();
            if (failure == null && updater.pending()) {
                state = State.READY;
            } else {
                state = State.FAILED;
                failureLine = Component.translatable("kizuna_meridian_updater.download_failed", Texts.of(failure));
            }
        }
        refreshButtons();
    }

    private void updateOrRecheck() {
        if (UpdaterClient.count(UpdaterClient.latest()) > 0) {
            startDownload();
        } else {
            state = State.LIST;
            scroll = 0;
            UpdaterClient.recheck();
            refreshButtons();
        }
    }

    private void startDownload() {
        Check check = UpdaterClient.latest();
        if (check == null || UpdaterClient.count(check) == 0) {
            return;
        }
        Updater updater = UpdaterClient.updater();
        if (updater.downloading()) {
            state = State.DOWNLOADING;
            return;
        }
        state = State.DOWNLOADING;
        refreshButtons();
        job = CompletableFuture.supplyAsync(() -> {
            Reason failure = updater.download(check, value -> { });
            if (failure == null) {
                updater.launchSwapperOnExit();
            }
            return failure;
        }, runnable -> {
            var thread = new Thread(runnable, "kizuna-updater-download");
            thread.setDaemon(true);
            thread.start();
        });
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return state != State.DOWNLOADING;
    }

    private void queueRollback() {
        try {
            UpdaterClient.updater().requestRollback();
            UpdaterClient.updater().launchSwapperOnExit();
            state = State.ROLLBACK_QUEUED;
        } catch (IOException failure) {
            // 排回滚被拒不是下载作废，用自己那一句。
            state = State.FAILED;
            failureLine = Component.translatable("kizuna_meridian_updater.rollback_refused", Texts.of(Reason.from(failure)));
        }
        refreshButtons();
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        scroll = Math.max(0, Math.min(maxScroll(), scroll - (int) Math.signum(vertical) * ROW_HEIGHT));
        return true;
    }

    private List<Check.Item> rows() {
        Check check = UpdaterClient.latest();
        if (check == null || check.status() != Check.Status.OK) {
            return List.of();
        }
        var rows = new ArrayList<>(check.actionable());
        check.items().stream().filter(item -> !item.actionable()).forEach(rows::add);
        return rows;
    }

    private int maxScroll() {
        return Math.max(0, rows().size() * ROW_HEIGHT - (height - TOP - FOOTER - 18));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        graphics.centeredText(font, title, width / 2, 12, WHITE);
        Check check = UpdaterClient.latest();
        graphics.centeredText(font, headline(check), width / 2, 24, GRAY);
        int left = width / 2 - LIST_WIDTH / 2;
        int right = left + LIST_WIDTH;
        int bottom = height - FOOTER;
        switch (state) {
            case DOWNLOADING -> {
                var now = UpdaterClient.updater().downloadProgress();
                String file = now == null ? "" : now.file();
                graphics.centeredText(font, Component.translatable("kizuna_meridian_updater.downloading",
                        size(now == null ? 0 : now.done()), size(now == null ? 0 : now.total()), file), width / 2, height / 2, WHITE);
                return;
            }
            case READY -> {
                graphics.centeredText(font, Component.translatable("kizuna_meridian_updater.ready"), width / 2, height / 2 - 6, WHITE);
                graphics.centeredText(font, Component.translatable("kizuna_meridian_updater.ready_hint"), width / 2, height / 2 + 6, GRAY);
                return;
            }
            case ROLLBACK_QUEUED -> {
                graphics.centeredText(font, Component.translatable("kizuna_meridian_updater.rollback_queued"), width / 2, height / 2, WHITE);
                return;
            }
            case FAILED -> graphics.centeredText(font, failureLine,
                    width / 2, bottom - 12, WHITE);
            default -> {
            }
        }
        if (check == null || check.status() != Check.Status.OK || UpdaterClient.checking()) {
            return;
        }
        int listBottom = state == State.FAILED ? bottom - 16 : bottom;
        graphics.enableScissor(left, TOP + 6, right, listBottom);
        int y = TOP + 8 - scroll;
        for (Check.Item item : rows()) {
            if (y + ROW_HEIGHT > TOP && y < listBottom) {
                graphics.text(font, item.name(), left, y, WHITE);
                String status = Component.translatable("kizuna_meridian_updater.kind." + item.kind().name().toLowerCase(Locale.ROOT)).getString();
                String sizeText = item.downloadSize() > 0 ? size(item.downloadSize()) : "";
                graphics.text(font, status, right - 70 - font.width(status), y, item.actionable() ? WHITE : GRAY);
                graphics.text(font, sizeText, right - font.width(sizeText), y, GRAY);
                String detail = detail(item);
                graphics.text(font, font.plainSubstrByWidth(detail, LIST_WIDTH), left, y + 11, GRAY);
            }
            y += ROW_HEIGHT;
        }
        graphics.disableScissor();
    }

    private Component headline(Check check) {
        if (check == null || UpdaterClient.checking()) {
            return Component.translatable("kizuna_meridian_updater.checking");
        }
        return switch (check.status()) {
            case OK -> UpdaterClient.count(check) > 0
                    ? Component.translatable("kizuna_meridian_updater.summary", check.manifest().release(),
                            UpdaterClient.count(check), size(check.downloadSize()))
                    : Component.translatable("kizuna_meridian_updater.current", check.manifest().release());
            case OFFLINE -> Component.translatable("kizuna_meridian_updater.offline");
            case BAD_SIGNATURE -> Component.translatable("kizuna_meridian_updater.bad_signature");
            case UNUSABLE -> Texts.of(check.reason());
        };
    }

    private static String detail(Check.Item item) {
        if (item.entry() == null) {
            return item.remove().stream().map(mod -> mod.file()).reduce((a, b) -> a + "，" + b).orElse("");
        }
        if (!item.entry().changes().isEmpty() && item.actionable()) {
            return String.join("；", item.entry().changes());
        }
        return item.entry().file();
    }

    static String size(long bytes) {
        if (bytes >= 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
        }
        return String.format(Locale.ROOT, "%.0f KB", Math.ceil(bytes / 1024.0));
    }
}
