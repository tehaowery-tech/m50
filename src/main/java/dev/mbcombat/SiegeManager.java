package dev.mbcombat;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/** Предмети, меню, розміщення, події та снаряди облогової техніки. */
public final class SiegeManager implements Listener {
    private static final class Hit {
        final SiegeMachine m;
        final SiegeDefs.Role role;

        Hit(SiegeMachine m, SiegeDefs.Role role) {
            this.m = m;
            this.role = role;
        }
    }

    private static final class Proj {
        BlockDisplay disp;
        Vector pos, vel;
        String type;
        UUID owner;
        int age;
        double gravity;
        boolean stuck;
        int stuckTicks;
    }

    private static final class Menu implements InventoryHolder {
        Inventory inv;

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    private static final String[] AMMO = {"stone", "ball", "powder", "bolt"};
    private static final int[] AMMO_CMD = {2101, 2102, 2103, 2104};

    private final MbCombat plugin;
    private final NamespacedKey idKey;
    private final NamespacedKey uidKey;
    private final Random rnd = new Random();
    private final List<SiegeMachine> machines = new ArrayList<>();
    private final Map<UUID, Hit> hits = new HashMap<>();
    private final List<Proj> projs = new ArrayList<>();
    private final Map<UUID, Long> lastLeft = new HashMap<>();
    private BukkitTask task;
    private long tick;
    private File file;

    SiegeManager(MbCombat plugin) {
        this.plugin = plugin;
        this.idKey = new NamespacedKey(plugin, "siege");
        this.uidKey = new NamespacedKey(plugin, "siege_uid");
    }

    // ===================== налаштування =====================

    private double d(String k, double def) {
        return plugin.getConfig().getDouble("siege." + k, def);
    }

    boolean enabled() {
        return plugin.getConfig().getBoolean("siege.enabled", true);
    }

    double seatOffset() {
        return d("seat-y-offset", 0.35);
    }

    double turnMult() {
        return d("turn-mult", 1.0);
    }

    double rotateMult() {
        return d("rotate-mult", 1.0);
    }

    double moveMult() {
        return d("move-mult", 1.0);
    }

    double pickupMult() {
        return d("pickup-mult", 1.0);
    }

    double crankMult() {
        return d("crank-mult", 1.0);
    }

    double fuseTicks() {
        return d("bombard-fuse-ticks", 60);
    }

    double speedMult() {
        return d("speed-mult", 1.0);
    }

    double ramDamage() {
        return d("ram-damage", 24);
    }

    boolean ramBreak() {
        return plugin.getConfig().getBoolean("siege.ram-break-blocks", true);
    }

    double ramMaxResistance() {
        return d("ram-max-resistance", 6);
    }

    boolean pickupRequiresSneak() {
        return plugin.getConfig().getBoolean("siege.pickup-requires-sneak", true);
    }

    // ===================== предмети =====================

