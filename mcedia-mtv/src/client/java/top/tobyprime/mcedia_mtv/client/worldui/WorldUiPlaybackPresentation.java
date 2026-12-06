package top.tobyprime.mcedia_mtv.client.worldui;

/** Small mapping-independent strings for the MPV-style world controls. */
public final class WorldUiPlaybackPresentation {
    private WorldUiPlaybackPresentation() {
    }

    public static String timeLabel(long positionUs, long durationUs) {
        var sb = new StringBuilder(16);
        appendTime(sb, positionUs);
        sb.append(" / ");
        if (durationUs == 0L) {
            sb.append("--:--");
        } else {
            appendTime(sb, durationUs);
        }
        return sb.toString();
    }

    private static void appendTime(StringBuilder sb, long timeUs) {
        long seconds = Math.max(0L, timeUs) / 1_000_000L;
        long minutes = seconds / 60L;
        long remSeconds = seconds % 60L;
        sb.append(minutes).append(':');
        if (remSeconds < 10L) {
            sb.append('0');
        }
        sb.append(remSeconds);
    }
}
