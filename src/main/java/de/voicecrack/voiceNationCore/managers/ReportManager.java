package de.voicecrack.voiceNationCore.managers;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import de.voicecrack.voiceNationCore.api.AuditLogEntry;
import de.voicecrack.voiceNationCore.api.ReportBridgeAPI;
import de.voicecrack.voiceNationCore.api.ReportListener;
import de.voicecrack.voiceNationCore.config.PluginConfig;
import de.voicecrack.voiceNationCore.database.Database;
import de.voicecrack.voiceNationCore.messaging.PluginMessageBridge;
import de.voicecrack.voiceNationCore.models.ChatMessageEntry;
import de.voicecrack.voiceNationCore.models.Report;
import de.voicecrack.voiceNationCore.models.ReportData;
import de.voicecrack.voiceNationCore.util.Text;
import org.slf4j.Logger;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Optional;

public final class ReportManager {
    public record CreatedReport(Report report, String chatLog, ReportData data) {}
    private final ProxyServer server;
    private final Database database;
    private final PluginConfig config;
    private final PluginMessageBridge bridge;
    private final ChatBufferManager chatBuffer;
    private final CopyOnWriteArrayList<ReportBridgeAPI> reportBridges = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<ReportListener> reportListeners = new CopyOnWriteArrayList<>();
    private final PunishmentManager discord;
    private final Logger logger;
    private final AuditLogDispatcher auditLogs;

    public ReportManager(ProxyServer server, Database database, PluginConfig config,
                         PluginMessageBridge bridge, ChatBufferManager chatBuffer,
                         PunishmentManager discord, Logger logger, AuditLogDispatcher auditLogs) {
        this.server = server;
        this.database = database;
        this.config = config;
        this.bridge = bridge;
        this.chatBuffer = chatBuffer;
        this.discord = discord;
        this.logger = logger;
        this.auditLogs = auditLogs;
    }

    public void registerBridge(ReportBridgeAPI api) { reportBridges.addIfAbsent(api); }
    public void unregisterBridge(ReportBridgeAPI api) { reportBridges.remove(api); }
    public void registerListener(ReportListener listener) { reportListeners.addIfAbsent(listener); }
    public void unregisterListener(ReportListener listener) { reportListeners.remove(listener); }

