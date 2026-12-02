package com.progamermc.guard;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Shulker;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Simple anti-cheat: suspicious = kick, repeated kicks = ban. Everything is logged to the console. */
public final class Guard implements Listener, TabExecutor {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final Set<Material> SPECIAL = Set.of(Material.COBWEB, Material.BUBBLE_COLUMN, Material.POWDER_SNOW,
            Material.SWEET_BERRY_BUSH, Material.SCAFFOLDING, Material.WATER, Material.LAVA);
    private static final Set<Material> ORES = Set.of(Material.DIAMOND_ORE, Material.DEEPSLATE_DIAMOND_ORE,
            Material.ANCIENT_DEBRIS, Material.EMERALD_ORE, Material.DEEPSLATE_EMERALD_ORE);
    private static final Set<Material> STONE = Set.of(Material.STONE, Material.DEEPSLATE, Material.TUFF, Material.ANDESITE,
            Material.DIORITE, Material.GRANITE, Material.NETHERRACK, Material.BLACKSTONE, Material.BASALT, Material.SMOOTH_BASALT);

    private static final class State {
        final Map<String, double[]> vl = new HashMap<>();
        final Map<String, Long> lastAlert = new HashMap<>();
        final ArrayDeque<Long> clicks = new ArrayDeque<>();
        final ArrayDeque<long[]> breaks = new ArrayDeque<>();
        long ignoreUntil;
        long lastXray;
        double groundY;
        int airTicks;
        int ores;
        int total;
    }

    private final GuardPlugin pl;
    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    private final Map<UUID, long[]> strikes = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Long>> history = new ConcurrentHashMap<>();
    private final Set<UUID> alertsOff = ConcurrentHashMap.newKeySet();

    Guard(GuardPlugin pl) { this.pl = pl; }

    private FileConfiguration cfg() { return pl.getConfig(); }
    private State st(Player p) { return states.computeIfAbsent(p.getUniqueId(), k -> new State()); }
    private static String r(double v) { return String.format(Locale.US, "%.2f", v); }
    private static boolean isBedrock(Player p) { return p.getUniqueId().getMostSignificantBits() == 0L; }

    private boolean skipPlayer(Player p) {
        if (p.hasPermission("guard.bypass")) return true;
        return cfg().getBoolean("exempt-bedrock", true) && isBedrock(p);
    }

    private boolean exempt(Player p) {
        GameMode g = p.getGameMode();
        return skipPlayer(p) || g == GameMode.CREATIVE || g == GameMode.SPECTATOR || p.getAllowFlight() || p.isFlying()
                || p.isGliding() || p.isInsideVehicle() || p.isRiptiding() || p.isSwimming()
                || p.hasPotionEffect(PotionEffectType.LEVITATION) || p.hasPotionEffect(PotionEffectType.SLOW_FALLING)
                || p.hasPotionEffect(PotionEffectType.JUMP_BOOST);
    }

    // ---------------------------------------------------------------- flagging
    private void flag(Player p, String check, double points, String detail) {
        ConfigurationSection c = cfg().getConfigurationSection("checks." + check);
        if (c != null && !c.getBoolean("enabled", true)) return;
        boolean punish = c == null || c.getString("action", "punish").equalsIgnoreCase("punish");
        State s = st(p);
        long now = System.currentTimeMillis();
        double[] v = s.vl.computeIfAbsent(check, k -> new double[]{0, now});
        v[0] = Math.max(0, v[0] - cfg().getDouble("decay-per-second", 1.0) * (now - v[1]) / 1000.0) + points;
        v[1] = now;
        alert(p, s, check, detail, v[0]);
        double kickAt = c == null ? 30 : c.getDouble("kick-at", 30);
        if (punish && v[0] >= kickAt) {
            v[0] = 0;
            String reason = c == null ? "Suspicious activity (" + check + ")"
                    : c.getString("reason", "Suspicious activity (" + check + ")");
            punishPlayer(p, check, c, reason, detail);
        }
    }

