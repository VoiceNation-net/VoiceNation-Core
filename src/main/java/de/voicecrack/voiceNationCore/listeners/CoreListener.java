package de.voicecrack.voiceNationCore.listeners;

import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.KickedFromServerEvent;
import com.velocitypowered.api.event.player.PlayerChatEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerPing;
import de.voicecrack.voiceNationCore.commands.RejoinCommand;
import de.voicecrack.voiceNationCore.api.VoiceNationCoreAPI;
import de.voicecrack.voiceNationCore.config.PluginConfig;
import de.voicecrack.voiceNationCore.database.Database;
import de.voicecrack.voiceNationCore.managers.ChatBufferManager;
import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.ManhuntRouter;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import de.voicecrack.voiceNationCore.managers.PunishmentManager;
import de.voicecrack.voiceNationCore.managers.ReportManager;
import de.voicecrack.voiceNationCore.managers.SessionTracker;
import de.voicecrack.voiceNationCore.messaging.PluginMessageBridge;
import de.voicecrack.voiceNationCore.util.Text;
import org.slf4j.Logger;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

public final class CoreListener {
    private static final int MAX_PLUGIN_MESSAGE_ARGUMENTS = 32767;
    private final ProxyServer server;
    private final Database database;
    private final PluginConfig config;
    private final PluginMessageBridge bridge;
    private final FriendManager friends;
    private final PartyManager parties;
    private final PunishmentManager punishments;
    private final ReportManager reports;
    private final ChatBufferManager chatBuffer;
    private final SessionTracker sessions;
    private final Logger logger;
    private final BiConsumer<String, String> matchStateHandler;
    private final ConcurrentMap<UUID, RejoinCommand.ReconnectSession> reconnectSessions;
    private final BiConsumer<UUID, String> reconnectForfeitHandler;
    private final BiConsumer<UUID, String> manhuntRoleUpdateHandler;
    private final ManhuntRouter manhuntRouter;
    private final ConcurrentMap<UUID, PendingServerStatus> pendingServerStatuses = new ConcurrentHashMap<>();
    private static final Set<String> MANHUNT_MATCH_STATES = Set.of(
            "WAITING", "STARTING", "WAITING_FOR_RUNNER", "HEADSTART", "INGAME", "PAUSED", "ENDING");

    public CoreListener(ProxyServer server, Database database, PluginConfig config, PluginMessageBridge bridge,
                        FriendManager friends, PartyManager parties, PunishmentManager punishments,
                        ReportManager reports, ChatBufferManager chatBuffer, SessionTracker sessions, Logger logger,
                        BiConsumer<String, String> matchStateHandler,
                        ConcurrentMap<UUID, RejoinCommand.ReconnectSession> reconnectSessions,
                        BiConsumer<UUID, String> reconnectForfeitHandler,
                        ManhuntRouter manhuntRouter,
                        BiConsumer<UUID, String> manhuntRoleUpdateHandler) {
        this.server = server;
        this.database = database;
        this.config = config;
        this.bridge = bridge;
        this.friends = friends;
        this.parties = parties;
        this.punishments = punishments;
        this.reports = reports;
        this.chatBuffer = chatBuffer;
        this.sessions = sessions;
        this.logger = logger;
        this.matchStateHandler = matchStateHandler;
        this.reconnectSessions = reconnectSessions;
        this.reconnectForfeitHandler = reconnectForfeitHandler;
        this.manhuntRouter = manhuntRouter;
        this.manhuntRoleUpdateHandler = manhuntRoleUpdateHandler;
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
        sessions.start(player);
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
        event.getPlayer().getCurrentServer().ifPresent(connection -> {
            bridge.send(connection, "PLAYER_SERVER", event.getPlayer().getUniqueId().toString(),
                    connection.getServer().getServerInfo().getName());
            RegisteredServer previous = event.getPreviousServer();
            if (previous == null || !previous.equals(connection.getServer())) {
                manhuntRoleUpdateHandler.accept(event.getPlayer().getUniqueId(), "0");
            }
            parties.onServerChanged(event.getPlayer(), event.getPreviousServer(), connection.getServer());
        });
    }

