package dev.senz.lobby;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.senz.shared.Wire;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

public final class WorldSelector extends JavaPlugin implements Listener {
    private static final Gson GSON = new Gson();
    private static final int HOTBAR_SLOT = 4;
    private static final Component COMPASS_NAME = Component.text("Choose an SMP");
    private static final ClickCallback.Options PROMPT_OPTIONS = ClickCallback.Options.builder()
        .uses(1).lifetime(Duration.ofMinutes(2)).build();
    private final HashSet<UUID> openOnUpdate = new HashSet<>();
    private Wire.View view;
    private long lastUpdate;
    private Location spawn;
    private NamespacedKey compassKey;
    private ServerSidebar sidebar;

    @Override
    public void onEnable() {
        compassKey = new NamespacedKey(this, "selector");
        spawn = createRoom(getServer().getWorlds().getFirst());
        sidebar = new ServerSidebar(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, Wire.CHANNEL);
        getServer().getMessenger().registerIncomingPluginChannel(this, Wire.CHANNEL, (channel, player, payload) -> {
            if (payload.length > 65_536) return;
            try {
                var json = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8));
                if (!json.isJsonObject()) return;
                if (json.getAsJsonObject().has("prompt")) {
                    Wire.Prompt prompt = GSON.fromJson(json, Wire.Prompt.class);
                    getServer().getScheduler().runTask(this, () -> {
                        if (player.isOnline()) prompt(player, prompt.prompt());
                    });
                    return;
                }
                Wire.View update = GSON.fromJson(json, Wire.View.class);
                if (update == null || update.servers() == null || update.title() == null
                        || update.scoreboard() == null || update.credit() == null) return;
                getServer().getScheduler().runTask(this, () -> receive(update));
            } catch (JsonParseException ignored) {
                // Ignore malformed snapshots.
            }
        });
        getCommand("servers").setExecutor((sender, command, label, args) -> {
            if (sender instanceof Player player) showMenu(player);
            return true;
        });
        getServer().getScheduler().runTaskTimer(this, () -> {
            if (view != null && !fresh()) {
                view = null;
                sidebar.render(null);
            }
        }, 100L, 100L);
    }

    private Location createRoom(World world) {
        int floor = 104;
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                for (int y = floor; y <= floor + 5; y++) {
                    boolean shell = y == floor || y == floor + 5 || Math.abs(x) == 6 || Math.abs(z) == 6;
                    Material block = shell ? Material.BLACK_CONCRETE : Material.AIR;
                    if (y == floor + 1 && Math.abs(x) == 4 && Math.abs(z) == 4) block = Material.SOUL_LANTERN;
                    world.getBlockAt(x, y, z).setType(block, false);
                }
            }
        }
        Location center = new Location(world, 0.5, floor + 1, 0.5);
        world.setSpawnLocation(center);
        return center;
    }

    private void receive(Wire.View snapshot) {
        view = snapshot;
        lastUpdate = System.nanoTime();
        sidebar.render(snapshot);
        for (UUID uuid : List.copyOf(openOnUpdate)) {
            openOnUpdate.remove(uuid);
            Player player = getServer().getPlayer(uuid);
            if (player != null) showMenu(player);
        }
    }

    private boolean fresh() {
        return view != null && System.nanoTime() - lastUpdate < Duration.ofSeconds(20).toNanos();
    }

    private void showMenu(Player player) {
        if (!fresh()) {
            openOnUpdate.add(player.getUniqueId());
            player.sendMessage(Component.text("Waiting for the server list..."));
            return;
        }
        openOnUpdate.remove(player.getUniqueId());
        var buttons = view.servers().stream().map(server -> ActionButton.create(
            Component.text(server.button()),
            Component.text(server.locked() ? "Access code required" : server.status()),
            240, DialogAction.customClick((response, audience) -> {
                if (audience instanceof Player selected) send(selected, server.alias(), null);
            }, PROMPT_OPTIONS))).toList();
        if (buttons.isEmpty()) {
            player.sendMessage(Component.text("No SMPs are available."));
            return;
        }
        String title = view.title();
        player.showDialog(Dialog.create(factory -> factory.empty()
            .base(DialogBase.builder(Component.text(title)).build())
            .type(DialogType.multiAction(buttons, null, 1))));
    }

    private void prompt(Player player, String alias) {
        if (!fresh()) {
            showMenu(player);
            return;
        }
        view.servers().stream().filter(server -> alias.equals(server.alias())).findFirst().ifPresent(server -> {
            var submit = ActionButton.create(Component.text("Join"), null, 110,
                DialogAction.customClick((response, audience) -> {
                    if (audience instanceof Player selected) send(selected, alias, response.getText("code"));
                }, PROMPT_OPTIONS));
            var back = ActionButton.create(Component.text("Back"), null, 110,
                DialogAction.customClick((response, audience) -> {
                    if (audience instanceof Player selected) showMenu(selected);
                }, PROMPT_OPTIONS));
            player.showDialog(Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(Component.text(server.name()))
                    .inputs(List.of(DialogInput.text("code", Component.text("SMP access code")).maxLength(64).build()))
                    .build())
                .type(DialogType.confirmation(submit, back))));
        });
    }

    private void send(Player player, String alias, String code) {
        player.sendPluginMessage(this, Wire.CHANNEL, GSON.toJson(new Wire.Selection(alias, code))
            .getBytes(StandardCharsets.UTF_8));
    }

    private boolean selector(ItemStack item) {
        if (item == null || item.getType() != Material.COMPASS) return false;
        return item.getItemMeta().getPersistentDataContainer().has(compassKey, PersistentDataType.BYTE);
    }

    private boolean oldSelector(ItemStack item) {
        return item != null && item.getType() == Material.COMPASS
            && COMPASS_NAME.equals(item.getItemMeta().customName());
    }

    private void giveCompass(Player player) {
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack item = inv.getItem(i);
            if (selector(item) || oldSelector(item)) inv.clear(i);
        }
        if (selector(player.getItemOnCursor())) player.setItemOnCursor(null);
        int slot = HOTBAR_SLOT;
        ItemStack displaced = inv.getItem(slot);
        if (displaced != null && !displaced.getType().isAir()) {
            int empty = inv.firstEmpty();
            if (empty < 0) {
                player.sendMessage(Component.text("Inventory full. Use /servers to open the menu."));
                return;
            }
            inv.setItem(empty, displaced);
        }
        ItemStack compass = new ItemStack(Material.COMPASS);
        compass.editMeta(meta -> {
            meta.customName(COMPASS_NAME);
            meta.getPersistentDataContainer().set(compassKey, PersistentDataType.BYTE, (byte) 1);
        });
        inv.setItem(slot, compass);
        inv.setHeldItemSlot(slot);
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        sidebar.showTo(player);
        player.teleport(spawn);
        giveCompass(player);
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) showMenu(player);
        }, 10L);
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        openOnUpdate.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void death(PlayerDeathEvent event) {
        event.getDrops().removeIf(this::selector);
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        event.setRespawnLocation(spawn);
        Player player = event.getPlayer();
        getServer().getScheduler().runTask(this, () -> {
            if (player.isOnline()) giveCompass(player);
        });
    }

    @EventHandler
    public void interact(PlayerInteractEvent event) {
        if (event.getHand() == EquipmentSlot.HAND && selector(event.getItem()) && event.getAction().isRightClick()) {
            event.setCancelled(true);
            showMenu(event.getPlayer());
        }
    }

    @EventHandler
    public void drop(PlayerDropItemEvent event) {
        if (selector(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler
    public void swap(PlayerSwapHandItemsEvent event) {
        if (selector(event.getMainHandItem()) || selector(event.getOffHandItem())) event.setCancelled(true);
    }

    @EventHandler
    public void move(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (selector(event.getCurrentItem()) || selector(event.getCursor())
                || (event.getHotbarButton() >= 0 && selector(player.getInventory().getItem(event.getHotbarButton())))
                || (event.getClick() == ClickType.SWAP_OFFHAND && selector(player.getInventory().getItemInOffHand()))
                || (event.getClick() == ClickType.DOUBLE_CLICK && event.getCursor().getType() == Material.COMPASS)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void drag(InventoryDragEvent event) {
        if (selector(event.getOldCursor())) event.setCancelled(true);
    }

    @EventHandler
    public void damage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player) event.setCancelled(true);
    }

    @EventHandler
    public void hunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player) event.setCancelled(true);
    }
}
