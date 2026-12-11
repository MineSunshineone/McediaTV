package top.tobyprime.mcedia_mtv.client.channel;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public record MtvBilibiliPartsReportPayload(MtvBilibiliPartsReport report) implements CustomPacketPayload {
    public static final Type<MtvBilibiliPartsReportPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("mcedia_mtv", "bilibili_parts_report"));
    public static final StreamCodec<FriendlyByteBuf, MtvBilibiliPartsReportPayload> CODEC =
            CustomPacketPayload.codec(MtvBilibiliPartsReportPayload::write, MtvBilibiliPartsReportPayload::new);

    private MtvBilibiliPartsReportPayload(FriendlyByteBuf buffer) {
        this(MtvChannelProtocol.readBilibiliPartsReport(buffer));
    }

    private void write(FriendlyByteBuf buffer) {
        MtvChannelProtocol.writeBilibiliPartsReport(buffer, report);
    }

    @Override
    public Type<MtvBilibiliPartsReportPayload> type() {
        return TYPE;
    }
}
