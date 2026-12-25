package de.voicecrack.voiceNationCore.models;

import java.util.UUID;

public record ReportData(
        int id,
        UUID reporterUuid,
        String reporterName,
        UUID targetUuid,
        String targetName,
        String reportType,
        String reason,
        String evidence,
        String serverName,
        String chatLog,
        String replayId,
        String status,
        String handledBy,
        String discordMessageId,
        long createdAt
) {}