    private void alert(Player p, State s, String check, String detail, double vl) {
        long now = System.currentTimeMillis();
        Long last = s.lastAlert.get(check);
        if (last != null && now - last < 2000) return;
        s.lastAlert.put(check, now);
        pl.getLogger().warning("[Guard] " + p.getName() + " | " + check + " | " + detail + " | VL " + (int) vl);
        Component msg = MM.deserialize(cfg().getString("messages.alert",
                        "<dark_red>[Guard] <red><player> <gray>failed <white><check> <gray>(<white><detail><gray>) VL <yellow><vl>"),
                TagResolver.resolver(Placeholder.unparsed("player", p.getName()), Placeholder.unparsed("check", check),
                        Placeholder.unparsed("detail", detail), Placeholder.unparsed("vl", String.valueOf((int) vl))));
        for (Player o : Bukkit.getOnlinePlayers()) {
            if (o.hasPermission("guard.alerts") && !alertsOff.contains(o.getUniqueId())) o.sendMessage(msg);
        }
    }

    private void punishPlayer(Player p, String check, ConfigurationSection c, String reason, String detail) {
        long now = System.currentTimeMillis();
        long window = cfg().getLong("actions.strike-window-minutes", 60) * 60_000L;
        long[] sk = strikes.computeIfAbsent(p.getUniqueId(), k -> new long[]{0, now});
        if (now - sk[1] > window) sk[0] = 0;
        sk[0]++;
        sk[1] = now;
        int globalAfter = cfg().getInt("actions.ban-after-kicks", 3);
        String globalDuration = cfg().getString("actions.ban-duration", "7d");
        int banAfter = c == null ? globalAfter : c.getInt("ban-after-kicks", globalAfter);
        String duration = c == null ? globalDuration : c.getString("ban-duration", globalDuration);
        boolean ban = sk[0] >= banAfter;
        // several different cheats in a short time -> longer ban
        Map<String, Long> hist = history.computeIfAbsent(p.getUniqueId(), k -> new HashMap<>());
        hist.put(check, now);
        hist.values().removeIf(t -> now - t > window);
        if (hist.size() >= 2) {
            ban = true;
            duration = cfg().getString("actions.multi-cheat-ban-duration", "30d");
            reason = reason + " + " + (hist.size() - 1) + " more";
        }
        if (ban) sk[0] = 0;
        String template = cfg().getString(ban ? "actions.ban-command" : "actions.kick-command",
                ban ? "ban {player} {duration} [Guard] {reason}" : "kick {player} [Guard] {reason}");
        String cmd = template.replace("{player}", p.getName()).replace("{reason}", reason).replace("{duration}", duration);
        pl.getLogger().warning("[Guard] " + (ban ? "BAN " + duration : "KICK") + " " + p.getName() + " | " + check + " | " + reason + " | " + detail);
        Bukkit.getScheduler().runTask(pl, () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd));
    }

    // ---------------------------------------------------------------- movement (fly / speed)
    private boolean nearGround(Location l) {
        double[] offs = {-0.3, 0.0, 0.3};
        double[] ys = {-0.1, -0.5};
        for (double ox : offs) for (double oz : offs) for (double oy : ys) {
            if (!l.clone().add(ox, oy, oz).getBlock().isPassable()) return true;
        }
        return false;
    }

    private boolean entityBelow(Location l) {
        for (Entity en : l.getWorld().getNearbyEntities(l.clone().subtract(0, 0.6, 0), 0.9, 0.9, 0.9)) {
            if (en instanceof Player) continue;
            if (en instanceof Vehicle || en instanceof Shulker) return true;
        }
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Location from = e.getFrom(), to = e.getTo();
        if (to == null || from.getWorld() != to.getWorld()) return;
        double dx = to.getX() - from.getX(), dy = to.getY() - from.getY(), dz = to.getZ() - from.getZ();
        if (dx == 0 && dy == 0 && dz == 0) return;
        Player p = e.getPlayer();
        State s = st(p);
        long now = System.currentTimeMillis();
        if (exempt(p) || now < s.ignoreUntil) { s.airTicks = 0; s.groundY = to.getY(); return; }

        boolean special = false;
        Material[] around = {to.getBlock().getType(), to.clone().add(0, 1.5, 0).getBlock().getType(),
                to.clone().subtract(0, 0.2, 0).getBlock().getType(), to.clone().subtract(0, 1.0, 0).getBlock().getType()};
        for (Material m : around) {
            if (m == Material.SLIME_BLOCK || m == Material.HONEY_BLOCK || Tag.BEDS.isTagged(m)) s.ignoreUntil = now + 3000;
            if (m == Material.WATER || m == Material.LAVA) s.ignoreUntil = now + 1500;
            if (SPECIAL.contains(m) || Tag.CLIMBABLE.isTagged(m)) special = true;
        }
        if (special || now < s.ignoreUntil) { s.airTicks = 0; s.groundY = to.getY(); return; }

        double hz = Math.sqrt(dx * dx + dz * dz);
        if (hz > cfg().getDouble("checks.speed.max-horizontal-per-move", 1.0)) flag(p, "speed", 2, "moved " + r(hz) + " blocks in one move");

        if (nearGround(to)) { s.airTicks = 0; s.groundY = to.getY(); return; }
        s.airTicks++;
        double up = to.getY() - s.groundY;
        if (dy > 0 && up > cfg().getDouble("checks.fly.max-jump", 1.6) && !entityBelow(to)) {
            flag(p, "fly", 3, "rose " + r(up) + " blocks in the air");
        } else if (s.airTicks > cfg().getInt("checks.fly.hover-ticks", 30) && dy > -0.05 && !entityBelow(to)) {
            flag(p, "fly", 1, "hovering " + s.airTicks + " ticks, dy " + r(dy));
        }
    }

    // ---------------------------------------------------------------- boat fly
    @EventHandler(ignoreCancelled = true)
    public void onVehicle(VehicleMoveEvent e) {
        if (!(e.getVehicle() instanceof Boat boat)) return;
        Player p = null;
        for (Entity en : boat.getPassengers()) { if (en instanceof Player pp) { p = pp; break; } }
        if (p == null || skipPlayer(p)) return;
        State s = st(p);
        if (System.currentTimeMillis() < s.ignoreUntil) return;
        Location to = e.getTo();
        double dy = to.getY() - e.getFrom().getY();
        Block at = to.getBlock();
        Block b1 = to.clone().subtract(0, 0.5, 0).getBlock();
        Block b2 = to.clone().subtract(0, 1.1, 0).getBlock();
        if (at.getType() == Material.BUBBLE_COLUMN || b1.getType() == Material.BUBBLE_COLUMN || b2.getType() == Material.BUBBLE_COLUMN) return;
        boolean supported = at.isLiquid() || b1.isLiquid() || b2.isLiquid() || !b1.isPassable() || !b2.isPassable();
        if (!supported) {
            if (dy >= -0.04) flag(p, "boatfly", 2, "boat in the air, dy " + r(dy));
        } else if (dy > 0.25) {
            flag(p, "boatfly", 2, "boat rising fast, dy " + r(dy));
        }
    }

    // ---------------------------------------------------------------- reach
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p) || skipPlayer(p) || p.getGameMode() == GameMode.CREATIVE) return;
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        BoundingBox bb = e.getEntity().getBoundingBox();
        Location eye = p.getEyeLocation();
        Vector closest = new Vector(Math.max(bb.getMinX(), Math.min(eye.getX(), bb.getMaxX())),
                Math.max(bb.getMinY(), Math.min(eye.getY(), bb.getMaxY())),
                Math.max(bb.getMinZ(), Math.min(eye.getZ(), bb.getMaxZ())));
        double d = eye.toVector().distance(closest);
        if (d > cfg().getDouble("checks.reach.max-reach", 5.0)) flag(p, "reach", 2, "hit from " + r(d) + " blocks");
    }

    // ---------------------------------------------------------------- autoclicker
    @EventHandler
    public void onSwing(PlayerAnimationEvent e) {
        if (e.getAnimationType() != PlayerAnimationType.ARM_SWING) return;
        Player p = e.getPlayer();
        if (skipPlayer(p)) return;
        State s = st(p);
        long now = System.currentTimeMillis();
        s.clicks.addLast(now);
        while (!s.clicks.isEmpty() && now - s.clicks.peekFirst() > 1000) s.clicks.pollFirst();
        int max = cfg().getInt("checks.autoclick.max-cps", 25);
        if (s.clicks.size() > max) flag(p, "autoclick", 1, s.clicks.size() + " clicks per second");
    }

    // ---------------------------------------------------------------- x-ray (alert only by default)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Material m = e.getBlock().getType();
        boolean ore = ORES.contains(m);
        if (!ore && !STONE.contains(m)) return;
        Player p = e.getPlayer();
        if (skipPlayer(p) || p.getGameMode() == GameMode.CREATIVE) return;
        State s = st(p);
        long now = System.currentTimeMillis();
        long window = cfg().getLong("checks.xray.window-minutes", 10) * 60_000L;
        s.breaks.addLast(new long[]{now, ore ? 1 : 0});
        s.total++;
        if (ore) s.ores++;
        while (!s.breaks.isEmpty() && now - s.breaks.peekFirst()[0] > window) {
            long[] old = s.breaks.pollFirst();
            s.total--;
            if (old[1] == 1) s.ores--;
        }
        double ratio = s.total == 0 ? 0 : (double) s.ores / s.total;
        if (ore && s.ores >= cfg().getInt("checks.xray.min-ores", 6) && ratio >= cfg().getDouble("checks.xray.min-ratio", 0.12)
                && now - s.lastXray > 300_000L) {
            s.lastXray = now;
            flag(p, "xray", 1, "ores " + s.ores + "/" + s.total + " (" + (int) (ratio * 100) + "%) at y=" + e.getBlock().getY());
        }
    }

    // ---------------------------------------------------------------- ignore windows
    private void ignore(Player p, long ms) { State s = st(p); s.ignoreUntil = System.currentTimeMillis() + ms; s.airTicks = 0; }

    @EventHandler public void onJoin(PlayerJoinEvent e) { ignore(e.getPlayer(), 3000); }
    @EventHandler public void onQuit(PlayerQuitEvent e) { states.remove(e.getPlayer().getUniqueId()); }
    @EventHandler public void onTeleport(PlayerTeleportEvent e) { ignore(e.getPlayer(), 2000); }
    @EventHandler public void onWorld(PlayerChangedWorldEvent e) { ignore(e.getPlayer(), 3000); }
    @EventHandler public void onRespawn(PlayerRespawnEvent e) { ignore(e.getPlayer(), 3000); }
    @EventHandler public void onVelocity(PlayerVelocityEvent e) { ignore(e.getPlayer(), 2500); }

    // ---------------------------------------------------------------- command
    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (a.length >= 1 && a[0].equalsIgnoreCase("reload")) {
            pl.reloadConfig();
            s.sendMessage(MM.deserialize("<green>Guard config reloaded."));
            return true;
        }
        if (a.length >= 1 && a[0].equalsIgnoreCase("alerts") && s instanceof Player p) {
            if (!alertsOff.remove(p.getUniqueId())) alertsOff.add(p.getUniqueId());
            s.sendMessage(MM.deserialize(alertsOff.contains(p.getUniqueId()) ? "<yellow>Guard alerts: <red>OFF" : "<yellow>Guard alerts: <green>ON"));
            return true;
        }
        s.sendMessage(MM.deserialize("<gray>Usage: /guard [reload | alerts]"));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        return a.length == 1 ? List.of("reload", "alerts") : List.of();
    }
}
