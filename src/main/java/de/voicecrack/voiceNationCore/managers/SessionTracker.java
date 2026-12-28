package de.voicecrack.voiceNationCore.managers;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import de.voicecrack.voiceNationCore.api.BanEvasionAlert;
import de.voicecrack.voiceNationCore.api.VoiceNationCoreAPI;
import de.voicecrack.voiceNationCore.database.Database;
import de.voicecrack.voiceNationCore.messaging.PluginMessageBridge;
import de.voicecrack.voiceNationCore.util.Text;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.slf4j.Logger;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

public final class SessionTracker {
    private static final long PLAYTIME_REQUEST_TIMEOUT_MILLIS = 1_000;

    public record SessionRecord(Instant loginAt, Instant logoutAt, long durationSeconds, String ipAddress) {}
    public record AltRecord(UUID uuid, String username, Instant lastSeen, boolean banned) {}

    private final ProxyServer server;
    private final Database database;
    private final PluginMessageBridge bridge;
    private final VoiceNationCoreAPI api;
    private final Logger logger;
    private final ConcurrentMap<UUID, ActiveSession> activeSessions = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, PendingPlaytime> pendingPlaytimes = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, PendingPlaytime> pendingPlaytimeRequests = new ConcurrentHashMap<>();

    public SessionTracker(ProxyServer server, Database database, PluginMessageBridge bridge,
                         VoiceNationCoreAPI api, Logger logger) {
        this.server = server;
        this.database = database;
        this.bridge = bridge;
        this.api = api;
        this.logger = logger;
    }

