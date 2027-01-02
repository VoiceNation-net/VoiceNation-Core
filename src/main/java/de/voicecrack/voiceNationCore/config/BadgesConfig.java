package de.voicecrack.voiceNationCore.config;

import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class BadgesConfig {
    private static final String MIGRATED_RANK_ORDER = """
            rank-order:
              - OWNER
              - ADMIN
              - MOD
              - SUP
              - ULTRA
              - ELITE
              - PRO
              - PREMIUM
              - PLAYER
            """;
    private static final String MIGRATED_RANKS = """
            ranks:
              OWNER:
                groups: ["owner"]
                color: "#C43CE0"
                glyph: "\\uE101"
              ADMIN:
                groups: ["admin"]
                color: "#AA0000"
                glyph: "\\uE102"
              MOD:
                groups: ["moderator"]
                color: "#D93636"
                glyph: "\\uE103"
              SUP:
                groups: ["supporter"]
                color: "#D98C00"
                glyph: "\\uE104"
              ULTRA:
                groups: ["ultra"]
                color: "#E03CE0"
                glyph: "\\uE105"
              ELITE:
                groups: ["elite"]
                color: "#2EAD3B"
                glyph: "\\uE106"
              PRO:
                groups: ["pro"]
                color: "#1FA2B8"
                glyph: "\\uE107"
              PREMIUM:
                groups: ["premium"]
                color: "#D99B00"
                glyph: "\\uE108"
              PLAYER:
                groups: ["default"]
                color: "#6E737B"
                glyph: "\\uE109"
            """;

    public record Rank(String id, Set<String> groups, String permission, String glyph, String color) {}

    private final boolean enabled;
    private final String font;
    private final List<Rank> ranks;
    private final Map<String, String> roleGlyphs;
    private final Map<String, String> scoreboardIcons;

    private BadgesConfig(boolean enabled, String font, List<Rank> ranks,
                         Map<String, String> roleGlyphs, Map<String, String> scoreboardIcons) {
        this.enabled = enabled;
        this.font = font;
        this.ranks = List.copyOf(ranks);
        this.roleGlyphs = Map.copyOf(roleGlyphs);
        this.scoreboardIcons = Map.copyOf(scoreboardIcons);
    }

    public static BadgesConfig load(Path dataDirectory) throws Exception {
        Files.createDirectories(dataDirectory);
        Path file = dataDirectory.resolve("badges.yml");
        if (Files.notExists(file)) {
            try (InputStream input = BadgesConfig.class.getResourceAsStream("/badges.yml")) {
                if (input == null) throw new IllegalStateException("Bundled badges.yml is missing.");
                Files.copy(input, file);
            }
        }
        migrateDefaults(file);

        try (InputStream input = Files.newInputStream(file)) {
            Object loaded = new Yaml().load(input);
            if (!(loaded instanceof Map<?, ?> rawRoot)) {
                throw new IllegalStateException("badges.yml must contain a YAML mapping.");
            }
            Map<String, Object> root = stringMap(rawRoot);
            boolean enabled = bool(root.get("enabled"), true);
            String font = scalar(root.get("font"), "voicenation:gui");
            if (!font.matches("[a-z0-9._-]+:[a-z0-9/._-]+")) {
                throw new IllegalStateException("badges.yml font must be a namespaced key.");
            }

            Map<String, Object> rawRanks = section(root.get("ranks"));
            List<String> rankOrder = strings(root.get("rank-order"));
            if (rankOrder.isEmpty()) rankOrder = new ArrayList<>(rawRanks.keySet());
            List<Rank> ranks = new ArrayList<>();
            for (String rankId : rankOrder) {
                String key = rankId.toUpperCase(Locale.ROOT);
                Map<String, Object> rawRank = section(rawRanks.get(key));
                if (rawRank.isEmpty()) continue;
                Set<String> groups = new LinkedHashSet<>();
                for (String group : strings(rawRank.get("groups"))) {
                    if (!group.isBlank()) groups.add(group.toLowerCase(Locale.ROOT));
                }
                String glyph = validateGlyph(scalar(rawRank.get("glyph"), ""), "rank " + key);
                String color = scalar(rawRank.get("color"), "#FFFFFF");
                if (!color.matches("#[0-9A-Fa-f]{6}")) {
                    throw new IllegalStateException("badges.yml rank " + key + " color must be a hex RGB value.");
                }
                ranks.add(new Rank(
                        key, Set.copyOf(groups), scalar(rawRank.get("permission"), ""), glyph, color));
            }

            Map<String, String> roleGlyphs = glyphMap(section(root.get("role-glyphs")), "role");
            Map<String, String> scoreboardIcons = glyphMap(section(root.get("scoreboard-icons")), "scoreboard icon");
            return new BadgesConfig(enabled, font, ranks, roleGlyphs, scoreboardIcons);
        }
    }

    private static void migrateDefaults(Path file) throws Exception {
        String original = Files.readString(file, StandardCharsets.UTF_8);
        String contents = original;
        Object loaded = new Yaml().load(original);
        if (!(loaded instanceof Map<?, ?> rawRoot)) return;
        Map<String, Object> root = stringMap(rawRoot);
        int configVersion = integer(root.get("config-version"), 0);
        if (configVersion < 2) {
            contents = contents.replaceFirst("(?m)^enabled:[ \\t]*false[ \\t]*$", "enabled: true");
        }
        if (configVersion < 3) {
            contents = replaceSection(contents, "rank-order", "ranks", MIGRATED_RANK_ORDER);
            contents = replaceSection(contents, "ranks", "role-glyphs", MIGRATED_RANKS);
        }
        boolean hasOnlineIcon = section(root.get("scoreboard-icons")).keySet().stream()
                .anyMatch(key -> key.equalsIgnoreCase("online"));
        if (!hasOnlineIcon) {
            contents = addOnlineIcon(contents);
        }
        if (configVersion < 4) {
            if (root.containsKey("config-version")) {
                contents = contents.replaceFirst("(?m)^config-version:[^\\r\\n]*$", "config-version: 4");
            } else {
                contents = contents.stripTrailing() + "\n\nconfig-version: 4\n";
            }
        }
        if (!contents.equals(original)) {
            Files.writeString(file, contents, StandardCharsets.UTF_8);
        }
    }

    private static String addOnlineIcon(String contents) {
        String newline = contents.contains("\r\n") ? "\r\n" : "\n";
        int sectionStart = contents.indexOf("scoreboard-icons:");
        if (sectionStart < 0) {
            return contents.stripTrailing() + newline + newline
                    + "scoreboard-icons:" + newline + "  online: \"\\uE126\"" + newline;
        }
        int lineEnd = contents.indexOf('\n', sectionStart);
        if (lineEnd < 0) {
            return contents + newline + "  online: \"\\uE126\"" + newline;
        }
        return contents.substring(0, lineEnd + 1)
                + "  online: \"\\uE126\"" + newline
                + contents.substring(lineEnd + 1);
    }

    private static String replaceSection(String contents, String section, String nextSection, String replacement) {
        String expression = "(?ms)^" + java.util.regex.Pattern.quote(section)
                + ":[ \\t]*\\r?\\n.*?(?=^" + java.util.regex.Pattern.quote(nextSection) + ":[ \\t]*$)";
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(expression).matcher(contents);
        if (!matcher.find()) {
            throw new IllegalStateException("badges.yml is missing the " + section + " section for migration.");
        }
        return matcher.replaceFirst(java.util.regex.Matcher.quoteReplacement(replacement + "\n"));
    }

    public boolean enabled() {
        return enabled;
    }

    public String font() {
        return font;
    }

    public List<Rank> ranks() {
        return ranks;
    }

    public String fallbackRankGlyph() {
        return ranks.stream().filter(rank -> rank.id().equals("PLAYER"))
                .map(Rank::glyph).findFirst().orElse("");
    }

    public String roleGlyph(String roleOrder) {
        String role = switch (roleOrder) {
            case "1" -> "runner";
            case "2" -> "hunter";
            case "3" -> "spectator";
            default -> "";
        };
        return roleGlyphs.getOrDefault(role, "");
    }

    public String scoreboardIcon(String icon) {
        return scoreboardIcons.getOrDefault(icon, "");
    }

    public String formattedGlyph(String glyph) {
        return glyph == null || glyph.isEmpty() ? ""
                : "<font:" + font + ">" + glyph + "</font>";
    }

    private static Map<String, Object> section(Object value) {
        return value instanceof Map<?, ?> map ? stringMap(map) : Map.of();
    }

    private static Map<String, Object> stringMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static Map<String, String> glyphMap(Map<String, Object> source, String description) {
        Map<String, String> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(key.toLowerCase(Locale.ROOT),
                validateGlyph(scalar(value, ""), description + " " + key)));
        return result;
    }

    private static String validateGlyph(String glyph, String description) {
        if (glyph.isEmpty()) return "";
        if (glyph.codePointCount(0, glyph.length()) != 1
                || Character.getType(glyph.codePointAt(0)) != Character.PRIVATE_USE) {
            throw new IllegalStateException("badges.yml " + description
                    + " glyph must be one private-use Unicode character.");
        }
        return glyph;
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        return list.stream().map(String::valueOf).toList();
    }

    private static String scalar(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    private static boolean bool(Object value, boolean fallback) {
        return value instanceof Boolean result ? result
                : value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) return number.intValue();
        try {
            return value == null ? fallback : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }
}
