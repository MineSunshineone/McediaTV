package top.tobyprime.mcedia_mtv_plugin.gui;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import top.tobyprime.mcedia_mtv_plugin.bilibili.BilibiliMultiPartService;
import top.tobyprime.mcedia_mtv_plugin.bilibili.BilibiliMultiPartService.PartInfo;
import top.tobyprime.mcedia_mtv_plugin.bilibili.BilibiliMultiPartService.VideoPartsInfo;
import top.tobyprime.mcedia_mtv_plugin.channel.ChannelRuntimeState;
import top.tobyprime.mcedia_mtv_plugin.manager.MtvPlayerManager;

import java.util.UUID;

/**
 * B 站多 P 视频选集页面。
 * 支持：分页浏览全部 P、左键立即跳转播放、右键加入播放列表、上一P/下一P、聊天输入分P号直达、一键导入全部分P连播。
 */
public class MultiPartSelectPage extends GuiPage {
    private static final int PARTS_PER_PAGE = 36; // slots 9..44
    private static final int DEGRADED_PARTS_PER_PAGE = 18; // slots 18..35
    private static final int MAX_DIRECT_JUMP_PAGE = 999;
    private static final String PAGE_INDEX_KEY = "mp_page";
    private static final String AUTO_PAGED_KEY = "mp_auto_paged";
    private static final String ERROR_KEY = "mp_error";
    private static final String FETCHING_URL_KEY = "mp_fetching_url";
    private static final String LAST_URL_KEY = "mp_last_url";
    private static final String AWAITING_JUMP_P = "multipart_jump_p";

    @Override
    public MtvGui.GuiType type() {
        return MtvGui.GuiType.MULTI_PART_SELECT;
    }

    @Override
    public Component getTitle(PageEntry entry) {
        String title = entry.getState("mp_title", "");
        if (!title.isBlank()) {
            return Component.text("选择分P - " + MtvGui.summarize(title));
        }
        return Component.text("选择分P");
    }

    @Override
    public Material icon() {
        return Material.BOOKSHELF;
    }

    @Override
    protected void renderPage(Player player, GuiPageContext context,
                              NavigationState nav, PageEntry entry) {
        UUID uuid = entry.getEntityUuid();
        if (uuid != null) {
            context.read(player, uuid, snap -> {
                var binding = context.manager().getChannelService().resolveBinding(snap);
                entry.putState("channel_id", binding.channelId());
                renderMultiPartContent(player, context, nav, entry);
            });
        } else {
            renderMultiPartContent(player, context, nav, entry);
        }
    }

