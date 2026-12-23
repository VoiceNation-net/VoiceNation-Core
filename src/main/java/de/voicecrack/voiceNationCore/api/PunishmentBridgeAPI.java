package de.voicecrack.voiceNationCore.api;

import de.voicecrack.voiceNationCore.models.Punishment;

@FunctionalInterface
public interface PunishmentBridgeAPI {
    void onPunishmentApplied(Punishment punishment, String duration);
}
