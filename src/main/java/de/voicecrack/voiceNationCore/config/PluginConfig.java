package de.voicecrack.voiceNationCore.config;

import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class PluginConfig {
    public record OffenseRule(String type, String duration) {}
    public record PunishmentCategory(String displayName, List<OffenseRule> escalation) {}

    private final Map<String, Object> root;

    private PluginConfig(Map<String, Object> root) {
        this.root = root;
    }

    public static PluginConfig load(Path dataDirectory) throws Exception {
        Files.createDirectories(dataDirectory);
        Path file = dataDirectory.resolve("config.yml");
        if (Files.notExists(file)) {
            try (InputStream input = PluginConfig.class.getResourceAsStream("/config.yml")) {
                if (input == null) {
                    throw new IllegalStateException("Bundled config.yml is missing.");
                }
                Files.copy(input, file);
            }
        }
        try (InputStream input = Files.newInputStream(file)) {
            Object loaded = new Yaml().load(input);
            if (!(loaded instanceof Map<?, ?> map)) {
                throw new IllegalStateException("config.yml must contain a YAML mapping.");
            }
            return new PluginConfig(stringMap(map));
        }
    }

    public String databaseUrl() {
        return string("database.host", "localhost") + ":" + string("database.port", "3306")
                + "/" + string("database.name", "voicenation")
                + "?useUnicode=true&characterEncoding=utf8&useSsl=" + bool("database.ssl", false);
    }

    public String databaseHost() { return string("database.host", "localhost"); }
    public int databasePort() { return integer("database.port", 3306); }
    public String databaseName() { return string("database.name", "voicenation"); }
    public String databaseUsername() { return string("database.username", "root"); }
    public String databasePassword() { return string("database.password", "change-me"); }
    public boolean databaseSsl() { return bool("database.ssl", false); }
    public int poolSize() { return integer("database.pool-size", 10); }
    public String lobbyServer() { return string("network.lobby-server", "lobby"); }
    public String appealLink() { return string("punishments.appeal-link", "https://discord.gg/"); }
    public String discordWebhook() { return string("discord.webhook-url", ""); }
    public String discordBridgePlugin() { return "voicenation-discordlink"; }

    public Map<String, PunishmentCategory> punishmentCategories() {
        Map<String, PunishmentCategory> result = new LinkedHashMap<>();
        Map<String, Object> categories = section("punishments.categories");
        categories.forEach((key, rawValue) -> {
            if (!(rawValue instanceof Map<?, ?> rawCategory)) return;
            Map<String, Object> category = stringMap(rawCategory);
            List<OffenseRule> rules = new ArrayList<>();
            Object rawRules = category.get("escalation");
            if (rawRules instanceof List<?> list) {
                for (Object rawRule : list) {
                    if (rawRule instanceof Map<?, ?> ruleMap) {
                        Map<String, Object> rule = stringMap(ruleMap);
                        rules.add(new OffenseRule(
                                value(rule.get("type"), "WARN").toUpperCase(),
                                value(rule.get("duration"), "PERM")
                        ));
                    }
                }
            }
            if (!rules.isEmpty()) {
                result.put(key, new PunishmentCategory(value(category.get("display-name"), key), List.copyOf(rules)));
            }
        });
        return result;
    }

    public String string(String path, String fallback) {
        Object value = path(path);
        return value == null ? fallback : String.valueOf(value);
    }

    public int integer(String path, int fallback) {
        Object value = path(path);
        if (value instanceof Number number) return number.intValue();
        try { return value == null ? fallback : Integer.parseInt(String.valueOf(value)); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    public boolean bool(String path, boolean fallback) {
        Object value = path(path);
        return value instanceof Boolean bool ? bool : value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }

    private Map<String, Object> section(String path) {
        Object value = path(path);
        return value instanceof Map<?, ?> map ? stringMap(map) : Map.of();
    }

    private Object path(String path) {
        Object value = root;
        for (String part : path.split("\\.")) {
            if (!(value instanceof Map<?, ?> map)) return null;
            value = map.get(part);
        }
        return value;
    }

    private static String value(Object object, String fallback) {
        return object == null ? fallback : String.valueOf(object);
    }

    private static Map<String, Object> stringMap(Map<?, ?> source) {
        Map<String, Object> map = new LinkedHashMap<>();
        source.forEach((key, value) -> map.put(String.valueOf(key), value));
        return map;
    }
}
