package top.tobyprime.mcedia_mtv.client.worldui;

import org.jspecify.annotations.Nullable;
import top.tobyprime.mcedia.api.player.PlaybackState;

/** Small mapping-independent strings for the MPV-style world controls. */
public final class WorldUiPlaybackPresentation {
    public static final String STATUS_KEY_LOADING = "mcedia_mtv.status.loading";
    public static final String STATUS_KEY_BUFFERING = "mcedia_mtv.status.buffering";
    public static final String STATUS_KEY_PAUSED = "mcedia_mtv.status.paused";
    public static final String STATUS_KEY_ENDED = "mcedia_mtv.status.ended";
    public static final String STATUS_KEY_ERROR = "mcedia_mtv.status.error";

    private WorldUiPlaybackPresentation() {
    }

    /**
     * Resolves the localization key for the MTV screen & World UI playback status overlay.
     * Distinguishes active prebuffering/rebuffering ({@code buffering == true}) from initial
     * media resolution/open ({@code PlaybackState.LOADING} without buffering).
     */
    public static @Nullable String statusTranslationKey(@Nullable PlaybackState state, boolean buffering) {
        if (state == null) {
            return buffering ? STATUS_KEY_BUFFERING : null;
        }
        if (buffering && state != PlaybackState.IDLE && state != PlaybackState.ENDED && state != PlaybackState.ERROR) {
            return STATUS_KEY_BUFFERING;
        }
        return switch (state) {
            case LOADING -> STATUS_KEY_LOADING;
            case PAUSED -> STATUS_KEY_PAUSED;
            case ENDED -> STATUS_KEY_ENDED;
            case ERROR -> STATUS_KEY_ERROR;
            default -> null;
        };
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
