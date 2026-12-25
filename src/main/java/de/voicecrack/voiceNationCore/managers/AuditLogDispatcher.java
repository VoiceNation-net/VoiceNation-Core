package de.voicecrack.voiceNationCore.managers;

import de.voicecrack.voiceNationCore.api.AuditLogEntry;
import de.voicecrack.voiceNationCore.api.AuditLogListener;
import org.slf4j.Logger;

import java.util.concurrent.CopyOnWriteArrayList;

public final class AuditLogDispatcher {
    private final CopyOnWriteArrayList<AuditLogListener> listeners = new CopyOnWriteArrayList<>();
    private final Logger logger;

    public AuditLogDispatcher(Logger logger) {
        this.logger = logger;
    }

    public void register(AuditLogListener listener) {
        listeners.addIfAbsent(listener);
    }

    public void unregister(AuditLogListener listener) {
        listeners.remove(listener);
    }

    public void publish(AuditLogEntry entry) {
        for (AuditLogListener listener : listeners) {
            try {
                listener.onAuditAction(entry);
            } catch (RuntimeException exception) {
                logger.error("A registered audit log listener failed for {}.", entry.action(), exception);
            }
        }
    }
}
