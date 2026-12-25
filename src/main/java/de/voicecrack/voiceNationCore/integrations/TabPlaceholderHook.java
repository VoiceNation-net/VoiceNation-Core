package de.voicecrack.voiceNationCore.integrations;

import com.velocitypowered.api.proxy.ProxyServer;
import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import me.neznamy.tab.api.TabAPI;
import me.neznamy.tab.api.TabPlayer;
import me.neznamy.tab.api.placeholder.Placeholder;
import me.neznamy.tab.api.placeholder.PlaceholderManager;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class TabPlaceholderHook implements AutoCloseable {
    private static final int REFRESH_INTERVAL_MILLIS = 1_000;
    private static final int REFRESH_FAILURE_RETRY_MILLIS = 10_000;
    private static final int FRIEND_PLACEHOLDER_COUNT = 18;
    private static final String NO_FRIENDS_ONLINE = "§7No friends online";

    private final ProxyServer server;
    private final FriendManager friends;
    private final PartyManager parties;
    private final Logger logger;
    private final ConcurrentMap<UUID, List<FriendManager.PlayerRecord>> friendCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Long> nextRefreshAt = new ConcurrentHashMap<>();
    private final Set<UUID> refreshInProgress = ConcurrentHashMap.newKeySet();
    private final List<Placeholder> placeholders = new ArrayList<>();
    private PlaceholderManager placeholderManager;
    private volatile boolean closed;

    public TabPlaceholderHook(ProxyServer server, FriendManager friends, PartyManager parties, Logger logger) {
        this.server = server;
        this.friends = friends;
        this.parties = parties;
        this.logger = logger;
    }

    public void register() {
        if (placeholderManager != null) {
            throw new IllegalStateException("TAB placeholders have already been registered.");
        }
        TabAPI tabApi = TabAPI.getInstance();
        if (tabApi == null) {
            throw new IllegalStateException("TAB API is unavailable.");
        }
        placeholderManager = tabApi.getPlaceholderManager();

        register("%voicenation_friends_online%", player ->
                Integer.toString(onlineFriends(player.getUniqueId()).size()));
        register("%voicenation_friends_total%", player ->
                Integer.toString(friendRecords(player.getUniqueId()).size()));
        for (int index = 1; index <= FRIEND_PLACEHOLDER_COUNT; index++) {
            int friendIndex = index;
            register("%voicenation_friend_" + friendIndex + "%", player ->
                    friendPlaceholder(player.getUniqueId(), friendIndex));
        }
        register("%voicenation_party_count%", player -> Integer.toString(
                parties.party(player.getUniqueId()).map(party -> party.members().size()).orElse(0)));
        register("%voicenation_party_max%", player -> Integer.toString(parties.maxPartySize()));
        register("%voicenation_party_status%", player -> parties.party(player.getUniqueId())
                .map(party -> "§d" + party.members().size() + "/" + parties.maxPartySize())
                .orElse("§7None"));
    }

    private void register(String identifier, java.util.function.Function<TabPlayer, String> function) {
        placeholders.add(placeholderManager.registerPlayerPlaceholder(
                identifier, REFRESH_INTERVAL_MILLIS, function));
    }

    private String friendPlaceholder(UUID playerId, int index) {
        List<OnlineFriend> onlineFriends = onlineFriends(playerId);
        if (onlineFriends.isEmpty()) {
            return index == 1 ? NO_FRIENDS_ONLINE : "";
        }
        if (index > onlineFriends.size()) {
            return "";
        }
        OnlineFriend friend = onlineFriends.get(index - 1);
        return "§d" + friend.name() + " §7(" + friend.serverName() + ")";
    }

    private List<OnlineFriend> onlineFriends(UUID playerId) {
        List<OnlineFriend> online = new ArrayList<>();
        for (FriendManager.PlayerRecord friend : friendRecords(playerId)) {
            server.getPlayer(friend.uuid()).ifPresent(player -> {
                String serverName = player.getCurrentServer()
                        .map(connection -> connection.getServer().getServerInfo().getName())
                        .orElse("Unknown");
                online.add(new OnlineFriend(player.getUsername(), serverName));
            });
        }
        online.sort(Comparator.comparing(OnlineFriend::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(OnlineFriend::name));
        return List.copyOf(online);
    }

    private List<FriendManager.PlayerRecord> friendRecords(UUID playerId) {
        long now = System.currentTimeMillis();
        if (!closed && now >= nextRefreshAt.getOrDefault(playerId, 0L) && refreshInProgress.add(playerId)) {
            nextRefreshAt.put(playerId, now + REFRESH_INTERVAL_MILLIS);
            friends.list(playerId).whenComplete((records, error) -> {
                refreshInProgress.remove(playerId);
                if (error != null) {
                    if (!closed) {
                        nextRefreshAt.put(playerId, System.currentTimeMillis() + REFRESH_FAILURE_RETRY_MILLIS);
                        logger.warn("Could not refresh TAB friend placeholders for player {}.", playerId, error);
                    }
                    return;
                }
                if (!closed) {
                    friendCache.put(playerId, List.copyOf(records));
                }
            });
        }
        return friendCache.getOrDefault(playerId, List.of());
    }

    @Override
    public void close() {
        closed = true;
        if (placeholderManager != null) {
            for (Placeholder placeholder : placeholders) {
                try {
                    placeholderManager.unregisterPlaceholder(placeholder);
                } catch (RuntimeException | LinkageError exception) {
                    logger.warn("Could not unregister TAB placeholder {}.", placeholder.getIdentifier(), exception);
                }
            }
        }
        placeholders.clear();
        friendCache.clear();
        nextRefreshAt.clear();
        refreshInProgress.clear();
        placeholderManager = null;
    }

    private record OnlineFriend(String name, String serverName) {
    }
}
