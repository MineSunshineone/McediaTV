package top.tobyprime.mcedia_mtv.client.channel;

import java.util.List;

public record MtvBilibiliPartsReport(String bvid, String title, String owner, List<PartEntry> parts) {
    public record PartEntry(int page, int durationSec, String partTitle) {
    }

    public MtvBilibiliPartsReport {
        parts = parts == null ? List.of() : List.copyOf(parts);
    }
}
