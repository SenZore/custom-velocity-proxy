package dev.senz.waiting;

import com.velocitypowered.api.proxy.ProxyServer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

record LobbySettings(String title, String scoreboard, String credit, List<Smp> servers) {
    record Smp(UUID id, String alias, String name, String button, long idleSeconds, String passwordHash) {
        boolean locked() {
            return !passwordHash.isEmpty();
        }
    }

    static LobbySettings load(Path file, ProxyServer proxy) throws IOException {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setCodePointLimit(65_536);
        try (var reader = Files.newBufferedReader(file)) {
            if (!(new Yaml(new SafeConstructor(options)).load(reader) instanceof Map<?, ?> root)) {
                throw new IllegalArgumentException("Expected a YAML mapping");
            }
            if (!(root.get("servers") instanceof List<?> items) || items.size() > 30) {
                throw new IllegalArgumentException("servers must be a list with at most 30 entries");
            }
            var ids = new HashSet<UUID>();
            var aliases = new HashSet<String>();
            var servers = new ArrayList<Smp>();
            for (Object entry : items) {
                if (!(entry instanceof Map<?, ?> row)) throw new IllegalArgumentException("Invalid server entry");
                String alias = field(row, "alias", "", 32);
                UUID id = parseId(field(row, "id", "", 36));
                if (!alias.matches("[a-z0-9_-]+") || alias.equals("lobby") || proxy.getServer(alias).isEmpty()) {
                    throw new IllegalArgumentException("Invalid or unregistered Velocity alias: " + alias);
                }
                if (!ids.add(id) || !aliases.add(alias)) throw new IllegalArgumentException("Duplicate ID or alias: " + alias);
                String name = requireText(field(row, "name", alias, 80), "name");
                String button = field(row, "button", "", 100);
                long idle = Long.parseLong(String.valueOf(row.containsKey("idle-seconds") ? row.get("idle-seconds") : 600));
                validateIdle(idle);
                String hash = field(row, "password-hash", "", 128);
                if (!hash.isEmpty() && !SmpPassword.validHash(hash)) {
                    throw new IllegalArgumentException("Invalid password-hash for " + alias);
                }
                servers.add(new Smp(id, alias, name, button, idle, hash));
            }
            return new LobbySettings(requireText(field(root, "menu-title", "Choose an SMP", 80), "menu-title"),
                requireText(field(root, "scoreboard-title", "SMP Lobby", 80), "scoreboard-title"),
                field(root, "credit", "senz", 60), List.copyOf(servers));
        }
    }

    void save(Path file) throws IOException {
        var root = new LinkedHashMap<String, Object>();
        root.put("menu-title", title);
        root.put("scoreboard-title", scoreboard);
        root.put("credit", credit);
        var items = new ArrayList<Map<String, Object>>();
        for (var server : servers) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", server.id().toString());
            row.put("alias", server.alias());
            row.put("name", server.name());
            row.put("button", server.button());
            row.put("idle-seconds", server.idleSeconds());
            row.put("password-hash", server.passwordHash());
            items.add(row);
        }
        root.put("servers", items);
        var yamlOptions = new DumperOptions();
        yamlOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        var temporary = Files.createTempFile(file.getParent(), ".config-", ".yml");
        try {
            Files.writeString(temporary, new Yaml(yamlOptions).dump(root));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static UUID parseId(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException("Expected a full server UUID");
        return id;
    }

    static String requireText(String value, String label) {
        if (value.isBlank() || value.length() > 80 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + label);
        }
        return value;
    }

    static void validateIdle(long value) {
        if (value < 5 || value > 86_400) throw new IllegalArgumentException("Idle time must be 5s to 24h");
    }

    private static String field(Map<?, ?> row, String key, String fallback, int max) {
        if (!row.containsKey(key)) return fallback;
        Object value = row.get(key);
        if (!(value instanceof String text) || text.length() > max || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + key);
        }
        return text;
    }
}
