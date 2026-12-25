package de.voicecrack.voiceNationCore.api;

@FunctionalInterface
public interface AuditLogListener {
    void onAuditAction(AuditLogEntry entry);
}
