package dev.senz.shared;

import java.util.List;

public final class Wire {
    public static final String CHANNEL = "senz:smp_lobby";
    public record Entry(String alias, String name, String button, boolean locked, String status, int players) {}
    public record View(String title, String scoreboard, String credit, int online, List<Entry> servers) {}
    public record Selection(String alias, String code) {}
    public record Prompt(String prompt) {}

    private Wire() {}
}