    private void renderMultiPartContent(Player player, GuiPageContext context,
                                        NavigationState nav, PageEntry entry) {
        String channelId = entry.getState("channel_id", "");
        if (channelId.isBlank()) {
            player.closeInventory();
            player.sendMessage("未能确定当前频道，无法打开分P列表。");
            return;
        }
        var state = context.manager().getChannelService().ensureChannelState(channelId);
        if (state == null) {
            player.closeInventory();
            player.sendMessage("该频道不存在或无法加载。");
            return;
        }

        String mediaUrl = state.getPlayState().getMediaUrl();
        String lastUrl = entry.getState(LAST_URL_KEY, "");
        if (!mediaUrl.equals(lastUrl)) {
            entry.putState(LAST_URL_KEY, mediaUrl);
            entry.getState().remove(ERROR_KEY);
            entry.getState().remove(FETCHING_URL_KEY);
            if (!sameBvid(lastUrl, mediaUrl)) {
                entry.getState().remove(AUTO_PAGED_KEY);
                entry.putState(PAGE_INDEX_KEY, "0");
            }
        }

        var multiPartService = context.multiPartService();
        boolean supported = BilibiliMultiPartService.isSupportedBilibiliVideoInput(mediaUrl);
        VideoPartsInfo info = supported ? multiPartService.getCached(mediaUrl) : null;
        if (info != null) {
            entry.putState("mp_title", info.title());
        }

        String invTitle = info != null
                ? "选择分P (" + info.totalPages() + "P) - " + MtvGui.summarize(info.title())
                : "选择分P";
        var inv = Bukkit.createInventory(
                new MtvGui.MtvHolder(type(), entry.getEntityUuid(), entry.getPeripheralId()),
                54, Component.text(invTitle));

        if (!supported) {
            inv.setItem(22, item(Material.BARRIER,
                    "§c当前播放的不是 B 站普通视频",
                    "§7当前链接: §f" + MtvGui.summarize(mediaUrl),
                    "§7仅支持 B 站 BV 视频与 b23.tv 视频短链的分P选择"));
            setupTitleBar(inv, nav, entry);
            openInventory(player, inv);
            return;
        }

        if (info == null) {
            String error = entry.getState(ERROR_KEY, "");
            if (!error.isBlank()) {
                String bvid = multiPartService.resolveBvidSync(mediaUrl);
                if (bvid != null) {
                    int currentPage = multiPartService.resolveCurrentPageNumber(mediaUrl);
                    int degradedPage = Math.max(0, parseGuiPage(entry));
                    int basePart = degradedPage * DEGRADED_PARTS_PER_PAGE + 1;

                    inv.setItem(13, item(Material.ORANGE_DYE,
                            "§e⚠ 服务端获取标题被限流，已开启直接选P",
                            "§7原因: §f" + error,
                            "§a客户端播放后会自动同步真实标题与分P数",
                            "§7现在也可直接点击下方 P" + basePart + "~P" + (basePart + DEGRADED_PARTS_PER_PAGE - 1) + " 跳转",
                            "§e点击此按钮重试拉取标题"));

                    for (int i = 0; i < DEGRADED_PARTS_PER_PAGE; i++) {
                        int partNum = basePart + i;
                        int slot = 18 + i;
                        boolean isCurrent = partNum == currentPage;
                        inv.setItem(slot, item(
                                isCurrent ? Material.MUSIC_DISC_11 : Material.PAPER,
                                (isCurrent ? "§a▶ P" : "§fP") + partNum,
                                isCurrent ? "§a当前正在播放此分P" : "§7左键立即跳转播放 P" + partNum,
                                "§7右键加入播放列表"));
                    }

                    boolean hasPrevDegraded = degradedPage > 0;
                    inv.setItem(45, item(hasPrevDegraded ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                            hasPrevDegraded ? "§b◀ 上一页分P" : " ",
                            hasPrevDegraded ? "§7显示更小的分P序号" : ""));

                    boolean hasPrevPart = currentPage > 1;
                    inv.setItem(47, item(hasPrevPart ? Material.SPECTRAL_ARROW : Material.GRAY_STAINED_GLASS_PANE,
                            hasPrevPart ? "§b⏮ 上一P (P" + (currentPage - 1) + ")" : "§7已是第 1 P",
                            hasPrevPart ? "§7直接切换到 P" + (currentPage - 1) : ""));

                    inv.setItem(48, item(Material.NAME_TAG,
                            "§e🔢 输入分P号跳转",
                            "§7支持直接输入任意分P号 (1 - " + MAX_DIRECT_JUMP_PAGE + ")",
                            "§7点击后在聊天栏输入数字即可直达"));

                    inv.setItem(50, item(Material.SPECTRAL_ARROW,
                            "§b⏭ 下一P (P" + (currentPage + 1) + ")",
                            "§7直接切换到 P" + (currentPage + 1)));

                    inv.setItem(51, item(Material.BOOK,
                            "§6📑 直接选P模式",
                            "§7当前: §fP" + currentPage,
                            "§7BV: §f" + bvid,
                            "§7客户端播放视频后会自动补全标题"));

                    boolean hasNextDegraded = basePart + DEGRADED_PARTS_PER_PAGE <= MAX_DIRECT_JUMP_PAGE;
                    inv.setItem(53, item(hasNextDegraded ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                            hasNextDegraded ? "§b▶ 下一页分P" : " ",
                            hasNextDegraded ? "§7显示 P" + (basePart + DEGRADED_PARTS_PER_PAGE) + " 起" : ""));
                } else {
                    inv.setItem(22, item(Material.BARRIER,
                            "§c获取分P列表失败",
                            "§7原因: §f" + error,
                            "§e点击重新获取"));
                }
            } else {
                inv.setItem(22, item(Material.CLOCK,
                        "§e正在获取 B 站分P列表...",
                        "§7请稍候，加载完成后将自动刷新界面"));
                triggerAsyncFetch(player, context, entry, mediaUrl);
            }
            setupTitleBar(inv, nav, entry);
            openInventory(player, inv);
            return;
        }

        int currentPage = multiPartService.resolveCurrentPageNumber(mediaUrl);
        int totalParts = info.totalPages();
        int totalGuiPages = Math.max(1, (totalParts + PARTS_PER_PAGE - 1) / PARTS_PER_PAGE);

        if (!"true".equals(entry.getState(AUTO_PAGED_KEY, ""))) {
            int autoGuiPage = Math.max(0, Math.min((currentPage - 1) / PARTS_PER_PAGE, totalGuiPages - 1));
            entry.putState(PAGE_INDEX_KEY, String.valueOf(autoGuiPage));
            entry.putState(AUTO_PAGED_KEY, "true");
        }

        int guiPage = Math.max(0, Math.min(parseGuiPage(entry), totalGuiPages - 1));
        entry.putState(PAGE_INDEX_KEY, String.valueOf(guiPage));

        int startIdx = guiPage * PARTS_PER_PAGE;
        for (int i = 0; i < PARTS_PER_PAGE; i++) {
            int slot = 9 + i;
            int idx = startIdx + i;
            if (idx >= totalParts) {
                break;
            }
            PartInfo part = info.parts().get(idx);
            boolean isCurrent = part.page() == currentPage;
            String label = MtvGui.summarize(part.displayLabel());
            if (isCurrent) {
                inv.setItem(slot, item(Material.MUSIC_DISC_11,
                        "§a▶ " + label,
                        "§a当前正在播放此分P",
                        "§7时长: §f" + part.formattedDuration(),
                        "§7左键从头重播 / 右键加入播放列表"));
            } else {
                inv.setItem(slot, item(Material.PAPER,
                        "§f" + label,
                        "§7时长: §f" + part.formattedDuration(),
                        "§7左键立即跳转播放 / 右键加入播放列表"));
            }
        }

        // ── Bottom bar (slots 45-53) ──
        boolean hasPrevGuiPage = guiPage > 0;
        boolean hasNextGuiPage = guiPage + 1 < totalGuiPages;
        inv.setItem(45, item(hasPrevGuiPage ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                hasPrevGuiPage ? "§b◀ 上一页分P" : " ",
                hasPrevGuiPage ? "§7切换到第 " + guiPage + " / " + totalGuiPages + " 页" : ""));

        boolean hasPrevPart = currentPage > 1;
        inv.setItem(47, item(hasPrevPart ? Material.SPECTRAL_ARROW : Material.GRAY_STAINED_GLASS_PANE,
                hasPrevPart ? "§b⏮ 上一P (P" + (currentPage - 1) + ")" : "§7已是第 1 P",
                hasPrevPart ? "§7切换到 P" + (currentPage - 1) : ""));

        inv.setItem(48, item(Material.NAME_TAG,
                "§e🔢 输入分P号跳转",
                "§7范围: §f1 - " + totalParts,
                "§7点击后在聊天栏输入数字即可直达"));

        inv.setItem(49, item(Material.CHEST_MINECART,
                "§a📋 导入全部分P并连播",
                "§7将全部 §f" + Math.min(totalParts, BilibiliMultiPartService.MAX_IMPORT_PARTS) + " §7个分P导入播放列表",
                "§7自动开启顺序连播，并保留当前 P" + currentPage + " 播放"));

        boolean hasNextPart = currentPage < totalParts;
        inv.setItem(50, item(hasNextPart ? Material.SPECTRAL_ARROW : Material.GRAY_STAINED_GLASS_PANE,
                hasNextPart ? "§b⏭ 下一P (P" + (currentPage + 1) + ")" : "§7已是最后一P",
                hasNextPart ? "§7切换到 P" + (currentPage + 1) : ""));

        inv.setItem(51, item(Material.BOOK,
                "§6📑 分P信息",
                "§7当前: §fP" + currentPage + " / " + totalParts,
                "§7页码: §f第 " + (guiPage + 1) + " / " + totalGuiPages + " 页",
                info.owner().isBlank() ? "§7BV: §f" + info.bvid() : "§7UP主: §f" + info.owner()));

        inv.setItem(53, item(hasNextGuiPage ? Material.ARROW : Material.GRAY_STAINED_GLASS_PANE,
                hasNextGuiPage ? "§b▶ 下一页分P" : " ",
                hasNextGuiPage ? "§7切换到第 " + (guiPage + 2) + " / " + totalGuiPages + " 页" : ""));

        setupTitleBar(inv, nav, entry);
        openInventory(player, inv);
    }

