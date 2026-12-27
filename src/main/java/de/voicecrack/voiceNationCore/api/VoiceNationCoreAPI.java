package de.voicecrack.voiceNationCore.api;

import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.AuditLogDispatcher;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import de.voicecrack.voiceNationCore.managers.PunishmentManager;
import de.voicecrack.voiceNationCore.managers.ReportManager;
import de.voicecrack.voiceNationCore.models.ReportData;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;

public final class VoiceNationCoreAPI {
    private static volatile VoiceNationCoreAPI instance;
    private static final UUID DISCORD_MODERATOR_UUID = new UUID(0L, 0L);
    private static final System.Logger LOGGER = System.getLogger(VoiceNationCoreAPI.class.getName());

    private final FriendManager friends;
    private final PartyManager parties;
    private final PunishmentManager punishments;
    private final ReportManager reports;
    private final AuditLogDispatcher auditLogs;
    private final CopyOnWriteArrayList<BanEvasionAlertListener> banEvasionListeners =
            new CopyOnWriteArrayList<>();

    public VoiceNationCoreAPI(FriendManager friends, PartyManager parties, PunishmentManager punishments,
                              ReportManager reports, AuditLogDispatcher auditLogs) {
        this.friends = friends;
        this.parties = parties;
        this.punishments = punishments;
        this.reports = reports;
        this.auditLogs = auditLogs;
        instance = this;
    }

    public static VoiceNationCoreAPI get() {
        VoiceNationCoreAPI current = instance;
        if (current == null) {
            throw new IllegalStateException("VoiceNation-Core has not finished initializing.");
        }
        return current;
    }

    public FriendManager friends() { return friends; }
    public PartyManager parties() { return parties; }
    public PunishmentManager punishments() { return punishments; }
    public ReportManager reports() { return reports; }

    public void registerPunishmentBridge(PunishmentBridgeAPI bridge) {
        punishments.registerBridge(bridge);
    }

    public void unregisterPunishmentBridge(PunishmentBridgeAPI bridge) {
        punishments.unregisterBridge(bridge);
    }

    public void registerReportBridge(ReportBridgeAPI bridge) {
        reports.registerBridge(bridge);
    }

    public void unregisterReportBridge(ReportBridgeAPI bridge) {
        reports.unregisterBridge(bridge);
    }

    public void registerReportListener(ReportListener listener) {
        reports.registerListener(listener);
    }

    public void unregisterReportListener(ReportListener listener) {
        reports.unregisterListener(listener);
    }

    public void registerAuditLogListener(AuditLogListener listener) {
        auditLogs.register(listener);
    }

    public void unregisterAuditLogListener(AuditLogListener listener) {
        auditLogs.unregister(listener);
    }

    public void registerBanEvasionAlertListener(BanEvasionAlertListener listener) {
        banEvasionListeners.addIfAbsent(listener);
    }

    public void unregisterBanEvasionAlertListener(BanEvasionAlertListener listener) {
        banEvasionListeners.remove(listener);
    }

    public void publishBanEvasionAlert(BanEvasionAlert alert) {
        for (BanEvasionAlertListener listener : banEvasionListeners) {
            try {
                listener.onBanEvasionAlert(alert);
            } catch (RuntimeException exception) {
                LOGGER.log(System.Logger.Level.ERROR, "A ban-evasion alert listener failed.", exception);
            }
        }
    }

    public CompletableFuture<Optional<ReportData>> getReport(int reportId) {
        return reports.getReport(reportId);
    }

    public CompletableFuture<Boolean> updateDiscordMessageId(int reportId, String discordMessageId) {
        return reports.updateDiscordMessageId(reportId, discordMessageId);
    }

    public CompletableFuture<PunishmentResult> acceptReportAndPunish(int reportId, String category, String handledBy) {
        return reports.getReport(reportId).thenCompose(report -> {
            if (report.isEmpty()) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("Report was not found or is already resolved."));
            }
            return acceptReportAndPunish(reportId, category, report.get().evidence(), handledBy);
        });
    }

    public CompletableFuture<PunishmentResult> acceptReportAndPunish(int reportId, String category,
                                                                      String evidence, String handledBy) {
        validateHandledBy(handledBy);
        if (evidence == null || evidence.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("A punishment reason is required."));
        }
        return reports.resolveOpenReport(reportId, "ACCEPTED", handledBy).thenCompose(resolved -> {
            if (resolved.isEmpty()) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Report was not found or is already resolved."));
            }
            ReportData report = resolved.get();
            FriendManager.PlayerRecord target = new FriendManager.PlayerRecord(
                    report.targetUuid(), report.targetName(), report.targetName().startsWith("."));
            String reportEvidence = evidence.strip() + " (Report #" + reportId + ")";
            return punishments.punish(DISCORD_MODERATOR_UUID, handledBy, target, category,
                            reportEvidence, report.replayId())
                    .thenApply(applied -> {
                        reports.notifyResolved(report);
                        reports.publishAuditAction(report, AuditLogEntry.Action.REPORT_ACCEPTED);
                        return new PunishmentResult(report, applied.punishment(), applied.duration());
                    })
                    .exceptionallyCompose(error -> reports.reopenAcceptedReport(reportId, handledBy)
                            .thenCompose(ignored -> CompletableFuture.failedFuture(unwrap(error))));
        });
    }

    public CompletableFuture<Boolean> denyReport(int reportId, String handledBy) {
        validateHandledBy(handledBy);
        return reports.denyReport(reportId, handledBy);
    }

    private static void validateHandledBy(String handledBy) {
        if (handledBy == null || handledBy.isBlank() || handledBy.length() > 64) {
            throw new IllegalArgumentException("handledBy must contain between 1 and 64 characters.");
        }
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause instanceof java.util.concurrent.CompletionException) {
            cause = cause.getCause();
        }
        return cause;
    }
}
