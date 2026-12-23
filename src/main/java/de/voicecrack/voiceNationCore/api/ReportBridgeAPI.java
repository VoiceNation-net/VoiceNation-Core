package de.voicecrack.voiceNationCore.api;

import de.voicecrack.voiceNationCore.models.Report;

@FunctionalInterface
public interface ReportBridgeAPI {
    void onReportCreated(Report report, String replayId, String chatLog);
}