    public CompletableFuture<CreatedReport> create(Player reporter, FriendManager.PlayerRecord target,
                                                     String type, String evidence, String serverName) {
        String normalizedType = type.toUpperCase(java.util.Locale.ROOT);
        if (!normalizedType.equals("CHAT") && !normalizedType.equals("GAMEPLAY")) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Report type must be CHAT or GAMEPLAY."));
        }
        String normalizedEvidence = evidence == null ? "" : evidence.strip();
        if (normalizedEvidence.length() > 128) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Report evidence must be 128 characters or fewer."));
        }
        String chatLog = normalizedType.equals("CHAT") ? formatChat(chatBuffer.latest(target.uuid())) : "";
        long createdAt = System.currentTimeMillis();
        return database.submit(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO vn_reports (reporter_uuid,reporter_name,target_uuid,target_name,report_type,reason,evidence,server_name,chat_log,status,created_at) VALUES (?,?,?,?,?,?,?,?,?, 'OPEN', ?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                insert.setString(1, reporter.getUniqueId().toString());
                insert.setString(2, reporter.getUsername());
                insert.setString(3, target.uuid().toString());
                insert.setString(4, target.username());
                insert.setString(5, normalizedType);
                insert.setString(6, normalizedType);
                insert.setString(7, normalizedEvidence);
                insert.setString(8, serverName);
                insert.setString(9, chatLog.isEmpty() ? null : chatLog);
                insert.setLong(10, createdAt);
                insert.executeUpdate();
                try (ResultSet keys = insert.getGeneratedKeys()) {
                    if (!keys.next()) throw new IllegalStateException("The database did not return a report ID.");
                    Report report = new Report(keys.getInt(1), reporter.getUsername(), target.username(),
                            normalizedType, normalizedType, normalizedEvidence, "OPEN", createdAt);
                    ReportData data = new ReportData(report.id(), reporter.getUniqueId(), reporter.getUsername(),
                            target.uuid(), target.username(), normalizedType, normalizedType, normalizedEvidence,
                            serverName, chatLog, null, "OPEN", null, null, createdAt);
                    return new CreatedReport(report, chatLog, data);
                }
            }
        }).thenApply(created -> {
            notifyStaff(created.report());
            for (ReportListener listener : reportListeners) {
                try {
                    listener.onNewReport(created.data());
                } catch (RuntimeException exception) {
                    logger.error("A registered report listener failed for report {}.", created.report().id(), exception);
                }
            }
            if (normalizedType.equals("GAMEPLAY")) {
                server.getPlayer(reporter.getUniqueId()).flatMap(Player::getCurrentServer).ifPresent(connection ->
                        bridge.send(connection.getServer(), "FLAG_REPLAY_REPORT", Integer.toString(created.report().id()),
                                target.uuid().toString(), normalizedEvidence, reporter.getUniqueId().toString()));
            }
            sendDiscord(created);
            for (ReportBridgeAPI api : reportBridges) {
                try {
                    api.onReportCreated(created.report(), null, created.chatLog());
                } catch (RuntimeException exception) {
                    logger.error("A registered report bridge failed for report {}.", created.report().id(), exception);
                }
            }
            return created;
        });
    }

    public CompletableFuture<Optional<ReportData>> getReport(int reportId) {
        return database.submit(connection -> {
            try (PreparedStatement query = connection.prepareStatement("SELECT * FROM vn_reports WHERE id=?")) {
                query.setInt(1, reportId);
                try (ResultSet result = query.executeQuery()) {
                    return result.next() ? Optional.of(readReportData(result)) : Optional.empty();
                }
            }
        });
    }

    public CompletableFuture<Boolean> updateDiscordMessageId(int reportId, String discordMessageId) {
        if (reportId <= 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Report ID must be positive."));
        }
        if (discordMessageId == null || discordMessageId.isBlank()) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Discord message ID must contain between 1 and 64 characters."));
        }
        String normalizedMessageId = discordMessageId.strip();
        if (normalizedMessageId.length() > 64) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Discord message ID must contain between 1 and 64 characters."));
        }
        return database.submit(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE vn_reports SET discord_message_id=? WHERE id=?")) {
                update.setString(1, normalizedMessageId);
                update.setInt(2, reportId);
                return update.executeUpdate() > 0;
            }
        });
    }

    public CompletableFuture<Optional<ReportData>> resolveOpenReport(int reportId, String status, String handledBy) {
        if (!status.equals("ACCEPTED") && !status.equals("DENIED")) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid report resolution status."));
        }
        return database.transaction(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE vn_reports SET status=?, handled_by=? WHERE id=? AND status='OPEN'")) {
                update.setString(1, status);
                update.setString(2, handledBy);
                update.setInt(3, reportId);
                if (update.executeUpdate() == 0) return Optional.empty();
            }
            try (PreparedStatement query = connection.prepareStatement("SELECT * FROM vn_reports WHERE id=?")) {
                query.setInt(1, reportId);
                try (ResultSet result = query.executeQuery()) {
                    return result.next() ? Optional.of(readReportData(result)) : Optional.empty();
                }
            }
        });
    }

    public CompletableFuture<Boolean> acceptReport(int reportId, String handledBy) {
        return resolveOpenReport(reportId, "ACCEPTED", handledBy).thenApply(resolved -> {
            resolved.ifPresent(report -> {
                notifyResolved(report);
                publishAuditAction(report, AuditLogEntry.Action.REPORT_ACCEPTED);
            });
            return resolved.isPresent();
        });
    }

    public CompletableFuture<Boolean> denyReport(int reportId, String handledBy) {
        return resolveOpenReport(reportId, "DENIED", handledBy).thenApply(resolved -> {
            resolved.ifPresent(report -> {
                notifyResolved(report);
                publishAuditAction(report, AuditLogEntry.Action.REPORT_DENIED);
            });
            return resolved.isPresent();
        });
    }

    public CompletableFuture<Void> reopenAcceptedReport(int reportId, String handledBy) {
        return database.submit(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE vn_reports SET status='OPEN', handled_by=NULL WHERE id=? AND status='ACCEPTED' AND handled_by=?")) {
                update.setInt(1, reportId);
                update.setString(2, handledBy);
                update.executeUpdate();
            }
            return null;
        });
    }

    public void notifyResolved(ReportData report) {
        for (ReportListener listener : reportListeners) {
            try {
                listener.onReportResolved(report);
            } catch (RuntimeException exception) {
                logger.error("A registered report listener failed while resolving report {}.", report.id(), exception);
            }
        }
    }

    public void publishAuditAction(ReportData report, AuditLogEntry.Action action) {
        auditLogs.publish(new AuditLogEntry(action, report.handledBy(), null, report.targetName(),
                report.targetUuid(), null, report.id(), null, null, report.reason(), null, report.evidence(),
                System.currentTimeMillis()));
    }

    public CompletableFuture<List<Report>> openReports() {
        return database.submit(connection -> {
            List<Report> reports = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT id,reporter_name,target_name,report_type,reason,evidence,status,created_at FROM vn_reports WHERE status='OPEN' ORDER BY created_at DESC LIMIT 50");
                 ResultSet result = query.executeQuery()) {
                while (result.next()) reports.add(new Report(result.getInt(1), result.getString(2), result.getString(3),
                        result.getString(4), result.getString(5), result.getString(6), result.getString(7),
                        result.getLong(8)));
            }
            return reports;
        });
    }

    public CompletableFuture<Void> attachReplayId(int reportId, String replayId) {
        return database.submit(connection -> {
            try (PreparedStatement update = connection.prepareStatement("UPDATE vn_reports SET replay_id=? WHERE id=?")) {
                update.setString(1, replayId);
                update.setInt(2, reportId);
                update.executeUpdate();
            }
            return null;
        });
    }

    private void notifyStaff(Report report) {
        var message = Text.message("<red>New " + report.type() + " report <white>#" + report.id() +
                "</white> against <#FF55FF>" + Text.escape(report.targetName()) +
                " <gray>by <white>" + Text.escape(report.reporterName()) +
                " <dark_gray>┃ <gray>Reason: <white>" + Text.escape(report.reason()) +
                " <dark_gray>┃ <gray>Evidence: <white>" + Text.escape(report.evidence()) + " " +
                "<click:run_command:'/reportreview " + report.id() + "'><#FF55FF>[Review]</#FF55FF></click>");
        for (Player player : server.getAllPlayers()) {
            if (player.hasPermission("voicenation.staff.reports")) player.sendMessage(message);
        }
    }

    private void sendDiscord(CreatedReport created) {
        String webhook = config.discordWebhook();
        if (webhook.isBlank()) return;
        Report report = created.report();
        String payload = "{\"embeds\":[{\"title\":\"" + PunishmentManager.json("Report #" + report.id()) +
                " (" + report.type() + ")\",\"color\":14761184,\"fields\":[" +
                PunishmentManager.reportField("Reporter", report.reporterName()) + "," +
                PunishmentManager.reportField("Target", report.targetName()) + "," +
                PunishmentManager.reportField("Reason", report.reason()) + "," +
                PunishmentManager.reportField("Evidence", report.evidence()) + "," +
                PunishmentManager.reportField("Chat Log", created.chatLog().isBlank() ? "No buffered messages" : created.chatLog()) +
                "]}]}";
        discord.sendWebhook(webhook, payload);
    }

    private static String formatChat(List<ChatMessageEntry> entries) {
        return entries.stream().map(entry -> "[" + Instant.ofEpochMilli(entry.timestamp()) + "][" +
                entry.serverName() + "] " + entry.message()).collect(java.util.stream.Collectors.joining("\n"));
    }

    private static ReportData readReportData(ResultSet result) throws java.sql.SQLException {
        return new ReportData(result.getInt("id"),
                java.util.UUID.fromString(result.getString("reporter_uuid")),
                result.getString("reporter_name"),
                java.util.UUID.fromString(result.getString("target_uuid")),
                result.getString("target_name"),
                result.getString("report_type"),
                result.getString("reason"),
                result.getString("evidence"),
                result.getString("server_name"),
                result.getString("chat_log"),
                result.getString("replay_id"),
                result.getString("status"),
                result.getString("handled_by"),
                result.getString("discord_message_id"),
                result.getLong("created_at"));
    }
}
