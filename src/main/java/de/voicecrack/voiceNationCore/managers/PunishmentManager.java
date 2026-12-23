package de.voicecrack.voiceNationCore.managers;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import de.voicecrack.voiceNationCore.api.PunishmentBridgeAPI;
import de.voicecrack.voiceNationCore.config.PluginConfig;
import de.voicecrack.voiceNationCore.database.Database;
import de.voicecrack.voiceNationCore.models.Punishment;
import de.voicecrack.voiceNationCore.util.Text;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.key.Key;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentMap;

public final class PunishmentManager {
    public record AppliedPunishment(Punishment punishment, String duration) {}
    private final ProxyServer server;
    private final Database database;
    private final PluginConfig config;
    private final Logger logger;
    private final ConcurrentMap<UUID, Punishment> activeMutes = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> escalationLocks = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<PunishmentBridgeAPI> punishmentBridges = new CopyOnWriteArrayList<>();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    public PunishmentManager(ProxyServer server, Database database, PluginConfig config, Logger logger) {
        this.server = server;
        this.database = database;
        this.config = config;
        this.logger = logger;
    }

    public CompletableFuture<AppliedPunishment> punish(Player moderator, FriendManager.PlayerRecord target, String category, String proof, String replayId) {
        return punish(moderator.getUniqueId(), moderator.getUsername(), target, category, proof, replayId);
    }

    public CompletableFuture<AppliedPunishment> punish(UUID moderatorUuid, String moderatorName,
                                                       FriendManager.PlayerRecord target, String category,
                                                       String proof, String replayId) {
        PluginConfig.PunishmentCategory configured = config.punishmentCategories().get(category.toLowerCase());
        if (configured == null) return CompletableFuture.failedFuture(new IllegalArgumentException("Unknown punishment category."));
        return database.transaction(connection -> {
            String lockKey = target.uuid() + ":" + category.toLowerCase();
            synchronized (escalationLocks.computeIfAbsent(lockKey, ignored -> new Object())) {
                return createPunishment(connection, moderatorUuid, moderatorName, target, category, proof, replayId, configured);
            }
        }).thenApply(applied -> {
            enforce(applied);
            sendDiscordPunishment(applied);
            for (PunishmentBridgeAPI api : punishmentBridges) {
                try {
                    api.onPunishmentApplied(applied.punishment(), applied.duration());
                } catch (RuntimeException exception) {
                    logger.error("A registered punishment bridge failed for punishment {}.",
                            applied.punishment().id(), exception);
                }
            }
            return applied;
        });
    }

    public void registerBridge(PunishmentBridgeAPI api) {
        punishmentBridges.addIfAbsent(api);
    }

    public void unregisterBridge(PunishmentBridgeAPI api) {
        punishmentBridges.remove(api);
    }

