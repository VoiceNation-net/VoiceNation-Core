package de.voicecrack.voiceNationCore.commands;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import de.voicecrack.voiceNationCore.config.PluginConfig;
import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import de.voicecrack.voiceNationCore.managers.PunishmentManager;
import de.voicecrack.voiceNationCore.managers.ReportManager;
import de.voicecrack.voiceNationCore.managers.SessionTracker;
import de.voicecrack.voiceNationCore.messaging.PluginMessageBridge;
import de.voicecrack.voiceNationCore.util.Text;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

public final class CoreCommand implements SimpleCommand {
    private static final UUID CONSOLE_UUID = new UUID(0L, 0L);
    private static final List<String> FRIEND_SUBCOMMANDS = List.of("add", "accept", "deny", "remove", "jump", "list");
    private static final List<String> PARTY_SUBCOMMANDS = List.of("invite", "accept", "deny", "kick", "promote", "leave", "list", "private");
    private static final List<String> DIRECT_PUNISHMENT_DURATIONS =
            List.of("30m", "2h", "1d", "7d", "14d", "30d", "PERM");
    private final ProxyServer server;
    private final PluginConfig config;
    private final FriendManager friends;
    private final PartyManager parties;
    private final PunishmentManager punishments;
    private final ReportManager reports;
    private final PluginMessageBridge bridge;
    private final SessionTracker sessions;
    private final BiConsumer<UUID, String> clearReconnectSession;
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    public CoreCommand(ProxyServer server, PluginConfig config, FriendManager friends, PartyManager parties,
                      PunishmentManager punishments, ReportManager reports, PluginMessageBridge bridge,
                      SessionTracker sessions, BiConsumer<UUID, String> clearReconnectSession) {
        this.server = server;
        this.config = config;
        this.friends = friends;
        this.parties = parties;
        this.punishments = punishments;
        this.reports = reports;
        this.bridge = bridge;
        this.sessions = sessions;
        this.clearReconnectSession = clearReconnectSession;
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return switch (invocation.alias().toLowerCase(Locale.ROOT)) {
            case "punish" -> invocation.source().hasPermission("voicenation.staff.punish");
            case "checkpunish" -> invocation.source().hasPermission("voicenation.staff.check");
            case "unpunish" -> invocation.source().hasPermission("voicenation.staff.unpunish");
            case "reportreview", "reports" -> invocation.source().hasPermission("voicenation.staff.reports");
            case "reportdeny", "reportaccept" -> invocation.source().hasPermission("voicenation.staff.punish");
            case "ban", "mute", "kick", "warn" -> invocation.source().hasPermission("voicenation.staff.directpunish");
            case "alts", "sessions", "punishments" ->
                    invocation.source().hasPermission("voicenation.staff.check");
            case "adminspectate" -> invocation.source().hasPermission("voicenation.staff.spectate");
            default -> true;
        };
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource source = invocation.source();
        String root = invocation.alias().toLowerCase(Locale.ROOT);
        String[] args = invocation.arguments();
        try {
            switch (root) {
                case "playtime" -> {
                    showPlaytime(source, args);
                    return;
                }
                case "alts" -> {
                    showAlts(source, args);
                    return;
                }
                case "sessions" -> {
                    showSessions(source, args);
                    return;
                }
                case "punishments" -> {
                    showPunishments(source, args);
                    return;
                }
                case "adminspectate" -> {
                    adminSpectate(source, args);
                    return;
                }
                default -> {
                }
            }
            if (source instanceof Player player) {
                switch (root) {
                    case "friend", "f" -> friend(player, args);
                    case "party", "p" -> party(player, args, root.equals("p"));
                    case "hub", "lobby", "l" -> connectLobby(player);
                    case "leave" -> leave(player);
                    case "punish" -> punish(source, args);
                    case "checkpunish" -> checkPunish(source, args);
                    case "unpunish" -> unpunish(source, args);
                    case "ban", "mute", "kick", "warn" -> directPunish(source, root, args);
                    case "report" -> report(player, args);
                    case "reports" -> showReports(player);
                    case "reportreview" -> reviewReport(player, args);
                    case "reportdeny" -> denyReport(player, args);
                    case "reportaccept" -> acceptReport(player, args);
                    default -> player.sendMessage(Text.message("<red>Unknown command."));
                }

            } else if (source instanceof ConsoleCommandSource) {
                switch (root) {
                    case "punish" -> punish(source, args);
                    case "checkpunish" -> checkPunish(source, args);
                    case "unpunish" -> unpunish(source, args);
                    case "ban", "mute", "kick", "warn" -> directPunish(source, root, args);
                    default -> source.sendMessage(Text.message("<red>This command can only be used by a player."));
                }
            } else {
                source.sendMessage(Text.message("<red>This command can only be used by a player."));
            }
        } catch (IllegalArgumentException | IllegalStateException exception) {
            source.sendMessage(Text.message("<red>" + Text.escape(exception.getMessage())));
        }
    }

    private void showPlaytime(CommandSource source, String[] args) {
        if (args.length > 1 || (args.length == 0 && !(source instanceof Player))) {
            usageError(source, "/playtime [player]");
            return;
        }
        String name = args.length == 0 ? ((Player) source).getUsername() : args[0];
        Player online = server.getPlayer(name).orElse(null);
        if (online != null) {
            displayPlaytime(source, online.getUsername(), sessions.playtime(online.getUniqueId()));
            return;
        }
        friends.findPlayer(name).whenComplete((target, lookupError) -> {
            if (lookupError != null) {
                error(source, lookupError);
            } else if (target.isEmpty()) {
                source.sendMessage(Text.message("<red>Player was not found."));
            } else {
                displayPlaytime(source, target.get().username(), sessions.storedPlaytime(target.get().uuid()));
            }
        });
    }

    private void displayPlaytime(CommandSource source, String username, CompletableFuture<Long> playtime) {
        playtime.whenComplete((seconds, error) -> complete(source, error, () ->
                source.sendMessage(Text.message("<yellow>" + Text.escape(username)
                        + " <gray>has played for <white>" + formatDuration(seconds) + "</white>."))));
    }

