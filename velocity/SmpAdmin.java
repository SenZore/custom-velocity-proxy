package dev.senz.waiting;

import com.velocitypowered.api.command.SimpleCommand;
import java.util.Arrays;
import net.kyori.adventure.text.Component;
import org.yaml.snakeyaml.error.YAMLException;

final class SmpAdmin implements SimpleCommand {
    private final WaitingLobby lobby;

    SmpAdmin(WaitingLobby lobby) {
        this.lobby = lobby;
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return invocation.source() == lobby.proxy().getConsoleCommandSource();
    }

    @Override
    public void execute(Invocation invocation) {
        if (!hasPermission(invocation)) return;
        String[] args = invocation.arguments();
        var console = invocation.source();
        if (args.length == 0) {
            console.sendMessage(Component.text("smp <list|add|rename|button|idle|lock|unlock|wake|reload>"));
            return;
        }
        try {
            synchronized (lobby) {
                switch (args[0]) {
                    case "list" -> {
                        var config = lobby.settings();
                        if (config == null) throw new IllegalArgumentException("No valid configuration loaded");
                        config.servers().forEach(server -> console.sendMessage(Component.text(
                            server.id() + " | " + server.name() + " | alias: " + server.alias() + " | "
                            + lobby.status(server) + " | " + (server.locked() ? "Locked" : "Unlocked")
                            + " | idle " + server.idleSeconds() + "s")));
                    }
                    case "reload" -> {
                        lobby.reload();
                        console.sendMessage(Component.text("SMP configuration reloaded"));
                    }
                    case "add" -> {
                        if (args.length < 4) throw new IllegalArgumentException("Usage: smp add <uuid> <alias> <display name>");
                        var id = LobbySettings.parseId(args[1]);
                        String alias = args[2];
                        if (!alias.matches("[a-z0-9_-]{1,32}") || alias.equals(WaitingLobby.LOBBY)
                                || lobby.proxy().getServer(alias).isEmpty()) {
                            throw new IllegalArgumentException("Register this alias in velocity.toml first");
                        }
                        if (lobby.find(alias) != null || lobby.find(id.toString()) != null) {
                            throw new IllegalArgumentException("Alias or UUID already registered");
                        }
                        String name = text(args, "name");
                        var server = new LobbySettings.Smp(id, alias, name, "", 600, "");
                        lobby.checkRegistration(server);
                        lobby.save(server);
                        console.sendMessage(Component.text("Added " + alias));
                    }
                    case "rename", "button", "idle", "lock", "unlock", "wake" -> {
                        if (args.length < 2) throw new IllegalArgumentException("Specify a server alias or UUID");
                        var server = lobby.find(args[1]);
                        if (server == null) throw new IllegalArgumentException("Unknown SMP");
                        if (args[0].equals("wake")) {
                            lobby.wake(server);
                            console.sendMessage(Component.text("Start requested for " + server.alias()));
                            return;
                        }
                        String name = server.name();
                        String button = server.button();
                        String hash = server.passwordHash();
                        long idle = server.idleSeconds();
                        String code = null;
                        switch (args[0]) {
                            case "rename" -> name = text(args, "name");
                            case "button" -> button = text(args, "button");
                            case "idle" -> idle = idle(args);
                            case "lock" -> {
                                code = SmpPassword.generate();
                                hash = SmpPassword.hash(code);
                            }
                            case "unlock" -> hash = "";
                        }
                        lobby.save(new LobbySettings.Smp(server.id(), server.alias(), name, button, idle, hash));
                        console.sendMessage(Component.text(code == null ? "Updated " + server.alias()
                            : "Access code for " + server.alias() + ": " + code));
                    }
                    default -> throw new IllegalArgumentException("Unknown command. Run smp for help.");
                }
            }
        } catch (YAMLException invalidYaml) {
            console.sendMessage(Component.text("Invalid YAML in plugins/smp-waiting/config.yml. Check syntax and duplicate keys."));
        } catch (Exception error) {
            console.sendMessage(Component.text("SMP: " + error.getMessage()));
        }
    }

    private static String text(String[] args, String label) {
        if (args.length < 3) throw new IllegalArgumentException("Specify the " + label);
        String value = String.join(" ", Arrays.copyOfRange(args, args[0].equals("add") ? 3 : 2, args.length));
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) value = value.substring(1, value.length() - 1);
        return LobbySettings.requireText(value, label);
    }

    private static long idle(String[] args) {
        if (args.length != 3 || !args[2].matches("[0-9]{1,6}[smh]?")) {
            throw new IllegalArgumentException("Use a duration such as 600s, 10m, or 1h");
        }
        String value = args[2];
        long seconds = Long.parseLong(value.replaceAll("[smh]$", ""));
        if (value.endsWith("m")) seconds *= 60;
        if (value.endsWith("h")) seconds *= 3600;
        LobbySettings.validateIdle(seconds);
        return seconds;
    }
}
