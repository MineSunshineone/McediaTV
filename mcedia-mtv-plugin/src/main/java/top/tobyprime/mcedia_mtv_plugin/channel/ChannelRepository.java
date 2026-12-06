package top.tobyprime.mcedia_mtv_plugin.channel;

import java.util.Collection;

public interface ChannelRepository {
    ChannelRuntimeState load(String channelId);

    void save(ChannelRuntimeState state);

    void delete(String channelId);

    Collection<ChannelRuntimeState> list();

    default void applyBatch(Collection<ChannelRuntimeState> saves, Collection<String> deletes) {
        if (saves != null) {
            for (var state : saves) {
                save(state);
            }
        }
        if (deletes != null) {
            for (var channelId : deletes) {
                delete(channelId);
            }
        }
    }
}
