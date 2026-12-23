package de.voicecrack.voiceNationCore.managers;

import de.voicecrack.voiceNationCore.models.ChatMessageEntry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class ChatBufferManager {
    private static final int CAPACITY = 15;
    private final ConcurrentHashMap<UUID, Deque<ChatMessageEntry>> messages = new ConcurrentHashMap<>();

    public void add(UUID playerId, String serverName, String message) {
        Deque<ChatMessageEntry> queue = messages.computeIfAbsent(playerId, ignored -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addLast(new ChatMessageEntry(System.currentTimeMillis(), serverName, message));
            while (queue.size() > CAPACITY) queue.removeFirst();
        }
    }

    public List<ChatMessageEntry> latest(UUID playerId) {
        Deque<ChatMessageEntry> queue = messages.get(playerId);
        if (queue == null) return List.of();
        synchronized (queue) {
            return List.copyOf(new ArrayList<>(queue));
        }
    }
}
