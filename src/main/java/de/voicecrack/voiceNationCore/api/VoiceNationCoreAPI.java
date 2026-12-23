package de.voicecrack.voiceNationCore.api;

import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import de.voicecrack.voiceNationCore.managers.PunishmentManager;
import de.voicecrack.voiceNationCore.managers.ReportManager;
import de.voicecrack.voiceNationCore.models.Punishment;
import de.voicecrack.voiceNationCore.models.ReportData;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class VoiceNationCoreAPI {
    private static volatile VoiceNationCoreAPI instance;
    private static final UUID DISCORD_MODERATOR_UUID = new UUID(0L, 0L);

    private final FriendManager friends;
    private final PartyManager parties;
    private final PunishmentManager punishments;
    private final ReportManager reports;

    public VoiceNationCoreAPI(FriendManager friends, PartyManager parties, PunishmentManager punishments, ReportManager reports) {
        this.friends = friends;
        this.parties = parties;
        this.punishments = punishments;
        this.reports = reports;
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

    public CompletableFuture<Optional<ReportData>> getReport(int reportId) {
        return reports.getReport(reportId);
    }

    public CompletableFuture<PunishmentResult> acceptReportAndPunish(int reportId, String category, String handledBy) {
        validateHandledBy(handledBy);
        return reports.resolveOpenReport(reportId, "ACCEPTED", handledBy).thenCompose(resolved -> {
            if (resolved.isEmpty()) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Report was not found or is already resolved."));
            }
            ReportData report = resolved.get();
            FriendManager.PlayerRecord target = new FriendManager.PlayerRecord(
                    report.targetUuid(), report.targetName(), report.targetName().startsWith("."));
            return punishments.punish(DISCORD_MODERATOR_UUID, handledBy, target, category,
                            "Report #" + reportId, report.replayId())
                    .thenApply(applied -> {
                        reports.notifyResolved(report);
                        return new PunishmentResult(report, applied.punishment(), applied.duration());
                    })
                    .exceptionallyCompose(error -> reports.reopenAcceptedReport(reportId, handledBy)
                            .thenCompose(ignored -> CompletableFuture.failedFuture(unwrap(error))));
        });
    }

    public CompletableFuture<Boolean> denyReport(int reportId, String handledBy) {
        validateHandledBy(handledBy);
        return reports.resolveOpenReport(reportId, "DENIED", handledBy).thenApply(resolved -> {
            resolved.ifPresent(reports::notifyResolved);
            return resolved.isPresent();
        });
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
