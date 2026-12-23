package de.voicecrack.voiceNationCore.listeners;

import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.PlayerChatEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import de.voicecrack.voiceNationCore.config.PluginConfig;
import de.voicecrack.voiceNationCore.database.Database;
import de.voicecrack.voiceNationCore.managers.ChatBufferManager;
import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import de.voicecrack.voiceNationCore.managers.PunishmentManager;
import de.voicecrack.voiceNationCore.managers.ReportManager;
import de.voicecrack.voiceNationCore.messaging.PluginMessageBridge;
import de.voicecrack.voiceNationCore.util.Text;
import org.slf4j.Logger;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.UUID;

public final class CoreListener {
    private final ProxyServer server;
    private final Database database;
    private final PluginConfig config;
    private final PluginMessageBridge bridge;
    private final FriendManager friends;
    private final PartyManager parties;
    private final PunishmentManager punishments;
    private final ReportManager reports;
    private final ChatBufferManager chatBuffer;
    private final Logger logger;

    public CoreListener(ProxyServer server, Database database, PluginConfig config, PluginMessageBridge bridge,
                        FriendManager friends, PartyManager parties, PunishmentManager punishments,
                        ReportManager reports, ChatBufferManager chatBuffer, Logger logger) {
        this.server = server;
        this.database = database;
        this.config = config;
        this.bridge = bridge;
        this.friends = friends;
        this.parties = parties;
        this.punishments = punishments;
        this.reports = reports;
        this.chatBuffer = chatBuffer;
        this.logger = logger;
    }

    @Subscribe(order = PostOrder.FIRST)
    public EventTask onPreLogin(PreLoginEvent event) {
        return EventTask.async(() -> {
            try {
                punishments.activeBan(event.getUniqueId()).join().ifPresent(ban ->
                        event.setResult(PreLoginEvent.PreLoginComponentResult.denied(punishments.banScreen(ban))));
            } catch (RuntimeException exception) {
                logger.error("Unable to validate punishments for login {}.", event.getUsername(), exception);
                event.setResult(PreLoginEvent.PreLoginComponentResult.denied(
                        Text.message("<red>We could not verify your network status. Please try again shortly.")));
            }
        });
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        Player player = event.getPlayer();
        boolean bedrock = player.getUsername().startsWith(".");
        friends.updatePlayer(player, bedrock).whenComplete((ignored, error) -> {
            if (error != null) logger.error("Unable to update player cache for {}.", player.getUsername(), error);
        });
        punishments.loadMute(player.getUniqueId()).whenComplete((ignored, error) -> {
            if (error != null) logger.error("Unable to load active mute for {}.", player.getUsername(), error);
        });
    }

    @Subscribe(order = PostOrder.FIRST)
    public void onPlayerChat(PlayerChatEvent event) {
        Player player = event.getPlayer();
        String currentServer = player.getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("unknown");
        chatBuffer.add(player.getUniqueId(), currentServer, event.getMessage());
        if (punishments.onChat(player)) event.setResult(PlayerChatEvent.ChatResult.denied());
    }

    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent event) {
        event.getPlayer().getCurrentServer().ifPresent(connection ->
                parties.onServerChanged(event.getPlayer(), event.getPreviousServer(), connection.getServer()));
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!event.getIdentifier().equals(MinecraftChannelIdentifier.from("voicenation:main"))) return;
        if (!(event.getSource() instanceof ServerConnection)) return;
        try (DataInputStream input = new DataInputStream(event.dataAsInputStream())) {
            String action = input.readUTF();
            int count = input.readInt();
            if (count < 0 || count > 16) throw new IOException("Invalid VoiceNation payload argument count.");
            String[] values = new String[count];
            for (int i = 0; i < count; i++) values[i] = input.readUTF();
            switch (action) {
                case "REPORT_REPLAY_ID" -> {
                    if (values.length >= 2) {
                        reports.attachReplayId(Integer.parseInt(values[0]), values[1])
                                .whenComplete((ignored, error) -> {
                                    if (error != null) logger.error("Unable to attach replay ID to report.", error);
                                });
                        event.setResult(PluginMessageEvent.ForwardResult.handled());
                    }
                }
                case "PARTY_DATA_REQUEST" -> {
                    if (values.length > 0) {
                        try {
                            UUID playerId = UUID.fromString(values[0]);
                            parties.party(playerId).ifPresentOrElse(party -> {
                                Player player = server.getPlayer(playerId).orElse(null);
                                if (player != null) player.getCurrentServer().ifPresent(connection ->
                                        bridge.send(connection.getServer(), "PARTY_DATA_RESPONSE",
                                                party.leader().toString(), Boolean.toString(party.privateMode()),
                                                party.members().stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(","))));
                            }, () -> server.getPlayer(playerId).ifPresent(player -> player.getCurrentServer().ifPresent(connection ->
                                    bridge.send(connection.getServer(), "PARTY_DATA_RESPONSE", "", "false", ""))));
                            event.setResult(PluginMessageEvent.ForwardResult.handled());
                        } catch (IllegalArgumentException exception) {
                            logger.warn("Received a malformed party data request.");
                        }
                    }
                }
                case "RUN_COMMAND" -> {
                    if (values.length > 0 && event.getTarget() instanceof Player player) {
                        String command = values[0].strip();
                        String root = command.split("\\s+", 2)[0].toLowerCase(java.util.Locale.ROOT);
                        if (java.util.Set.of("friend", "f", "party", "p", "punish", "report").contains(root)) {
                            server.getCommandManager().executeAsync(player, command);
                            event.setResult(PluginMessageEvent.ForwardResult.handled());
                        }
                    }
                }
                default -> logger.debug("Ignoring unsupported VoiceNation plugin message: {}", action);
            }
        } catch (IOException | RuntimeException exception) {
            logger.warn("Received an invalid VoiceNation plugin message.", exception);
        }
    }
}
