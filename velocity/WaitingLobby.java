package dev.senz.waiting;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.senz.shared.Wire;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.slf4j.Logger;

@Plugin(id = "smpwaiting", name = "SMP Waiting Lobby", version = "3.0.0", authors = {"senz"})
public final class WaitingLobby {
    static final String LOBBY = "lobby";
    private static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from(Wire.CHANNEL);
    private static final Path CONFIG = Path.of("plugins", "smp-waiting", "config.yml");
    private static final Gson GSON = new Gson();
    private final ProxyServer proxy;
    private final Logger logger;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final AtomicBoolean ticking = new AtomicBoolean();
    private final ConcurrentHashMap<Player, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Attempts> attempts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, RuntimeState> runtime = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor checks = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(16), Thread.ofVirtual().factory());
    private volatile LobbySettings config;
    private URI controlUrl;
    private String token;

    private static final class Session {
        final ConcurrentHashMap<UUID, String> grants = new ConcurrentHashMap<>();
        final AtomicLong selection = new AtomicLong();
        volatile Choice choice;
    }

    private record Attempts(long startedAt, int count) {
        boolean expired(long now) {
            return now - startedAt >= 60;
        }
    }

    private static final class Choice {
        final UUID id;
        final long selectedAt = now();
        long readyAt;
        long lastAttempt;

        Choice(UUID id) {
            this.id = id;
        }
    }

    private static final class RuntimeState {
        long emptySince, lastStart, lastStop, lastCheck;
        volatile String status = "Unknown";
    }

    @Inject
    public WaitingLobby(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
    }

    @Subscribe
    public void start(ProxyInitializeEvent event) {
        proxy.getChannelRegistrar().register(CHANNEL);
        var commands = proxy.getCommandManager();
        commands.register(commands.metaBuilder("smp").plugin(this).build(), new SmpAdmin(this));
        commands.register(commands.metaBuilder("joinsmp").plugin(this).build(), (SimpleCommand) invocation -> {
            if (!(invocation.source() instanceof Player player) || !atLobby(player)) return;
            String[] args = invocation.arguments();
            if (args.length != 1) return;
            if (args[0].equals("cancel")) {
                Session session = sessions.get(player);
                cancelChoice(session);
                show(player, "Selection canceled. Use /servers to choose again.");
            } else {
                select(player, args[0], null);
            }
        });
        commands.register(commands.metaBuilder("lobby").plugin(this).build(), (SimpleCommand) invocation -> {
            if (!(invocation.source() instanceof Player player)) return;
            Session session = sessions.get(player);
            cancelChoice(session);
            if (!atLobby(player)) proxy.getServer(LOBBY).ifPresent(server ->
                player.createConnectionRequest(server).fireAndForget());
        });
        try {
            token = Files.readString(Path.of("control.secret")).strip();
            if (token.isEmpty()) throw new IllegalStateException("control.secret is empty");
            Path url = Path.of("control-url");
            controlUrl = URI.create(Files.readString(url).strip().replaceAll("/+$", ""));
            if (controlUrl.getHost() == null || !List.of("http", "https").contains(controlUrl.getScheme())
                    || controlUrl.getUserInfo() != null || controlUrl.getQuery() != null || controlUrl.getFragment() != null) {
                controlUrl = null;
                throw new IllegalArgumentException("Invalid control-url");
            }
            reload();
        } catch (Exception error) {
            logger.error("SMP setup failed. Only the lobby is available until configuration is fixed ({}).",
                error.getClass().getSimpleName());
        }
        proxy.getScheduler().buildTask(this, this::tick).repeat(Duration.ofSeconds(1)).schedule();
    }

    @Subscribe(order = PostOrder.LAST)
    public void gate(ServerPreConnectEvent event) {
        var destination = event.getResult().getServer();
        if (destination.isEmpty()) return;
        String alias = destination.get().getServerInfo().getName();
        if (alias.equals(LOBBY)) return;
        var current = config;
        if (current == null) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            return;
        }
        var smp = current.servers().stream().filter(server -> server.alias().equals(alias)).findFirst();
        if (smp.isEmpty() || !allowed(event.getPlayer(), smp.get())) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            show(event.getPlayer(), smp.isEmpty() ? "This SMP is unavailable."
                : "That SMP is locked. Use the lobby compass to enter its access code.");
        }
    }

    @Subscribe
    public void leave(DisconnectEvent event) {
        sessions.remove(event.getPlayer());
    }

    @Subscribe
    public void receive(PluginMessageEvent event) {
        if (!CHANNEL.equals(event.getIdentifier())) return;
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!(event.getSource() instanceof ServerConnection origin)
                || !(event.getTarget() instanceof Player player)
                || origin.getPlayer() != player || !origin.getServerInfo().getName().equals(LOBBY)
                || !atLobby(player) || event.getData().length > 1024) return;
        try {
            var input = GSON.fromJson(new String(event.getData(), StandardCharsets.UTF_8), Wire.Selection.class);
            if (input != null && input.alias() != null) select(player, input.alias(), input.code());
        } catch (JsonParseException ignored) {
            // Ignore malformed messages.
        }
    }

    private void select(Player player, String key, String code) {
        var smp = find(key);
        if (smp == null) {
            show(player, "This SMP is unavailable.");
            return;
        }
        var session = sessions.computeIfAbsent(player, ignored -> new Session());
        long selection = session.selection.incrementAndGet();
        if (allowed(player, smp)) {
            queue(player, session, smp);
            return;
        }
        session.choice = null;
        if (code == null) {
            byte[] prompt = GSON.toJson(new Wire.Prompt(smp.alias())).getBytes(StandardCharsets.UTF_8);
            player.getCurrentServer().ifPresent(connection -> connection.sendPluginMessage(CHANNEL, prompt));
            return;
        }
        if (code.isBlank() || code.length() > 64) {
            show(player, "Enter a valid access code. Use /servers to try again.");
            return;
        }
        long now = now();
        var count = attempts.compute(player.getUniqueId(), (uuid, previous) ->
            previous == null || previous.expired(now) ? new Attempts(now, 1)
                : new Attempts(previous.startedAt(), Math.min(6, previous.count() + 1)));
        if (count.count() > 5) {
            show(player, "Too many attempts. Try again in a minute.");
            return;
        }
        try {
            checks.execute(() -> {
                if (session.selection.get() != selection) return;
                boolean valid = SmpPassword.matches(code, smp.passwordHash());
                if (!atLobby(player) || sessions.get(player) != session || session.selection.get() != selection) return;
                var current = find(smp.id().toString());
                if (current == null || !current.passwordHash().equals(smp.passwordHash())) {
                    show(player, "SMP settings changed. Please try again.");
                } else if (valid) {
                    session.grants.put(smp.id(), smp.passwordHash());
                    queue(player, session, current);
                } else {
                    show(player, "Incorrect access code. Use /servers to try again.");
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            show(player, "The lobby is busy. Try again shortly.");
        }
    }

    private void cancelChoice(Session session) {
        if (session == null) return;
        session.selection.incrementAndGet();
        session.choice = null;
    }

    private void queue(Player player, Session session, LobbySettings.Smp smp) {
        Choice current = session.choice;
        if (current == null || !current.id.equals(smp.id())) session.choice = new Choice(smp.id());
        show(player, "Checking " + smp.name() + "...");
    }

    private boolean allowed(Player player, LobbySettings.Smp smp) {
        var session = sessions.get(player);
        return !smp.locked() || (session != null && smp.passwordHash().equals(session.grants.get(smp.id())));
    }

    LobbySettings.Smp find(String key) {
        var current = config;
        return current == null ? null : current.servers().stream()
            .filter(server -> server.alias().equalsIgnoreCase(key) || server.id().toString().equalsIgnoreCase(key))
            .findFirst().orElse(null);
    }

    LobbySettings settings() {
        return config;
    }

    ProxyServer proxy() {
        return proxy;
    }

    synchronized void reload() throws IOException {
        if (controlUrl == null || token == null || token.isEmpty()) throw new IllegalStateException("Fix control connection files and restart Velocity");
        config = LobbySettings.load(CONFIG, proxy);
        logger.info("Configured SMP destinations: {}", config.servers().stream().map(LobbySettings.Smp::alias).toList());
    }

    synchronized void save(LobbySettings.Smp entry) throws IOException {
        var current = config;
        if (current == null) throw new IllegalArgumentException("Load a valid config first");
        var servers = new ArrayList<>(current.servers());
        servers.removeIf(server -> server.id().equals(entry.id()));
        var existing = find(entry.id().toString());
        int index = existing == null ? servers.size() : current.servers().indexOf(existing);
        if (servers.size() >= 30) throw new IllegalArgumentException("A maximum of 30 SMPs can be registered");
        servers.add(index, entry);
        var updated = new LobbySettings(current.title(), current.scoreboard(), current.credit(), List.copyOf(servers));
        updated.save(CONFIG);
        config = updated;
    }

    String status(LobbySettings.Smp smp) {
        var state = runtime.get(smp.id());
        return state == null ? "Unknown" : state.status;
    }

    private static long now() {
        return System.nanoTime() / 1_000_000_000L;
    }

    private boolean atLobby(Player player) {
        return player.isActive() && player.getCurrentServer()
            .map(connection -> connection.getServerInfo().getName().equals(LOBBY)).orElse(false);
    }

    private record Stats(String state, double cpu, long ram) {}

    private String request(LobbySettings.Smp smp, String action) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create(controlUrl + "/" + smp.id() + "/" + action))
            .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer " + token);
        if (!action.equals("status")) builder.POST(HttpRequest.BodyPublishers.noBody());
        var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 && response.statusCode() != 204) {
            throw new IOException("Controller returned HTTP " + response.statusCode() + " for " + smp.alias());
        }
        return response.body();
    }

    void wake(LobbySettings.Smp smp) throws IOException, InterruptedException {
        request(smp, "start");
    }

    void checkRegistration(LobbySettings.Smp smp) throws IOException, InterruptedException {
        request(smp, "status");
    }

    private void tick() {
        var current = config;
        if (current == null || !ticking.compareAndSet(false, true)) return;
        try {
            var lobby = proxy.getServer(LOBBY).orElseThrow();
            long now = now();
            attempts.entrySet().removeIf(entry -> entry.getValue().expired(now));
            sessions.forEach((player, session) -> {
                Choice choice = session.choice;
                if (choice == null) return;
                var smp = find(choice.id.toString());
                if (!atLobby(player) || smp == null || !allowed(player, smp)) session.choice = null;
                else if (now - choice.selectedAt >= 180) {
                    session.choice = null;
                    show(player, "Server startup timed out. Use /servers to try again.");
                }
            });
            for (var smp : current.servers()) {
                var server = proxy.getServer(smp.alias());
                server.ifPresent(target -> tickServer(smp, target, lobby.getPlayersConnected().stream().toList(), now));
            }
            publish(current, lobby);
        } finally {
            ticking.set(false);
        }
    }

    private void publish(LobbySettings current, RegisteredServer lobby) {
        if (lobby.getPlayersConnected().isEmpty()) return;
        var entries = current.servers().stream().map(smp -> new Wire.Entry(smp.alias(), smp.name(),
            smp.button().isEmpty() ? smp.name() : smp.button(), smp.locked(), status(smp),
            proxy.getServer(smp.alias()).map(target -> target.getPlayersConnected().size()).orElse(0))).toList();
        var view = new Wire.View(current.title(), current.scoreboard(), current.credit(), proxy.getPlayerCount(), entries);
        lobby.sendPluginMessage(CHANNEL, GSON.toJson(view).getBytes(StandardCharsets.UTF_8));
    }

    private void tickServer(LobbySettings.Smp smp, RegisteredServer server, List<Player> lobbyPlayers, long now) {
        var state = runtime.computeIfAbsent(smp.id(), ignored -> new RuntimeState());
        var waiting = lobbyPlayers.stream().filter(player -> waitingFor(player, smp)).toList();
        if (waiting.isEmpty() && state.lastCheck + 10 > now) return;
        state.lastCheck = now;
        try {
            Stats stats = GSON.fromJson(request(smp, "status"), Stats.class);
            boolean running = "running".equals(stats.state);
            int readyPlayers = running ? playerCount(server) : -1;
            state.status = switch (stats.state) {
                case "running" -> readyPlayers >= 0 ? "Online" : "Starting";
                case "starting" -> "Starting";
                case "stopping" -> "Saving";
                case "offline", "stopped" -> "Offline";
                default -> "Unknown";
            };
            if (!waiting.isEmpty()) {
                state.emptySince = 0;
                if (state.status.equals("Offline") && now - state.lastStart >= 30
                        && waiting.stream().anyMatch(player -> waitingFor(player, smp))) {
                    state.lastStart = now;
                    wake(smp);
                    state.status = "Starting";
                    logger.info("Requested start for {}", smp.alias());
                }
                for (var player : waiting) update(player, smp, server, stats, readyPlayers >= 0, now);
                return;
            }
            if (!running || readyPlayers != 0 || !server.getPlayersConnected().isEmpty()) {
                state.emptySince = 0;
                return;
            }
            if (state.emptySince == 0) state.emptySince = now;
            if (now - state.emptySince >= smp.idleSeconds() && now - state.lastStop >= 30
                    && server.getPlayersConnected().isEmpty()
                    && lobbyPlayers.stream().noneMatch(player -> waitingFor(player, smp))) {
                state.lastStop = now;
                request(smp, "stop");
                state.status = "Saving";
                logger.info("Requested graceful stop for {}", smp.alias());
            }
        } catch (Exception error) {
            state.emptySince = 0;
            state.status = "Unknown";
            for (var player : waiting) {
                if (waitingFor(player, smp)) show(player, "Waiting for a server status update...");
            }
            logger.debug("Status check failed for {}", smp.alias(), error);
        }
    }

    private boolean waitingFor(Player player, LobbySettings.Smp smp) {
        var session = sessions.get(player);
        Choice choice = session == null ? null : session.choice;
        return choice != null && choice.id.equals(smp.id()) && atLobby(player) && allowed(player, smp);
    }

    private void update(Player player, LobbySettings.Smp smp, RegisteredServer server, Stats stats, boolean ready, long now) {
        if (!waitingFor(player, smp)) return;
        var session = sessions.get(player);
        if (session == null) return;
        Choice choice = session.choice;
        if (choice == null || !choice.id.equals(smp.id())) return;
        if (!ready) choice.readyAt = 0;
        else if (choice.readyAt == 0) choice.readyAt = now + 3;
        String state = ready ? "Joining in " + Math.max(0, choice.readyAt - now) + "s"
            : ("stopping".equals(stats.state) ? "Saving the world" : "Starting the server") + " (" + (now - choice.selectedAt) + "s)";
        show(player, String.format(Locale.ROOT, "%s | %s | CPU %.0f%% | RAM %d MiB", smp.name(), state, stats.cpu, stats.ram));
        if (ready && now >= choice.readyAt && now - choice.lastAttempt >= 5 && session.choice == choice) {
            choice.lastAttempt = now;
            player.createConnectionRequest(server).connect().thenAccept(result -> {
                if (!result.isSuccessful() && session.choice == choice) show(player, "Retrying connection...");
            });
        }
    }

    private int playerCount(RegisteredServer server) {
        try {
            return server.ping().get(2, TimeUnit.SECONDS).getPlayers().map(players -> players.getOnline()).orElse(-1);
        } catch (Exception error) {
            return -1;
        }
    }

    private void show(Player player, String message) {
        player.sendActionBar(Component.text(message, NamedTextColor.AQUA));
    }
}
