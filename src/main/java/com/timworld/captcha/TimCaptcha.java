package com.timworld.captcha;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class TimCaptcha extends JavaPlugin implements Listener {

    private enum Stage { FALLING, WAIT }

    private static class Session {
        Stage stage = Stage.FALLING;
        int fallsNeeded;
        int falls;
        int attempts;
        boolean busy;
        String code;
        int[] pixels;
        GameMode oldMode;
        ItemStack oldSlot0;
        BukkitTask timeout;
    }

    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    private static final Map<String, String> DEFAULTS = Map.of(
            "actionbar", "&eНапишите в чат цифры с карты или &f/captcha КОД",
            "wait-fall", "&7Подождите, сначала закончится падение...");
    private final Random rnd = new Random();
    private World captchaWorld;
    private MapView mapView;

    // 5x7 цифры
    private static final String[][] DIGITS = {
        {"01110", "10001", "10011", "10101", "11001", "10001", "01110"},
        {"00100", "01100", "00100", "00100", "00100", "00100", "01110"},
        {"01110", "10001", "00001", "00010", "00100", "01000", "11111"},
        {"11110", "00001", "00001", "01110", "00001", "00001", "11110"},
        {"00010", "00110", "01010", "10010", "11111", "00010", "00010"},
        {"11111", "10000", "11110", "00001", "00001", "10001", "01110"},
        {"00110", "01000", "10000", "11110", "10001", "10001", "01110"},
        {"11111", "00001", "00010", "00100", "01000", "01000", "01000"},
        {"01110", "10001", "10001", "01110", "10001", "10001", "01110"},
        {"01110", "10001", "10001", "01111", "00001", "00010", "01100"}
    };

    @Override
    public void onEnable() {
        saveDefaultConfig();
        captchaWorld = new WorldCreator("captcha")
                .generator(new VoidGen())
                .generateStructures(false)
                .createWorld();
        if (captchaWorld == null) {
            getLogger().severe("Не удалось создать мир captcha, плагин выключен.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        captchaWorld.setSpawnLocation(0, 101, 0);
        captchaWorld.getBlockAt(0, 100, 0).setType(Material.BARRIER);

        mapView = Bukkit.createMap(captchaWorld);
        for (MapRenderer r : new ArrayList<>(mapView.getRenderers())) {
            mapView.removeRenderer(r);
        }
        mapView.addRenderer(new CodeRenderer());
        mapView.setTrackingPosition(false);

        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (UUID id : sessions.keySet()) {
                Player pl = Bukkit.getPlayer(id);
                Session ss = sessions.get(id);
                if (pl != null && ss != null) {
                    pl.sendActionBar(ss.stage == Stage.WAIT ? m("actionbar") : m("wait-fall"));
                }
            }
        }, 20L, 20L);
        getLogger().info("TimCaptcha включён.");
    }

    @Override
    public void onDisable() {
        for (UUID id : new ArrayList<>(sessions.keySet())) {
            Player p = Bukkit.getPlayer(id);
            Session s = sessions.get(id);
            if (p != null && s != null) {
                finish(p, s);
            }
        }
    }

    // ---------- вспомогательное ----------

    private Component m(String key) {
        String text = getConfig().getString("messages." + key, DEFAULTS.getOrDefault(key, key));
        return LegacyComponentSerializer.legacyAmpersand().deserialize(text);
    }

    private Location startLoc() {
        return new Location(captchaWorld, 0.5, getConfig().getDouble("start-y", 220), 0.5);
    }

    private boolean locked(Entity e) {
        return e instanceof Player pl && sessions.containsKey(pl.getUniqueId());
    }

    private ItemStack mapItem() {
        ItemStack item = new ItemStack(Material.FILLED_MAP);
        MapMeta meta = (MapMeta) item.getItemMeta();
        meta.setMapView(mapView);
        meta.displayName(m("title"));
        item.setItemMeta(meta);
        return item;
    }

    // ---------- ход капчи ----------

    private void begin(Player p) {
        Session s = new Session();
        s.oldMode = p.getGameMode();
        s.oldSlot0 = p.getInventory().getItem(0);
        s.fallsNeeded = 1 + rnd.nextInt(Math.max(1, getConfig().getInt("max-falls", 3)));
        sessions.put(p.getUniqueId(), s);
        getLogger().info("Капча началась для " + p.getName() + ", падений: " + s.fallsNeeded);

        p.setGameMode(GameMode.ADVENTURE);
        p.setFallDistance(0f);
        p.setVelocity(new Vector(0, 0, 0));
        p.teleport(startLoc());
        p.sendMessage(m("start"));

        long ticks = getConfig().getInt("timeout-seconds", 60) * 20L;
        s.timeout = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (sessions.get(p.getUniqueId()) == s && p.isOnline()) {
                finish(p, s);
                p.kick(m("kick-timeout"));
            }
        }, ticks);
    }

    private void land(Player p, Session s) {
        s.stage = Stage.WAIT;
        p.setFallDistance(0f);
        p.setVelocity(new Vector(0, 0, 0));
        p.teleport(new Location(captchaWorld, 0.5, 101, 0.5));
        newCode(s);
        getLogger().info("Игрок " + p.getName() + " приземлился, код: " + s.code);
        p.getInventory().setItem(0, mapItem());
        p.getInventory().setHeldItemSlot(0);
        p.sendMap(mapView);
        p.showTitle(Title.title(m("title"), m("subtitle")));
        p.sendMessage(m("enter-code"));
    }

    private void newCode(Session s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            sb.append(rnd.nextInt(10));
        }
        s.code = sb.toString();
        s.pixels = drawCode(s.code);
    }

    private void check(Player p, Session s, String text) {
        if (sessions.get(p.getUniqueId()) != s || s.stage != Stage.WAIT) {
            return;
        }
        if (text.equals(s.code)) {
            finish(p, s);
            World w = Bukkit.getWorld(getConfig().getString("target-world", "world"));
            if (w == null) {
                w = Bukkit.getWorlds().get(0);
            }
            p.teleport(w.getSpawnLocation());
            p.sendMessage(m("success"));
            return;
        }
        s.attempts++;
        if (s.attempts >= getConfig().getInt("max-attempts", 3)) {
            finish(p, s);
            p.kick(m("kick-attempts"));
        } else {
            newCode(s);
            p.sendMap(mapView);
            p.sendMessage(m("wrong"));
        }
    }

    private void finish(Player p, Session s) {
        sessions.remove(p.getUniqueId());
        if (s.timeout != null) {
            s.timeout.cancel();
        }
        p.getInventory().setItem(0, s.oldSlot0);
        p.setGameMode(s.oldMode);
        p.setFallDistance(0f);
    }

    // ---------- события ----------

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (p.hasPermission("timcaptcha.bypass")) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline() && !sessions.containsKey(p.getUniqueId())) {
                begin(p);
            }
        }, 2L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s != null) {
            finish(e.getPlayer(), s);
        }
    }

    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Session s = sessions.get(p.getUniqueId());
        if (s == null || e.getTo() == null) {
            return;
        }
        if (s.stage == Stage.FALLING) {
            if (e.getTo().getY() < getConfig().getDouble("reset-y", 140) && !s.busy) {
                s.busy = true;
                Bukkit.getScheduler().runTask(this, () -> {
                    s.busy = false;
                    if (!p.isOnline() || sessions.get(p.getUniqueId()) != s) {
                        return;
                    }
                    s.falls++;
                    if (s.falls >= s.fallsNeeded) {
                        land(p, s);
                    } else {
                        p.setFallDistance(0f);
                        p.setVelocity(new Vector(0, 0, 0));
                        p.teleport(startLoc());
                    }
                });
            }
        } else {
            Location f = e.getFrom();
            Location t = e.getTo();
            if (f.getX() != t.getX() || f.getY() != t.getY() || f.getZ() != t.getZ()) {
                Location n = f.clone();
                n.setYaw(t.getYaw());
                n.setPitch(t.getPitch());
                e.setTo(n);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        Session s = sessions.get(p.getUniqueId());
        if (s == null) {
            return;
        }
        e.setCancelled(true);
        String text = PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        getLogger().info("Чат от " + p.getName() + " (стадия " + s.stage + "): " + text);
        Bukkit.getScheduler().runTask(this, () -> {
            if (s.stage != Stage.WAIT) {
                p.sendMessage(m("wait-fall"));
            } else {
                check(p, s, text);
            }
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        Session s = sessions.get(p.getUniqueId());
        if (s == null) {
            return;
        }
        e.setCancelled(true);
        String[] parts = e.getMessage().trim().split("\\s+");
        if (parts.length >= 2 && parts[0].equalsIgnoreCase("/captcha")) {
            getLogger().info("Команда /captcha от " + p.getName() + " (стадия " + s.stage + ")");
            if (s.stage == Stage.WAIT) {
                check(p, s, parts[1]);
            } else {
                p.sendMessage(m("wait-fall"));
            }
            return;
        }
        p.sendMessage(m("blocked-command"));
    }

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (locked(e.getEntity())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onFood(FoodLevelChangeEvent e) {
        if (locked(e.getEntity())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onBreak(BlockBreakEvent e) {
        if (locked(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlace(BlockPlaceEvent e) {
        if (locked(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (locked(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent e) {
        if (locked(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onPickup(EntityPickupItemEvent e) {
        if (locked(e.getEntity())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onSwap(PlayerSwapHandItemsEvent e) {
        if (locked(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onHeld(PlayerItemHeldEvent e) {
        if (locked(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (locked(e.getWhoClicked())) {
            e.setCancelled(true);
        }
    }

    // ---------- карта с кодом ----------

    private class CodeRenderer extends MapRenderer {
        CodeRenderer() {
            super(true);
        }

        @Override
        public void render(MapView map, MapCanvas canvas, Player player) {
            Session s = sessions.get(player.getUniqueId());
            if (s == null || s.pixels == null) {
                return;
            }
            int[] px = s.pixels;
            for (int y = 0; y < 128; y++) {
                for (int x = 0; x < 128; x++) {
                    canvas.setPixelColor(x, y, new Color(px[y * 128 + x]));
                }
            }
        }
    }

    private int[] drawCode(String code) {
        int[] px = new int[128 * 128];
        int bg = rgb(215 + rnd.nextInt(35), 215 + rnd.nextInt(35), 205 + rnd.nextInt(45));
        for (int i = 0; i < px.length; i++) {
            px[i] = rnd.nextInt(100) < 9 ? rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)) : bg;
        }
        for (int i = 0; i < 7; i++) {
            line(px, 0, rnd.nextInt(128), 127, rnd.nextInt(128),
                    rgb(rnd.nextInt(160), rnd.nextInt(160), rnd.nextInt(160)));
        }
        int scale = 4;
        int gap = 4;
        int w = 5 * scale;
        int h = 7 * scale;
        int total = code.length() * w + (code.length() - 1) * gap;
        int startX = (128 - total) / 2;
        for (int i = 0; i < code.length(); i++) {
            int d = code.charAt(i) - '0';
            int x0 = startX + i * (w + gap);
            int y0 = (128 - h) / 2 + rnd.nextInt(31) - 15;
            int color = rgb(rnd.nextInt(110), rnd.nextInt(110), rnd.nextInt(110));
            for (int gy = 0; gy < 7; gy++) {
                for (int gx = 0; gx < 5; gx++) {
                    if (DIGITS[d][gy].charAt(gx) != '1') {
                        continue;
                    }
                    for (int dy = 0; dy < scale; dy++) {
                        for (int dx = 0; dx < scale; dx++) {
                            if (rnd.nextInt(100) < 7) {
                                continue;
                            }
                            set(px, x0 + gx * scale + dx, y0 + gy * scale + dy, color);
                        }
                    }
                }
            }
        }
        for (int i = 0; i < 3; i++) {
            line(px, 0, rnd.nextInt(128), 127, rnd.nextInt(128),
                    rgb(rnd.nextInt(200), rnd.nextInt(200), rnd.nextInt(200)));
        }
        return px;
    }

    private static int rgb(int r, int g, int b) {
        return (r << 16) | (g << 8) | b;
    }

    private static void set(int[] px, int x, int y, int c) {
        if (x >= 0 && x < 128 && y >= 0 && y < 128) {
            px[y * 128 + x] = c;
        }
    }

    private static void line(int[] px, int x0, int y0, int x1, int y1, int c) {
        int dx = Math.abs(x1 - x0);
        int dy = -Math.abs(y1 - y0);
        int sx = x0 < x1 ? 1 : -1;
        int sy = y0 < y1 ? 1 : -1;
        int err = dx + dy;
        while (true) {
            set(px, x0, y0, c);
            if (x0 == x1 && y0 == y1) {
                break;
            }
            int e2 = 2 * err;
            if (e2 >= dy) {
                err += dy;
                x0 += sx;
            }
            if (e2 <= dx) {
                err += dx;
                y0 += sy;
            }
        }
    }

    // ---------- пустой мир ----------

    public static class VoidGen extends ChunkGenerator {
        @Override
        public Location getFixedSpawnLocation(World world, Random random) {
            return new Location(world, 0.5, 101, 0.5);
        }
    }
}
