package de.voicecrack.voiceNationCore.api;

public record BanEvasionAlert(
        String suspectedUuid,
        String suspectedName,
        String bannedUuid,
        String bannedName,
        String ipAddress,
        long occurredAt
) {
}
