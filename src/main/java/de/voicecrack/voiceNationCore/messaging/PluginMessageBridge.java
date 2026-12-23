package de.voicecrack.voiceNationCore.messaging;

import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

public final class PluginMessageBridge {
    private final ProxyServer server;
    private final ChannelIdentifier channel;

    public PluginMessageBridge(ProxyServer server, ChannelIdentifier channel) {
        this.server = server;
        this.channel = channel;
    }

    public boolean send(RegisteredServer target, String action, String... values) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                output.writeUTF(action);
                output.writeInt(values.length);
                for (String value : values) output.writeUTF(value == null ? "" : value);
            }
            return target.sendPluginMessage(channel, bytes.toByteArray());
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to encode a VoiceNation plugin message.", exception);
        }
    }

    public boolean sendToServer(String serverName, String action, String... values) {
        Optional<RegisteredServer> target = server.getServer(serverName);
        return target.isPresent() && send(target.get(), action, values);
    }

    public static String readString(byte[] data) throws IOException {
        return new String(data, StandardCharsets.UTF_8);
    }
}
