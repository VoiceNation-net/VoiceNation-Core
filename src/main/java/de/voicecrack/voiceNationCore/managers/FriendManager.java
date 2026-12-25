package de.voicecrack.voiceNationCore.managers;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import de.voicecrack.voiceNationCore.database.Database;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

public final class FriendManager {
    public record PlayerRecord(UUID uuid, String username, boolean bedrock) {}
    private final ProxyServer server;
    private final Database database;
    private final List<BiConsumer<UUID, UUID>> friendChangeListeners = new CopyOnWriteArrayList<>();

    public FriendManager(ProxyServer server, Database database) {
        this.server = server;
        this.database = database;
    }

    public void addFriendChangeListener(BiConsumer<UUID, UUID> listener) {
        friendChangeListeners.add(listener);
    }

    public void removeFriendChangeListener(BiConsumer<UUID, UUID> listener) {
        friendChangeListeners.remove(listener);
    }

    public CompletableFuture<Void> updatePlayer(Player player, boolean bedrock) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO vn_players (uuid, username, is_bedrock, last_seen) VALUES (?, ?, ?, ?) " +
                            "ON DUPLICATE KEY UPDATE username=VALUES(username), is_bedrock=VALUES(is_bedrock), last_seen=VALUES(last_seen)")) {
                statement.setString(1, player.getUniqueId().toString());
                statement.setString(2, player.getUsername());
                statement.setBoolean(3, bedrock);
                statement.setLong(4, System.currentTimeMillis());
                statement.executeUpdate();
            }
            return null;
        });
    }

    public CompletableFuture<Optional<PlayerRecord>> findPlayer(String name) {
        Optional<Player> online = server.getPlayer(name);
        if (online.isPresent()) {
            Player player = online.get();
            return CompletableFuture.completedFuture(Optional.of(new PlayerRecord(player.getUniqueId(), player.getUsername(), isBedrockName(name))));
        }
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT uuid, username, is_bedrock FROM vn_players WHERE username = ? ORDER BY last_seen DESC LIMIT 1")) {
                statement.setString(1, name);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) return Optional.empty();
                    return Optional.of(new PlayerRecord(UUID.fromString(result.getString("uuid")),
                            result.getString("username"), result.getBoolean("is_bedrock")));
                }
            }
        });
    }

    public CompletableFuture<Void> request(UUID sender, UUID target) {
        return database.submit(connection -> {
            try (PreparedStatement exists = connection.prepareStatement(
                    "SELECT 1 FROM vn_friends WHERE player_uuid=? AND friend_uuid=?")) {
                exists.setString(1, sender.toString());
                exists.setString(2, target.toString());
                try (ResultSet result = exists.executeQuery()) {
                    if (result.next()) throw new IllegalStateException("You are already friends.");
                }
            }
            try (PreparedStatement exists = connection.prepareStatement(
                    "SELECT 1 FROM vn_friend_requests WHERE sender_uuid=? AND target_uuid=?")) {
                exists.setString(1, sender.toString());
                exists.setString(2, target.toString());
                try (ResultSet result = exists.executeQuery()) {
                    if (result.next()) throw new IllegalStateException("You have already sent a friend request.");
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO vn_friend_requests (sender_uuid, target_uuid, created_at) VALUES (?, ?, ?)")) {
                statement.setString(1, sender.toString());
                statement.setString(2, target.toString());
                statement.setLong(3, System.currentTimeMillis());
                statement.executeUpdate();
            }
            return null;
        });
    }

    public CompletableFuture<Void> accept(UUID receiver, UUID sender) {
        return database.transaction(connection -> {
            try (PreparedStatement request = connection.prepareStatement(
                    "DELETE FROM vn_friend_requests WHERE sender_uuid=? AND target_uuid=?")) {
                request.setString(1, sender.toString());
                request.setString(2, receiver.toString());
                if (request.executeUpdate() == 0) throw new IllegalStateException("No pending friend request from that player.");
            } catch (java.sql.SQLException exception) {
                throw new IllegalStateException(exception);
            }
            long now = System.currentTimeMillis();
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT IGNORE INTO vn_friends (player_uuid, friend_uuid, created_at) VALUES (?, ?, ?)")) {
                insert.setString(1, receiver.toString());
                insert.setString(2, sender.toString());
                insert.setLong(3, now);
                insert.executeUpdate();
                insert.setString(1, sender.toString());
                insert.setString(2, receiver.toString());
                insert.setLong(3, now);
                insert.executeUpdate();
            } catch (java.sql.SQLException exception) {
                throw new IllegalStateException(exception);
            }
            return null;
        }).thenRun(() -> notifyFriendChange(receiver, sender));
    }

    public CompletableFuture<Void> deny(UUID receiver, UUID sender) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM vn_friend_requests WHERE sender_uuid=? AND target_uuid=?")) {
                statement.setString(1, sender.toString());
                statement.setString(2, receiver.toString());
                if (statement.executeUpdate() == 0) throw new IllegalStateException("No pending friend request from that player.");
            }
            return null;
        });
    }

    public CompletableFuture<Void> remove(UUID first, UUID second) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM vn_friends WHERE (player_uuid=? AND friend_uuid=?) OR (player_uuid=? AND friend_uuid=?)")) {
                statement.setString(1, first.toString());
                statement.setString(2, second.toString());
                statement.setString(3, second.toString());
                statement.setString(4, first.toString());
                if (statement.executeUpdate() == 0) throw new IllegalStateException("Those players are not friends.");
            }
            return null;
        }).thenRun(() -> notifyFriendChange(first, second));
    }

    public CompletableFuture<List<PlayerRecord>> list(UUID player) {
        return database.submit(connection -> {
            List<PlayerRecord> records = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT p.uuid, p.username, p.is_bedrock FROM vn_friends f JOIN vn_players p ON p.uuid=f.friend_uuid WHERE f.player_uuid=? ORDER BY p.username")) {
                statement.setString(1, player.toString());
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) records.add(new PlayerRecord(UUID.fromString(result.getString(1)),
                            result.getString(2), result.getBoolean(3)));
                }
            }
            return records;
        });
    }

    public CompletableFuture<Boolean> areFriends(UUID first, UUID second) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM vn_friends WHERE player_uuid=? AND friend_uuid=?")) {
                statement.setString(1, first.toString());
                statement.setString(2, second.toString());
                try (ResultSet result = statement.executeQuery()) { return result.next(); }
            }
        });
    }

    public CompletableFuture<List<String>> searchPlayers(String prefix) {
        return database.submit(connection -> {
            List<String> names = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT username FROM vn_players WHERE username LIKE ? ORDER BY last_seen DESC LIMIT 50")) {
                statement.setString(1, prefix + "%");
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) names.add(result.getString(1));
                }
            }
            return names;
        });
    }

    private void notifyFriendChange(UUID first, UUID second) {
        for (BiConsumer<UUID, UUID> listener : friendChangeListeners) {
            listener.accept(first, second);
        }
    }

    private static boolean isBedrockName(String name) {
        return name.startsWith(".");
    }
}