    private void showAlts(CommandSource source, String[] args) {
        if (args.length != 1) {
            usageError(source, "/alts <player>");
            return;
        }
        friends.findPlayer(args[0]).whenComplete((target, lookupError) -> {
            if (lookupError != null) {
                error(source, lookupError);
            } else if (target.isEmpty()) {
                source.sendMessage(Text.message("<red>Player was not found."));
            } else {
                sessions.alts(target.get().uuid()).whenComplete((alts, error) -> complete(source, error, () -> {
                    source.sendMessage(Text.message("<#FF55FF>Accounts sharing past IPs with <white>"
                            + Text.escape(target.get().username()) + "</white>:"));
                    if (alts.isEmpty()) source.sendMessage(Text.message("<gray>No other accounts were found."));
                    for (SessionTracker.AltRecord alt : alts) {
                        boolean online = server.getPlayer(alt.uuid()).isPresent();
                        String status = online ? "<green>Online</green>"
                                : alt.banned() ? "<red>Banned</red>" : "<gray>Offline</gray>";
                        source.sendMessage(Text.message("<gray>" + Text.escape(alt.username()) + " <dark_gray>("
                                + alt.uuid() + ") <gray>┃ " + status + " <dark_gray>┃ <gray>Last seen: <white>"
                                + formatDate(alt.lastSeen())));
                    }
                }));
            }
        });
    }

    private void showSessions(CommandSource source, String[] args) {
        if (args.length != 1) {
            usageError(source, "/sessions <player>");
            return;
        }
        friends.findPlayer(args[0]).whenComplete((target, lookupError) -> {
            if (lookupError != null) {
                error(source, lookupError);
            } else if (target.isEmpty()) {
                source.sendMessage(Text.message("<red>Player was not found."));
            } else {
                sessions.sessions(target.get().uuid()).whenComplete((records, error) -> complete(source, error, () -> {
                    source.sendMessage(Text.message("<#FF55FF>Recent sessions for <white>"
                            + Text.escape(target.get().username()) + "</white>:"));
                    if (records.isEmpty()) source.sendMessage(Text.message("<gray>No sessions were found."));
                    for (SessionTracker.SessionRecord record : records) {
                        String logout = record.logoutAt() == null ? "Online" : formatDate(record.logoutAt());
                        source.sendMessage(Text.message("<gray>Login: <white>" + formatDate(record.loginAt())
                                + " <dark_gray>┃ <gray>Logout: <white>" + logout + " <dark_gray>┃ "
                                + "<gray>Duration: <white>" + formatDuration(record.durationSeconds())
                                + " <dark_gray>┃ <gray>IP: <white>" + Text.escape(record.ipAddress())));
                    }
                }));
            }
        });
    }

    private void showPunishments(CommandSource source, String[] args) {
        if (args.length != 1) {
            usageError(source, "/punishments <player>");
            return;
        }
        friends.findPlayer(args[0]).whenComplete((target, lookupError) -> {
            if (lookupError != null) {
                error(source, lookupError);
            } else if (target.isEmpty()) {
                source.sendMessage(Text.message("<red>Player was not found."));
            } else {
                punishments.history(target.get().uuid()).whenComplete((history, error) -> complete(source, error, () -> {
                    source.sendMessage(Text.message("<#FF55FF>Punishment history for <white>"
                            + Text.escape(target.get().username()) + "</white>:"));
                    if (history.isEmpty()) source.sendMessage(Text.message("<gray>No punishments were found."));
                    long now = System.currentTimeMillis();
                    for (var punishment : history) {
                        String status = punishment.revokedBy() != null ? "REVOKED"
                                : punishment.active() && (punishment.expiresAt() == 0
                                || punishment.expiresAt() > now) ? "ACTIVE" : "EXPIRED";
                        String color = status.equals("ACTIVE") ? "green"
                                : status.equals("EXPIRED") ? "gray" : "red";
                        source.sendMessage(Text.message("<#FF55FF>#" + punishment.id() + "</#FF55FF> "
                                + "<gray>" + Text.escape(punishment.type()) + " <dark_gray>┃ <gray>Category: <white>"
                                + Text.escape(punishment.category()) + " <dark_gray>┃ <gray>Reason: <white>"
                                + Text.escape(punishment.reason()) + " <dark_gray>┃ <gray>Evidence: <white>"
                                + Text.escape(punishment.evidence()) + " <dark_gray>┃ <gray>Moderator: <white>"
                                + Text.escape(punishment.moderatorName()) + " <dark_gray>┃ <gray>Date: <white>"
                                + formatDate(Instant.ofEpochMilli(punishment.createdAt()))
                                + " <dark_gray>┃ <" + color + ">" + status + "</" + color + ">"));
                    }
                }));
            }
        });
    }

