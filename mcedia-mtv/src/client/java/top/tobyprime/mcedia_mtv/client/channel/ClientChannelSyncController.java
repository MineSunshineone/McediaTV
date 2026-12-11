package top.tobyprime.mcedia_mtv.client.channel;

/**
 * Drift controller and readiness helpers for {@link ClientChannelSession}.
 * <p>
 * Keeps multiplayer playback synchronized without periodic hard-seek stutters or audible
 * OpenAL {@code AL_PITCH} distortion:
 * <ul>
 *   <li>Always preserves exact base speed so OpenAL pitch never warps voices or music.</li>
 *   <li>Hard seek ({@code > 4000ms}, or {@code > 2000ms} on forced resync): guarded by a 10s
 *       cooldown, seek-in-flight flag, buffering/loading suppression, and post-buffering grace,
 *       with small lead compensation while playing.</li>
 * </ul>
 */
final class ClientChannelSyncController {
    static final long FORCED_SEEK_THRESHOLD_US = 1_000_000L;
    static final long HARD_SEEK_THRESHOLD_US = 4_000_000L;
    static final long INITIAL_OPEN_SEEK_SKIP_THRESHOLD_US = 500_000L;
    static final long SEEK_COOLDOWN_MS = 10_000L;
    static final long POST_BUFFERING_SEEK_GRACE_MS = 8_000L;
    static final long POST_BUFFERING_MIN_SEEK_THRESHOLD_US = 8_000_000L;
    static final long POST_BUFFERING_MAX_SEEK_THRESHOLD_US = 12_000_000L;
    static final long SEEK_LEAD_COMPENSATION_US = 400_000L;
    static final double SPEED_CHANGE_EPSILON = 0.005D;

    private boolean hasSeeked;
    private long lastSeekAtMs;
    private boolean hasPostBufferingGrace;
    private long lastBufferingEndedAtMs;
    private long lastBufferingDurationMs;

    enum Action {
        SUPPRESSED,
        NONE,
        SEEK
    }

    record Decision(Action action, long seekTargetUs, double targetSpeed) {
        boolean isSuppressed() {
            return action == Action.SUPPRESSED;
        }

        boolean shouldSeek() {
            return action == Action.SEEK;
        }
    }

    void reset() {
        hasSeeked = false;
        lastSeekAtMs = 0L;
        hasPostBufferingGrace = false;
        lastBufferingEndedAtMs = 0L;
        lastBufferingDurationMs = 0L;
    }

    void recordSeek(long nowMs) {
        hasSeeked = true;
        lastSeekAtMs = nowMs;
        hasPostBufferingGrace = false;
    }

    /**
     * Records completion of a buffering/rebuffering episode so a transient stall does not
     * trigger an immediate seek storm right after refilling the buffer.
     */
    void recordBufferingEnded(long nowMs, long bufferedDurationMs) {
        hasPostBufferingGrace = true;
        lastBufferingEndedAtMs = nowMs;
        lastBufferingDurationMs = Math.max(0L, bufferedDurationMs);
    }

    Decision evaluate(
            long targetPositionUs,
            long localPositionUs,
            long durationUs,
            double baseSpeed,
            boolean paused,
            boolean forceResync,
            boolean loadingMedia,
            boolean seekInFlight,
            boolean buffering,
            long nowMs
    ) {
        double normalizedBaseSpeed = normalizeBaseSpeed(baseSpeed);
        if (loadingMedia || seekInFlight || (buffering && !forceResync)) {
            return new Decision(Action.SUPPRESSED, -1L, normalizedBaseSpeed);
        }
        if (localPositionUs < 0L) {
            return new Decision(Action.NONE, -1L, normalizedBaseSpeed);
        }

        long driftUs = targetPositionUs - localPositionUs;
        long absDriftUs = Math.abs(driftUs);
        long seekThresholdUs = forceResync ? FORCED_SEEK_THRESHOLD_US : HARD_SEEK_THRESHOLD_US;
        // Post-buffering grace and periodic cooldown guard background sync only; explicit user
        // seeks / revision updates (forceResync == true) must always apply immediately so
        // consecutive +5s / -5s clicks and progress-bar drags never get dropped.
        if (!forceResync && !paused && isPostBufferingGraceActive(nowMs)) {
            seekThresholdUs = Math.max(
                    seekThresholdUs,
                    computePostBufferingSeekThresholdUs(lastBufferingDurationMs, normalizedBaseSpeed)
            );
        }
        boolean cooldownElapsed = forceResync || !hasSeeked || (nowMs - lastSeekAtMs) >= SEEK_COOLDOWN_MS;

        if (absDriftUs > seekThresholdUs && cooldownElapsed) {
            long seekTargetUs = computeCompensatedSeekTargetUs(targetPositionUs, durationUs, normalizedBaseSpeed, paused);
            recordSeek(nowMs);
            return new Decision(Action.SEEK, seekTargetUs, normalizedBaseSpeed);
        }

        // OpenAL AL_PITCH shifts musical pitch directly without time-stretching; always keep exact base speed.
        return new Decision(Action.NONE, -1L, normalizedBaseSpeed);
    }

