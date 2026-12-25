package de.voicecrack.voiceNationCore.models;

import java.util.UUID;

public record Punishment(
        int id, UUID targetUuid, String targetName, UUID moderatorUuid, String moderatorName,
        String category, int offenseLevel, String type, String reason, String evidence,
        String replayId, long createdAt, long expiresAt, boolean active, String revokedBy, String revokedReason
) {
    public String proof() {
        return evidence;
    }
}