    private void triggerAsyncFetch(Player player, GuiPageContext context, PageEntry entry, String mediaUrl) {
        if (mediaUrl.equals(entry.getState(FETCHING_URL_KEY, ""))) {
            return;
        }
        entry.putState(FETCHING_URL_KEY, mediaUrl);
        context.multiPartService().fetchPartsAsync(mediaUrl).whenComplete((info, throwable) ->
                context.runOnPlayer(player, () -> {
                    entry.getState().remove(FETCHING_URL_KEY);
                    if (throwable != null) {
                        Throwable cause = throwable.getCause() != null ? throwable.getCause() : throwable;
                        entry.putState(ERROR_KEY, MtvGui.fallback(cause.getMessage(), "请求失败"));
                    } else if (info != null) {
                        entry.getState().remove(ERROR_KEY);
                        entry.putState("mp_title", info.title());
                    }
                    if (!player.isOnline()) {
                        return;
                    }
                    var openTop = player.getOpenInventory().getTopInventory();
                    if (openTop.getHolder() instanceof MtvGui.MtvHolder holder
                            && holder.getType() == MtvGui.GuiType.MULTI_PART_SELECT) {
                        context.refresh(player);
                    }
                }));
    }

    @Override
    protected boolean handleContentClick(Player player, GuiPageContext context,
                                         PageEntry entry, int slot,
                                         boolean rightClick, boolean shiftClick) {
        if (entry == null) {
            return false;
        }
        UUID uuid = entry.getEntityUuid();
        String channelId = entry.getState("channel_id", "");
        if (channelId.isBlank()) {
            return false;
        }
        var state = context.manager().getChannelService().ensureChannelState(channelId);
        if (state == null) {
            return true;
        }

        String mediaUrl = state.getPlayState().getMediaUrl();
        var multiPartService = context.multiPartService();
        VideoPartsInfo info = multiPartService.getCached(mediaUrl);

        if (info == null) {
            String error = entry.getState(ERROR_KEY, "");
            String bvid = multiPartService.resolveBvidSync(mediaUrl);
            if (!error.isBlank() && bvid != null) {
                if (slot == 13) {
                    entry.getState().remove(ERROR_KEY);
                    entry.getState().remove(FETCHING_URL_KEY);
                    context.refresh(player);
                    return true;
                }
                int degradedPage = Math.max(0, parseGuiPage(entry));
                int basePart = degradedPage * DEGRADED_PARTS_PER_PAGE + 1;
                if (slot == 45 && degradedPage > 0) {
                    entry.putState(PAGE_INDEX_KEY, String.valueOf(degradedPage - 1));
                    context.refresh(player);
                    return true;
                }
                if (slot == 53 && basePart + DEGRADED_PARTS_PER_PAGE <= MAX_DIRECT_JUMP_PAGE) {
                    entry.putState(PAGE_INDEX_KEY, String.valueOf(degradedPage + 1));
                    context.refresh(player);
                    return true;
                }
                if (!canControl(player, context, state)) {
                    return true;
                }
                int currentPage = multiPartService.resolveCurrentPageNumber(mediaUrl);
                if (slot >= 18 && slot < 18 + DEGRADED_PARTS_PER_PAGE) {
                    int targetPart = basePart + (slot - 18);
                    String targetUrl = BilibiliMultiPartService.buildPartUrl(bvid, targetPart);
                    if (rightClick) {
                        executeChannelMutation(player, context, uuid, channelId,
                                cid -> context.manager().getChannelService().appendPlaylistItem(cid, targetUrl),
                                () -> player.sendMessage("§a[MTV] 已将 P" + targetPart + " 加入播放列表。"));
                    } else {
                        executeChannelMutation(player, context, uuid, channelId,
                                cid -> context.manager().getChannelService().switchToPart(cid, targetUrl),
                                () -> player.sendMessage("§a[MTV] 已切换到 P" + targetPart + "。"));
                    }
                    return true;
                }
                if (slot == 47 && currentPage > 1) {
                    int targetPart = currentPage - 1;
                    String targetUrl = BilibiliMultiPartService.buildPartUrl(bvid, targetPart);
                    executeChannelMutation(player, context, uuid, channelId,
                            cid -> context.manager().getChannelService().switchToPart(cid, targetUrl),
                            () -> player.sendMessage("§a[MTV] 已切换到 P" + targetPart + "。"));
                    return true;
                }
                if (slot == 48) {
                    context.requestInput(player,
                            "§e请输入要跳转的分P序号 (1 - " + MAX_DIRECT_JUMP_PAGE + ")，例如输入 3：", AWAITING_JUMP_P);
                    return true;
                }
                if (slot == 50 && currentPage < MAX_DIRECT_JUMP_PAGE) {
                    int targetPart = currentPage + 1;
                    String targetUrl = BilibiliMultiPartService.buildPartUrl(bvid, targetPart);
                    executeChannelMutation(player, context, uuid, channelId,
                            cid -> context.manager().getChannelService().switchToPart(cid, targetUrl),
                            () -> player.sendMessage("§a[MTV] 已切换到 P" + targetPart + "。"));
                    return true;
                }
                return true;
            }
            if (slot == 22 && !error.isBlank()) {
                entry.getState().remove(ERROR_KEY);
                entry.getState().remove(FETCHING_URL_KEY);
                context.refresh(player);
                return true;
            }
            return true;
        }

        int totalParts = info.totalPages();
        int totalGuiPages = Math.max(1, (totalParts + PARTS_PER_PAGE - 1) / PARTS_PER_PAGE);
        int guiPage = Math.max(0, Math.min(parseGuiPage(entry), totalGuiPages - 1));
        int currentPage = multiPartService.resolveCurrentPageNumber(mediaUrl);

        // Pagination buttons don't mutate playback
        if (slot == 45 && guiPage > 0) {
            entry.putState(PAGE_INDEX_KEY, String.valueOf(guiPage - 1));
            context.refresh(player);
            return true;
        }
        if (slot == 53 && guiPage + 1 < totalGuiPages) {
            entry.putState(PAGE_INDEX_KEY, String.valueOf(guiPage + 1));
            context.refresh(player);
            return true;
        }

        if (!canControl(player, context, state)) {
            return true;
        }

        // Part slots 9..44
        if (slot >= 9 && slot < 9 + PARTS_PER_PAGE) {
            int idx = guiPage * PARTS_PER_PAGE + (slot - 9);
            if (idx < 0 || idx >= totalParts) {
                return true;
            }
            PartInfo part = info.parts().get(idx);
            String partUrl = info.partUrl(part.page());
            if (rightClick) {
                executeChannelMutation(player, context, uuid, channelId,
                        cid -> context.manager().getChannelService().appendPlaylistItem(cid, partUrl),
                        () -> player.sendMessage("§a[MTV] 已将 " + part.displayLabel() + " 加入播放列表。"));
            } else {
                executeChannelMutation(player, context, uuid, channelId,
                        cid -> context.manager().getChannelService().switchToPart(cid, partUrl),
                        () -> player.sendMessage("§a[MTV] 已切换到 " + part.displayLabel() + "。"));
            }
            return true;
        }

        switch (slot) {
            case 47 -> {
                if (currentPage > 1) {
                    PartInfo target = info.partAt(currentPage - 1);
                    String targetUrl = info.partUrl(currentPage - 1);
                    executeChannelMutation(player, context, uuid, channelId,
                            cid -> context.manager().getChannelService().switchToPart(cid, targetUrl),
                            () -> player.sendMessage("§a[MTV] 已切换到 " + target.displayLabel() + "。"));
                }
            }
            case 48 -> context.requestInput(player,
                    "§e请输入要跳转的分P序号 (1 - " + totalParts + ")，例如输入 3：", AWAITING_JUMP_P);
            case 49 -> {
                var allUrls = info.allPartUrls();
                int startIdx = Math.max(0, Math.min(currentPage - 1, allUrls.size() - 1));
                executeChannelMutation(player, context, uuid, channelId,
                        cid -> context.manager().getChannelService().importPartsAndPlay(cid, allUrls, startIdx),
                        () -> player.sendMessage("§a[MTV] 已导入全部 " + allUrls.size() + " 个分P并开启顺序连播（当前 P" + (startIdx + 1) + "）。"));
            }
            case 50 -> {
                if (currentPage < totalParts) {
                    PartInfo target = info.partAt(currentPage + 1);
                    String targetUrl = info.partUrl(currentPage + 1);
                    executeChannelMutation(player, context, uuid, channelId,
                            cid -> context.manager().getChannelService().switchToPart(cid, targetUrl),
                            () -> player.sendMessage("§a[MTV] 已切换到 " + target.displayLabel() + "。"));
                }
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean handleChatInput(Player player, GuiPageContext context,
                                   PageEntry entry, String message) {
        String awaiting = entry.getState().get(MtvGui.AWAITING_KEY);
        if (!AWAITING_JUMP_P.equals(awaiting)) {
            return false;
        }
        String channelId = entry.getState("channel_id", "");
        UUID uuid = entry.getEntityUuid();
        var state = context.manager().getChannelService().ensureChannelState(channelId);
        if (state == null || !canControl(player, context, state)) {
            return true;
        }

        String raw = message.trim();
        if (raw.startsWith("p") || raw.startsWith("P")) {
            raw = raw.substring(1).trim();
        }
        int targetPage;
        try {
            targetPage = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            player.sendMessage("§c请输入有效的分P数字（例如 2）。");
            context.delay(player, () -> context.refresh(player));
            return true;
        }

        String mediaUrl = state.getPlayState().getMediaUrl();
        VideoPartsInfo info = context.multiPartService().getCached(mediaUrl);
        if (info == null) {
            String bvid = context.multiPartService().resolveBvidSync(mediaUrl);
            if (bvid == null) {
                player.sendMessage("§c分P信息尚未就绪，请重新打开选P菜单。");
                return true;
            }
            if (targetPage < 1 || targetPage > MAX_DIRECT_JUMP_PAGE) {
                player.sendMessage("§c分P序号超出范围，请输入 1 - " + MAX_DIRECT_JUMP_PAGE + "。");
                context.delay(player, () -> context.refresh(player));
                return true;
            }
            String targetUrl = BilibiliMultiPartService.buildPartUrl(bvid, targetPage);
            entry.putState(PAGE_INDEX_KEY, String.valueOf((targetPage - 1) / DEGRADED_PARTS_PER_PAGE));
            executeChannelMutation(player, context, uuid, channelId,
                    cid -> context.manager().getChannelService().switchToPart(cid, targetUrl),
                    () -> player.sendMessage("§a[MTV] 已跳转到 P" + targetPage + "。"));
            return true;
        }
        if (targetPage < 1 || targetPage > info.totalPages()) {
            player.sendMessage("§c分P序号超出范围，请输入 1 - " + info.totalPages() + "。");
            context.delay(player, () -> context.refresh(player));
            return true;
        }

        PartInfo target = info.partAt(targetPage);
        String targetUrl = info.partUrl(targetPage);
        int targetGuiPage = (targetPage - 1) / PARTS_PER_PAGE;
        entry.putState(PAGE_INDEX_KEY, String.valueOf(targetGuiPage));
        executeChannelMutation(player, context, uuid, channelId,
                cid -> context.manager().getChannelService().switchToPart(cid, targetUrl),
                () -> player.sendMessage("§a[MTV] 已跳转到 " + target.displayLabel() + "。"));
        return true;
    }

    /** 玩家粘贴链接后异步探测是否为多 P 视频，若是则给出友好提示。 */
    public static void notifyIfMultiPart(Player player, GuiPageContext context, String url) {
        if (player == null || context == null || !BilibiliMultiPartService.isSupportedBilibiliVideoInput(url)) {
            return;
        }
        context.multiPartService().fetchPartsAsync(url).whenComplete((info, err) -> {
            if (err != null || info == null || !info.isMultiPart()) {
                return;
            }
            int currentPage = context.multiPartService().resolveCurrentPageNumber(url);
            context.runOnPlayer(player, () -> {
                if (!player.isOnline()) {
                    return;
                }
                player.sendMessage("§e[MTV] 检测到 B 站多P视频《" + MtvGui.summarize(info.title())
                        + "》（共 " + info.totalPages() + " P，当前 P" + currentPage + "）。");
                player.sendMessage("§7可在遥控器或频道菜单中点击「选择分P」切换分P或一键连播。");
            });
        });
    }

    private static void executeChannelMutation(Player player, GuiPageContext context,
                                               UUID uuid, String channelId,
                                               java.util.function.Function<String, Boolean> op,
                                               Runnable onSuccess) {
        if (uuid != null) {
            context.manager().withManagedPlayer(uuid, managed -> {
                var binding = context.manager().getChannelService().resolveBinding(managed);
                if (binding.isSelf() && !MtvPlayerManager.canControlPlayer(player, managed)) {
                    context.runOnPlayer(player, () ->
                            player.sendMessage("这是他人创建的私有 MTV 播放器，你没有权限控制其播放。"));
                    return false;
                }
                var state = context.manager().getChannelService().ensureChannelState(binding.channelId());
                if (!context.manager().getChannelService().canControlChannelPlayback(player, state)) {
                    context.runOnPlayer(player, () ->
                            player.sendMessage("该频道未开启公开控制，只有创建者或拥有频道控制权限的玩家可以控制播放。"));
                    return false;
                }
                return op.apply(binding.channelId());
            }, success -> context.runOnPlayer(player, () -> {
                if (Boolean.TRUE.equals(success)) {
                    if (onSuccess != null) {
                        onSuccess.run();
                    }
                    context.refresh(player);
                }
            }));
        } else {
            boolean success = op.apply(channelId);
            if (success) {
                if (onSuccess != null) {
                    onSuccess.run();
                }
                context.delay(player, () -> context.refresh(player));
            }
        }
    }

    private static boolean canControl(Player player, GuiPageContext context, ChannelRuntimeState state) {
        if (context.manager().getChannelService().canControlChannelPlayback(player, state)) {
            return true;
        }
        player.sendMessage("该频道未开启公开控制，只有创建者或拥有频道控制权限的玩家可以控制播放。");
        return false;
    }

    private static int parseGuiPage(PageEntry entry) {
        try {
            return Integer.parseInt(entry.getState(PAGE_INDEX_KEY, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean sameBvid(String urlA, String urlB) {
        String a = BilibiliMultiPartService.extractBvid(urlA);
        String b = BilibiliMultiPartService.extractBvid(urlB);
        return a != null && a.equals(b);
    }
}
