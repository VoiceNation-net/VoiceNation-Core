package de.voicecrack.voiceNationCore.integrations;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import de.voicecrack.voiceNationCore.config.BadgesConfig;
import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import de.voicecrack.voiceNationCore.util.Text;
import me.neznamy.tab.api.TabAPI;
import me.neznamy.tab.api.TabPlayer;
import me.neznamy.tab.api.event.EventBus;
import me.neznamy.tab.api.event.EventHandler;
import me.neznamy.tab.api.event.player.PlayerLoadEvent;
import me.neznamy.tab.api.event.plugin.TabLoadEvent;
import me.neznamy.tab.api.placeholder.Placeholder;
import me.neznamy.tab.api.placeholder.PlaceholderManager;
import me.neznamy.tab.api.placeholder.PlayerPlaceholder;
import me.neznamy.tab.api.tablist.TabListFormatManager;
import me.neznamy.tab.api.tablist.layout.LayoutManager;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.user.User;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

public final class TabPlaceholderHook implements AutoCloseable {
    private static final int REFRESH_INTERVAL_MILLIS = 1_000;
    private static final int REFRESH_FAILURE_RETRY_MILLIS = 10_000;
    private static final int FRIEND_PLACEHOLDER_COUNT = 18;
    private static final String MANHUNT_ROLE_ORDER_PLACEHOLDER = "%voicenation_manhunt_role_order%";
    private static final List<String> SCOREBOARD_ICON_IDS =
            List.of("player", "time", "role", "mode", "trophy", "network", "online", "banner");
    private static final List<String> SCOREBOARD_PANEL_IDS = List.of("top", "line", "bottom");
    private static final String NO_FRIENDS_ONLINE = "§7No friends online";
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEGACY_AMPERSAND =
            LegacyComponentSerializer.legacyAmpersand();
    private static final LegacyComponentSerializer LEGACY_SECTION =
            LegacyComponentSerializer.legacySection();

    private final ProxyServer server;
    private final Object plugin;
    private final FriendManager friends;
    private final PartyManager parties;
    private final Logger logger;
    private final ConcurrentMap<UUID, String> manhuntRoleOrders;
    private final ConcurrentMap<UUID, List<FriendManager.PlayerRecord>> friendCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Long> nextRefreshAt = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Object> serverConnectionGenerations = new ConcurrentHashMap<>();
    private final Set<UUID> refreshInProgress = ConcurrentHashMap.newKeySet();
    private final Set<UUID> refreshAgain = ConcurrentHashMap.newKeySet();
    private final List<PlayerPlaceholder> placeholders = new CopyOnWriteArrayList<>();
    private final AtomicBoolean luckPermsWarningLogged = new AtomicBoolean();
    private final BiConsumer<UUID, UUID> friendChangeListener = this::onFriendshipChanged;
    private final EventHandler<PlayerLoadEvent> playerLoadHandler = event ->
            refreshFriendData(event.getPlayer().getUniqueId());
    private final EventHandler<TabLoadEvent> tabLoadHandler = event -> refreshAfterTabLoad();
    private volatile PlaceholderManager placeholderManager;
    private volatile BadgesConfig badgesConfig;
    private EventBus eventBus;
    private boolean friendChangeListenerRegistered;
    private boolean playerLoadHandlerRegistered;
    private boolean tabLoadHandlerRegistered;
    private volatile boolean closed;

    public TabPlaceholderHook(Object plugin, ProxyServer server, FriendManager friends,
                              PartyManager parties, Logger logger, BadgesConfig badgesConfig,
                              ConcurrentMap<UUID, String> manhuntRoleOrders) {
        this.plugin = plugin;
        this.server = server;
        this.friends = friends;
        this.parties = parties;
        this.logger = logger;
        this.badgesConfig = badgesConfig;
        this.manhuntRoleOrders = manhuntRoleOrders;
    }