    private void adminSpectate(CommandSource source, String[] args) {
        if (!(source instanceof Player admin)) {
            source.sendMessage(Text.message("<red>This command can only be used by a player."));
            return;
        }
        if (args.length > 1) {
            usageError(source, "/adminspectate [player|off]");
            return;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("off")) {
            boolean sent = admin.getCurrentServer().map(connection ->
                    bridge.send(connection.getServer(), "ADMIN_SPECTATE_STOP", admin.getUniqueId().toString()))
                    .orElse(false);
            admin.sendMessage(Text.message(sent ? "<gray>Admin spectate stop requested."
                    : "<red>Could not reach your current server."));
            return;
        }
        server.getPlayer(args[0]).ifPresentOrElse(target -> target.getCurrentServer().ifPresentOrElse(connection -> {
            RegisteredServer destination = connection.getServer();
            boolean sameServer = admin.getCurrentServer().map(current ->
                    current.getServer().getServerInfo().getName()
                            .equalsIgnoreCase(destination.getServerInfo().getName())).orElse(false);
            if (sameServer) {
                sendAdminSpectateStart(admin, target, destination);
                return;
            }
            admin.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
                if (error != null || result == null || !result.isSuccessful()) {
                    admin.sendMessage(Text.message("<red>Could not connect you to the target's server."));
                } else {
                    sendAdminSpectateStart(admin, target, destination);
                }
            });
        }, () -> admin.sendMessage(Text.message("<red>The target is not connected to a server."))),
                () -> admin.sendMessage(Text.message("<red>That player is not online.")));
    }

    private void sendAdminSpectateStart(Player admin, Player target, RegisteredServer destination) {
        boolean sent = bridge.send(destination, "ADMIN_SPECTATE_START",
                admin.getUniqueId().toString(), target.getUniqueId().toString());
        admin.sendMessage(Text.message(sent ? "<green>Admin spectate started for <white>"
                + Text.escape(target.getUsername()) + "</white>."
                : "<red>Could not start admin spectate on the target's server."));
    }

    private static String formatDuration(long seconds) {
        long days = seconds / 86_400;
        long hours = seconds % 86_400 / 3_600;
        long minutes = seconds % 3_600 / 60;
        long remainingSeconds = seconds % 60;
        return (days > 0 ? days + "d " : "")
                + (hours > 0 || days > 0 ? hours + "h " : "")
                + (minutes > 0 || hours > 0 || days > 0 ? minutes + "m " : "")
                + remainingSeconds + "s";
    }

    private static String formatDate(Instant instant) {
        return DATE_FORMAT.format(instant);
    }

    private void friend(Player player, String[] args) {
        if (args.length == 0) {
            player.sendMessage(Text.message("<gray>Usage: <white>/friend <add|accept|deny|remove|list|jump> [player]"));
            return;
        }
        boolean implicitAdd = args.length == 1
                && !FRIEND_SUBCOMMANDS.contains(args[0].toLowerCase(Locale.ROOT));
        String action = implicitAdd ? "add" : args[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "list" -> friends.list(player.getUniqueId()).whenComplete((list, error) -> complete(player, error, () -> {
                if (list.isEmpty()) player.sendMessage(Text.message("<gray>You do not have any friends yet."));
                else player.sendMessage(Text.message("<#FF55FF>Friends <dark_gray>┃ <white>" +
                        list.stream().map(friend -> Text.escape(friend.username())).collect(java.util.stream.Collectors.joining("<gray>, <white>"))));
            }));
            case "add", "accept", "deny", "remove", "jump" -> {
                if (!implicitAdd && args.length < 2) {
                    player.sendMessage(Text.message("<gray>Usage: <white>/friend " + action + " <player>"));
                    return;
                }
                String name = implicitAdd ? args[0] : args[1];
                friends.findPlayer(name).whenComplete((found, lookupError) -> {
                    if (lookupError != null) {
                        error(player, lookupError);
                        return;
                    }
                    if (found.isEmpty()) {
                        player.sendMessage(Text.message("<red>Player <white>" + Text.escape(name) + "</white> was not found."));
                        return;
                    }
                    FriendManager.PlayerRecord target = found.get();
                    if (target.uuid().equals(player.getUniqueId())) {
                        player.sendMessage(Text.message("<red>You cannot use this command on yourself."));
                        return;
                    }
                    switch (action) {
                        case "add" -> {
                            friends.request(player.getUniqueId(), target.uuid()).whenComplete((v, error) -> {
                                complete(player, error, () -> player.sendMessage(Text.message(
                                        "<green>Friend request sent to <white>" + Text.escape(target.username()) + "</white>.")));
                                if (error == null) server.getPlayer(target.uuid()).ifPresent(recipient ->
                                        recipient.sendMessage(Text.message(
                                                "<#FF55FF>" + Text.escape(player.getUsername()) + " <gray>sent you a friend request. " +
                                                        "<click:run_command:'/friend accept " + Text.escape(player.getUsername()) + "'><hover:show_text:'<green>Accept request'><green>[Accept]</green></hover></click> " +
                                                        "<click:run_command:'/friend deny " + Text.escape(player.getUsername()) + "'><hover:show_text:'<red>Deny request'><red>[Deny]</red></hover></click>")));
                            });
                        }
                        case "accept" -> friends.accept(player.getUniqueId(), target.uuid()).whenComplete((v, error) ->
                                complete(player, error, () -> player.sendMessage(Text.message("<green>You are now friends with <white>" + Text.escape(target.username()) + "</white>."))));
                        case "deny" -> friends.deny(player.getUniqueId(), target.uuid()).whenComplete((v, error) ->
                                complete(player, error, () -> player.sendMessage(Text.message("<gray>Friend request denied."))));
                        case "remove" -> friends.remove(player.getUniqueId(), target.uuid()).whenComplete((v, error) ->
                                complete(player, error, () -> player.sendMessage(Text.message("<green>Friend removed."))));
                        case "jump" -> jumpToFriend(player, target);
                        default -> {}
                    }
                });
            }
            default -> player.sendMessage(Text.message("<red>Unknown friend subcommand."));
        }
    }

    private void jumpToFriend(Player player, FriendManager.PlayerRecord target) {
        server.getPlayer(target.uuid()).ifPresentOrElse(friend -> {
            friend.getCurrentServer().ifPresentOrElse(connection -> {
                String serverName = connection.getServer().getServerInfo().getName();
                if (parties.isPrivateServer(serverName)) {
                    player.sendMessage(Text.message("<red>You cannot join a private round."));
                    return;
                }
                friends.areFriends(player.getUniqueId(), target.uuid()).whenComplete((isFriend, error) -> {
                    if (error != null) {
                        error(player, error);
                    } else if (!isFriend) {
                        player.sendMessage(Text.message("<red>You are not friends with that player."));
                    } else {
                        connect(player, connection.getServer());
                    }
                });
            }, () -> player.sendMessage(Text.message("<red>That player is not connected to a server.")));
        }, () -> player.sendMessage(Text.message("<red>That player is offline.")));
    }

    private void party(Player player, String[] args, boolean shortAlias) {
        if (args.length == 0) {
            player.sendMessage(Text.message("<gray>Usage: <white>/party <invite|accept|deny|kick|promote|leave|list|private> [player]"));
            return;
        }
        boolean implicitInvite = args.length == 1
                && !PARTY_SUBCOMMANDS.contains(args[0].toLowerCase(Locale.ROOT));
        String action = implicitInvite ? "invite" : args[0].toLowerCase(Locale.ROOT);
        if (!implicitInvite && shortAlias && args.length > 1 && !PARTY_SUBCOMMANDS.contains(action)) {
            parties.chat(player, String.join(" ", args));
            return;
        }
        switch (action) {
            case "private" -> {
                parties.togglePrivate(player);
                player.sendMessage(Text.message("<green>Party privacy updated."));
            }
            case "list" -> {
                List<String> members = parties.list(player.getUniqueId());
                if (members.isEmpty()) player.sendMessage(Text.message("<gray>You are not in a party."));
                else player.sendMessage(Text.message("<#FF55FF>Party <dark_gray>┃ <white>" + members.stream()
                        .map(Text::escape).collect(java.util.stream.Collectors.joining("<gray>, <white>"))));
            }
            case "leave" -> {
                parties.leave(player.getUniqueId());
                player.sendMessage(Text.message("<gray>You left the party."));
            }
            case "invite", "accept", "deny", "kick", "promote" -> {
                if (!implicitInvite && args.length < 2) {
                    player.sendMessage(Text.message("<gray>Usage: <white>/party " + action + " <player>"));
                    return;
                }
                String targetName = implicitInvite ? args[0] : args[1];
                server.getPlayer(targetName).ifPresentOrElse(target -> {
                    switch (action) {
                        case "invite" -> {
                            try {
                                parties.invite(player.getUniqueId(), target.getUniqueId());
                                target.sendMessage(Text.message("<#FF55FF>" + Text.escape(player.getUsername()) +
                                        " <gray>invited you to their party. <click:run_command:'/party accept " +
                                        Text.escape(player.getUsername()) + "'><hover:show_text:'<green>Accept invite'><green>[Accept]</green></hover></click>"));
                                player.sendMessage(Text.message("<green>Party invite sent."));
                            } catch (IllegalArgumentException | IllegalStateException exception) {
                                player.sendMessage(Text.message("<red>" + Text.escape(exception.getMessage())));
                            }
                        }
                        case "accept" -> {
                            parties.accept(player.getUniqueId(), target.getUniqueId());
                            player.sendMessage(Text.message("<green>You joined the party."));
                        }
                        case "deny" -> {
                            parties.deny(player.getUniqueId(), target.getUniqueId());
                            player.sendMessage(Text.message("<gray>Party invite denied."));
                        }
                        case "kick" -> parties.kick(player.getUniqueId(), target.getUniqueId());
                        case "promote" -> parties.promote(player.getUniqueId(), target.getUniqueId());
                        default -> {}
                    }
                }, () -> player.sendMessage(Text.message("<red>That player must be online.")));
            }
            default -> player.sendMessage(Text.message("<red>Unknown party subcommand."));
        }
    }

    private void connectLobby(Player player) {
        String current = player.getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (current.equalsIgnoreCase(config.lobbyServer())) {
            boolean sent = player.getCurrentServer().map(connection ->
                    bridge.send(connection, "TELEPORT_SPAWN",
                            player.getUniqueId().toString(), player.getUsername())).orElse(false);
            if (!sent) {
                player.sendMessage(Text.message("<red>Could not teleport you to the lobby spawn."));
            }
            return;
        }
        Optional<RegisteredServer> lobby = server.getServer(config.lobbyServer());
        if (lobby.isEmpty()) {
            player.sendMessage(Text.message("<red>This game mode is currently unavailable or under maintenance."));
            return;
        }
        if (RejoinCommand.isManhuntServer(current)) {
            boolean notified = player.getCurrentServer().map(connection -> bridge.send(connection,
                    "MANHUNT_FORFEIT", player.getUniqueId().toString(), player.getUsername())).orElse(false);
            if (!notified) {
                player.sendMessage(Text.message("<red>Could not notify the Manhunt server. Please try again."));
                return;
            }
            clearReconnectSession.accept(player.getUniqueId(), current);
        }
        connect(player, lobby.get());
    }

    private void leave(Player player) {
        String current = player.getCurrentServer().map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (current.toLowerCase(Locale.ROOT).startsWith("lobby")) {
            if (parties.party(player.getUniqueId()).isPresent()) {
                parties.leave(player.getUniqueId());
                player.sendMessage(Text.message("<gray>You left the party."));
            } else {
                player.sendMessage(Text.message("<gray>You are already in the lobby."));
            }
            return;
        }
        connectLobby(player);
    }

    private void connect(Player player, RegisteredServer destination) {
        if (player.getCurrentServer().map(connection ->
                connection.getServer().getServerInfo().getName()
                        .equalsIgnoreCase(destination.getServerInfo().getName())).orElse(false)) {
            player.sendMessage(Text.message("You are already connected to this server."));
            player.playSound(Sound.sound(Key.key("minecraft", "block.note_block.bell"),
                    Sound.Source.MASTER, 1f, 1f));
            return;
        }
        player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
            if (error != null || result == null
                    || (!result.isSuccessful()
                    && result.getStatus() != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.SERVER_DISCONNECTED)) {
                player.sendMessage(Text.message("<red>This game mode is currently unavailable or under maintenance."));
            }
        });
    }

    private void punish(CommandSource moderator, String[] args) {
        if (!moderator.hasPermission("voicenation.staff.punish")) {
            moderator.sendMessage(Text.message("<red>You do not have permission to use this command."));
            return;
        }
        if (args.length < 1) {
            if (moderator instanceof ConsoleCommandSource) {
                moderator.sendMessage(Text.message("<gray>Usage: <white>/punish <player> <category> <reason>. "
                        + "Use a player client to open the punishment GUI."));
            } else {
                usageError(moderator, "/punish <player> <category> <reason>");
            }
            return;
        }
        if (args.length == 2 && args[1].startsWith("report:")) {
            try {
                int reportId = Integer.parseInt(args[1].substring("report:".length()));
                if (reportId <= 0) throw new NumberFormatException();
                if (moderator instanceof Player player) {
                    requestReportPunishGui(player, reportId);
                } else {
                    moderator.sendMessage(Text.message("<red>Opening a report punishment GUI requires a player client. "
                            + "Use /punish <player> <category> <reason> from the console."));
                }
            } catch (NumberFormatException exception) {
                moderator.sendMessage(Text.message("<red>Report ID must be a positive number."));
            }
            return;
        }
        friends.findPlayer(args[0]).whenComplete((target, error) -> {
            if (error != null) { error(moderator, error); return; }
            if (target.isEmpty()) {
                moderator.sendMessage(Text.message("<red>Player was not found."));
                return;
            }
            if (args.length == 1) {
                if (moderator instanceof Player player) {
                    requestPunishGui(player, target.get());
                } else {
                    moderator.sendMessage(Text.message("<red>Opening a punishment GUI requires a player client. "
                            + "Provide a category and reason: /punish <player> <category> <reason>."));
                }
                return;
            }
            String category = args[1].toLowerCase(Locale.ROOT);
            if (!config.punishmentCategories().containsKey(category)) {
                moderator.sendMessage(Text.message("<red>Unknown punishment category."));
                return;
            }
            if (args.length == 2) {
                usageError(moderator, "/punish <player> <category> <reason>");
                return;
            }
            String reason = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).strip();
            if (reason.isBlank()) {
                usageError(moderator, "/punish <player> <category> <reason>");
                return;
            }
            punishments.punish(moderatorUuid(moderator), moderatorName(moderator), target.get(),
                    category, reason, null).whenComplete((applied, punishError) ->
                    complete(moderator, punishError, () -> moderator.sendMessage(Text.message("<green>Applied <white>" +
                            applied.punishment().type() + "</white> punishment <#FF55FF>#" + applied.punishment().id() +
                            " <gray>(level " + applied.punishment().offenseLevel() + ")."))));
        });
    }

    private void checkPunish(CommandSource moderator, String[] args) {
        if (!moderator.hasPermission("voicenation.staff.check")) {
            moderator.sendMessage(Text.message("<red>You do not have permission to use this command."));
            return;
        }
        if (args.length < 1) {
            moderator.sendMessage(Text.message("<gray>Usage: <white>/checkpunish <player>"));
            return;
        }
        friends.findPlayer(args[0]).whenComplete((target, error) -> {
            if (error != null) { error(moderator, error); return; }
            if (target.isEmpty()) { moderator.sendMessage(Text.message("<red>Player was not found.")); return; }
            punishments.history(target.get().uuid()).whenComplete((history, historyError) -> complete(moderator, historyError, () -> {
                if (history.isEmpty()) {
                    moderator.sendMessage(Text.message("<gray>No punishments found."));
                    return;
                }
                moderator.sendMessage(Text.message("<#FF55FF>Punishments for <white>" + Text.escape(target.get().username()) + ":"));
                history.forEach(punishment -> {
                    String status = punishment.type().equals("KICK") ? "KICKED"
                            : punishment.revokedBy() != null ? "REVOKED"
                            : !punishment.active() || (punishment.expiresAt() != 0
                            && punishment.expiresAt() <= System.currentTimeMillis()) ? "EXPIRED" : "ACTIVE";
                    String evidence = punishment.evidence().isBlank() ? "None" : evidenceButtons(punishment.evidence());
                    moderator.sendMessage(Text.message("<gray>#" + punishment.id() + " <dark_gray>┃ " +
                            "<gray>Reason: <white>" + Text.escape(punishment.reason()) + " " +
                            "<gray>Evidence: <white>" + evidence + " <gray>Lv." + punishment.offenseLevel() + " " +
                            punishment.type() + " <dark_gray>┃ <gray>" + PunishmentManager.remaining(punishment.expiresAt()) +
                            " <dark_gray>┃ <gray>by " + Text.escape(punishment.moderatorName()) +
                            " <dark_gray>┃ <" + (status.equals("ACTIVE") ? "green" : status.equals("EXPIRED") ? "gray" : "red") +
                            ">" + status + "</" + (status.equals("ACTIVE") ? "green" : status.equals("EXPIRED") ? "gray" : "red") + ">"));
                });
            }));
        });
    }

    private void unpunish(CommandSource moderator, String[] args) {
        if (!moderator.hasPermission("voicenation.staff.unpunish")) {
            moderator.sendMessage(Text.message("<red>You do not have permission to use this command."));
            return;
        }
        if (args.length < 2) {
            moderator.sendMessage(Text.message("<gray>Usage: <white>/unpunish <id> <reason>"));
            return;
        }
        try {
            int id = Integer.parseInt(args[0]);
            String reason = String.join(" ", Arrays.copyOfRange(args, 1, args.length)).strip();
            if (reason.isBlank()) {
                moderator.sendMessage(Text.message("<gray>Usage: <white>/unpunish <id> <reason>"));
                return;
            }
            punishments.revoke(id, moderatorUuid(moderator), moderatorName(moderator), reason).whenComplete((ignored, error) ->
                    complete(moderator, error, () -> moderator.sendMessage(Text.message("<green>Punishment <white>#" + id + "</white> revoked."))));
        } catch (NumberFormatException exception) {
            moderator.sendMessage(Text.message("<red>Punishment ID must be a number."));
        }
    }

    private void directPunish(CommandSource moderator, String type, String[] args) {
        boolean hasDuration = type.equals("ban") || type.equals("mute");
        int categoryIndex = hasDuration ? 2 : 1;
        String usage = hasDuration
                ? "/" + type + " <player> <duration|PERM> [category] <reason>"
                : "/" + type + " <player> [category] <reason>";
        if (args.length <= categoryIndex || args[categoryIndex].isBlank()) {
            usageError(moderator, usage);
            return;
        }
        String duration = hasDuration ? args[1] : "PERM";
        String categoryOrReason = args[categoryIndex];
        String categoryKey = categoryOrReason.toLowerCase(Locale.ROOT);
        boolean categoryConfigured = config.punishmentCategories().containsKey(categoryKey);
        String reason = categoryConfigured && args.length > categoryIndex + 1
                ? String.join(" ", Arrays.copyOfRange(args, categoryIndex + 1, args.length)).strip()
                : categoryConfigured ? "" : String.join(" ", Arrays.copyOfRange(args, categoryIndex, args.length)).strip();
        if (reason.isBlank()) {
            usageError(moderator, usage);
            return;
        }
        friends.findPlayer(args[0]).whenComplete((target, lookupError) -> {
            if (lookupError != null) {
                error(moderator, lookupError);
                return;
            }
            if (target.isEmpty()) {
                moderator.sendMessage(Text.message("<red>Player was not found."));
                return;
            }
            if (categoryConfigured) {
                punishments.punishDirect(moderatorUuid(moderator), moderatorName(moderator), target.get(),
                                type, duration, categoryKey, reason)
                        .whenComplete((applied, punishError) -> complete(moderator, punishError, () ->
                                moderator.sendMessage(Text.message("<green>Applied <white>" +
                                        applied.punishment().type() + "</white> punishment <#FF55FF>#" +
                                        applied.punishment().id() + " <gray>(manual direct punishment)."))));
                return;
            }
            punishments.punishDirect(moderatorUuid(moderator), moderatorName(moderator), target.get(),
                            type, duration, reason, "")
                    .whenComplete((applied, punishError) -> complete(moderator, punishError, () ->
                            moderator.sendMessage(Text.message("<green>Applied <white>" +
                                    applied.punishment().type() + "</white> punishment <#FF55FF>#" +
                                    applied.punishment().id() + " <gray>(manual direct punishment)."))));
        });
    }

    private void report(Player reporter, String[] args) {
        if (args.length == 0) {
            requestReportGui(reporter, null);
            return;
        }
        if (args.length == 1) {
            friends.findPlayer(args[0]).whenComplete((target, error) -> {
                if (error != null) { error(reporter, error); return; }
                if (target.isEmpty()) {
                    reporter.sendMessage(Text.message("<red>Player was not found."));
                    return;
                }
                requestReportGui(reporter, target.get());
            });
            return;
        }
        String type = args[1].toUpperCase(Locale.ROOT);
        if (!type.equals("CHAT") && !type.equals("GAMEPLAY")) {
            reporter.sendMessage(Text.message("<gray>Usage: <white>/report <player> <CHAT|GAMEPLAY> [evidence]"));
            return;
        }
        String evidence = args.length > 2
                ? String.join(" ", Arrays.copyOfRange(args, 2, args.length))
                : "";
        friends.findPlayer(args[0]).whenComplete((target, error) -> {
            if (error != null) { error(reporter, error); return; }
            if (target.isEmpty()) { reporter.sendMessage(Text.message("<red>Player was not found.")); return; }
            if (target.get().uuid().equals(reporter.getUniqueId())) {
                reporter.sendMessage(Text.message("<red>You cannot report yourself."));
                return;
            }
            String serverName = reporter.getCurrentServer().map(connection -> connection.getServer().getServerInfo().getName()).orElse("unknown");
            reports.create(reporter, target.get(), type, evidence, serverName).whenComplete((created, reportError) ->
                    complete(reporter, reportError, () -> reporter.sendMessage(Text.message("<green>Report <white>#" +
                            created.report().id() + "</white> submitted to the staff team."))));
        });
    }

    private void showReports(Player player) {
        if (!player.hasPermission("voicenation.staff.reports")) {
            player.sendMessage(Text.message("<red>You do not have permission to use this command."));
            return;
        }
        reports.openReports().whenComplete((open, error) -> complete(player, error, () -> {
            if (open.isEmpty()) {
                player.sendMessage(Text.message("<gray>There are no open reports."));
                return;
            }
            open.forEach(report -> player.sendMessage(Text.message("<#FF55FF>#" + report.id() + " <dark_gray>┃ " +
                    "<white>" + Text.escape(report.type()) + " <gray>against <white>" + Text.escape(report.targetName()) +
                    " <gray>by <white>" + Text.escape(report.reporterName()) + " <dark_gray>┃ " +
                    "<gray>Reason: <white>" + Text.escape(report.reason()) + " <gray>Evidence: <white>" +
                    Text.escape(report.evidence()) + " " +
                    "<click:run_command:'/reportreview " + report.id() + "'><#FF55FF>[Review]</#FF55FF></click>")));
        }));
    }

    private void reviewReport(Player staff, String[] args) {
        if (!staff.hasPermission("voicenation.staff.reports")) {
            staff.sendMessage(Text.message("<red>You do not have permission to use this command."));
            return;
        }
        if (args.length < 1 || args.length > 2 || (args.length == 2 && !args[1].equalsIgnoreCase("deny"))) {
            staff.sendMessage(Text.message("<gray>Usage: <white>/reportreview <id> [deny]"));
            return;
        }
        if (args.length == 2) {
            if (!staff.hasPermission("voicenation.staff.punish")) {
                staff.sendMessage(Text.message("<red>You do not have permission to deny reports."));
                return;
            }
            denyReportById(staff, args[0]);
            return;
        }
        final int reportId;
        try {
            reportId = Integer.parseInt(args[0].trim());
        } catch (NumberFormatException exception) {
            staff.sendMessage(Text.message("<red>Report ID must be a number."));
            return;
        }
        if (reportId <= 0) {
            staff.sendMessage(Text.message("<red>Report ID must be a positive number."));
            return;
        }
        reports.getReport(reportId).whenComplete((result, error) -> {
            if (error != null) { error(staff, error); return; }
            if (result.isEmpty()) {
                staff.sendMessage(Text.message("<red>Report not found."));
                return;
            }
            var report = result.get();
            if (!report.status().equals("OPEN")) {
                reportAlreadyHandled(staff, report.id(), report.handledBy());
                return;
            }
            boolean reviewGuiSent = staff.getCurrentServer().map(connection ->
                    bridge.send(connection.getServer(), "OPEN_REPORT_REVIEW_GUI",
                            staff.getUniqueId().toString(), staff.getUsername(),
                            Integer.toString(report.id()), report.targetName())).orElse(false);
            if (!reviewGuiSent) {
                staff.sendMessage(Text.message("<gray>The backend report review GUI is unavailable."));
            }
            staff.sendMessage(Text.message("<#FF55FF>Report #" + report.id() + " <dark_gray>┃ <white>" +
                    Text.escape(report.reportType()) + " <gray>" + Text.escape(report.status())));
            staff.sendMessage(Text.message("<gray>Reporter: <white>" + Text.escape(report.reporterName()) +
                    " <dark_gray>┃ <gray>Target: <#FF55FF>" + Text.escape(report.targetName())));
            staff.sendMessage(Text.message("<gray>Reason: <white>" + Text.escape(report.reason()) +
                    " <dark_gray>┃ <gray>Server: <white>" + Text.escape(report.serverName())));
            if (report.replayId() != null && !report.replayId().isBlank()) {
                staff.sendMessage(Text.message("<gray>Replay: <white>" + Text.escape(report.replayId())));
            }
            if (report.chatLog() != null && !report.chatLog().isBlank()) {
                staff.sendMessage(Text.message("<#FF55FF>Recent chat:"));
                for (String line : report.chatLog().split("\\R")) {
                    staff.sendMessage(Text.message("<gray>" + Text.escape(line)));
                }
            }
            if (report.status().equals("OPEN") && staff.hasPermission("voicenation.staff.punish")) {
                staff.sendMessage(Text.message(
                        "<click:run_command:'/punish " + Text.escape(report.targetName()) + " report:" + report.id() +
                                "'><#FF55FF>[Open Punish GUI]</#FF55FF></click>"));
            }
        });
    }

    private void denyReport(Player staff, String[] args) {
        if (!staff.hasPermission("voicenation.staff.punish")) {
            staff.sendMessage(Text.message("<red>You do not have permission to use this command."));
            return;
        }
        if (args.length != 1) {
            staff.sendMessage(Text.message("<gray>Usage: <white>/reportdeny <id>"));
            return;
        }
        denyReportById(staff, args[0]);
    }

    private void denyReportById(Player staff, String rawId) {
        final int reportId;
        try {
            reportId = Integer.parseInt(rawId.trim());
        } catch (NumberFormatException exception) {
            staff.sendMessage(Text.message("<red>Report ID must be a number."));
            return;
        }
        if (reportId <= 0) {
            staff.sendMessage(Text.message("<red>Report ID must be a positive number."));
            return;
        }
        reports.denyReport(reportId, staff.getUsername()).whenComplete((denied, error) ->
                complete(staff, error, () -> staff.sendMessage(Text.message(denied
                        ? "<green>Report <white>#" + reportId + "</white> denied."
                        : "<red>Report not found or already resolved."))));
    }

    private void acceptReport(Player staff, String[] args) {
        if (!staff.hasPermission("voicenation.staff.punish")) {
            staff.sendMessage(Text.message("<red>You do not have permission to use this command."));
            return;
        }
        if (args.length != 1) {
            staff.sendMessage(Text.message("<gray>Usage: <white>/reportaccept <id>"));
            return;
        }
        final int reportId;
        try {
            reportId = Integer.parseInt(args[0].trim());
        } catch (NumberFormatException exception) {
            staff.sendMessage(Text.message("<red>Report ID must be a number."));
            return;
        }
        if (reportId <= 0) {
            staff.sendMessage(Text.message("<red>Report ID must be a positive number."));
            return;
        }
        reports.acceptReport(reportId, staff.getUsername()).whenComplete((accepted, error) ->
                complete(staff, error, () -> staff.sendMessage(Text.message(accepted
                        ? "<green>Report <white>#" + reportId + "</white> accepted."
                        : "<red>Report not found or already resolved."))));
    }

    private void requestPunishGui(Player player, FriendManager.PlayerRecord target) {
        sendPunishGui(player, target == null ? "" : target.uuid().toString(),
                target == null ? "" : target.username(), null);
    }

    private void requestReportPunishGui(Player player, int reportId) {
        reports.getReport(reportId).whenComplete((result, error) -> {
            if (error != null) {
                error(player, error);
                return;
            }
            if (result.isEmpty()) {
                player.sendMessage(Text.message("<red>Report not found."));
                return;
            }
            var report = result.get();
            if (!report.status().equals("OPEN")) {
                reportAlreadyHandled(player, report.id(), report.handledBy());
                return;
            }
            sendPunishGui(player, report.targetUuid().toString(), report.targetName(), report.id());
        });
    }

    private void sendPunishGui(Player player, String targetUuid, String targetName, Integer reportId) {
        String[] values = reportId == null
                ? new String[]{player.getUniqueId().toString(), player.getUsername(), targetUuid, targetName}
                : new String[]{player.getUniqueId().toString(), player.getUsername(), targetUuid, targetName,
                        Integer.toString(reportId)};
        boolean sent = player.getCurrentServer().map(connection ->
                bridge.send(connection.getServer(), "OPEN_PUNISH_GUI", values)).orElse(false);
        guiFallbackHelp(player, "punish", sent);
    }

    private static void reportAlreadyHandled(Player player, int reportId, String handledBy) {
        player.sendMessage(Text.message("<red>Report #" + reportId + " has already been handled by " +
                Text.escape(handledBy == null || handledBy.isBlank() ? "unknown" : handledBy) + "."));
    }

    private void requestReportGui(Player reporterPlayer, FriendManager.PlayerRecord target) {
        boolean sent = reporterPlayer.getCurrentServer().map(connection -> bridge.send(connection.getServer(), "OPEN_REPORT_GUI",
                reporterPlayer.getUniqueId().toString(), reporterPlayer.getUsername(),
                target == null ? "" : target.username(),
                target == null ? "" : target.uuid().toString())).orElse(false);
        guiFallbackHelp(reporterPlayer, "report", sent);
    }

    private static void guiFallbackHelp(Player player, String command, boolean sent) {
        String syntax = command.equals("punish")
                ? "<click:suggest_command:'/punish '><#FF55FF>[Syntax: /punish player category reason]</#FF55FF></click>"
                : "<click:suggest_command:'/report '><#FF55FF>[Syntax: /report player CHAT|GAMEPLAY [evidence]]</#FF55FF></click>";
        player.sendMessage(Text.message((sent
                ? "<gray>Opening the backend form. "
                : "<gray>A backend form is unavailable. Use this command instead: ") + syntax));
    }

    @Override
    public CompletableFuture<List<String>> suggestAsync(Invocation invocation) {
        if (!hasPermission(invocation)) return CompletableFuture.completedFuture(List.of());
        String root = invocation.alias().toLowerCase(Locale.ROOT);
        String[] invocationArgs = invocation.arguments();
        String[] args = invocationArgs.length == 0 ? new String[]{""} : invocationArgs;
        if (args.length == 1 && List.of("playtime", "alts", "sessions", "punishments").contains(root)) {
            return playerSuggestions(args[0]);
        }
        if (root.equals("adminspectate") && args.length == 1) {
            List<String> names = server.getAllPlayers().stream().map(Player::getUsername)
                    .filter(name -> starts(name, args[0])).sorted(String.CASE_INSENSITIVE_ORDER).toList();
            return CompletableFuture.completedFuture(combineMatches(List.of("off"), names, args[0]));
        }
        if (!(invocation.source() instanceof Player player)) return CompletableFuture.completedFuture(List.of());
        if (root.equals("friend") || root.equals("f")) {
            if (args.length <= 1) {
                String prefix = args[0];
                return onlinePlayerSuggestions(player, prefix)
                        .thenApply(players -> combineMatches(FRIEND_SUBCOMMANDS, players, prefix));
            }
            if (args.length == 2 && List.of("add", "accept", "deny", "remove", "jump").contains(args[0].toLowerCase(Locale.ROOT))) {
                return playerSuggestions(args[1]);
            }
            return CompletableFuture.completedFuture(List.of());
        }
        if (root.equals("party") || root.equals("p")) {
            if (args.length <= 1) {
                String prefix = args[0];
                return onlinePlayerSuggestions(player, prefix)
                        .thenApply(players -> combineMatches(PARTY_SUBCOMMANDS, players, prefix));
            }
            if (args.length == 2 && List.of("invite", "accept", "deny", "kick", "promote").contains(args[0].toLowerCase(Locale.ROOT))) {
                return playerSuggestions(args[1]);
            }
        }
        if ((root.equals("punish") || root.equals("checkpunish") || root.equals("report")) && args.length == 1) {
            return playerSuggestions(args[0]);
        }
        if (root.equals("unpunish") && args.length == 1) {
            return punishments.suggestActiveIds(args[0]).thenApply(ids -> matches(ids, args[0]));
        }
        if (List.of("ban", "mute", "kick", "warn").contains(root) && args.length == 1) {
            return playerSuggestions(args[0]);
        }
        if ((root.equals("ban") || root.equals("mute")) && args.length == 2) {
            return completedMatches(DIRECT_PUNISHMENT_DURATIONS, args[1]);
        }
        if ((List.of("ban", "mute").contains(root) && args.length == 3)
                || (List.of("kick", "warn").contains(root) && args.length == 2)) {
            return completedMatches(config.punishmentCategories().keySet(), args[args.length - 1]);
        }
        if (root.equals("punish") && args.length == 2) {
            return completedMatches(config.punishmentCategories().keySet(), args[1]);
        }
        if (root.equals("report") && args.length == 2) {
            return completedMatches(List.of("CHAT", "GAMEPLAY"), args[1]);
        }
        if (root.equals("reportreview") && args.length == 1) {
            return reports.openReports().thenApply(open -> matches(
                    open.stream().map(report -> Integer.toString(report.id())).toList(), args[0]));
        }
        return CompletableFuture.completedFuture(List.of());
    }

    private CompletableFuture<List<String>> playerSuggestions(String prefix) {
        return friends.searchPlayers(prefix).thenApply(cached -> {
            java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>(cached);
            server.getAllPlayers().stream().map(Player::getUsername).filter(name -> starts(name, prefix)).forEach(names::add);
            return matches(new ArrayList<>(names), prefix);
        });
    }

    private CompletableFuture<List<String>> onlinePlayerSuggestions(Player player, String prefix) {
        List<String> names = server.getAllPlayers().stream()
                .filter(candidate -> !candidate.getUniqueId().equals(player.getUniqueId()))
                .map(Player::getUsername)
                .filter(name -> starts(name, prefix))
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
        return CompletableFuture.completedFuture(names);
    }

    private static String evidenceButtons(String evidence) {
        String commandArgument = evidence.replace("\\", "\\\\").replace("'", "\\'").replace("\r", "").replace("\n", " ");
        String open = "";
        try {
            java.net.URI uri = java.net.URI.create(evidence);
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null) {
                open = "<click:open_url:'" + uri.toASCIIString().replace("'", "%27") +
                        "'><#FF55FF>[Open]</#FF55FF></click> ";
            }
        } catch (IllegalArgumentException ignored) {
            // Non-URL proof can still be copied.
        }
        return open + "<click:copy_to_clipboard:'" + commandArgument + "'><gray>[Copy]</gray></click>";
    }

    private CompletableFuture<List<String>> completedMatches(Iterable<String> values, String prefix) {
        List<String> matches = new ArrayList<>();
        values.forEach(value -> { if (starts(value, prefix)) matches.add(value); });
        return CompletableFuture.completedFuture(matches);
    }

    private static List<String> combineMatches(Iterable<String> subcommands, List<String> players, String prefix) {
        java.util.LinkedHashSet<String> combined = new java.util.LinkedHashSet<>();
        for (String subcommand : subcommands) {
            if (starts(subcommand, prefix)) combined.add(subcommand);
        }
        for (String player : players) {
            if (combined.stream().noneMatch(suggestion -> suggestion.equalsIgnoreCase(player))) {
                combined.add(player);
            }
        }
        return List.copyOf(combined);
    }

    private static List<String> matches(List<String> values, String prefix) {
        return values.stream().filter(value -> starts(value, prefix)).toList();
    }

    private static boolean starts(String value, String prefix) {
        return value.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT));
    }

    private static UUID moderatorUuid(CommandSource moderator) {
        return moderator instanceof Player player ? player.getUniqueId() : CONSOLE_UUID;
    }

    private static String moderatorName(CommandSource moderator) {
        return moderator instanceof Player player ? player.getUsername() : "Console";
    }

    private static void complete(CommandSource source, Throwable error, Runnable success) {
        if (error != null) error(source, error);
        else success.run();
    }

    private static void usageError(CommandSource source, String usage) {
        source.sendMessage(Text.message("<red>Usage: <white>" + Text.escape(usage)));
        if (source instanceof Player player) {
            player.playSound(Sound.sound(Key.key("minecraft", "block.note_block.bass"),
                    Sound.Source.MASTER, 1f, 0.7f));
        }
    }

    private static void error(CommandSource source, Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause instanceof java.util.concurrent.CompletionException) cause = cause.getCause();
        String message = cause.getMessage() == null ? "The operation failed." : cause.getMessage();
        source.sendMessage(Text.message("<red>" + Text.escape(message)));
    }
}
