package de.voicecrack.voiceNationCore.managers;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerPing;
import de.voicecrack.voiceNationCore.util.Text;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class ManhuntRouter {
    private static final long HEARTBEAT_TIMEOUT_MILLIS = 10_000L;
    private static final long HEALTH_TIMEOUT_MILLIS = 10_000L;
    private static final long RESERVATION_TIMEOUT_MILLIS = 30_000L;
    private static final String NO_SERVER_MESSAGE =
            "<red>All Manhunt servers are currently full or in a match. Please try again in a moment!</red>";
    private static final Set<String> ACCEPTING_STATES = Set.of("WAITING", "STARTING");

    private record ServerStatus(String state, int onlineCount, int maxPlayers, boolean partyLocked,
                                Set<UUID> allowedUuids, long updatedAtMillis) {}
    private record ServerHealth(boolean online, int maxPlayers, long updatedAtMillis) {}

    private static final class Reservation {
        private final UUID partyId;
        private final Set<UUID> remainingPlayers;
        private final long expiresAtMillis;

        private Reservation(UUID partyId, Set<UUID> players, long expiresAtMillis) {
            this.partyId = partyId;
            remainingPlayers = new HashSet<>(players);
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    private record Candidate(RegisteredServer server, int onlineCount, int maxPlayers, String state,
                            boolean partyLocked, Set<UUID> allowedUuids) {}
    private record Group(UUID partyId, Set<UUID> playerIds) {}

    private final ProxyServer server;
    private final PartyManager parties;
    private final Logger logger;
    private final Map<String, ServerStatus> statuses = new ConcurrentHashMap<>();
    private final Map<String, ServerHealth> health = new ConcurrentHashMap<>();
    private final Map<String, List<Reservation>> reservations = new ConcurrentHashMap<>();

    public ManhuntRouter(ProxyServer server, PartyManager parties, Logger logger) {
        this.server = server;
        this.parties = parties;
        this.logger = logger;
    }

    public void updateStatus(String serverName, String state, int onlineCount, int maxPlayers,
                             boolean partyLocked, Set<UUID> allowedUuids) {
        if (!isManhuntServer(serverName)) return;
        statuses.put(normalize(serverName), new ServerStatus(state, onlineCount, maxPlayers,
                partyLocked, Set.copyOf(allowedUuids), System.currentTimeMillis()));
    }

    public void refreshServerHealth() {
        for (RegisteredServer registered : server.getAllServers()) {
            String name = registered.getServerInfo().getName();
            if (!isManhuntServer(name)) continue;
            String key = normalize(name);
            registered.ping().orTimeout(2, TimeUnit.SECONDS).whenComplete((ping, failure) -> {
                boolean online = failure == null && ping != null;
                int maxPlayers = online
                        ? ping.getPlayers().map(ServerPing.Players::getMax).orElse(16)
                        : 16;
                health.put(key, new ServerHealth(online, Math.max(1, maxPlayers),
                        System.currentTimeMillis()));
            });
        }
        cleanupReservations();
    }

    public synchronized Optional<RegisteredServer> resolve(Player player, RegisteredServer requested) {
        cleanupReservations();
        if (requested != null) {
            String requestedName = requested.getServerInfo().getName();
            Group group = groupFor(player, requestedName);
            if (hasReservation(requestedName, player.getUniqueId(), group.partyId())) {
                Candidate reservedTarget = candidate(requested);
                if (reservedTarget != null && accepts(reservedTarget, player.getUniqueId())
                        && withinReservedCapacity(reservedTarget)) {
                    consumeReservation(requestedName, player.getUniqueId());
                    return Optional.of(requested);
                }
            }

            Candidate target = candidate(requested);
            if (target != null && accepts(target, player.getUniqueId())) {
                if (hasCapacity(target, group.playerIds().size(), requestedName)) {
                    reserveGroup(requestedName, group);
                    consumeReservation(requestedName, player.getUniqueId());
                    return Optional.of(requested);
                }
            }
        }

        String excluded = requested == null ? currentServerName(player) : requested.getServerInfo().getName();
        Group group = groupFor(player, null);
        Optional<Candidate> alternative = bestCandidate(group.playerIds().size(), excluded);
        alternative.ifPresent(candidate -> {
            String destinationName = candidate.server().getServerInfo().getName();
            reserveGroup(destinationName, group);
            consumeReservation(destinationName, player.getUniqueId());
        });
        return alternative.map(Candidate::server);
    }

    public boolean connectToBestServer(Player player, String excludedServer) {
        synchronized (this) {
            cleanupReservations();
            Group group = groupFor(player, null);
            Optional<Candidate> destination = bestCandidate(group.playerIds().size(), excludedServer);
            if (destination.isEmpty()) {
                player.sendMessage(Text.message(NO_SERVER_MESSAGE));
                return false;
            }
            RegisteredServer server = destination.get().server();
            reserveGroup(server.getServerInfo().getName(), group);
            player.createConnectionRequest(server).connect().whenComplete((result, failure) -> {
                if (failure != null || result == null || !result.isSuccessful()) {
                    releaseReservation(server.getServerInfo().getName(), player.getUniqueId());
                    logger.warn("Could not connect {} to Manhunt server {}.",
                            player.getUsername(), server.getServerInfo().getName(), failure);
                    player.sendMessage(Text.message(NO_SERVER_MESSAGE));
                }
            });
            return true;
        }
    }

    public void releaseReservation(String serverName, UUID playerId) {
        String key = normalize(serverName);
        List<Reservation> serverReservations = reservations.get(key);
        if (serverReservations == null) return;
        synchronized (this) {
            serverReservations.removeIf(reservation -> {
                reservation.remainingPlayers.remove(playerId);
                return reservation.remainingPlayers.isEmpty();
            });
            if (serverReservations.isEmpty()) reservations.remove(key, serverReservations);
        }
    }

    private Optional<Candidate> bestCandidate(int requiredSlots, String excludedServer) {
        List<Candidate> openLobbies = new ArrayList<>();
        List<Candidate> emptyLobbies = new ArrayList<>();
        for (RegisteredServer registered : server.getAllServers()) {
            String name = registered.getServerInfo().getName();
            if (!isManhuntServer(name)
                    || excludedServer != null && name.equalsIgnoreCase(excludedServer)) continue;
            Candidate candidate = candidate(registered);
            if (candidate == null || candidate.partyLocked()
                    || !ACCEPTING_STATES.contains(candidate.state())
                    || !hasCapacity(candidate, requiredSlots, name)) continue;
            if (candidate.onlineCount() > 0) {
                openLobbies.add(candidate);
            } else if (candidate.state().equals("WAITING")) {
                emptyLobbies.add(candidate);
            }
        }

        Comparator<Candidate> nameOrder = Comparator.comparing(
                candidate -> normalize(candidate.server().getServerInfo().getName()));
        openLobbies.sort(Comparator.comparingInt(Candidate::onlineCount).reversed().thenComparing(nameOrder));
        emptyLobbies.sort(nameOrder);
        return !openLobbies.isEmpty() ? Optional.of(openLobbies.get(0))
                : emptyLobbies.stream().findFirst();
    }

    private Candidate candidate(RegisteredServer registered) {
        String key = normalize(registered.getServerInfo().getName());
        long now = System.currentTimeMillis();
        ServerHealth serverHealth = health.get(key);
        if (serverHealth == null || !serverHealth.online()
                || now - serverHealth.updatedAtMillis() > HEALTH_TIMEOUT_MILLIS) return null;

        int connectedPlayers = registered.getPlayersConnected().size();
        ServerStatus status = statuses.get(key);
        boolean freshHeartbeat = status != null
                && now - status.updatedAtMillis() <= HEARTBEAT_TIMEOUT_MILLIS;
        if (connectedPlayers > 0 && !freshHeartbeat) return null;

        if (connectedPlayers == 0) {
            boolean freshAcceptingStatus = freshHeartbeat && ACCEPTING_STATES.contains(status.state());
            return new Candidate(registered, 0,
                    freshHeartbeat ? status.maxPlayers() : serverHealth.maxPlayers(),
                    freshAcceptingStatus ? status.state() : "WAITING",
                    freshAcceptingStatus && status.partyLocked(),
                    freshAcceptingStatus ? status.allowedUuids() : Set.of());
        }

        int onlineCount = Math.max(connectedPlayers, status.onlineCount());
        return new Candidate(registered, onlineCount, status.maxPlayers(), status.state(),
                status.partyLocked(), status.allowedUuids());
    }

    private boolean accepts(Candidate candidate, UUID playerId) {
        return ACCEPTING_STATES.contains(candidate.state())
                && (!candidate.partyLocked() || candidate.allowedUuids().contains(playerId));
    }

    private boolean hasCapacity(Candidate candidate, int requiredSlots, String serverName) {
        return candidate.onlineCount() + reservedSlots(serverName) + requiredSlots <= candidate.maxPlayers();
    }

    private boolean withinReservedCapacity(Candidate candidate) {
        String serverName = candidate.server().getServerInfo().getName();
        return candidate.onlineCount() + reservedSlots(serverName) <= candidate.maxPlayers();
    }

    private Group groupFor(Player player, String destinationName) {
        PartyManager.Party party = parties.party(player.getUniqueId()).orElse(null);
        if (party == null) {
            return new Group(null, Set.of(player.getUniqueId()));
        }
        if (!party.leader().equals(player.getUniqueId())) {
            return new Group(party.id(), Set.of(player.getUniqueId()));
        }
        Set<UUID> onlineMembers = new HashSet<>();
        for (UUID memberId : party.members()) {
            Player member = server.getPlayer(memberId).orElse(null);
            if (member == null) continue;
            String currentServer = currentServerName(member);
            if (destinationName == null || currentServer == null
                    || !currentServer.equalsIgnoreCase(destinationName)) {
                onlineMembers.add(memberId);
            }
        }
        onlineMembers.add(player.getUniqueId());
        return new Group(party.id(), Set.copyOf(onlineMembers));
    }

    private void reserveGroup(String serverName, Group group) {
        if (group.partyId() == null || group.playerIds().size() < 2) return;
        String key = normalize(serverName);
        List<Reservation> serverReservations = reservations.computeIfAbsent(key,
                ignored -> new ArrayList<>());
        serverReservations.removeIf(reservation -> reservation.expiresAtMillis <= System.currentTimeMillis());
        Reservation existing = serverReservations.stream()
                .filter(reservation -> reservation.partyId.equals(group.partyId()))
                .findFirst().orElse(null);
        if (existing != null) {
            existing.remainingPlayers.addAll(group.playerIds());
            return;
        }
        serverReservations.add(new Reservation(group.partyId(), group.playerIds(),
                System.currentTimeMillis() + RESERVATION_TIMEOUT_MILLIS));
    }

    private boolean hasReservation(String serverName, UUID playerId, UUID partyId) {
        List<Reservation> serverReservations = reservations.get(normalize(serverName));
        if (serverReservations == null) return false;
        return serverReservations.stream().anyMatch(reservation ->
                reservation.expiresAtMillis > System.currentTimeMillis()
                        && reservation.partyId.equals(partyId)
                        && reservation.remainingPlayers.contains(playerId));
    }

    private void consumeReservation(String serverName, UUID playerId) {
        releaseReservation(serverName, playerId);
    }

    private int reservedSlots(String serverName) {
        List<Reservation> serverReservations = reservations.get(normalize(serverName));
        if (serverReservations == null) return 0;
        long now = System.currentTimeMillis();
        return serverReservations.stream()
                .filter(reservation -> reservation.expiresAtMillis > now)
                .mapToInt(reservation -> reservation.remainingPlayers.size())
                .sum();
    }

    private synchronized void cleanupReservations() {
        long now = System.currentTimeMillis();
        reservations.entrySet().removeIf(entry -> {
            entry.getValue().removeIf(reservation -> reservation.expiresAtMillis <= now);
            return entry.getValue().isEmpty();
        });
    }

    private String currentServerName(Player player) {
        return player.getCurrentServer().map(connection ->
                connection.getServer().getServerInfo().getName()).orElse(null);
    }

    private static boolean isManhuntServer(String serverName) {
        return serverName != null && serverName.regionMatches(true, 0, "manhunt-", 0, 8);
    }

    private static String normalize(String serverName) {
        return serverName.toLowerCase(Locale.ROOT);
    }
}
