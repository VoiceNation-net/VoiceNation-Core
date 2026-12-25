package de.voicecrack.voiceNationCore.messaging;

import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

public final class PluginMessageBridge {
    private final ChannelIdentifier channel;

    public PluginMessageBridge(ChannelIdentifier channel) {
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
}