    public void start(Player player) {
        InetSocketAddress remoteAddress = player.getRemoteAddress();
        InetAddress address = remoteAddress == null ? null : remoteAddress.getAddress();
        if (address == null) {
            logger.error("Could not resolve the remote IP for player {}; session tracking was skipped.",
                    player.getUsername());
            return;
        }
        String ipAddress = address.getHostAddress();
        long loginMillis = System.currentTimeMillis();
        UUID uuid = player.getUniqueId();

        database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO vn_players (uuid, username, is_bedrock, last_seen) VALUES (?, ?, ?, ?) " +
                            "ON DUPLICATE KEY UPDATE username=VALUES(username), last_seen=VALUES(last_seen)")) {
                statement.setString(1, uuid.toString());
                statement.setString(2, player.getUsername());
                statement.setBoolean(3, player.getUsername().startsWith("."));
                statement.setLong(4, loginMillis);
                statement.executeUpdate();
            }
            return null;
        }).whenComplete((ignored, error) -> {
            if (error != null) logger.error("Could not update the current username for {}.", player.getUsername(), error);
        });

        CompletableFuture<Long> inserted = database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO vn_sessions (uuid, username, ip_address) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, uuid.toString());
                statement.setString(2, player.getUsername());
                statement.setString(3, ipAddress);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (!keys.next()) throw new IllegalStateException("The database did not return a session ID.");
                    return keys.getLong(1);
                }
            }
        });
        ActiveSession active = new ActiveSession(loginMillis, ipAddress, inserted);
        ActiveSession previous = activeSessions.put(uuid, active);
        if (previous != null) finish(uuid, previous, loginMillis);
        inserted.whenComplete((sessionId, error) -> {
            if (error != null) {
                logger.error("Could not start a session for {}.", player.getUsername(), error);
                return;
            }
            findBannedAlt(uuid, ipAddress).whenComplete((bannedAlt, lookupError) -> {
                if (lookupError != null) {
                    logger.error("Could not check the login IP for a banned alternate account for {}.",
                            player.getUsername(), lookupError);
                } else {
                    bannedAlt.ifPresent(alt -> sendBanEvasionAlert(player, alt, ipAddress));
                }
            });
        });
    }

    public CompletableFuture<Void> finish(UUID playerId) {
        ActiveSession active = activeSessions.remove(playerId);
        return active == null ? CompletableFuture.completedFuture(null)
                : finish(playerId, active, System.currentTimeMillis());
    }

    private CompletableFuture<Void> finish(UUID playerId, ActiveSession active, long logoutMillis) {
        long durationSeconds = Math.max(0, (logoutMillis - active.loginMillis()) / 1000);
        return active.sessionId().thenCompose(sessionId -> database.<Void>submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE vn_sessions SET logout_at=?, duration_seconds=? WHERE id=? AND logout_at IS NULL")) {
                statement.setTimestamp(1, new Timestamp(logoutMillis));
                statement.setLong(2, durationSeconds);
                statement.setLong(3, sessionId);
                statement.executeUpdate();
            }
            return null;
        })).whenComplete((ignored, error) -> {
            if (error != null) logger.error("Could not close the session record for {}.", playerId, error);
        });
    }

    public CompletableFuture<Void> finishAll(Collection<Player> connectedPlayers) {
        List<CompletableFuture<Void>> closing = new ArrayList<>();
        for (Player player : connectedPlayers) closing.add(finish(player.getUniqueId()));
        for (UUID playerId : List.copyOf(activeSessions.keySet())) closing.add(finish(playerId));
        return CompletableFuture.allOf(closing.toArray(CompletableFuture[]::new));
    }

    public CompletableFuture<Long> storedPlaytime(UUID playerId) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COALESCE(SUM(seconds), 0) FROM vn_server_playtime WHERE uuid=?")) {
                statement.setString(1, playerId.toString());
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getLong(1) : 0L;
                }
            }
        });
    }

    public CompletableFuture<Long> playtime(UUID playerId) {
        Player player = server.getPlayer(playerId).orElse(null);
        if (player == null) return storedPlaytime(playerId);
        var current = player.getCurrentServer().orElse(null);
        if (current == null) return storedPlaytime(playerId);

        String backendName = current.getServer().getServerInfo().getName();
        UUID requestId = UUID.randomUUID();
        PendingPlaytime pending = new PendingPlaytime(requestId, playerId, player.getUsername(), backendName,
                new CompletableFuture<>());
        PendingPlaytime existing = pendingPlaytimes.putIfAbsent(playerId, pending);
        if (existing != null) return existing.result();
        pendingPlaytimeRequests.put(requestId, pending);

        if (!bridge.send(current.getServer(), "PLAYTIME_REQUEST", requestId.toString(), playerId.toString())) {
            fallbackToStoredPlaytime(playerId, pending);
            return pending.result();
        }
        CompletableFuture.delayedExecutor(PLAYTIME_REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                .execute(() -> fallbackToStoredPlaytime(playerId, pending));
        return pending.result();
    }

    public void receivePlaytimeResponse(ServerConnection source, String[] values) {
        if (values.length != 3) {
            logger.warn("Ignoring PLAYTIME_RESPONSE with an invalid field count.");
            return;
        }

        UUID requestId;
        UUID playerId;
        try {
            requestId = UUID.fromString(values[0]);
            playerId = UUID.fromString(values[1]);
        } catch (IllegalArgumentException exception) {
            logger.warn("Ignoring PLAYTIME_RESPONSE with an invalid request or player UUID.");
            return;
        }
        long seconds;
        try {
            seconds = Long.parseLong(values[2]);
        } catch (NumberFormatException exception) {
            logger.warn("Ignoring PLAYTIME_RESPONSE with an invalid playtime value.");
            return;
        }
        if (seconds < 0) {
            logger.warn("Ignoring PLAYTIME_RESPONSE with a negative playtime value.");
            return;
        }

        PendingPlaytime pending = pendingPlaytimeRequests.get(requestId);
        String sourceBackend = source.getServer().getServerInfo().getName();
        if (pending == null || !pending.playerId().equals(playerId)
                || !pending.backendName().equalsIgnoreCase(sourceBackend)
                || !pendingPlaytimeRequests.remove(requestId, pending)
                || !pendingPlaytimes.remove(playerId, pending)) {
            return;
        }

        long now = System.currentTimeMillis();
        database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO vn_server_playtime (uuid, server_name, seconds) VALUES (?, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE seconds=GREATEST(seconds, VALUES(seconds))")) {
                statement.setString(1, playerId.toString());
                statement.setString(2, pending.backendName().toLowerCase(Locale.ROOT));
                statement.setLong(3, seconds);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO vn_players (uuid, username, is_bedrock, last_seen, total_playtime_seconds) "
                            + "VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE username=VALUES(username), "
                            + "is_bedrock=VALUES(is_bedrock), "
                            + "total_playtime_seconds=(SELECT COALESCE(SUM(seconds), 0) "
                            + "FROM vn_server_playtime WHERE uuid=VALUES(uuid))")) {
                statement.setString(1, playerId.toString());
                statement.setString(2, pending.username());
                statement.setBoolean(3, pending.username().startsWith("."));
                statement.setLong(4, now);
                statement.setLong(5, seconds);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE vn_players SET total_playtime_seconds=(SELECT COALESCE(SUM(seconds), 0) "
                            + "FROM vn_server_playtime WHERE uuid=?) WHERE uuid=?")) {
                statement.setString(1, playerId.toString());
                statement.setString(2, playerId.toString());
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COALESCE(SUM(seconds), 0) FROM vn_server_playtime WHERE uuid=?")) {
                statement.setString(1, playerId.toString());
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) throw new IllegalStateException("Playtime sum query returned no result.");
                    return result.getLong(1);
                }
            }
        }).whenComplete((ignored, error) -> {
            if (error != null) {
                logger.error("Could not cache official playtime for {}.", pending.username(), error);
                pending.result().completeExceptionally(error);
            } else {
                pending.result().complete(ignored);
            }
        });
    }

    private void fallbackToStoredPlaytime(UUID playerId, PendingPlaytime pending) {
        if (!pendingPlaytimes.remove(playerId, pending)) return;
        pendingPlaytimeRequests.remove(pending.requestId(), pending);
        storedPlaytime(playerId).whenComplete((seconds, error) -> {
            if (error != null) {
                logger.error("Could not load cached playtime for {}.", playerId, error);
                pending.result().completeExceptionally(error);
            } else {
                pending.result().complete(seconds);
            }
        });
    }

    public CompletableFuture<List<SessionRecord>> sessions(UUID playerId) {
        return database.submit(connection -> {
            List<SessionRecord> records = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT login_at, logout_at, duration_seconds, ip_address FROM vn_sessions " +
                            "WHERE uuid=? ORDER BY login_at DESC LIMIT 10")) {
                statement.setString(1, playerId.toString());
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        Timestamp login = result.getTimestamp("login_at");
                        Timestamp logout = result.getTimestamp("logout_at");
                        long duration = result.getLong("duration_seconds");
                        if (logout == null) duration = Math.max(duration,
                                Math.max(0, (System.currentTimeMillis() - login.getTime()) / 1000));
                        records.add(new SessionRecord(login.toInstant(),
                                logout == null ? null : logout.toInstant(), duration,
                                result.getString("ip_address")));
                    }
                }
            }
            return records;
        });
    }

    public CompletableFuture<List<AltRecord>> alts(UUID playerId) {
        return database.submit(connection -> {
            List<AltRecord> records = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT other.uuid,
                           (SELECT latest.username FROM vn_sessions latest
                            WHERE latest.uuid=other.uuid ORDER BY latest.login_at DESC LIMIT 1) AS username,
                           MAX(other.login_at) AS last_seen,
                           EXISTS(SELECT 1 FROM vn_punishments p
                                  WHERE p.target_uuid=other.uuid AND p.type='BAN' AND p.active=TRUE
                                    AND p.revoked_by IS NULL AND (p.expires_at=0 OR p.expires_at>?)) AS banned
                    FROM vn_sessions own
                    JOIN vn_sessions other ON other.ip_address=own.ip_address AND other.uuid<>own.uuid
                    WHERE own.uuid=?
                    GROUP BY other.uuid
                    ORDER BY last_seen DESC
                    """)) {
                statement.setLong(1, System.currentTimeMillis());
                statement.setString(2, playerId.toString());
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        records.add(new AltRecord(UUID.fromString(result.getString("uuid")),
                                result.getString("username"), result.getTimestamp("last_seen").toInstant(),
                                result.getBoolean("banned")));
                    }
                }
            }
            return records;
        });
    }

    private CompletableFuture<Optional<BannedAlt>> findBannedAlt(UUID playerId, String ipAddress) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT p.target_uuid, p.target_name
                    FROM vn_sessions s
                    JOIN vn_punishments p ON p.target_uuid=s.uuid
                    WHERE s.ip_address=? AND s.uuid<>? AND p.type='BAN' AND p.active=TRUE
                      AND p.revoked_by IS NULL AND (p.expires_at=0 OR p.expires_at>?)
                    ORDER BY p.created_at DESC
                    LIMIT 1
                    """)) {
                statement.setString(1, ipAddress);
                statement.setString(2, playerId.toString());
                statement.setLong(3, System.currentTimeMillis());
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) return Optional.empty();
                    return Optional.of(new BannedAlt(UUID.fromString(result.getString(1)),
                            result.getString(2)));
                }
            }
        });
    }

    private void sendBanEvasionAlert(Player player, BannedAlt alt, String ipAddress) {
        long occurredAt = System.currentTimeMillis();
        String suspectName = player.getUsername();
        String commandSuspect = commandName(suspectName);
        String commandAlt = commandName(alt.username());
        var alert = new BanEvasionAlert(player.getUniqueId().toString(), suspectName,
                alt.uuid().toString(), alt.username(), ipAddress, occurredAt);
        api.publishBanEvasionAlert(alert);

        var message = Text.raw(Text.PREFIX
                + "<red>Warning: possible ban evasion. <yellow>" + Text.escape(suspectName)
                + "</yellow> shares an IP with banned account <red>" + Text.escape(alt.username())
                + "</red> <dark_gray>(<gray>" + Text.escape(ipAddress) + "</gray>) "
                + "<click:run_command:'/punish " + commandSuspect
                + " ban_evasion Ban-Evasion (" + commandAlt + ")'><hover:show_text:'<red>Open punishment command'>"
                + "<red>[Punish]</red></hover></click>");
        for (Player staff : server.getAllPlayers()) {
            if (!staff.hasPermission("voicenation.staff.punish")
                    && !staff.hasPermission("voicenation.staff.reports")) continue;
            staff.sendMessage(message);
            staff.playSound(Sound.sound(Key.key("minecraft", "block.note_block.pling"),
                    Sound.Source.MASTER, 1f, 1.6f));
        }
    }

    private static String commandName(String name) {
        return name == null ? "" : name.replaceAll("[^A-Za-z0-9._-]", "");
    }

    private record ActiveSession(long loginMillis, String ipAddress, CompletableFuture<Long> sessionId) {}
    private record PendingPlaytime(UUID requestId, UUID playerId, String username, String backendName,
                                   CompletableFuture<Long> result) {}
    private record BannedAlt(UUID uuid, String username) {}
}