    @Subscribe(order = PostOrder.LAST)
    public void onServerPreConnect(ServerPreConnectEvent event) {
        RegisteredServer requested = event.getOriginalServer();
        String requestedName = requested.getServerInfo().getName();
        if (!parties.isManhuntServerName(requestedName)) return;

        RejoinCommand.ReconnectSession session = reconnectSessions.get(event.getPlayer().getUniqueId());
        if (session != null && session.expiresAtMillis() <= System.currentTimeMillis()) {
            reconnectSessions.remove(event.getPlayer().getUniqueId(), session);
            session = null;
        }
        if (session != null && session.serverName().equalsIgnoreCase(requestedName)) {
            event.setResult(ServerPreConnectEvent.ServerResult.allowed(requested));
            return;
        }

        Optional<RegisteredServer> destination = manhuntRouter.resolve(event.getPlayer(), requested);
        if (destination.isPresent()) {
            if (!destination.get().equals(requested)) {
                event.setResult(ServerPreConnectEvent.ServerResult.allowed(destination.get()));
            }
            return;
        }

        event.getPlayer().sendMessage(Text.message(
                "<red>All Manhunt servers are currently full or in a match. Please try again in a moment!</red>"));
        event.setResult(ServerPreConnectEvent.ServerResult.denied());
    }