    private AppliedPunishment createPunishment(java.sql.Connection connection, UUID moderatorUuid, String moderatorName,
                                               FriendManager.PlayerRecord target, String category,
                                               String proof, String replayId,
                                               PluginConfig.PunishmentCategory configured) throws java.sql.SQLException {
            int previous;
            try (PreparedStatement count = connection.prepareStatement(
                    "SELECT COUNT(*) FROM vn_punishments WHERE target_uuid=? AND category=? AND revoked_by IS NULL")) {
                count.setString(1, target.uuid().toString());
                count.setString(2, category.toLowerCase());
                try (ResultSet result = count.executeQuery()) { result.next(); previous = result.getInt(1); }
            }
            int level = previous + 1;
            PluginConfig.OffenseRule rule = configured.escalation().get(Math.min(level - 1, configured.escalation().size() - 1));
            long now = System.currentTimeMillis();
            long expiresAt = expiration(now, rule.duration());
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO vn_punishments (target_uuid,target_name,moderator_uuid,moderator_name,category,offense_level,type,reason,proof,replay_id,created_at,expires_at,active) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,TRUE)",
                    Statement.RETURN_GENERATED_KEYS)) {
                insert.setString(1, target.uuid().toString());
                insert.setString(2, target.username());
                insert.setString(3, moderatorUuid.toString());
                insert.setString(4, moderatorName);
                insert.setString(5, category.toLowerCase());
                insert.setInt(6, level);
                insert.setString(7, rule.type());
                insert.setString(8, configured.displayName());
                insert.setString(9, proof == null ? "" : proof);
                insert.setString(10, replayId);
                insert.setLong(11, now);
                insert.setLong(12, expiresAt);
                insert.executeUpdate();
                try (ResultSet keys = insert.getGeneratedKeys()) {
                    if (!keys.next()) throw new IllegalStateException("The database did not return a punishment ID.");
                    Punishment punishment = new Punishment(keys.getInt(1), target.uuid(), target.username(),
                            moderatorUuid, moderatorName, category.toLowerCase(), level,
                            rule.type(), configured.displayName(), proof == null ? "" : proof, replayId, now,
                            expiresAt, true, null, null);
                    return new AppliedPunishment(punishment, rule.duration());
                }
            }
    }

    public CompletableFuture<List<Punishment>> history(UUID target) {
        return database.submit(connection -> {
            List<Punishment> punishments = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM vn_punishments WHERE target_uuid=? ORDER BY created_at DESC")) {
                statement.setString(1, target.toString());
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) punishments.add(readPunishment(result));
                }
            }
            return punishments;
        });
    }

    public CompletableFuture<Boolean> hasActiveBan(UUID playerId) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM vn_punishments WHERE target_uuid=? AND type='BAN' AND active=TRUE AND (expires_at=0 OR expires_at>?) ORDER BY created_at DESC LIMIT 1")) {
                statement.setString(1, playerId.toString());
                statement.setLong(2, System.currentTimeMillis());
                try (ResultSet result = statement.executeQuery()) { return result.next(); }
            }
        });
    }

    public CompletableFuture<Optional<Punishment>> activeBan(UUID playerId) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM vn_punishments WHERE target_uuid=? AND type='BAN' AND active=TRUE AND (expires_at=0 OR expires_at>?) ORDER BY created_at DESC LIMIT 1")) {
                statement.setString(1, playerId.toString());
                statement.setLong(2, System.currentTimeMillis());
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.of(readPunishment(result)) : Optional.empty();
                }
            }
        });
    }

    public CompletableFuture<Void> loadMute(UUID playerId) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM vn_punishments WHERE target_uuid=? AND type='MUTE' AND active=TRUE AND (expires_at=0 OR expires_at>?) ORDER BY created_at DESC LIMIT 1")) {
                statement.setString(1, playerId.toString());
                statement.setLong(2, System.currentTimeMillis());
                try (ResultSet result = statement.executeQuery()) {
                    if (result.next()) activeMutes.put(playerId, readPunishment(result));
                    else activeMutes.remove(playerId);
                }
            }
            return null;
        });
    }

    public Optional<Punishment> activeMute(UUID playerId) {
        Punishment punishment = activeMutes.get(playerId);
        if (punishment != null && punishment.expiresAt() != 0 && punishment.expiresAt() <= System.currentTimeMillis()) {
            activeMutes.remove(playerId, punishment);
            return Optional.empty();
        }
        return Optional.ofNullable(punishment);
    }

    public CompletableFuture<Void> revoke(int id, UUID moderator, String reason) {
        return database.submit(connection -> {
            UUID target;
            try (PreparedStatement select = connection.prepareStatement("SELECT target_uuid FROM vn_punishments WHERE id=? AND active=TRUE")) {
                select.setInt(1, id);
                try (ResultSet result = select.executeQuery()) {
                    if (!result.next()) throw new IllegalArgumentException("No active punishment exists with that ID.");
                    target = UUID.fromString(result.getString(1));
                }
            }
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE vn_punishments SET active=FALSE, revoked_by=?, revoked_reason=? WHERE id=?")) {
                update.setString(1, moderator.toString());
                update.setString(2, reason);
                update.setInt(3, id);
                update.executeUpdate();
            }
            activeMutes.remove(target);
            return null;
        });
    }

    public boolean onChat(Player player) {
        Optional<Punishment> active = activeMute(player.getUniqueId());
        if (active.isPresent()) {
            Punishment punishment = active.get();
            player.sendMessage(Text.message("<red>You are muted for <white>" + Text.escape(punishment.reason())
                    + "</white>. Remaining: <white>" + remaining(punishment.expiresAt()) + "</white>." ));
            return true;
        }
        return false;
    }

    public boolean isMuted(UUID playerId) {
        return activeMute(playerId).isPresent();
    }

    private void enforce(AppliedPunishment applied) {
        Punishment punishment = applied.punishment();
        Optional<Player> target = server.getPlayer(punishment.targetUuid());
        switch (punishment.type()) {
            case "BAN" -> target.ifPresent(player -> player.disconnect(banScreen(punishment)));
            case "MUTE" -> activeMutes.put(punishment.targetUuid(), punishment);
            case "WARN" -> target.ifPresent(player -> {
                player.sendMessage(Text.message("<red>WARNING <gray>Category: <white>" +
                        Text.escape(punishment.category()) + " <dark_gray>┃ <gray>" + Text.escape(punishment.reason())));
                player.playSound(Sound.sound(Key.key("minecraft", "block.note_block.pling"), Sound.Source.MASTER, 1f, 0.7f));
            });
            default -> logger.warn("Unknown punishment type {} for record {}", punishment.type(), punishment.id());
        }
    }

    public net.kyori.adventure.text.Component banScreen(Punishment punishment) {
        String duration = punishment.expiresAt() == 0 ? "Permanent" : remaining(punishment.expiresAt());
        return Text.raw("<gradient:#E03CE0:#FF55FF><bold>VoiceNation</bold></gradient>\n\n" +
                "<red>You are banned from this network</red>\n\n" +
                "<gray>Reason: <white>" + Text.escape(punishment.reason()) + "\n" +
                "<gray>Duration: <white>" + duration + "\n" +
                "<gray>Punishment ID: <white>#" + punishment.id() + "\n" +
                (punishment.proof().isBlank() ? "" : "<gray>Proof: <white>" + Text.escape(punishment.proof()) + "\n") +
                "<gray>Appeal: <#FF55FF>" + Text.escape(config.appealLink()));
    }

    private void sendDiscordPunishment(AppliedPunishment applied) {
        String webhook = config.discordWebhook();
        if (webhook.isBlank()) return;
        Punishment p = applied.punishment();
        String embed = "{\"embeds\":[{\"title\":\"Punishment #"+p.id()+"\",\"color\":14761184,\"fields\":[" +
                field("Player", p.targetName() + " (" + p.targetUuid() + ")") + "," +
                field("Moderator", p.moderatorName()) + "," +
                field("Category / Level", p.category() + " / " + p.offenseLevel()) + "," +
                field("Punishment", p.type() + " (" + applied.duration() + ")") + "," +
                field("Reason", p.reason()) + "," + field("Proof", p.proof()) +
                "]}]}";
        sendWebhook(webhook, embed);
    }

    public void sendWebhook(String webhook, String payload) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(webhook))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .thenAccept(response -> {
                        if (response.statusCode() >= 300) logger.warn("Discord webhook returned HTTP {}.", response.statusCode());
                    }).exceptionally(error -> {
                        logger.warn("Unable to send a Discord webhook.", error);
                        return null;
                    });
        } catch (IllegalArgumentException exception) {
            logger.warn("Configured Discord webhook URL is invalid.", exception);
        }
    }

    private static String field(String name, String value) {
        return reportField(name, value);
    }

    public static String reportField(String name, String value) {
        String display = value.isBlank() ? "None" : value;
        if (display.length() > 1000) display = display.substring(0, 997) + "...";
        return "{\"name\":\"" + json(name) + "\",\"value\":\"" + json(display) + "\",\"inline\":true}";
    }

    public static String json(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    public static String remaining(long expiresAt) {
        if (expiresAt == 0) return "Permanent";
        long seconds = Math.max(0, (expiresAt - System.currentTimeMillis()) / 1000);
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long minutes = (seconds % 3600) / 60;
        return days + "d " + hours + "h " + minutes + "m";
    }

    private static long expiration(long now, String duration) {
        if (duration.equalsIgnoreCase("PERM")) return 0L;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d+)([smhdw])", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(duration);
        if (!matcher.matches()) throw new IllegalArgumentException("Invalid configured punishment duration: " + duration);
        long amount = Long.parseLong(matcher.group(1));
        long multiplier = switch (matcher.group(2).toLowerCase()) {
            case "s" -> 1_000L;
            case "m" -> 60_000L;
            case "h" -> 3_600_000L;
            case "d" -> 86_400_000L;
            case "w" -> 604_800_000L;
            default -> throw new IllegalArgumentException("Invalid configured duration unit.");
        };
        return Math.addExact(now, Math.multiplyExact(amount, multiplier));
    }

    private static Punishment readPunishment(ResultSet result) throws java.sql.SQLException {
        String revokedBy = result.getString("revoked_by");
        return new Punishment(result.getInt("id"), UUID.fromString(result.getString("target_uuid")),
                result.getString("target_name"), UUID.fromString(result.getString("moderator_uuid")),
                result.getString("moderator_name"), result.getString("category"), result.getInt("offense_level"),
                result.getString("type"), result.getString("reason"), result.getString("proof"),
                result.getString("replay_id"), result.getLong("created_at"), result.getLong("expires_at"),
                result.getBoolean("active"), revokedBy, result.getString("revoked_reason"));
    }
}