    private boolean isPostBufferingGraceActive(long nowMs) {
        if (!hasPostBufferingGrace) {
            return false;
        }
        if ((nowMs - lastBufferingEndedAtMs) >= POST_BUFFERING_SEEK_GRACE_MS) {
            hasPostBufferingGrace = false;
            return false;
        }
        return true;
    }

    static long computePostBufferingSeekThresholdUs(long bufferedDurationMs, double baseSpeed) {
        long clampedBufferMs = Math.max(0L, bufferedDurationMs);
        double normalizedBase = normalizeBaseSpeed(baseSpeed);
        long computed = HARD_SEEK_THRESHOLD_US + (long) (clampedBufferMs * 1_000L * normalizedBase);
        return Math.max(POST_BUFFERING_MIN_SEEK_THRESHOLD_US, Math.min(POST_BUFFERING_MAX_SEEK_THRESHOLD_US, computed));
    }

    static boolean shouldSeekAfterOpen(long targetPositionUs) {
        return targetPositionUs >= INITIAL_OPEN_SEEK_SKIP_THRESHOLD_US;
    }

    static long computeCompensatedSeekTargetUs(long targetPositionUs, long durationUs, double baseSpeed, boolean paused) {
        long target = Math.max(0L, targetPositionUs);
        if (!paused) {
            target += (long) (SEEK_LEAD_COMPENSATION_US * normalizeBaseSpeed(baseSpeed));
        }
        if (durationUs > 0L) {
            target = Math.min(target, durationUs);
        }
        return Math.max(0L, target);
    }

    static boolean shouldApplySpeed(double lastAppliedSpeed, double desiredSpeed, double baseSpeed) {
        if (Double.isNaN(lastAppliedSpeed)) {
            return true;
        }
        double normalizedBase = normalizeBaseSpeed(baseSpeed);
        boolean snappingToBase = Math.abs(desiredSpeed - normalizedBase) < 1e-6D
                && Math.abs(lastAppliedSpeed - normalizedBase) >= 1e-6D;
        if (snappingToBase) {
            return true;
        }
        return Math.abs(desiredSpeed - lastAppliedSpeed) >= SPEED_CHANGE_EPSILON;
    }

    static long resolveMediaClockUs(long mediaTimeUs, long estimatedTimeUs) {
        if (mediaTimeUs >= 0L) {
            return mediaTimeUs;
        }
        return estimatedTimeUs >= 0L ? estimatedTimeUs : -1L;
    }

    static boolean isMediaLoaded(boolean loadingMedia, boolean hasMedia, boolean decoderSuspended, boolean prebuffered) {
        return !loadingMedia && hasMedia && !decoderSuspended && prebuffered;
    }

    static boolean isMediaCompleted(boolean loaded, long resolvedDurationUs, long localPositionUs) {
        return loaded && resolvedDurationUs > 0L && localPositionUs >= resolvedDurationUs;
    }

    private static double normalizeBaseSpeed(double speed) {
        if (!Double.isFinite(speed) || speed <= 0.0D) {
            return 1.0D;
        }
        return speed;
    }
}
