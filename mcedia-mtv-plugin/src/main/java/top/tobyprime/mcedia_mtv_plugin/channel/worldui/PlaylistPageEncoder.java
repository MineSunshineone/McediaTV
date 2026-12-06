package top.tobyprime.mcedia_mtv_plugin.channel.worldui;

import top.tobyprime.mcedia_mtv_plugin.channel.ChannelRuntimeState;
import top.tobyprime.mcedia_mtv_plugin.channel.MtvChannelProtocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class PlaylistPageEncoder {
    private static final int PAGE_SIZE = MtvChannelProtocol.MAX_PLAYLIST_PAGE_ITEMS;

    private PlaylistPageEncoder() {
    }

    public static WorldUiPlaylistPage encodePage(ChannelRuntimeState state, int offset) {
        if (state == null || offset < 0 || offset % PAGE_SIZE != 0 || offset > state.getPlaylist().size()) {
            throw new IllegalArgumentException("playlist page offset is invalid");
        }

        int itemCount = state.getPlaylist().size();
        int cursor = state.getNormalizedPlaylistCursor();
        String playOrderMode = state.getPlayOrderMode().name();

        // Compute exact Minecraft wire byte size incrementally in O(N) instead of re-encoding O(N^2).
        int headerBytes = utfBytes(state.getChannelId())
                + Long.BYTES
                + varIntBytes(itemCount)
                + varIntBytes(cursor)
                + utfBytes(playOrderMode)
                + varIntBytes(offset);

        var mediaUrls = new ArrayList<String>(Math.min(PAGE_SIZE, itemCount - offset));
        int urlsBytes = 0;
        int end = Math.min(itemCount, offset + PAGE_SIZE);
        for (int index = offset; index < end; index++) {
            String mediaUrl = state.getPlaylist().get(index).mediaUrl();
            if (mediaUrl == null || mediaUrl.isBlank() || mediaUrl.length() > MtvChannelProtocol.MAX_MEDIA_URL_LENGTH) {
                throw new IllegalArgumentException("playlist contains an invalid media URL at index " + index);
            }
            int entryBytes = utfBytes(mediaUrl);
            int nextCount = mediaUrls.size() + 1;
            int totalBytes = headerBytes + varIntBytes(nextCount) + urlsBytes + entryBytes;
            if (totalBytes > MtvChannelProtocol.MAX_PLAYLIST_PAGE_BYTES) {
                if (mediaUrls.isEmpty()) {
                    throw new IllegalArgumentException("one playlist URL cannot fit in a page");
                }
                break;
            }
            mediaUrls.add(mediaUrl);
            urlsBytes += entryBytes;
        }
        return new WorldUiPlaylistPage(
                state.getChannelId(),
                state.getRevision(),
                itemCount,
                cursor,
                playOrderMode,
                offset,
                mediaUrls
        );
    }

    private static int utfBytes(String value) {
        int byteLen = value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
        return varIntBytes(byteLen) + byteLen;
    }

    private static int varIntBytes(int value) {
        int v = value;
        int bytes = 1;
        while ((v & ~0x7F) != 0) {
            v >>>= 7;
            bytes++;
        }
        return bytes;
    }
}
