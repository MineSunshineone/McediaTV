package top.tobyprime.mcedia_mtv.client.channel;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.media.Media;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端在本地住宅 IP 成功解析 B 站视频后，将分 P 元数据轻量上报给服务端缓存，
 * 避免云服务器机房 IP 请求 B 站 API 触发 412 风控导致选 P 列表失败。
 */
public final class MtvBilibiliPartsReporter {
    private static final Logger LOGGER = LoggerFactory.getLogger(MtvBilibiliPartsReporter.class);
    private static final Set<String> REPORTED_BVIDS = ConcurrentHashMap.newKeySet();

    private MtvBilibiliPartsReporter() {
    }

    public static void clearSession() {
        REPORTED_BVIDS.clear();
    }

    public static void reportIfPresent(Media media) {
        if (media == null || media.getInfo() == null) {
            return;
        }
        var info = media.getInfo();
        var meta = info.getExtraMetadata();
        if (meta == null || meta.isEmpty()) {
            return;
        }
        String bvid = meta.get("bilibili.bvid");
        String partsJson = meta.get("bilibili.parts_json");
        if (bvid == null || bvid.isBlank() || partsJson == null || partsJson.isBlank()) {
            return;
        }
        if (!REPORTED_BVIDS.add(bvid)) {
            return;
        }
        var report = parseReport(
                bvid.trim(),
                meta.getOrDefault("bilibili.video_title", info.getTitle()),
                meta.getOrDefault("bilibili.owner", ""),
                partsJson
        );
        if (report == null || report.parts().isEmpty()) {
            REPORTED_BVIDS.remove(bvid);
            return;
        }
        var mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        mc.execute(() -> {
            try {
                MtvChannelClientPacketSender.send(new MtvBilibiliPartsReportPayload(report));
            } catch (Exception e) {
                LOGGER.debug("Skip reporting Bilibili parts to server: bvid={}, reason={}", bvid, e.getMessage());
            }
        });
    }

    static MtvBilibiliPartsReport parseReport(String bvid, String title, String owner, String partsJson) {
        try {
            var array = JsonParser.parseString(partsJson).getAsJsonArray();
            if (array == null || array.isEmpty()) {
                return null;
            }
            int limit = Math.min(array.size(), MtvChannelProtocol.MAX_BILIBILI_REPORT_PARTS);
            var parts = new ArrayList<MtvBilibiliPartsReport.PartEntry>(limit);
            int fallbackPage = 1;
            for (int i = 0; i < limit; i++) {
                JsonElement el = array.get(i);
                if (el == null || !el.isJsonObject()) {
                    continue;
                }
                JsonObject obj = el.getAsJsonObject();
                int p = obj.has("p") && !obj.get("p").isJsonNull() ? Math.max(1, obj.get("p").getAsInt()) : fallbackPage;
                fallbackPage = p + 1;
                int d = obj.has("d") && !obj.get("d").isJsonNull() ? Math.max(0, obj.get("d").getAsInt()) : 0;
                String t = obj.has("t") && !obj.get("t").isJsonNull() ? obj.get("t").getAsString() : "";
                parts.add(new MtvBilibiliPartsReport.PartEntry(p, d, truncate(t, MtvChannelProtocol.MAX_BILIBILI_PART_TITLE_LENGTH)));
            }
            if (parts.isEmpty()) {
                return null;
            }
            return new MtvBilibiliPartsReport(
                    truncate(bvid, MtvChannelProtocol.MAX_BILIBILI_BVID_LENGTH),
                    truncate(title == null || title.isBlank() ? bvid : title, MtvChannelProtocol.MAX_BILIBILI_TITLE_LENGTH),
                    truncate(owner == null ? "" : owner, MtvChannelProtocol.MAX_BILIBILI_OWNER_LENGTH),
                    parts
            );
        } catch (Exception e) {
            return null;
        }
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }
}
