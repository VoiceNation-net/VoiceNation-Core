package de.voicecrack.voiceNationCore.api;

import java.util.UUID;

public record AuditLogEntry(
        Action action,
        String actorName,
        UUID actorUuid,
        String targetName,
        UUID targetUuid,
        Integer punishmentId,
        Integer reportId,
        String category,
        String punishmentType,
        String reason,
        String duration,
        String evidence,
        long occurredAt
) {
    public String proof() {
        return evidence;
    }

    public enum Action {
        PUNISHMENT_APPLIED,
        PUNISHMENT_REVOKED,
        REPORT_ACCEPTED,
        REPORT_DENIED
    }
}
