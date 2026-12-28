package de.voicecrack.voiceNationCore.database;

import com.zaxxer.hikari.HikariDataSource;
import de.voicecrack.voiceNationCore.config.PluginConfig;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class Database implements AutoCloseable {
    private final HikariDataSource dataSource;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile CompletableFuture<Void> schemaReady = CompletableFuture.completedFuture(null);

    public Database(PluginConfig config) {
        HikariDataSource source = new HikariDataSource();
        source.setJdbcUrl("jdbc:mariadb://" + config.databaseUrl());
        source.setUsername(config.databaseUsername());
        source.setPassword(config.databasePassword());
        source.setMaximumPoolSize(Math.max(1, config.poolSize()));
        source.setPoolName("VoiceNation-Core");
        source.setConnectionTimeout(10_000);
        source.setDriverClassName("de.voicecrack.voiceNationCore.libs.mariadb.Driver");
        dataSource = source;
    }

    public CompletableFuture<Void> initializeSchema() {
        CompletableFuture<Void> schema = execute(connection -> {
            try (Statement statement = connection.createStatement()) {
                for (String sql : SCHEMA) statement.execute(sql);
                statement.executeUpdate("INSERT IGNORE INTO vn_server_playtime (uuid, server_name, seconds) "
                        + "SELECT p.uuid, 'lobby', p.total_playtime_seconds FROM vn_players p "
                        + "WHERE p.total_playtime_seconds > 0 AND NOT EXISTS "
                        + "(SELECT 1 FROM vn_server_playtime s WHERE s.uuid=p.uuid)");
            }
            return null;
        });
        schemaReady = schema;
        return schema;
    }

    public <T> CompletableFuture<T> submit(SqlFunction<T> operation) {
        return schemaReady.thenCompose(ignored -> execute(operation));
    }

    private <T> CompletableFuture<T> execute(SqlFunction<T> operation) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection connection = dataSource.getConnection()) {
                return operation.apply(connection);
            } catch (SQLException exception) {
                throw new java.util.concurrent.CompletionException(exception);
            }
        }, executor);
    }

    public <T> CompletableFuture<T> transaction(SqlFunction<T> operation) {
        return submit(connection -> {
            boolean previous = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                T result = operation.apply(connection);
                connection.commit();
                return result;
            } catch (RuntimeException | SQLException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(previous);
            }
        });
    }

    @Override
    public void close() {
        executor.shutdown();
        dataSource.close();
    }

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    private static final String[] SCHEMA = {
            "CREATE TABLE IF NOT EXISTS vn_players (uuid VARCHAR(36) PRIMARY KEY, username VARCHAR(32) NOT NULL, is_bedrock BOOLEAN NOT NULL DEFAULT FALSE, last_seen BIGINT NOT NULL)",
            "ALTER TABLE vn_players ADD COLUMN IF NOT EXISTS total_playtime_seconds BIGINT NOT NULL DEFAULT 0",
            "CREATE TABLE IF NOT EXISTS vn_server_playtime (uuid VARCHAR(36) NOT NULL, server_name VARCHAR(32) NOT NULL, seconds BIGINT NOT NULL DEFAULT 0, PRIMARY KEY (uuid, server_name))",
            "CREATE TABLE IF NOT EXISTS vn_sessions (id BIGINT AUTO_INCREMENT PRIMARY KEY, uuid VARCHAR(36) NOT NULL, username VARCHAR(32) NOT NULL, ip_address VARCHAR(45) NOT NULL, login_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, logout_at TIMESTAMP NULL, duration_seconds BIGINT NOT NULL DEFAULT 0, INDEX idx_vn_sessions_uuid (uuid), INDEX idx_vn_sessions_ip_address (ip_address))",
            "CREATE TABLE IF NOT EXISTS vn_friends (id INT AUTO_INCREMENT PRIMARY KEY, player_uuid VARCHAR(36) NOT NULL, friend_uuid VARCHAR(36) NOT NULL, created_at BIGINT NOT NULL, UNIQUE KEY unique_pair (player_uuid, friend_uuid))",
            "CREATE TABLE IF NOT EXISTS vn_friend_requests (id INT AUTO_INCREMENT PRIMARY KEY, sender_uuid VARCHAR(36) NOT NULL, target_uuid VARCHAR(36) NOT NULL, created_at BIGINT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS vn_punishments (id INT AUTO_INCREMENT PRIMARY KEY, target_uuid VARCHAR(36) NOT NULL, target_name VARCHAR(32) NOT NULL, moderator_uuid VARCHAR(36) NOT NULL, moderator_name VARCHAR(32) NOT NULL, category VARCHAR(32) NOT NULL, offense_level INT NOT NULL, type ENUM('WARN','MUTE','BAN','KICK') NOT NULL, reason VARCHAR(255) NOT NULL, proof VARCHAR(512) NOT NULL, replay_id VARCHAR(64) NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, active BOOLEAN NOT NULL, revoked_by VARCHAR(36) NULL, revoked_reason VARCHAR(255) NULL)",
            "CREATE TABLE IF NOT EXISTS vn_reports (id INT AUTO_INCREMENT PRIMARY KEY, reporter_uuid VARCHAR(36) NOT NULL, reporter_name VARCHAR(32) NOT NULL, target_uuid VARCHAR(36) NOT NULL, target_name VARCHAR(32) NOT NULL, report_type ENUM('CHAT','GAMEPLAY') NOT NULL, reason VARCHAR(128) NOT NULL, evidence VARCHAR(128) NOT NULL DEFAULT '', server_name VARCHAR(64) NOT NULL, chat_log TEXT NULL, replay_id VARCHAR(64) NULL, status ENUM('OPEN','ACCEPTED','DENIED') NOT NULL, handled_by VARCHAR(64) NULL, discord_message_id VARCHAR(64) NULL, created_at BIGINT NOT NULL)",
            "ALTER TABLE vn_punishments MODIFY COLUMN type ENUM('WARN','MUTE','BAN','KICK') NOT NULL",
            "ALTER TABLE vn_reports ADD COLUMN IF NOT EXISTS evidence VARCHAR(128) NOT NULL DEFAULT ''",
            "UPDATE vn_reports SET evidence=reason, reason=report_type WHERE evidence='' AND reason<>report_type"
    };
}