    ItemStack machineItem(SiegeDefs.Def def) {
        ItemStack it = new ItemStack(Material.STICK);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text(def.name, NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text(def.desc, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text("ПКМ по землі - поставити", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
        m.lore(lore);
        m.setCustomModelData(def.cmd);
        m.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, def.id);
        m.getPersistentDataContainer().set(uidKey, PersistentDataType.STRING, UUID.randomUUID().toString());
        it.setItemMeta(m);
        return it;
    }

    static String ammoName(String id) {
        return switch (id) {
            case "stone" -> "Камінь для катапульти";
            case "ball" -> "Чавунне ядро";
            case "powder" -> "Вибухова суміш (порох)";
            case "bolt" -> "Болт для баліст";
            default -> id;
        };
    }

    ItemStack ammoItem(String id, int amount) {
        int idx = 0;
        for (int i = 0; i < AMMO.length; i++) if (AMMO[i].equals(id)) idx = i;
        ItemStack it = new ItemStack(Material.STICK, amount);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text(ammoName(id), NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        m.lore(List.of(Component.text("Боєприпас для облогової техніки", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        m.setCustomModelData(AMMO_CMD[idx]);
        m.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, "ammo:" + id);
        it.setItemMeta(m);
        return it;
    }

    private static String rawId(ItemStack it, SiegeManager mgr) {
        if (it == null || it.getType() != Material.STICK || !it.hasItemMeta()) return null;
        return it.getItemMeta().getPersistentDataContainer().get(mgr.idKey, PersistentDataType.STRING);
    }

    static String ammoId(ItemStack it, SiegeManager mgr) {
        String r = rawId(it, mgr);
        if (r != null && r.startsWith("ammo:")) return r.substring(5);
        return null;
    }

    private SiegeDefs.Def defOf(ItemStack it) {
        String r = rawId(it, this);
        if (r == null || r.startsWith("ammo:")) return null;
        return SiegeDefs.ALL.get(r);
    }

    ItemStack partItem(String key) {
        Integer cmd = SiegePartIds.CMD.get(key);
        ItemStack it = new ItemStack(Material.STICK);
        ItemMeta m = it.getItemMeta();
        if (cmd != null) m.setCustomModelData(cmd);
        it.setItemMeta(m);
        return it;
    }

    // ===================== меню =====================

    void openMenu(Player p) {
        Menu h = new Menu();
        Inventory inv = Bukkit.createInventory(h, 27, Component.text("Облогова техніка"));
        h.inv = inv;
        int[] slots = {1, 2, 3, 4, 5, 6, 7};
        int i = 0;
        for (SiegeDefs.Def d : SiegeDefs.ALL.values()) inv.setItem(slots[i++], machineItem(d));
        int[] as = {11, 12, 14, 15};
        for (int k = 0; k < AMMO.length; k++) inv.setItem(as[k], ammoItem(AMMO[k], 1));
        p.openInventory(inv);
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() == null || !(e.getClickedInventory().getHolder() instanceof Menu)) return;
        ItemStack it = e.getCurrentItem();
        if (it == null || it.getType().isAir()) return;
        SiegeDefs.Def d = defOf(it);
        ItemStack give;
        if (d != null) give = machineItem(d);
        else {
            String a = ammoId(it, this);
            if (a == null) return;
            give = ammoItem(a, e.isShiftClick() ? 64 : 16);
        }
        p.getInventory().addItem(give).values().forEach(r -> p.getWorld().dropItemNaturally(p.getLocation(), r));
    }

    @EventHandler
    public void onMenuDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    // ===================== життєвий цикл =====================

    void start() {
        file = new File(plugin.getDataFolder(), "siege.yml");
        for (World w : Bukkit.getWorlds()) {
            for (Entity e : w.getEntities()) if (e.getScoreboardTags().contains("mbsiege")) e.remove();
        }
        load();
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    void shutdown() {
        if (task != null) task.cancel();
        save();
        for (SiegeMachine m : new ArrayList<>(machines)) m.remove();
        for (Proj p : projs) if (p.disp != null) p.disp.remove();
        projs.clear();
        hits.clear();
        machines.clear();
    }

    private void register(SiegeMachine m) {
        m.spawn();
        for (int i = 0; i < m.hit.size(); i++) hits.put(m.hit.get(i).getUniqueId(), new Hit(m, m.def.boxes.get(i).role));
    }

    private void unregister(SiegeMachine m) {
        for (var in : m.hit) hits.remove(in.getUniqueId());
        m.remove();
        machines.remove(m);
    }

    private void load() {
        if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        var list = y.getMapList("machines");
        for (Map<?, ?> m : list) {
            try {
                SiegeDefs.Def def = SiegeDefs.ALL.get(String.valueOf(m.get("type")));
                World w = Bukkit.getWorld(String.valueOf(m.get("world")));
                if (def == null || w == null) continue;
                Location l = new Location(w, ((Number) m.get("x")).doubleValue(), ((Number) m.get("y")).doubleValue(), ((Number) m.get("z")).doubleValue());
                SiegeMachine sm = new SiegeMachine(plugin, this, def, l, ((Number) m.get("yaw")).floatValue());
                sm.armed = Boolean.TRUE.equals(m.get("armed"));
                sm.latched = Boolean.TRUE.equals(m.get("latched"));
                sm.loaded = Boolean.TRUE.equals(m.get("loaded"));
                sm.stage = ((Number) m.get("stage")).intValue();
                sm.elev = ((Number) m.get("elev")).doubleValue();
                sm.bridgeOpen = Boolean.TRUE.equals(m.get("bridge"));
                machines.add(sm);
                register(sm);
            } catch (Exception ex) {
                plugin.getLogger().warning("siege.yml: пропущено запис: " + ex.getMessage());
            }
        }
    }

    void save() {
        if (file == null) return;
        YamlConfiguration y = new YamlConfiguration();
        List<Map<String, Object>> out = new ArrayList<>();
        for (SiegeMachine m : machines) out.add(m.save());
        y.set("machines", out);
        try {
            y.save(file);
        } catch (Exception ex) {
            plugin.getLogger().warning("Не вдалося зберегти siege.yml: " + ex.getMessage());
        }
    }

    void pickedUp(SiegeMachine m, Player p) {
        List<ItemStack> give = new ArrayList<>();
        give.add(machineItem(m.def));
        switch (m.def.kind) {
            case ARM -> {
                if (m.loaded) give.add(ammoItem("stone", 1));
            }
            case BALLISTA -> {
                if (m.loaded) give.add(ammoItem("bolt", 1));
            }
            case BOMBARD -> {
                if (m.stage >= 1) give.add(ammoItem("powder", 1));
                if (m.stage >= 3) give.add(ammoItem("ball", 1));
            }
            default -> {
            }
        }
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1f, 0.7f);
        unregister(m);
        for (ItemStack it : give) p.getInventory().addItem(it).values().forEach(r -> p.getWorld().dropItemNaturally(p.getLocation(), r));
        plugin.msg(p, Component.text("Машину піднято", NamedTextColor.GREEN));
        save();
    }

    // ===================== тік =====================

    private void tick() {
        tick = Bukkit.getCurrentTick();
        for (SiegeMachine m : new ArrayList<>(machines)) {
            m.tick(tick);
        }
        if (tick % 40 == 0) {
            for (SiegeMachine m : new ArrayList<>(machines)) {
                if (!m.alive() && m.world.isChunkLoaded((int) Math.floor(m.x) >> 4, (int) Math.floor(m.z) >> 4)) {
                    for (var in : m.hit) hits.remove(in.getUniqueId());
                    register(m);
                }
            }
        }
        if (tick % 10 == 0 && plugin.getConfig().getBoolean("siege.hints", true)) hints();
        tickProjectiles();
        if (tick % 6000 == 0) save();
    }

    private void hints() {
        for (SiegeMachine m : machines) {
            SiegeDefs.Role r = m.nextRole();
            if (r == null) continue;
            Location c = m.boxCenter(r);
            if (c == null) continue;
            for (Player p : m.world.getPlayers()) {
                if (p.getLocation().distanceSquared(c) < 100) p.spawnParticle(Particle.END_ROD, c, 1, 0.05, 0.05, 0.05, 0.0);
            }
        }
    }

    // ===================== розміщення =====================

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlace(PlayerInteractEvent e) {
        if (!enabled()) return;
        if (e.getAction() == Action.LEFT_CLICK_AIR || e.getAction() == Action.LEFT_CLICK_BLOCK) {
            leftClick(e.getPlayer());
            return;
        }
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND) return;
        ItemStack it = e.getItem();
        SiegeDefs.Def def = defOf(it);
        if (def == null) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        if (!p.hasPermission("mbcombat.siege.use")) {
            p.sendMessage("§cНемає дозволу");
            return;
        }
        Block b = e.getClickedBlock().getRelative(e.getBlockFace());
        Location at = new Location(p.getWorld(), b.getX() + 0.5, b.getY(), b.getZ() + 0.5);
        float yaw = Math.round(p.getLocation().getYaw() / 15f) * 15f;
        SiegeMachine m = new SiegeMachine(plugin, this, def, at, yaw);
        if (!hasSpace(m)) {
            plugin.msg(p, Component.text("Недостатньо місця", NamedTextColor.RED));
            return;
        }
        it.setAmount(it.getAmount() - 1);
        machines.add(m);
        register(m);
        p.getWorld().playSound(at, Sound.BLOCK_WOOD_PLACE, 1.5f, 0.6f);
        save();
        plugin.msg(p, Component.text(def.name + " встановлено. Підказка: світляні частинки показують наступну дію.", NamedTextColor.GREEN));
    }

    private boolean hasSpace(SiegeMachine m) {
        double r = m.def.footprint / 2.0;
        for (double dx = -r; dx <= r; dx += 0.75) {
            for (double dz = -r; dz <= r; dz += 0.75) {
                for (double h = 0.5; h <= Math.min(2.5, m.def.height); h += 1.0) {
                    if (!m.world.getBlockAt((int) Math.floor(m.x + dx), (int) Math.floor(m.y + h), (int) Math.floor(m.z + dz)).isPassable()) return false;
                }
            }
        }
        return true;
    }

    // ===================== кліки по хітбоксах =====================

    @EventHandler(priority = EventPriority.HIGH)
    public void onUse(PlayerInteractEntityEvent e) {
        Hit h = hits.get(e.getRightClicked().getUniqueId());
        if (h == null) return;
        e.setCancelled(true);
        if (e instanceof PlayerInteractAtEntityEvent) return;
        if (e.getHand() != EquipmentSlot.HAND) return;
        Player p = e.getPlayer();
        if (!p.hasPermission("mbcombat.siege.use")) return;
        h.m.click(p, h.role, Bukkit.getCurrentTick(), p.getInventory().getItemInMainHand());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onHitBox(EntityDamageByEntityEvent e) {
        Hit h = hits.get(e.getEntity().getUniqueId());
        if (h == null) return;
        e.setCancelled(true);
        if (e.getDamager() instanceof Player p) leftClick(p);
    }

    private void leftClick(Player p) {
        long now = Bukkit.getCurrentTick();
        Long last = lastLeft.get(p.getUniqueId());
        if (last != null && now - last < 4) return;
        for (SiegeMachine m : machines) {
            if (m.rider != null && m.rider.equals(p.getUniqueId())) {
                lastLeft.put(p.getUniqueId(), now);
                m.fire(p);
                return;
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        lastLeft.remove(e.getPlayer().getUniqueId());
        for (SiegeMachine m : machines) {
            if (m.rider != null && m.rider.equals(e.getPlayer().getUniqueId()) && m.seat != null) {
                m.seat.removePassenger(e.getPlayer());
                m.rider = null;
            }
        }
    }

    // ===================== снаряди =====================

    void launch(SiegeMachine m, Location from, Vector vel, String type, double spread) {
        if (spread > 0) {
            vel.add(new Vector(rnd.nextGaussian(), rnd.nextGaussian() * 0.5, rnd.nextGaussian()).multiply(spread * vel.length()));
        }
        Proj pr = new Proj();
        pr.type = type;
        pr.pos = from.toVector();
        pr.vel = vel;
        pr.owner = m.rider;
        pr.gravity = type.equals("bolt") ? 0.03 : 0.05;
        Material mat = switch (type) {
            case "ball" -> Material.COAL_BLOCK;
            case "bolt" -> Material.STRIPPED_BIRCH_LOG;
            default -> Material.COBBLESTONE;
        };
        final World w = m.world;
        pr.disp = w.spawn(from, BlockDisplay.class, bd -> {
            bd.setBlock(mat.createBlockData());
            bd.setPersistent(false);
            bd.addScoreboardTag("mbsiege");
            bd.setDisplayWidth(4f);
            bd.setDisplayHeight(4f);
            bd.setViewRange(2f);
        });
        orient(pr);
        projs.add(pr);
    }

    private void orient(Proj p) {
        org.joml.Matrix4f mx = new org.joml.Matrix4f();
        if (p.type.equals("bolt")) {
            org.joml.Vector3f dir = new org.joml.Vector3f((float) p.vel.getX(), (float) p.vel.getY(), (float) p.vel.getZ());
            if (dir.lengthSquared() > 1e-6) {
                dir.normalize();
                // болт лежить уздовж Y: довжина 1.4, товщина 0.1
                mx.rotate(new Quaternionf().rotationTo(new org.joml.Vector3f(0, 1, 0), dir)).scale(0.1f, 1.4f, 0.1f).translate(-0.5f, -0.5f, -0.5f);
            }
        } else if (p.type.equals("ball")) {
            mx.scale(0.55f).translate(-0.5f, -0.5f, -0.5f);
        } else {
            mx.scale(0.5f).translate(-0.5f, -0.5f, -0.5f);
        }
        p.disp.setTransformationMatrix(mx);
    }

    private void tickProjectiles() {
        for (int i = projs.size() - 1; i >= 0; i--) {
            Proj p = projs.get(i);
            if (!p.disp.isValid()) {
                projs.remove(i);
                continue;
            }
            p.age++;
            if (p.stuck) {
                if (--p.stuckTicks <= 0) {
                    p.disp.remove();
                    projs.remove(i);
                }
                continue;
            }
            World w = p.disp.getWorld();
            p.vel.setY(p.vel.getY() - p.gravity);
            p.vel.multiply(0.995);
            double dist = p.vel.length();
            Location from = p.pos.toLocation(w);
            RayTraceResult r = dist > 1e-6 ? w.rayTrace(from, p.vel.clone().normalize(), dist, FluidCollisionMode.NEVER, true, 0.25,
                    en -> en instanceof LivingEntity && !(en instanceof org.bukkit.entity.ArmorStand) && !(en instanceof org.bukkit.entity.Shulker)
                            && !en.getUniqueId().equals(p.owner)) : null;
            if (r != null) {
                Vector hp = r.getHitPosition();
                impact(p, hp.toLocation(w), r.getHitEntity());
                if (p.type.equals("bolt") && r.getHitEntity() == null) {
                    p.pos = hp;
                    p.disp.teleport(hp.toLocation(w));
                    p.stuck = true;
                    p.stuckTicks = 100;
                    continue;
                }
                p.disp.remove();
                projs.remove(i);
                continue;
            }
            p.pos.add(p.vel);
            if (p.age > 400 || p.pos.getY() < w.getMinHeight() - 10) {
                p.disp.remove();
                projs.remove(i);
                continue;
            }
            p.disp.teleport(p.pos.toLocation(w));
            if (p.type.equals("bolt") && p.age % 2 == 0) orient(p);
            if (!p.type.equals("bolt")) w.spawnParticle(Particle.SMOKE_NORMAL, p.pos.toLocation(w), 1, 0, 0, 0, 0);
        }
    }

    private void impact(Proj p, Location at, Entity hitEntity) {
        World w = at.getWorld();
        boolean breakBlocks = plugin.getConfig().getBoolean("siege.block-damage", true);
        Player owner = p.owner == null ? null : Bukkit.getPlayer(p.owner);
        switch (p.type) {
            case "bolt" -> {
                w.playSound(at, Sound.ENTITY_ARROW_HIT, 1.2f, 0.7f);
                if (hitEntity instanceof LivingEntity le) {
                    double dmg = d("bolt-damage", 16);
                    if (owner != null) le.damage(dmg, owner);
                    else le.damage(dmg);
                    le.setVelocity(p.vel.clone().normalize().multiply(0.6).setY(0.2));
                }
            }
            case "ball" -> w.createExplosion(at, (float) d("ball-power", 3.5), false, breakBlocks, owner);
            default -> w.createExplosion(at, (float) d("stone-power", 2.0), false, breakBlocks, owner);
        }
    }
}
