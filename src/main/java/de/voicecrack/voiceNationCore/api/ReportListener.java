package de.voicecrack.voiceNationCore.api;

import de.voicecrack.voiceNationCore.models.ReportData;

public interface ReportListener {
    void onNewReport(ReportData report);
    void onReportResolved(ReportData report);
}
