package de.voicecrack.voiceNationCore.api;

import de.voicecrack.voiceNationCore.models.Punishment;
import de.voicecrack.voiceNationCore.models.ReportData;

public record PunishmentResult(ReportData report, Punishment punishment, String duration) {}
