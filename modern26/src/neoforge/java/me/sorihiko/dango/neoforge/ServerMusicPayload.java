package me.sorihiko.dango.neoforge;

import me.sorihiko.dango.protocol.MusicProtocol;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Shared wire format for the 26.1.2, 26.2 and 26.3 NeoForge clients. */
public record ServerMusicPayload(byte[] bytes) implements CustomPacketPayload {
    public static final Type<ServerMusicPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("dangomusic", "channel"));
    public static final StreamCodec<RegistryFriendlyByteBuf, ServerMusicPayload> CODEC = StreamCodec.of(
            (buf, value) -> buf.writeBytes(value.bytes), buf -> {
                int size = buf.readableBytes();
                if (size > MusicProtocol.MAX_FRAME) {
                    buf.skipBytes(size);
                    return new ServerMusicPayload(new byte[0]);
                }
                byte[] bytes = new byte[size];
                buf.readBytes(bytes);
                return new ServerMusicPayload(bytes);
            });
    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