    @Subscribe
    public void onKickedFromServer(KickedFromServerEvent event) {
        if (!event.kickedDuringServerConnect() || event.getPlayer().getCurrentServer().isEmpty()) {
            return;
        }
        event.setResult(KickedFromServerEvent.Notify.create(Text.message(
                "<red>This game mode is currently unavailable or under maintenance.")));
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!event.getIdentifier().equals(MinecraftChannelIdentifier.from("voicenation:main"))) return;
        if (!(event.getSource() instanceof ServerConnection connection)) return;
        Player sender = connection.getPlayer();
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        try (DataInputStream in = new DataInputStream(event.dataAsInputStream())) {
            String action = in.readUTF();
            int argCount = in.readInt();
            if (argCount < 0 || argCount > MAX_PLUGIN_MESSAGE_ARGUMENTS) {
                throw new IOException("Invalid VoiceNation payload argument count.");
            }
            String[] args = new String[argCount];
            for (int i = 0; i < argCount; i++) args[i] = in.readUTF();
            if (in.available() != 0) throw new IOException("Unexpected trailing VoiceNation payload bytes.");
            switch (action) {
                case "EXECUTE_PUNISH" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    if (isReportPunishPayload(sender, args)) punishReport(sender, args);
                    else executePunish(sender, args);
                }
                case "EXECUTE_REPORT" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    executeReport(sender, args);
                }
                case "REPORT_PUNISH" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    punishReport(sender, args);
                }
                case "REPORT_ACCEPT" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    acceptReport(sender, args);
                }
                case "REPORT_DENY" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    denyReport(sender, args);
                }
                case "FRIEND_JUMP" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    jumpToFriend(sender, args);
                }
                case "PARTY_ACTION" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    partyAction(sender, args);
                }
                case "REPORT_REPLAY_ID" -> {
                    if (args.length != 2) {
                        invalidPayload(sender, "REPORT_REPLAY_ID");
                    } else {
                        try {
                            int reportId = Integer.parseInt(args[0].trim());
                            if (reportId <= 0 || args[1].isBlank()) {
                                invalidPayload(sender, "REPORT_REPLAY_ID");
                            } else {
                                reports.attachReplayId(reportId, args[1]).whenComplete((ignored, error) -> {
                                    if (error != null) logger.error("Unable to attach replay ID to report.", error);
                                });
                                event.setResult(PluginMessageEvent.ForwardResult.handled());
                            }
                        } catch (NumberFormatException exception) {
                            invalidPayload(sender, "REPORT_REPLAY_ID");
                        }
                    }
                }
                case "PARTY_DATA_REQUEST" -> {
                    if (args.length == 1) {
                        try {
                            UUID playerId = UUID.fromString(args[0]);
                            parties.partyForParticipant(playerId).ifPresentOrElse(party -> {
                                Player player = server.getPlayer(playerId).orElse(null);
                                if (player != null) player.getCurrentServer().ifPresent(playerConnection ->
                                        bridge.send(playerConnection.getServer(), "PARTY_DATA_RESPONSE",
                                                player.getUniqueId().toString(), player.getUsername(),
                                                party.leader().toString(), Boolean.toString(party.privateMode()),
                                                party.membersAndInvites().stream().map(UUID::toString)
                                                        .collect(java.util.stream.Collectors.joining(","))));
                            }, () -> server.getPlayer(playerId).ifPresent(player ->
                                    player.getCurrentServer().ifPresent(playerConnection ->
                                    bridge.send(playerConnection.getServer(), "PARTY_DATA_RESPONSE",
                                            player.getUniqueId().toString(), player.getUsername(),
                                            "", "false", ""))));
                            event.setResult(PluginMessageEvent.ForwardResult.handled());
                        } catch (IllegalArgumentException exception) {
                            logger.warn("Received a malformed party data request.");
                        }
                    } else {
                        invalidPayload(sender, "PARTY_DATA_REQUEST");
                    }
                }
                case "SERVER_STATUS_REQUEST" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    requestServerStatus(connection, args);
                }
                case "SERVER_COUNTS_REQUEST" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    requestServerCounts(connection, args);
                }
                case "MANHUNT_STATUS" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    updateManhuntStatus(connection, args);
                }
                case "MATCH_STATE" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    updateManhuntMatchState(connection, sender, args);
                }
                case "MANHUNT_ROLE_UPDATE" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    updateManhuntRoleOrder(connection, sender, args);
                }
                case "MANHUNT_REJOIN_FORFEIT" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    clearManhuntReconnectSession(connection, sender, args);
                }
                case "MANHUNT_ROUTE_REQUEST" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    String sourceServer = connection.getServer().getServerInfo().getName();
                    String playerServer = sender.getCurrentServer()
                            .map(current -> current.getServer().getServerInfo().getName()).orElse("");
                    if (args.length != 0 || !parties.isManhuntServerName(sourceServer)
                            || !sourceServer.equalsIgnoreCase(playerServer)) {
                        invalidPayload(sender, "MANHUNT_ROUTE_REQUEST");
                    } else {
                        manhuntRouter.connectToBestServer(sender, sourceServer);
                    }
                }
                case "PLAYTIME_RESPONSE" -> {
                    event.setResult(PluginMessageEvent.ForwardResult.handled());
                    sessions.receivePlaytimeResponse(connection, args);
                }
                case "RUN_COMMAND" -> {
                    runProxyCommand(args);
                }
                default -> logger.debug("Ignoring unsupported VoiceNation plugin message: {}", action);
            }
        } catch (IOException | RuntimeException exception) {
            logger.warn("Failed to process backend request", exception);
            sender.sendMessage(Text.message("<red>Unable to process the backend request."));
        }
    }

    private void updateManhuntStatus(ServerConnection source, String[] args) {
        String serverName = source.getServer().getServerInfo().getName();
        if (!parties.isManhuntServerName(serverName)) {
            logger.warn("Ignoring MANHUNT_STATUS from non-Manhunt server {}.", serverName);
            return;
        }
        if (args.length == 2) {
            updateLegacyManhuntStatus(serverName, args);
            return;
        }
        if (args.length != 5) {
            logger.warn("Ignoring MANHUNT_STATUS with an invalid field count.");
            return;
        }
        String state = args[0].toUpperCase(java.util.Locale.ROOT);
        if (!MANHUNT_MATCH_STATES.contains(state)) {
            logger.warn("Ignoring MANHUNT_STATUS with an invalid state from {}.", serverName);
            return;
        }
        try {
            int onlineCount = Integer.parseInt(args[1]);
            int maxPlayers = Integer.parseInt(args[2]);
            if (onlineCount < 0 || maxPlayers < 1) {
                logger.warn("Ignoring MANHUNT_STATUS with invalid player counts from {}.", serverName);
                return;
            }
            if (!args[3].equalsIgnoreCase("true") && !args[3].equalsIgnoreCase("false")) {
                logger.warn("Ignoring MANHUNT_STATUS with invalid party-lock value from {}.", serverName);
                return;
            }
            Set<UUID> allowedUuids = new java.util.HashSet<>();
            if (!args[4].isBlank()) {
                for (String value : args[4].split(",")) allowedUuids.add(UUID.fromString(value));
            }
            manhuntRouter.updateStatus(serverName, state, onlineCount, maxPlayers,
                    Boolean.parseBoolean(args[3]), allowedUuids);
            parties.updateManhuntStatus(serverName, onlineCount, maxPlayers);
            matchStateHandler.accept(serverName, state);
        } catch (NumberFormatException exception) {
            logger.warn("Ignoring MANHUNT_STATUS with invalid player counts from {}.", serverName);
        } catch (IllegalArgumentException exception) {
            logger.warn("Ignoring MANHUNT_STATUS with invalid allowed UUIDs from {}.", serverName);
        }
    }

    private void updateLegacyManhuntStatus(String serverName, String[] args) {
        try {
            int queuedPlayers = Integer.parseInt(args[0]);
            int maxPlayers = Integer.parseInt(args[1]);
            if (queuedPlayers < 0 || maxPlayers < 1) {
                logger.warn("Ignoring MANHUNT_STATUS with invalid player counts from {}.", serverName);
                return;
            }
            parties.updateManhuntStatus(serverName, queuedPlayers, maxPlayers);
        } catch (NumberFormatException exception) {
            logger.warn("Ignoring MANHUNT_STATUS with invalid player counts from {}.", serverName);
        }
    }

    private void updateManhuntMatchState(ServerConnection source, Player sender, String[] args) {
        String serverName = source.getServer().getServerInfo().getName();
        String senderServer = sender.getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (args.length != 1 || !parties.isManhuntServerName(serverName)
                || !serverName.equalsIgnoreCase(senderServer)
                || !MANHUNT_MATCH_STATES.contains(args[0])) {
            invalidPayload(sender, "MATCH_STATE");
            return;
        }
        matchStateHandler.accept(serverName, args[0]);
    }

    private void updateManhuntRoleOrder(ServerConnection source, Player sender, String[] args) {
        String serverName = source.getServer().getServerInfo().getName();
        String senderServer = sender.getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (args.length != 2 || !parties.isManhuntServerName(serverName)
                || !serverName.equalsIgnoreCase(senderServer)) {
            invalidPayload(sender, "MANHUNT_ROLE_UPDATE");
            return;
        }
        try {
            UUID playerId = UUID.fromString(args[0]);
            if (!playerId.equals(sender.getUniqueId())
                    || !Set.of("0", "1", "2", "3", "4").contains(args[1])) {
                invalidPayload(sender, "MANHUNT_ROLE_UPDATE");
                return;
            }
            manhuntRoleUpdateHandler.accept(playerId, args[1]);
        } catch (IllegalArgumentException exception) {
            invalidPayload(sender, "MANHUNT_ROLE_UPDATE");
        }
    }

    private void clearManhuntReconnectSession(ServerConnection source, Player sender, String[] args) {
        String serverName = source.getServer().getServerInfo().getName();
        String senderServer = sender.getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (args.length != 1 || !parties.isManhuntServerName(serverName)
                || !serverName.equalsIgnoreCase(senderServer)) {
            invalidPayload(sender, "MANHUNT_REJOIN_FORFEIT");
            return;
        }
        try {
            reconnectForfeitHandler.accept(UUID.fromString(args[0]), serverName);
        } catch (IllegalArgumentException exception) {
            invalidPayload(sender, "MANHUNT_REJOIN_FORFEIT");
        }
    }

    private void requestServerCounts(ServerConnection source, String[] args) {
        if (args.length != 1) {
            logger.warn("Ignoring SERVER_COUNTS_REQUEST with an invalid field count.");
            return;
        }
        UUID requestId;
        try {
            requestId = UUID.fromString(args[0]);
        } catch (IllegalArgumentException exception) {
            logger.warn("Ignoring SERVER_COUNTS_REQUEST with an invalid request ID.");
            return;
        }

        Map<String, Integer> counts = new TreeMap<>();
        for (RegisteredServer registeredServer : server.getAllServers()) {
            String name = registeredServer.getServerInfo().getName().toLowerCase(Locale.ROOT);
            counts.put(name, registeredServer.getPlayersConnected().size());
        }
        if (3L + counts.size() * 2L > MAX_PLUGIN_MESSAGE_ARGUMENTS) {
            logger.warn("Could not return all server counts: too many registered servers ({}).", counts.size());
            return;
        }

        String[] response = new String[3 + counts.size() * 2];
        response[0] = requestId.toString();
        response[1] = Integer.toString(server.getPlayerCount());
        response[2] = Integer.toString(counts.size());
        int index = 3;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            response[index++] = entry.getKey();
            response[index++] = Integer.toString(entry.getValue());
        }
        if (!bridge.send(source.getServer(), "SERVER_COUNTS_RESPONSE", response)) {
            logger.warn("Could not send SERVER_COUNTS_RESPONSE to backend {}.",
                    source.getServer().getServerInfo().getName());
        }
    }

    private void requestServerStatus(ServerConnection source, String[] args) {
        if (args.length != 3 || args[0].isBlank() || args[1].isBlank() || args[2].isBlank()) {
            logger.warn("Ignoring SERVER_STATUS_REQUEST with an invalid field count or empty fields.");
            return;
        }
        UUID requestId;
        UUID viewerId;
        try {
            requestId = UUID.fromString(args[0]);
            viewerId = UUID.fromString(args[1]);
        } catch (IllegalArgumentException exception) {
            logger.warn("Ignoring SERVER_STATUS_REQUEST with an invalid request or player UUID.");
            return;
        }
        String sourceServer = source.getServer().getServerInfo().getName();
        Player requester = server.getPlayer(viewerId).orElse(null);
        String requesterServer = requester == null ? "" : requester.getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (requester == null || !requesterServer.equalsIgnoreCase(sourceServer)) {
            logger.warn("Ignoring SERVER_STATUS_REQUEST from a player not connected to its source backend.");
            return;
        }
        PendingServerStatus pending = new PendingServerStatus(viewerId, source.getServer(), sourceServer, args[2]);
        if (pendingServerStatuses.putIfAbsent(requestId, pending) != null) {
            logger.warn("Ignoring duplicate SERVER_STATUS_REQUEST ID {}.", requestId);
            return;
        }
        if (sourceServer.equalsIgnoreCase(args[2])) {
            completeServerStatus(requestId, true, source.getServer().getPlayersConnected().size());
            return;
        }
        RegisteredServer target = server.getServer(args[2]).orElse(null);
        if (target == null) {
            completeServerStatus(requestId, false, 0);
            return;
        }
        try {
            target.ping().orTimeout(800, TimeUnit.MILLISECONDS).whenComplete((ping, error) -> {
                boolean online = error == null && ping != null;
                int playerCount = online
                        ? ping.getPlayers().map(ServerPing.Players::getOnline).orElse(0)
                        : 0;
                completeServerStatus(requestId, online, Math.max(0, playerCount));
            });
        } catch (RuntimeException exception) {
            logger.debug("Could not check availability of backend {}.", args[2], exception);
            completeServerStatus(requestId, false, 0);
        }
    }

    private void completeServerStatus(UUID requestId, boolean online, int playerCount) {
        PendingServerStatus pending = pendingServerStatuses.remove(requestId);
        if (pending == null) return;
        Player requester = server.getPlayer(pending.requesterUuid()).orElse(null);
        String currentServer = requester == null ? "" : requester.getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (requester == null || !currentServer.equalsIgnoreCase(pending.requesterServer())) return;
        bridge.send(pending.replyServer(), "SERVER_STATUS_RESPONSE", requestId.toString(),
                pending.requesterUuid().toString(), pending.targetServer(), Boolean.toString(online),
                Integer.toString(playerCount));
    }

    private record PendingServerStatus(UUID requesterUuid, RegisteredServer replyServer, String requesterServer,
                                       String targetServer) {}

    private void runProxyCommand(String[] args) {
        if (args.length != 3 || args[0].isBlank() || args[1].isBlank() || args[2].isBlank()) {
            logger.warn("Ignoring backend command request with an invalid viewer header or command.");
            return;
        }

        UUID viewerUuid;
        try {
            viewerUuid = UUID.fromString(args[0].trim());
        } catch (IllegalArgumentException exception) {
            logger.warn("Ignoring backend command request without a valid viewer UUID.");
            return;
        }
        Player player = server.getPlayer(viewerUuid).orElse(null);
        if (player == null) {
            logger.warn("Ignoring backend command request for offline viewer {}.", viewerUuid);
            return;
        }

        String command = args[2].strip();
        if (command.startsWith("/")) command = command.substring(1).stripLeading();
        if (command.isBlank()) return;
        String root = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (!java.util.Set.of("friend", "f", "party", "p", "punish", "report", "ban", "mute", "kick", "warn",
                "reportreview", "reportdeny", "reportaccept").contains(root)) {
            logger.debug("Ignoring unsupported backend command request: {}", root);
            return;
        }
        server.getCommandManager().executeAsync(player, command);
    }

    private void executePunish(Player moderator, String[] values) {
        TargetPayload payload = targetPayload(values, 0);
        if (payload == null || (values.length != payload.nextIndex() + 2
                && values.length != payload.nextIndex() + 3)) {
            invalidPayload(moderator, "EXECUTE_PUNISH");
            return;
        }
        String category = values[payload.nextIndex()].trim();
        String evidence = values.length > payload.nextIndex() + 1
                ? values[payload.nextIndex() + 1].strip()
                : "";
        if (category.isBlank() || evidence.isBlank()) {
            moderator.sendMessage(Text.message("<red>A punishment category and evidence are required."));
            return;
        }
        resolveTarget(payload).thenAccept(target -> {
            if (target.isEmpty()) {
                moderator.sendMessage(Text.message("<red>Player was not found."));
                return;
            }
            String replayId = values.length > payload.nextIndex() + 2 ? values[payload.nextIndex() + 2] : null;
            punishments.punish(moderator, target.get(), category, evidence, replayId)
                    .whenComplete((applied, error) -> reportActionResult(moderator, "EXECUTE_PUNISH", error,
                            () -> moderator.sendMessage(Text.message("<green>Applied <white>" +
                                    applied.punishment().type() + "</white> punishment <#FF55FF>#" +
                                    applied.punishment().id() + "."))));
        }).exceptionally(error -> {
            reportActionResult(moderator, "EXECUTE_PUNISH", error, () -> {});
            return null;
        });
    }

    private static boolean isReportPunishPayload(Player player, String[] values) {
        if (values.length != 4 && values.length != 5) return false;
        if (!values[0].equals(player.getUniqueId().toString())) return false;
        int reportIdIndex = values.length == 4 ? 1 : 2;
        try {
            return Integer.parseInt(values[reportIdIndex].trim()) > 0;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    private void executeReport(Player reporter, String[] values) {
        TargetPayload payload = targetPayload(values, 0);
        if (payload == null || (values.length != payload.nextIndex() + 2
                && values.length != payload.nextIndex() + 3)) {
            invalidPayload(reporter, "EXECUTE_REPORT");
            return;
        }
        if (values[payload.nextIndex()].isBlank()) {
            invalidPayload(reporter, "EXECUTE_REPORT");
            return;
        }
        resolveTarget(payload).thenAccept(target -> {
            if (target.isEmpty()) {
                reporter.sendMessage(Text.message("<red>Player was not found."));
                return;
            }
            String serverName = values.length > payload.nextIndex() + 2
                    ? values[payload.nextIndex() + 2]
                    : reporter.getCurrentServer().map(current ->
                            current.getServer().getServerInfo().getName()).orElse("unknown");
            reports.create(reporter, target.get(), values[payload.nextIndex()],
                            values[payload.nextIndex() + 1], serverName)
                    .whenComplete((created, error) -> reportActionResult(reporter, "EXECUTE_REPORT", error,
                            () -> reporter.sendMessage(Text.message("<green>Report <white>#" +
                                    created.report().id() + "</white> submitted."))));
        }).exceptionally(error -> {
            reportActionResult(reporter, "EXECUTE_REPORT", error, () -> {});
            return null;
        });
    }

    private void punishReport(Player player, String[] args) {
        ViewerPayload payload = viewerPayload(player, args, 3, "REPORT_PUNISH");
        if (payload == null) return;
        if (args.length != payload.offset() + 3) {
            invalidPayload(payload.viewer(), "REPORT_PUNISH");
            return;
        }
        final int reportId;
        try {
            reportId = Integer.parseInt(args[payload.offset()].trim());
        } catch (NumberFormatException exception) {
            invalidPayload(payload.viewer(), "REPORT_PUNISH");
            return;
        }
        String category = args[payload.offset() + 1].strip();
        String evidence = args[payload.offset() + 2].strip();
        if (reportId <= 0 || category.isBlank()) {
            invalidPayload(payload.viewer(), "REPORT_PUNISH");
            return;
        }
        if (evidence.isBlank()) {
            payload.viewer().sendMessage(Text.message("<red>A punishment reason is required."));
            return;
        }
        VoiceNationCoreAPI.get().acceptReportAndPunish(
                        reportId, category, evidence, payload.viewer().getUsername())
                .whenComplete((result, error) -> reportActionResult(payload.viewer(), "REPORT_PUNISH", error, () ->
                        payload.viewer().sendMessage(Text.message("<green>Applied punishment <white>#" +
                                result.punishment().id() + "</white> to report <#FF55FF>#" + reportId + "."))));
    }

    private void denyReport(Player player, String[] args) {
        ViewerPayload payload = viewerPayload(player, args, 1, "REPORT_DENY");
        if (payload == null) return;
        if (args.length != payload.offset() + 1) {
            invalidPayload(player, "REPORT_DENY");
            return;
        }
        final int reportId;
        try {
            reportId = Integer.parseInt(args[payload.offset()].trim());
        } catch (NumberFormatException exception) {
            invalidPayload(payload.viewer(), "REPORT_DENY");
            return;
        }
        if (reportId <= 0) {
            invalidPayload(payload.viewer(), "REPORT_DENY");
            return;
        }
        reports.denyReport(reportId, payload.viewer().getUsername())
                .whenComplete((denied, error) -> reportActionResult(payload.viewer(), "REPORT_DENY", error, () -> {
                    if (!denied) {
                        payload.viewer().sendMessage(Text.message("<red>Report not found or already resolved."));
                    } else {
                        payload.viewer().sendMessage(Text.message("<green>Report <white>#" + reportId + "</white> denied."));
                    }
                }));
    }

    private void acceptReport(Player player, String[] args) {
        ViewerPayload payload = viewerPayload(player, args, 1, "REPORT_ACCEPT");
        if (payload == null) return;
        if (args.length != payload.offset() + 1) {
            invalidPayload(payload.viewer(), "REPORT_ACCEPT");
            return;
        }
        final int reportId;
        try {
            reportId = Integer.parseInt(args[payload.offset()].trim());
        } catch (NumberFormatException exception) {
            invalidPayload(payload.viewer(), "REPORT_ACCEPT");
            return;
        }
        if (reportId <= 0) {
            invalidPayload(payload.viewer(), "REPORT_ACCEPT");
            return;
        }
        reports.acceptReport(reportId, payload.viewer().getUsername())
                .whenComplete((accepted, error) -> reportActionResult(payload.viewer(), "REPORT_ACCEPT", error, () ->
                        payload.viewer().sendMessage(Text.message(accepted
                                ? "<green>Report <white>#" + reportId + "</white> accepted."
                                : "<red>Report not found or already resolved."))));
    }

    private void jumpToFriend(Player player, String[] values) {
        TargetPayload payload = targetPayload(values, 0);
        if (payload == null || values.length != payload.nextIndex()) {
            invalidPayload(player, "FRIEND_JUMP");
            return;
        }
        resolveTarget(payload).thenAccept(found -> {
            if (found.isEmpty()) {
                player.sendMessage(Text.message("<red>That player is offline."));
                return;
            }
            FriendManager.PlayerRecord target = found.get();
            server.getPlayer(target.uuid()).ifPresentOrElse(friend ->
                    friend.getCurrentServer().ifPresentOrElse(targetConnection -> {
                        String targetServer = targetConnection.getServer().getServerInfo().getName();
                        if (parties.isPrivateServer(targetServer)) {
                            player.sendMessage(Text.message("<red>You cannot join a private round."));
                            return;
                        }
                        friends.areFriends(player.getUniqueId(), target.uuid()).whenComplete((isFriend, error) -> {
                            if (error != null) {
                                reportActionResult(player, "FRIEND_JUMP", error, () -> {});
                            } else if (!isFriend) {
                                player.sendMessage(Text.message("<red>You are not friends with that player."));
                            } else {
                                player.createConnectionRequest(targetConnection.getServer()).connect()
                                        .whenComplete((result, connectionError) -> {
                                            if (connectionError != null || result == null
                                                    || (!result.isSuccessful() && result.getStatus()
                                                    != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.SERVER_DISCONNECTED)) {
                                                player.sendMessage(Text.message("<red>This game mode is currently unavailable or under maintenance."));
                                            }
                                        });
                            }
                        });
                    }, () -> player.sendMessage(Text.message("<red>That player is not connected to a server."))),
                    () -> player.sendMessage(Text.message("<red>That player is offline.")));
        }).exceptionally(error -> {
            reportActionResult(player, "FRIEND_JUMP", error, () -> {});
            return null;
        });
    }

    private void partyAction(Player player, String[] values) {
        if (values.length == 0) {
            invalidPayload(player, "PARTY_ACTION");
            return;
        }
        String action = values[0].toLowerCase(Locale.ROOT);
        UUID actor = player.getUniqueId();
        try {
            switch (action) {
                case "leave" -> {
                    if (values.length != 1) invalidPayload(player, "PARTY_ACTION");
                    else parties.leave(actor);
                }
                case "private" -> {
                    if (values.length != 1) invalidPayload(player, "PARTY_ACTION");
                    else parties.togglePrivate(player);
                }
                case "invite", "accept", "deny", "kick", "promote" -> {
                    TargetPayload payload = targetPayload(values, 1);
                    if (payload == null || values.length != payload.nextIndex()) {
                        invalidPayload(player, "PARTY_ACTION");
                        return;
                    }
                    resolveTarget(payload).whenComplete((target, error) -> {
                        if (error != null) {
                            reportActionResult(player, "PARTY_ACTION", error, () -> {});
                            return;
                        }
                        if (target.isEmpty()) {
                            player.sendMessage(Text.message("<red>Player was not found."));
                            return;
                        }
                        UUID targetId = target.get().uuid();
                        try {
                            switch (action) {
                                case "invite" -> parties.invite(actor, targetId);
                                case "accept" -> parties.accept(actor, targetId);
                                case "deny" -> parties.deny(actor, targetId);
                                case "kick" -> parties.kick(actor, targetId);
                                case "promote" -> parties.promote(actor, targetId);
                                default -> throw new IllegalStateException("Unsupported party action.");
                            }
                        } catch (IllegalArgumentException | IllegalStateException exception) {
                            player.sendMessage(Text.message("<red>" + Text.escape(exception.getMessage())));
                        }
                    });
                }
                default -> {
                    logger.warn("Received unsupported PARTY_ACTION value: {}", action);
                    player.sendMessage(Text.message("<red>Unknown party action."));
                }
            }
        } catch (IllegalArgumentException | IllegalStateException exception) {
            player.sendMessage(Text.message("<red>" + Text.escape(exception.getMessage())));
        }
    }

    private ViewerPayload viewerPayload(Player transportPlayer, String[] args, int actionArgumentCount,
                                        String action) {
        int viewerArgumentCount = args.length - actionArgumentCount;
        if (viewerArgumentCount < 1 || viewerArgumentCount > 2) {
            invalidPayload(transportPlayer, action);
            return null;
        }

        final UUID viewerUuid;
        try {
            viewerUuid = UUID.fromString(args[0].trim());
        } catch (IllegalArgumentException exception) {
            invalidPayload(transportPlayer, action);
            return null;
        }
        Player viewer = server.getPlayer(viewerUuid).orElse(null);
        if (viewer == null) {
            logger.warn("Ignoring {} request for offline viewer {}.", action, viewerUuid);
            return null;
        }
        return new ViewerPayload(viewer, viewerArgumentCount);
    }

    private CompletableFuture<Optional<FriendManager.PlayerRecord>> resolveTarget(TargetPayload payload) {
        if (payload.uuid() != null) {
            return CompletableFuture.completedFuture(Optional.of(new FriendManager.PlayerRecord(
                    payload.uuid(), payload.name(), payload.name().startsWith("."))));
        }
        return friends.findPlayer(payload.name());
    }

    private static TargetPayload targetPayload(String[] values, int startIndex) {
        if (values.length <= startIndex || values[startIndex].isBlank()) return null;
        try {
            UUID uuid = UUID.fromString(values[startIndex]);
            if (values.length <= startIndex + 1 || values[startIndex + 1].isBlank()) return null;
            return new TargetPayload(uuid, values[startIndex + 1], startIndex + 2);
        } catch (IllegalArgumentException ignored) {
            return new TargetPayload(null, values[startIndex], startIndex + 1);
        }
    }

    private void invalidPayload(Player player, String action) {
        logger.warn("Received an invalid {} plugin message payload.", action);
        player.sendMessage(Text.message("<red>Unable to process the backend request."));
    }

    private void reportActionResult(Player player, String action, Throwable error, Runnable success) {
        if (error == null) {
            success.run();
            return;
        }
        logger.error("Unable to process {} plugin message for {}.", action, player.getUsername(), error);
        Throwable cause = error;
        while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? "The operation failed." : cause.getMessage();
        player.sendMessage(Text.message("<red>" + Text.escape(message)));
    }

    private record TargetPayload(UUID uuid, String name, int nextIndex) {}
    private record ViewerPayload(Player viewer, int offset) {}
}
