package dev.senz.lobby;

import dev.senz.shared.Wire;
import io.papermc.paper.scoreboard.numbers.NumberFormat;
import java.util.Objects;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;

final class ServerSidebar {
    private final Scoreboard board;
    private final Objective objective;
    private int previousRows;

    ServerSidebar(JavaPlugin plugin) {
        board = plugin.getServer().getScoreboardManager().getNewScoreboard();
        objective = board.registerNewObjective("smp_status", Criteria.DUMMY, Component.text("SMP Lobby"));
        objective.numberFormat(NumberFormat.blank());
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        render(null);
    }

    void showTo(Player player) {
        player.setScoreboard(board);
    }

    void render(Wire.View view) {
        int row = view == null ? 1 : Math.min(12, view.servers().size()) + 3;
        for (int i = row + 1; i <= previousRows; i++) board.resetScores("smp_" + i);
        previousRows = row;
        if (view == null) {
            line(row, Component.text("Waiting for server status", NamedTextColor.GRAY));
            return;
        }
        Component title = Component.text(view.scoreboard(), NamedTextColor.GOLD);
        if (!title.equals(objective.displayName())) objective.displayName(title);
        line(row--, Component.text("Network online: " + view.online(), NamedTextColor.AQUA));
        for (var server : view.servers().stream().limit(12).toList()) {
            NamedTextColor color = switch (server.status()) {
                case "Online" -> NamedTextColor.GREEN;
                case "Offline" -> NamedTextColor.RED;
                case "Starting", "Saving" -> NamedTextColor.YELLOW;
                default -> NamedTextColor.GRAY;
            };
            line(row--, Component.text(server.name() + " ", NamedTextColor.WHITE)
                .append(Component.text(server.status(), color))
                .append(Component.text(" (" + server.players() + ")", NamedTextColor.WHITE)));
        }
        line(row--, Component.text("/servers", NamedTextColor.YELLOW).append(Component.text(" to choose")));
        if (view.credit().isBlank()) board.resetScores("smp_" + row);
        else line(row, Component.text("Credit: " + view.credit(), NamedTextColor.GRAY));
    }

    private void line(int row, Component text) {
        var score = objective.getScore("smp_" + row);
        if (!score.isScoreSet()) score.setScore(row);
        if (!Objects.equals(score.customName(), text)) score.customName(text);
    }
}