    public void reloadBadges(BadgesConfig config) {
        badgesConfig = config;
        try {
            TabAPI tabApi = TabAPI.getInstance();
            if (tabApi == null) return;
            for (TabPlayer player : tabApi.getOnlinePlayers()) updatePlaceholders(player.getUniqueId());
        } catch (RuntimeException | LinkageError exception) {
            logger.warn("Could not refresh TAB badge placeholders after reloading badges.yml.", exception);
        }
    }

    public void refreshPlayer(UUID playerId) {
        updatePlaceholders(playerId);
    }

    public void register() {
        if (placeholderManager != null) {
            throw new IllegalStateException("TAB placeholders have already been registered.");
        }
        TabAPI tabApi = TabAPI.getInstance();
        eventBus = tabApi.getEventBus();
        if (eventBus != null) {
            eventBus.register(PlayerLoadEvent.class, playerLoadHandler);
            playerLoadHandlerRegistered = true;
            eventBus.register(TabLoadEvent.class, tabLoadHandler);
            tabLoadHandlerRegistered = true;
        }
        friends.addFriendChangeListener(friendChangeListener);
        friendChangeListenerRegistered = true;
        registerPlaceholders(tabApi.getPlaceholderManager());
        refreshOnlinePlayers();
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        refreshFriends(event.getPlayer().getUniqueId(), true);
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        serverConnectionGenerations.remove(event.getPlayer().getUniqueId());
        resetManhuntRoleOrder(event.getPlayer().getUniqueId());
        refreshFriends(event.getPlayer().getUniqueId(), true);
    }

    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        String destinationName = event.getPlayer().getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        RegisteredServer previous = event.getPreviousServer();
        boolean returnedFromManhunt = previous != null
                && isManhuntServer(previous.getServerInfo().getName())
                && !isManhuntServer(destinationName);
        if (returnedFromManhunt) resetManhuntRoleOrder(playerId);
        Object generation = new Object();
        serverConnectionGenerations.put(playerId, generation);
        refreshPlayerAndFriends(playerId);
        server.getScheduler().buildTask(plugin, () -> {
            if (closed || serverConnectionGenerations.get(playerId) != generation) return;
            Player current = server.getPlayer(playerId).orElse(null);
            if (current == null || !current.getCurrentServer().map(connection ->
                    connection.getServer().getServerInfo().getName().equalsIgnoreCase(destinationName))
                    .orElse(false)) return;
            refreshPlayerAndFriends(playerId);
        }).delay(1, TimeUnit.SECONDS).schedule();
        if (returnedFromManhunt) {
            scheduleManhuntExitTabCleanup(playerId, destinationName, generation, 300);
            scheduleManhuntExitTabCleanup(playerId, destinationName, generation, 800);
        }
    }

    private void scheduleManhuntExitTabCleanup(UUID playerId, String destinationName,
                                               Object generation, long delayMillis) {
        server.getScheduler().buildTask(plugin, () -> {
            if (closed || serverConnectionGenerations.get(playerId) != generation) return;
            Player current = server.getPlayer(playerId).orElse(null);
            if (current == null || !current.getCurrentServer().map(connection ->
                    connection.getServer().getServerInfo().getName().equalsIgnoreCase(destinationName))
                    .orElse(false)) return;

            RegisteredServer targetServer = current.getCurrentServer()
                    .map(connection -> connection.getServer()).orElse(null);
            if (targetServer == null || isManhuntServer(targetServer.getServerInfo().getName())) return;
            removeStaleTabEntries(current, targetServer);
            resetManhuntRoleOrder(playerId);
            refreshTabPlayers(destinationName, playerId);
        }).delay(delayMillis, TimeUnit.MILLISECONDS).schedule();
    }

    private void removeStaleTabEntries(Player player, RegisteredServer targetServer) {
        Set<UUID> connectedPlayerIds = new HashSet<>();
        for (Player connectedPlayer : targetServer.getPlayersConnected()) {
            connectedPlayerIds.add(connectedPlayer.getUniqueId());
        }

        List<UUID> staleEntryIds = new ArrayList<>();
        for (var entry : player.getTabList().getEntries()) {
            UUID entryId = entry.getProfile().getId();
            if (!connectedPlayerIds.contains(entryId)) staleEntryIds.add(entryId);
        }
        for (UUID entryId : staleEntryIds) {
            player.getTabList().removeEntry(entryId);
        }
    }

    private void resetManhuntRoleOrder(UUID playerId) {
        try {
            TabAPI tabApi = TabAPI.getInstance();
            if (tabApi == null) return;
            TabPlayer tabPlayer = tabApi.getPlayer(playerId);
            if (tabPlayer == null) return;
            resetManhuntRoleOrder(tabApi, tabPlayer);
        } catch (RuntimeException | LinkageError exception) {
            logger.warn("Could not reset the Manhunt role-order placeholder for player {}.", playerId, exception);
        }
    }

    private void resetManhuntRoleOrder(TabAPI tabApi, TabPlayer tabPlayer) {
        Placeholder placeholder = tabApi.getPlaceholderManager()
                .getPlaceholder(MANHUNT_ROLE_ORDER_PLACEHOLDER);
        if (placeholder instanceof PlayerPlaceholder roleOrder) {
            roleOrder.updateValue(tabPlayer, "0");
        }
    }

    private void refreshTabPlayers(String destinationName, UUID returningPlayerId) {
        try {
            TabAPI tabApi = TabAPI.getInstance();
            if (tabApi == null) return;
            LayoutManager layoutManager = tabApi.getLayoutManager();
            TabListFormatManager formatManager = tabApi.getTabListFormatManager();
            for (TabPlayer tabPlayer : tabApi.getOnlinePlayers()) {
                if (!destinationName.equalsIgnoreCase(tabPlayer.getServer())) continue;
                resetManhuntRoleOrder(tabApi, tabPlayer);
                if (tabPlayer.getUniqueId().equals(returningPlayerId)) {
                    if (formatManager != null) {
                        formatManager.setPrefix(tabPlayer, null);
                        formatManager.setName(tabPlayer, null);
                        formatManager.setSuffix(tabPlayer, null);
                    }
                }
                if (layoutManager != null) layoutManager.sendLayout(tabPlayer, null);
                for (PlayerPlaceholder placeholder : placeholders) {
                    placeholder.update(tabPlayer);
                }
            }
        } catch (RuntimeException | LinkageError exception) {
            logger.warn("Could not refresh TAB entries after a player returned from Manhunt.", exception);
        }
    }

    private static boolean isManhuntServer(String serverName) {
        return serverName.regionMatches(true, 0, "manhunt-", 0, "manhunt-".length());
    }

    private void registerPlaceholders(PlaceholderManager manager) {
        unregisterPlaceholders();
        placeholderManager = manager;

        register("%voicenation_friends_online%", player ->
                Integer.toString(onlineFriends(player.getUniqueId()).size()));
        register("%voicenation_friends_total%", player ->
                Integer.toString(friendRecords(player.getUniqueId()).size()));
        for (int index = 1; index <= FRIEND_PLACEHOLDER_COUNT; index++) {
            int friendIndex = index;
            register("%voicenation_friend_" + friendIndex + "%", player ->
                    friendPlaceholder(player.getUniqueId(), friendIndex));
            register("%voicenation_friend_name_" + friendIndex + "%", player ->
                    friendNamePlaceholder(player.getUniqueId(), friendIndex));
        }
        register("%voicenation_party_count%", player -> Integer.toString(
                parties.party(player.getUniqueId()).map(party -> party.members().size()).orElse(0)));
        register("%voicenation_party_max%", player -> Integer.toString(parties.maxPartySize()));
        register("%voicenation_party_status%", player -> parties.party(player.getUniqueId())
                .map(party -> "§d" + party.members().size() + "/" + parties.maxPartySize())
                .orElse("§7None"));
        register("%voicenation_rank_badge%", this::rankBadge);
        register("%voicenation_manhunt_role_badge%", this::manhuntRoleBadge);
        for (String icon : SCOREBOARD_ICON_IDS) {
            register("%voicenation_scoreboard_" + icon + "%", player -> scoreboardIcon(icon));
            register("%voicenation_icon_" + icon + "%", player -> scoreboardIcon(icon));
        }
        for (String panel : SCOREBOARD_PANEL_IDS) {
            register("%voicenation_sb_" + panel + "%", player -> scoreboardPanel(panel));
        }
    }

    private String rankBadge(TabPlayer tabPlayer) {
        BadgesConfig current = badgesConfig;
        if (closed || !current.enabled()) return "";
        Player player = server.getPlayer(tabPlayer.getUniqueId()).orElse(null);
        if (player == null) return "";

        String tabGroup = tabPlayer.getGroup() == null
                ? "" : tabPlayer.getGroup().toLowerCase(java.util.Locale.ROOT);
        String permissionGroup = luckPermsPrimaryGroup(tabPlayer.getUniqueId());
        for (BadgesConfig.Rank rank : current.ranks()) {
            if (rank.id().equals("PLAYER")) continue;
            if (rank.groups().contains(tabGroup) || rank.groups().contains(permissionGroup)
                    || (!rank.permission().isBlank() && player.hasPermission(rank.permission()))) {
                return current.formattedGlyph(rank.glyph());
            }
        }
        return current.formattedGlyph(current.fallbackRankGlyph());
    }

    private String manhuntRoleBadge(TabPlayer tabPlayer) {
        BadgesConfig current = badgesConfig;
        if (closed || !current.enabled()) return "";
        String roleOrder = manhuntRoleOrders.get(tabPlayer.getUniqueId());
        return current.formattedGlyph(current.roleGlyph(roleOrder == null ? "" : roleOrder));
    }

    private String scoreboardIcon(String icon) {
        BadgesConfig current = badgesConfig;
        return !closed && current.enabled()
                ? current.formattedGlyph(current.scoreboardIcon(icon)) : "";
    }

    private String scoreboardPanel(String panel) {
        BadgesConfig current = badgesConfig;
        if (closed || !current.enabled()) return "";
        String glyph = switch (panel) {
            case "top" -> "\uE140";
            case "line" -> "\uE141";
            case "bottom" -> "\uE142";
            default -> "";
        };
        return glyph.isEmpty() ? "" : current.formattedGlyph(glyph + "\uF808".repeat(16));
    }

    private String luckPermsPrimaryGroup(UUID playerId) {
        if (server.getPluginManager().getPlugin("luckperms").isEmpty()) return "";
        try {
            User user = LuckPermsProvider.get().getUserManager().getUser(playerId);
            return user == null ? "" : user.getPrimaryGroup().toLowerCase(java.util.Locale.ROOT);
        } catch (RuntimeException | LinkageError exception) {
            if (luckPermsWarningLogged.compareAndSet(false, true)) {
                logger.warn("LuckPerms is present but rank groups could not be read.", exception);
            }
            return "";
        }
    }

    private void register(String identifier, java.util.function.Function<TabPlayer, String> function) {
        placeholders.add(placeholderManager.registerPlayerPlaceholder(
                identifier, REFRESH_INTERVAL_MILLIS, function));
    }

    private void refreshOnlinePlayers() {
        for (Player player : server.getAllPlayers()) {
            refreshFriends(player.getUniqueId(), true);
        }
    }

    private void refreshAfterTabLoad() {
        try {
            TabAPI tabApi = TabAPI.getInstance();
            registerPlaceholders(tabApi.getPlaceholderManager());
            for (TabPlayer player : tabApi.getOnlinePlayers()) {
                refreshFriends(player.getUniqueId(), true);
            }
        } catch (RuntimeException | LinkageError exception) {
            logger.error("Could not restore VoiceNation TAB placeholders after a TAB reload.", exception);
        }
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
        String prefix = luckPermsPrefix(friend.uuid());
        String formattedPrefix = prefix == null || prefix.isBlank()
                ? "<gray>"
                : toMiniMessagePrefix(prefix);
        return formattedPrefix + Text.escape(friend.name()) + " <dark_gray>(<gray>"
                + Text.escape(friend.serverName()) + "<dark_gray>)";
    }

    private String friendNamePlaceholder(UUID playerId, int index) {
        List<OnlineFriend> onlineFriends = onlineFriends(playerId);
        return index <= onlineFriends.size() ? onlineFriends.get(index - 1).name() : "";
    }

    private List<OnlineFriend> onlineFriends(UUID playerId) {
        List<OnlineFriend> online = new ArrayList<>();
        for (FriendManager.PlayerRecord friend : friendRecords(playerId)) {
            server.getPlayer(friend.uuid()).ifPresent(player -> {
                String serverName = player.getCurrentServer()
                        .map(connection -> connection.getServer().getServerInfo().getName())
                        .orElse("Unknown");
                online.add(new OnlineFriend(friend.uuid(), player.getUsername(), serverName));
            });
        }
        online.sort(Comparator.comparing(OnlineFriend::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(OnlineFriend::name));
        return List.copyOf(online);
    }

    private String luckPermsPrefix(UUID playerId) {
        if (server.getPluginManager().getPlugin("luckperms").isEmpty()) {
            return null;
        }
        try {
            User user = LuckPermsProvider.get().getUserManager().getUser(playerId);
            if (user == null) {
                return null;
            }
            return user.getCachedData().getMetaData().getPrefix();
        } catch (RuntimeException | LinkageError exception) {
            if (luckPermsWarningLogged.compareAndSet(false, true)) {
                logger.warn("LuckPerms is present but friend prefixes could not be read; using the default color.",
                        exception);
            }
            return null;
        }
    }

    private static String toMiniMessagePrefix(String prefix) {
        if (prefix.indexOf('§') >= 0) {
            return MINI_MESSAGE.serialize(LEGACY_SECTION.deserialize(prefix));
        }
        if (prefix.indexOf('&') >= 0) {
            return MINI_MESSAGE.serialize(LEGACY_AMPERSAND.deserialize(prefix));
        }
        return prefix;
    }

    private List<FriendManager.PlayerRecord> friendRecords(UUID playerId) {
        refreshFriends(playerId, false);
        return friendCache.getOrDefault(playerId, List.of());
    }

    private void refreshFriends(UUID playerId, boolean force) {
        if (closed) {
            return;
        }
        if (force) {
            nextRefreshAt.remove(playerId);
        }
        long now = System.currentTimeMillis();
        if (!force && now < nextRefreshAt.getOrDefault(playerId, 0L)) {
            return;
        }
        if (!refreshInProgress.add(playerId)) {
            if (force) {
                refreshAgain.add(playerId);
            }
            return;
        }
        nextRefreshAt.put(playerId, now + REFRESH_INTERVAL_MILLIS);

        try {
            friends.list(playerId).whenComplete((records, error) -> {
                refreshInProgress.remove(playerId);
                if (closed) {
                    return;
                }
                if (refreshAgain.remove(playerId)) {
                    nextRefreshAt.remove(playerId);
                    refreshFriends(playerId, true);
                    return;
                }
                if (error != null) {
                    nextRefreshAt.put(playerId, System.currentTimeMillis() + REFRESH_FAILURE_RETRY_MILLIS);
                    logger.warn("Could not refresh TAB friend placeholders for player {}.", playerId, error);
                } else {
                    friendCache.put(playerId, List.copyOf(records));
                    updatePlaceholders(playerId);
                    records.forEach(friend -> updatePlaceholders(friend.uuid()));
                }
            });
        } catch (RuntimeException exception) {
            refreshInProgress.remove(playerId);
            nextRefreshAt.put(playerId, System.currentTimeMillis() + REFRESH_FAILURE_RETRY_MILLIS);
            logger.warn("Could not start TAB friend placeholder refresh for player {}.", playerId, exception);
        }
    }

    private void refreshPlayerAndFriends(UUID playerId) {
        List<FriendManager.PlayerRecord> records = friendCache.get(playerId);
        if (records == null) {
            refreshFriends(playerId, false);
            return;
        }
        updatePlaceholders(playerId);
        records.forEach(friend -> updatePlaceholders(friend.uuid()));
    }

    private void refreshFriendData(UUID playerId) {
        if (friendCache.containsKey(playerId)) {
            refreshPlayerAndFriends(playerId);
        } else {
            refreshFriends(playerId, true);
        }
    }

    private void onFriendshipChanged(UUID first, UUID second) {
        try {
            refreshFriends(first, true);
            refreshFriends(second, true);
        } catch (RuntimeException | LinkageError exception) {
            logger.warn("Could not refresh TAB placeholders after a friendship change.", exception);
        }
    }

    private void updatePlaceholders(UUID playerId) {
        if (closed || placeholders.isEmpty()) {
            return;
        }
        try {
            TabPlayer tabPlayer = TabAPI.getInstance().getPlayer(playerId);
            if (tabPlayer == null) {
                return;
            }
            for (PlayerPlaceholder placeholder : placeholders) {
                try {
                    placeholder.update(tabPlayer);
                } catch (RuntimeException | LinkageError exception) {
                    logger.warn("Could not update TAB placeholder {} for player {}.",
                            placeholder.getIdentifier(), playerId, exception);
                }
            }
        } catch (RuntimeException | LinkageError exception) {
            logger.warn("Could not retrieve TAB player {} to refresh placeholders.", playerId, exception);
        }
    }

    private void unregisterPlaceholders() {
        PlaceholderManager currentManager;
        try {
            TabAPI tabApi = TabAPI.getInstance();
            if (tabApi == null) {
                placeholders.clear();
                placeholderManager = null;
                return;
            }
            currentManager = tabApi.getPlaceholderManager();
        } catch (RuntimeException | LinkageError exception) {
            placeholders.clear();
            placeholderManager = null;
            return;
        }
        if (currentManager != null) {
            for (PlayerPlaceholder placeholder : placeholders) {
                try {
                    currentManager.unregisterPlaceholder(placeholder);
                } catch (IllegalStateException ignored) {
                    // TAB has already discarded this placeholder, usually during reload or shutdown.
                } catch (RuntimeException | LinkageError exception) {
                    logger.warn("Could not unregister TAB placeholder {}.", placeholder.getIdentifier(), exception);
                }
            }
        }
        placeholders.clear();
        placeholderManager = null;
    }

    @Override
    public void close() {
        closed = true;
        if (friendChangeListenerRegistered) {
            friends.removeFriendChangeListener(friendChangeListener);
            friendChangeListenerRegistered = false;
        }
        if (eventBus != null) {
            if (playerLoadHandlerRegistered) {
                try {
                    eventBus.unregister(playerLoadHandler);
                } catch (RuntimeException | LinkageError exception) {
                    logger.warn("Could not unregister the TAB player-load listener.", exception);
                }
                playerLoadHandlerRegistered = false;
            }
            if (tabLoadHandlerRegistered) {
                try {
                    eventBus.unregister(tabLoadHandler);
                } catch (RuntimeException | LinkageError exception) {
                    logger.warn("Could not unregister the TAB reload listener.", exception);
                }
                tabLoadHandlerRegistered = false;
            }
        }
        unregisterPlaceholders();
        friendCache.clear();
        nextRefreshAt.clear();
        refreshInProgress.clear();
        refreshAgain.clear();
        serverConnectionGenerations.clear();
        eventBus = null;
    }

    private record OnlineFriend(UUID uuid, String name, String serverName) {
    }
}
