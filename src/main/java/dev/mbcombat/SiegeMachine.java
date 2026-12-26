package dev.mbcombat;

import io.papermc.paper.entity.TeleportFlag;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Shulker;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Один екземпляр облогової машини у світі: сутності, стан, анімація та логіка кнопок. */
final class SiegeMachine {
    static final int FRAME = 2;       // тіків на один кадр анімації
    static final int FRAMES = 15;     // максимум кадрів руху

    private static final class Hold {
        final SiegeDefs.Role role;
        final long start;
        long last;

        Hold(SiegeDefs.Role role, long start) {
            this.role = role;
            this.start = start;
            this.last = start;
        }
    }

    private static final class Frame {
        final Map<String, Double> set = new HashMap<>();
        Runnable event;
    }

    final MbCombat plugin;
    final SiegeManager mgr;
    final SiegeDefs.Def def;
    World world;
    double x, y, z;
    float yaw;

    final Map<String, Double> vars = new HashMap<>();
    boolean armed, latched, loaded, bridgeOpen;
    int stage;
    double progress;       // 0..1 (натяг / утрамбовування)
    int lastFrameIdx = -1;
    double elev;
    double pull;           // таран
    long fuseEnd = -1;
    boolean busy;
    UUID rider;

    final List<ItemDisplay> disp = new ArrayList<>();
    final List<Interaction> hit = new ArrayList<>();
    final List<Shulker> floor = new ArrayList<>();
    ArmorStand seat;

    private final Map<UUID, Hold> holds = new HashMap<>();
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private boolean dirty;
    private long lastRamStrike;

    SiegeMachine(MbCombat plugin, SiegeManager mgr, SiegeDefs.Def def, Location at, float yaw) {
        this.plugin = plugin;
        this.mgr = mgr;
        this.def = def;
        this.world = at.getWorld();
        this.x = at.getX();
        this.y = at.getY();
        this.z = at.getZ();
        this.yaw = yaw;
        this.elev = def.elevDefault;
    }

    // ===================== геометрія =====================

    Vector forward() {
        double r = Math.toRadians(yaw);
        return new Vector(-Math.sin(r), 0, Math.cos(r));
    }

    Location toWorld(Vector3f v) {
        double r = Math.toRadians(yaw);
        double c = Math.cos(r), s = Math.sin(r);
        // поворот навколо Y на -yaw: (x,z) -> (x*c - z*s*(-1)...)
        double wx = v.x * c - v.z * s;
        double wz = v.x * s + v.z * c;
        return new Location(world, x + wx, y + v.y, z + wz);
    }

    private Matrix4f groupMatrix(String name) {
        if (name == null) return new Matrix4f();
        SiegeDefs.Group g = def.groups.get(name);
        if (g == null) return new Matrix4f();
        if (g.type == SiegeDefs.GType.FOLLOW) {
            Matrix4f am = groupMatrix(g.follow);
            Vector3f np = am.transformPosition(new Vector3f(g.point));
            return new Matrix4f().translate(np.x - g.point.x, np.y - g.point.y, np.z - g.point.z);
        }
        Matrix4f parent = groupMatrix(g.parent);
        double val = vars.getOrDefault(g.var, 0.0);
        if (g.type == SiegeDefs.GType.SLIDE) {
            return parent.translate(g.axis.x * (float) val, g.axis.y * (float) val, g.axis.z * (float) val);
        }
        return parent.translate(g.pivot).rotate((float) Math.toRadians(val), g.axis).translate(-g.pivot.x, -g.pivot.y, -g.pivot.z);
    }

    boolean isLoadedVisual() {
        return switch (def.kind) {
            case BOMBARD -> stage >= 3;
            default -> loaded;
        };
    }

    // ===================== створення / видалення =====================

    void applyStateVars() {
        switch (def.kind) {
            case ARM -> {
                vars.put("arm", armed ? def.armTo : def.armFrom);
                vars.put("crank", 0.0);
            }
            case BALLISTA -> {
                double d = armed ? 0.8 : 0;
                vars.put("draw", d);
                vars.put("limb", limbAngle(d));
                vars.put("elev", elev);
                vars.put("crank", 0.0);
            }
            case BOMBARD -> {
                vars.put("recoil", 0.0);
                vars.put("rod", 0.0);
                vars.put("elev", elev);
            }
            case RAM -> vars.put("swing", 0.0);
            case TOWER -> vars.put("bridge", bridgeOpen ? 0.0 : -90.0);
        }
    }

    private static double limbAngle(double draw) {
        return Math.toDegrees(Math.asin(Math.min(1.0, draw / 2.3)));
    }

    void spawn() {
        remove();
        applyStateVars();
        Location base = new Location(world, x, y, z);
        for (SiegeDefs.Part p : def.parts) {
            final ItemStack partItem = mgr.partItem(p.key);
            ItemDisplay d = world.spawn(base, ItemDisplay.class, bd -> {
                bd.setItemStack(partItem);
                bd.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
                bd.setPersistent(false);
                bd.addScoreboardTag("mbsiege");
                bd.setDisplayWidth(30f);
                bd.setDisplayHeight(30f);
                bd.setViewRange(1.6f);
                bd.setInterpolationDuration(FRAME);
                bd.setInterpolationDelay(0);
            });
            disp.add(d);
        }
        for (SiegeDefs.Box b : def.boxes) {
            Location l = toWorld(b.center);
            float w = Math.max(b.size.x, b.size.z);
            float h = b.size.y;
            l.setY(l.getY() - h / 2.0);
            Interaction in = world.spawn(l, Interaction.class, i -> {
                i.setInteractionWidth(w);
                i.setInteractionHeight(h);
                i.setResponsive(true);
                i.setPersistent(false);
                i.addScoreboardTag("mbsiege");
            });
            hit.add(in);
        }
        if (def.seat != null) {
            Location sl = seatLoc();
            seat = world.spawn(sl, ArmorStand.class, a -> {
                a.setMarker(true);
                a.setInvisible(true);
                a.setGravity(false);
                a.setSmall(true);
                a.setInvulnerable(true);
                a.setPersistent(false);
                a.addScoreboardTag("mbsiege");
            });
        }
        if (def.kind == SiegeDefs.Kind.TOWER) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    Location l = toWorld(new Vector3f(dx, 7.7f, dz));
                    final int fx = dx, fz = dz;
                    Shulker s = world.spawn(l, Shulker.class, sh -> {
                        sh.setAI(false);
                        sh.setSilent(true);
                        sh.setGravity(false);
                        sh.setInvulnerable(true);
                        sh.setInvisible(true);
                        sh.setPersistent(false);
                        sh.setPeek(0f);
                        sh.setCollidable(true);
                        sh.addScoreboardTag("mbsiege");
                    });
                    floor.add(s);
                }
            }
        }
        render();
    }

    void remove() {
        for (Entity e : disp) if (e != null) e.remove();
        for (Entity e : hit) if (e != null) e.remove();
        for (Entity e : floor) if (e != null) e.remove();
        if (seat != null) {
            seat.eject();
            seat.remove();
        }
        disp.clear();
        hit.clear();
        floor.clear();
        seat = null;
        rider = null;
    }

    boolean alive() {
        if (disp.isEmpty()) return false;
        for (ItemDisplay d : disp) if (!d.isValid()) return false;
        for (Interaction i : hit) if (!i.isValid()) return false;
        if (seat != null && !seat.isValid()) return false;
        for (Shulker s : floor) if (!s.isValid()) return false;
        return true;
    }

    private Location seatLoc() {
        Location l = toWorld(def.seat);
        l.setY(l.getY() + mgr.seatOffset());
        l.setYaw(yaw);
        return l;
    }

    // ===================== відображення =====================

    void render() {
        Matrix4f yawM = new Matrix4f().rotateY((float) -Math.toRadians(yaw));
        Map<String, Matrix4f> cache = new HashMap<>();
        for (int i = 0; i < def.parts.size() && i < disp.size(); i++) {
            SiegeDefs.Part p = def.parts.get(i);
            ItemDisplay d = disp.get(i);
            if (!d.isValid()) continue;
            Matrix4f gm = p.group == null ? new Matrix4f() : cache.computeIfAbsent(p.group, this::groupMatrix);
            Matrix4f m = new Matrix4f(yawM).mul(gm).translate(p.center).rotate(p.rot);
            if (p.loadedOnly && !isLoadedVisual()) m.scale(0f, 0f, 0f);
            else m.scale(p.k);
            d.setInterpolationDuration(FRAME);
            d.setInterpolationDelay(0);
            d.setTransformationMatrix(m);
        }
        dirty = false;
    }

    /** Перемістити всі сутності на поточні x,y,z,yaw. */
    void reposition() {
        Location base = new Location(world, x, y, z);
        for (ItemDisplay d : disp) if (d.isValid()) d.teleport(base);
        for (int i = 0; i < hit.size() && i < def.boxes.size(); i++) {
            Interaction in = hit.get(i);
            if (!in.isValid()) continue;
            SiegeDefs.Box b = def.boxes.get(i);
            Location l = toWorld(b.center);
            l.setY(l.getY() - b.size.y / 2.0);
            in.teleport(l);
        }
        for (int i = 0; i < floor.size(); i++) {
            int dx = i / 3 - 1, dz = i % 3 - 1;
            Shulker s = floor.get(i);
            if (s.isValid()) s.teleport(toWorld(new Vector3f(dx, 7.7f, dz)));
        }
        if (seat != null && seat.isValid()) {
            Location sl = seatLoc();
            try {
                seat.teleport(sl, TeleportFlag.EntityState.RETAIN_PASSENGERS);
            } catch (Throwable t) {
                seat.teleport(sl);
            }
        }
        render();
    }

    // ===================== кадри анімації =====================

    private Frame frame(Object... kv) {
        Frame f = new Frame();
        for (int i = 0; i + 1 < kv.length; i += 2) f.set.put((String) kv[i], ((Number) kv[i + 1]).doubleValue());
        return f;
    }

    /** Додає n кадрів зміни змінної var від a до b (з прискоренням accel>1 = розгін). */
    private void queue(String var, double a, double b, int n, double accel) {
        for (int i = 1; i <= n; i++) {
            double t = Math.pow((double) i / n, accel);
            frames.add(frame(var, a + (b - a) * t));
        }
    }

    // ===================== оновлення =====================

    void tick(long tick) {
        if (tick % FRAME == 0 && !frames.isEmpty()) {
            Frame f = frames.poll();
            vars.putAll(f.set);
            if (def.kind == SiegeDefs.Kind.BALLISTA && f.set.containsKey("draw")) vars.put("limb", limbAngle(f.set.get("draw")));
            dirty = true;
            if (f.event != null) f.event.run();
            if (frames.isEmpty()) busy = false;
        }
        if (fuseEnd > 0) {
            Location fl = toWorld(new Vector3f(0, 1.9f, -1.3f));
            world.spawnParticle(Particle.SMALL_FLAME, fl, 2, 0.03, 0.03, 0.03, 0.01);
            world.spawnParticle(Particle.SMOKE_NORMAL, fl, 1, 0.03, 0.03, 0.03, 0.01);
            if (tick % 6 == 0) world.playSound(fl, Sound.BLOCK_FIRE_AMBIENT, 0.8f, 1.6f);
            if (tick >= fuseEnd) {
                fuseEnd = -1;
                fireBombard();
            }
        }
        if (rider != null) seatTick(tick);
        if (def.kind == SiegeDefs.Kind.RAM && pull > 0 && !busy) {
            long lastPull = 0;
            for (Hold h : holds.values()) if (h.role == SiegeDefs.Role.PULL) lastPull = Math.max(lastPull, h.last);
            if (tick - lastPull > 6) ramStrike(tick);
        }
        if (dirty) render();
    }

    private void seatTick(long tick) {
        Player p = Bukkit.getPlayer(rider);
        if (p == null || seat == null || !seat.isValid() || seat.getPassengers().isEmpty() || !seat.getPassengers().contains(p)) {
            rider = null;
            return;
        }
        boolean changed = false;
        Location pl = p.getLocation();
        double dy = wrap(pl.getYaw() - yaw);
        double lim = def.turnRate * mgr.turnMult();
        if (Math.abs(dy) > 0.4) {
            yaw += (float) Math.max(-lim, Math.min(lim, dy));
            yaw = (float) wrap(yaw);
            changed = true;
        }
        if (def.kind == SiegeDefs.Kind.BALLISTA || def.kind == SiegeDefs.Kind.BOMBARD) {
            double target = Math.max(def.elevMin, Math.min(def.elevMax, -pl.getPitch()));
            double de = target - elev;
            if (Math.abs(de) > 0.4) {
                elev += Math.max(-0.5, Math.min(0.5, de));
                vars.put("elev", elev);
                changed = true;
            }
        }
        if (changed && tick % 2 == 0) reposition();
    }

    private static double wrap(double a) {
        a %= 360;
        if (a > 180) a -= 360;
        if (a < -180) a += 360;
        return a;
    }

    // ===================== наступна потрібна дія (підказки) =====================

    SiegeDefs.Role nextRole() {
        if (busy || fuseEnd > 0) return null;
        switch (def.kind) {
            case ARM:
                if (!armed) return SiegeDefs.Role.CRANK;
                if (def.needsLatch && !latched) return SiegeDefs.Role.LATCH;
                if (!loaded) return SiegeDefs.Role.LOAD;
                return SiegeDefs.Role.FIRE;
            case BALLISTA:
                if (!armed) return SiegeDefs.Role.CRANK;
                if (!loaded) return SiegeDefs.Role.LOAD;
                return SiegeDefs.Role.FIRE;
            case BOMBARD:
                if (stage == 0 || stage == 2) return SiegeDefs.Role.LOAD;
                if (stage == 1) return SiegeDefs.Role.TAMP;
                return SiegeDefs.Role.FIRE;
            case RAM:
                return SiegeDefs.Role.PULL;
            default:
                return null;
        }
    }

    Location boxCenter(SiegeDefs.Role r) {
        for (SiegeDefs.Box b : def.boxes) if (b.role == r) return toWorld(b.center);
        return null;
    }

    // ===================== кліки =====================

    private void say(Player p, String s) {
        plugin.msg(p, Component.text(s, NamedTextColor.YELLOW));
    }

    /** Повертає true, якщо сутність (кнопка) обробила клік. */
    void click(Player p, SiegeDefs.Role role, long tick, ItemStack hand) {
        // підняття: Shift + утримання ПКМ
        if (p.isSneaking() && mgr.pickupRequiresSneak() && role != SiegeDefs.Role.CONTROL || (p.isSneaking() && role == SiegeDefs.Role.CONTROL && rider == null)) {
            pickup(p, tick);
            return;
        }
        Hold h = holds.get(p.getUniqueId());
        boolean cont = h != null && h.role == role && tick - h.last <= 6;
        long dt = cont ? Math.max(1, tick - h.last) : 4;
        if (!cont) h = new Hold(role, tick);
        h.last = tick;
        holds.put(p.getUniqueId(), h);

        switch (role) {
            case CONTROL -> control(p);
            case ROTATE_L -> rotate(-def.rotateStep * mgr.rotateMult(), p);
            case ROTATE_R -> rotate(def.rotateStep * mgr.rotateMult(), p);
            case ELEV_UP -> elevate(1.0, p);
            case ELEV_DOWN -> elevate(-1.0, p);
            case MOVE -> push(p, tick);
            case CRANK -> crank(p, dt, cont);
            case TAMP -> tamp(p, dt, cont);
            case LATCH -> latch(p, cont);
            case LOAD -> {
                if (!cont) load(p, hand);
            }
            case FIRE -> {
                if (!cont) fire(p);
            }
            case PULL -> pullRam(p, dt, cont);
            case BRIDGE -> {
                if (!cont) {
                    if (bridgeOpen && !p.isSneaking() && p.getLocation().getY() > y + 7) crossBridge(p);
                    else toggleBridge(p);
                }
            }
            case CLIMB_UP -> {
                if (!cont) climb(p, true);
            }
            case CLIMB_DOWN -> {
                if (!cont) climb(p, false);
            }
        }
    }

    private void control(Player p) {
        if (seat == null) return;
        if (rider == null) {
            seat.addPassenger(p);
            rider = p.getUniqueId();
            say(p, "Сидіння: дивіться, щоб цілитись; ЛКМ - постріл; Shift - встати");
        } else if (rider.equals(p.getUniqueId())) {
            seat.removePassenger(p);
            rider = null;
        } else {
            say(p, "Місце зайняте");
        }
    }

    private void rotate(double deg, Player p) {
        if (busy) return;
        yaw = (float) wrap(yaw + deg);
        world.playSound(new Location(world, x, y + 1, z), Sound.BLOCK_WOOD_STEP, 0.5f, 0.6f);
        reposition();
    }

    private void elevate(double sign, Player p) {
        if (def.kind != SiegeDefs.Kind.BALLISTA && def.kind != SiegeDefs.Kind.BOMBARD) return;
        elev = Math.max(def.elevMin, Math.min(def.elevMax, elev + sign * 1.0));
        vars.put("elev", elev);
        world.playSound(new Location(world, x, y + 1, z), Sound.BLOCK_CHAIN_STEP, 0.5f, 0.8f);
        say(p, "Кут підйому: " + Math.round(elev) + "°");
        reposition();
    }

    // ----- пересування -----

    private final Map<UUID, Long> pushers = new HashMap<>();
    private long lastMove;

    private void push(Player p, long tick) {
        pushers.put(p.getUniqueId(), tick);
        pushers.values().removeIf(t -> tick - t > 6);
        if (pushers.size() < def.pushers) {
            say(p, "Потрібно " + def.pushers + " гравці, щоб штовхати (" + pushers.size() + "/" + def.pushers + ")");
            return;
        }
        if (tick - lastMove < 3) return;
        lastMove = tick;
        double dx = 0, dz = 0;
        for (UUID u : pushers.keySet()) {
            Player q = Bukkit.getPlayer(u);
            if (q == null) continue;
            Vector f = q.getLocation().getDirection().setY(0);
            if (f.lengthSquared() < 1e-4) continue;
            f.normalize();
            dx += f.getX();
            dz += f.getZ();
        }
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 0.2) return;
        double step = def.moveSpeed * 3 * mgr.moveMult();
        tryMove(dx / len * step, dz / len * step);
    }

    private boolean free(double px, double py, double pz) {
        Block b = world.getBlockAt((int) Math.floor(px), (int) Math.floor(py), (int) Math.floor(pz));
        return b.isPassable();
    }

    private boolean spaceAt(double nx, double ny, double nz) {
        double r = def.footprint / 2.0 - 0.3;
        double[][] pts = {{0, 0}, {r, r}, {-r, r}, {r, -r}, {-r, -r}};
        for (double[] pt : pts) {
            if (!free(nx + pt[0], ny + 0.5, nz + pt[1])) return false;
            if (!free(nx + pt[0], ny + 1.5, nz + pt[1])) return false;
        }
        return true;
    }

    private void tryMove(double dx, double dz) {
        double nx = x + dx, nz = z + dz, ny = y;
        if (!spaceAt(nx, ny, nz)) {
            if (spaceAt(nx, ny + 1, nz) && y - Math.floor(y) < 0.01) ny = y + 1;
            else return;
        } else if (free(nx, ny - 0.5, nz) && free(nx, ny - 1.0, nz) == false) {
            // стоїмо на землі
        } else if (free(nx, ny - 0.5, nz) && spaceAt(nx, ny - 1, nz)) {
            ny = y - 1;
        }
        List<Player> carry = new ArrayList<>();
        if (def.kind == SiegeDefs.Kind.TOWER) {
            for (Player q : world.getPlayers()) {
                Location l = q.getLocation();
                if (Math.abs(l.getX() - x) < 2.0 && Math.abs(l.getZ() - z) < 2.0 && l.getY() > y + 7 && l.getY() < y + 12) carry.add(q);
            }
        }
        double ddx = nx - x, ddy = ny - y, ddz = nz - z;
        x = nx;
        y = ny;
        z = nz;
        reposition();
        for (Player q : carry) {
            Location l = q.getLocation();
            l.add(ddx, ddy, ddz);
            q.teleport(l);
        }
        world.playSound(new Location(world, x, y + 0.5, z), Sound.BLOCK_WOOD_STEP, 0.4f, 0.7f);
    }

    // ----- підняття -----

    private void pickup(Player p, long tick) {
        Hold h = holds.get(p.getUniqueId());
        boolean cont = h != null && h.role == null && tick - h.last <= 6;
        if (!cont) h = new Hold(null, tick);
        h.last = tick;
        holds.put(p.getUniqueId(), h);
        double total = def.pickupSeconds * mgr.pickupMult() * 20.0;
        double held = tick - h.start + 4;
        if (held >= total) {
            holds.remove(p.getUniqueId());
            mgr.pickedUp(this, p);
            return;
        }
        int bars = 20;
        int fill = (int) (bars * held / total);
        StringBuilder sb = new StringBuilder("Піднімаємо ").append(def.name).append(" [");
        for (int i = 0; i < bars; i++) sb.append(i < fill ? '|' : '.');
        sb.append(String.format("] %.1f с", Math.max(0, (total - held) / 20.0)));
        plugin.msg(p, Component.text(sb.toString(), NamedTextColor.GOLD));
    }

    // ----- ворот -----

    private void crank(Player p, long dt, boolean cont) {
        if (def.kind != SiegeDefs.Kind.ARM && def.kind != SiegeDefs.Kind.BALLISTA) return;
        if (busy) return;
        if (armed) {
            if (!cont) say(p, def.kind == SiegeDefs.Kind.ARM && def.needsLatch && !latched ? "Натягнуто. Зафіксуйте стопор (важіль збоку)." : "Вже натягнуто.");
            return;
        }
        progress = Math.min(1.0, progress + dt / (def.crankSeconds * 20.0 * mgr.crankMult()));
        int idx = (int) (progress * FRAMES);
        if (idx != lastFrameIdx) {
            lastFrameIdx = idx;
            double t = (double) idx / FRAMES;
            if (def.kind == SiegeDefs.Kind.ARM) {
                vars.put("arm", def.armFrom + (def.armTo - def.armFrom) * t);
            } else {
                vars.put("draw", 0.8 * t);
                vars.put("limb", limbAngle(0.8 * t));
            }
            vars.put("crank", idx * 48.0);
            dirty = true;
            Location c = boxCenter(SiegeDefs.Role.CRANK);
            if (c != null) {
                world.playSound(c, Sound.BLOCK_WOOD_HIT, 0.5f, 0.55f);
                if (idx % 3 == 0) world.playSound(c, Sound.BLOCK_PISTON_EXTEND, 0.15f, 1.8f);
            }
        }
        plugin.msg(p, Component.text("Ворот: " + (int) (progress * 100) + "%", NamedTextColor.GOLD));
        if (progress >= 1.0) {
            armed = true;
            progress = 0;
            lastFrameIdx = -1;
            Location c = boxCenter(SiegeDefs.Role.CRANK);
            if (c != null) world.playSound(c, Sound.BLOCK_LEVER_CLICK, 0.8f, 0.7f);
            if (def.kind == SiegeDefs.Kind.ARM && def.needsLatch) say(p, "Натягнуто. Зафіксуйте стопор (ПКМ на важелі збоку).");
            else say(p, "Натягнуто. Покладіть снаряд (ПКМ з ним у руці).");
        }
    }

    private void latch(Player p, boolean cont) {
        if (cont) return;
        if (!def.needsLatch) return;
        if (!armed) {
            say(p, "Спершу натягніть ворот");
            return;
        }
        if (latched) {
            say(p, "Стопор уже зафіксовано");
            return;
        }
        latched = true;
        Location c = boxCenter(SiegeDefs.Role.LATCH);
        if (c != null) world.playSound(c, Sound.BLOCK_IRON_DOOR_CLOSE, 0.7f, 0.8f);
        say(p, "Зафіксовано. Тепер покладіть камінь у пращу.");
    }

    private void load(Player p, ItemStack hand) {
        if (busy) return;
        String ammo = SiegeManager.ammoId(hand, mgr);
        switch (def.kind) {
            case ARM, BALLISTA -> {
                if (loaded) {
                    say(p, "Вже заряджено");
                    return;
                }
                if (!armed) {
                    say(p, "Спершу натягніть ворот");
                    return;
                }
                if (def.kind == SiegeDefs.Kind.ARM && def.needsLatch && !latched) {
                    say(p, "Спершу зафіксуйте стопор");
                    return;
                }
                if (!def.ammo.equals(ammo)) {
                    say(p, "Потрібен снаряд: " + SiegeManager.ammoName(def.ammo));
                    return;
                }
                hand.setAmount(hand.getAmount() - 1);
                loaded = true;
                dirty = true;
                world.playSound(toWorld(def.launchPoint), Sound.BLOCK_STONE_PLACE, 0.8f, 0.9f);
            }
            case BOMBARD -> {
                if (stage == 0) {
                    if (!"powder".equals(ammo)) {
                        say(p, "Спершу засипте порох");
                        return;
                    }
                    hand.setAmount(hand.getAmount() - 1);
                    stage = 1;
                    world.playSound(toWorld(def.launchPoint), Sound.BLOCK_SAND_PLACE, 0.8f, 0.8f);
                    say(p, "Порох засипано. Утрамбуйте (тримайте ПКМ на шомполі збоку).");
                } else if (stage == 1) {
                    say(p, "Спершу утрамбуйте порох шомполом");
                } else if (stage == 2) {
                    if (!"ball".equals(ammo)) {
                        say(p, "Потрібне ядро");
                        return;
                    }
                    hand.setAmount(hand.getAmount() - 1);
                    stage = 3;
                    dirty = true;
                    world.playSound(toWorld(def.launchPoint), Sound.BLOCK_ANVIL_PLACE, 0.5f, 0.6f);
                    say(p, "Ядро закладено. Підпаліть (ПКМ на запалі).");
                } else {
                    say(p, "Вже заряджено");
                }
            }
            default -> {
            }
        }
    }

    private void tamp(Player p, long dt, boolean cont) {
        if (def.kind != SiegeDefs.Kind.BOMBARD) return;
        if (stage != 1) {
            if (!cont) say(p, stage == 0 ? "Спершу засипте порох" : "Вже утрамбовано");
            return;
        }
        progress = Math.min(1.0, progress + dt / (def.crankSeconds * 20.0 * mgr.crankMult()));
        int idx = (int) (progress * FRAMES);
        if (idx != lastFrameIdx) {
            lastFrameIdx = idx;
            vars.put("rod", idx % 2 == 0 ? 0.0 : 0.55);
            dirty = true;
            world.playSound(toWorld(def.launchPoint), idx % 2 == 0 ? Sound.BLOCK_GRAVEL_HIT : Sound.BLOCK_STONE_HIT, 0.6f, 0.7f);
        }
        plugin.msg(p, Component.text("Утрамбовування: " + (int) (progress * 100) + "%", NamedTextColor.GOLD));
        if (progress >= 1.0) {
            progress = 0;
            lastFrameIdx = -1;
            stage = 2;
            vars.put("rod", 0.0);
            dirty = true;
            say(p, "Порох утрамбовано. Закладіть ядро (ПКМ на жерлі з ядром).");
        }
    }

    // ----- постріл -----

    void fire(Player p) {
        if (busy || fuseEnd > 0) return;
        switch (def.kind) {
            case ARM -> {
                if (!armed) {
                    say(p, "Спершу натягніть ворот");
                    return;
                }
                if (def.needsLatch && !latched) {
                    say(p, "Спершу зафіксуйте стопор");
                    return;
                }
                if (!loaded) say(p, "Порожній постріл (немає снаряда)");
                fireArm();
            }
            case BALLISTA -> {
                if (!armed) {
                    say(p, "Спершу натягніть тятиву");
                    return;
                }
                if (!loaded) {
                    say(p, "Немає болта");
                    return;
                }
                fireBallista();
            }
            case BOMBARD -> {
                if (stage < 3) {
                    say(p, stage == 0 ? "Немає пороху" : stage == 1 ? "Порох не утрамбовано" : "Немає ядра");
                    return;
                }
                fuseEnd = Bukkit.getCurrentTick() + (long) mgr.fuseTicks();
                world.playSound(toWorld(new Vector3f(0, 1.9f, -1.3f)), Sound.ITEM_FLINTANDSTEEL_USE, 1f, 1f);
            }
            default -> {
            }
        }
    }

    private void fireArm() {
        busy = true;
        armed = false;
        latched = false;
        final int n = 12;
        final int rel = def.needsLatch ? 7 : 5;
        for (int i = 1; i <= n; i++) {
            double t = Math.pow((double) i / n, 1.6);
            Frame f = frame("arm", def.armTo + (def.armFrom - def.armTo) * t, "crank", 0);
            if (i == 1) {
                f.event = () -> world.playSound(toWorld(def.launchPoint), Sound.ENTITY_IRON_GOLEM_ATTACK, 1.5f, 0.5f);
            }
            if (i == rel) {
                f.event = () -> {
                    if (!loaded) return;
                    Location from = toWorld(groupMatrix(def.launchGroup).transformPosition(new Vector3f(def.launchPoint)));
                    Vector dir = dirWith(def.elevation);
                    loaded = false;
                    dirty = true;
                    mgr.launch(this, from, dir.multiply(def.speed * mgr.speedMult()), def.ammo, 0.012);
                    world.playSound(from, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1.5f, 0.5f);
                };
            }
            frames.add(f);
        }
        frames.add(frame());
    }

    private Vector dirWith(double elevDeg) {
        double er = Math.toRadians(elevDeg);
        Vector f = forward();
        return new Vector(f.getX() * Math.cos(er), Math.sin(er), f.getZ() * Math.cos(er));
    }

    private void fireBallista() {
        busy = true;
        armed = false;
        double d0 = vars.getOrDefault("draw", 0.8);
        for (int i = 1; i <= 3; i++) {
            Frame f = frame("draw", d0 * (1.0 - i / 3.0), "crank", 0);
            if (i == 1) {
                f.event = () -> {
                    Location from = toWorld(groupMatrix("top").transformPosition(new Vector3f(def.launchPoint)));
                    Vector dir = dirWith(elev);
                    loaded = false;
                    dirty = true;
                    mgr.launch(this, from, dir.multiply(def.speed * mgr.speedMult()), "bolt", 0.004);
                    world.playSound(from, Sound.ENTITY_ARROW_SHOOT, 1.4f, 0.6f);
                    world.playSound(from, Sound.BLOCK_BAMBOO_BREAK, 1.2f, 0.7f);
                };
            }
            frames.add(f);
        }
        frames.add(frame());
    }

    private void fireBombard() {
        busy = true;
        stage = 0;
        for (int i = 1; i <= 3; i++) {
            Frame f = frame("recoil", 0.9 * i / 3.0);
            if (i == 1) {
                f.event = () -> {
                    Location from = toWorld(groupMatrix("elev").transformPosition(new Vector3f(def.launchPoint)));
                    Vector dir = dirWith(elev);
                    dirty = true;
                    mgr.launch(this, from, dir.multiply(def.speed * mgr.speedMult()), "ball", 0.0);
                    world.spawnParticle(Particle.EXPLOSION_LARGE, from, 1);
                    world.spawnParticle(Particle.SMOKE_LARGE, from, 25, 0.3, 0.3, 0.3, 0.05);
                    world.spawnParticle(Particle.FLAME, from, 20, 0.2, 0.2, 0.2, 0.1);
                    world.playSound(from, Sound.ENTITY_GENERIC_EXPLODE, 3f, 0.5f);
                };
            }
            frames.add(f);
        }
        for (int i = 1; i <= 6; i++) frames.add(frame("recoil", 0.9 * (1.0 - i / 6.0)));
        frames.add(frame());
    }

    // ----- таран -----

    private void pullRam(Player p, long dt, boolean cont) {
        if (busy) return;
        pull = Math.min(1.0, pull + dt / 50.0);
        int idx = (int) (pull * 14);
        double ang = 28.0 * idx / 14.0;
        if (vars.getOrDefault("swing", 0.0) != ang) {
            vars.put("swing", ang);
            dirty = true;
            world.playSound(new Location(world, x, y + 2, z), Sound.BLOCK_CHAIN_STEP, 0.6f, 0.7f);
        }
        plugin.msg(p, Component.text("Замах: " + (int) (pull * 100) + "% (відпустіть для удару)", NamedTextColor.GOLD));
    }

    private void ramStrike(long tick) {
        if (pull < 0.3) {
            pull = 0;
            vars.put("swing", 0.0);
            dirty = true;
            return;
        }
        busy = true;
        final double power = pull;
        double a0 = vars.getOrDefault("swing", 0.0);
        pull = 0;
        for (int i = 1; i <= 4; i++) {
            double t = (double) i / 4;
            Frame f = frame("swing", a0 + (-14.0 - a0) * t * t);
            if (i == 4) f.event = () -> ramImpact(power);
            frames.add(f);
        }
        for (int i = 1; i <= 4; i++) frames.add(frame("swing", -14.0 * (1.0 - i / 4.0)));
        frames.add(frame());
    }

    private void ramImpact(double power) {
        Vector f = forward();
        Location tip = new Location(world, x + f.getX() * 3.4, y + 1.6, z + f.getZ() * 3.4);
        world.playSound(tip, Sound.ENTITY_GENERIC_EXPLODE, 1.2f, 0.6f);
        world.playSound(tip, Sound.BLOCK_WOOD_BREAK, 1.5f, 0.5f);
        world.spawnParticle(Particle.BLOCK_CRACK, tip, 25, 0.5, 0.5, 0.5, 0.1, Material.OAK_PLANKS.createBlockData());
        double dmg = mgr.ramDamage() * power;
        for (Entity e : world.getNearbyEntities(tip, 1.8, 1.8, 1.8)) {
            if (e instanceof LivingEntity le && !(e instanceof ArmorStand) && !(e instanceof Shulker)) {
                le.damage(dmg);
                le.setVelocity(f.clone().multiply(0.9 * power).setY(0.35));
            }
        }
        if (power >= 0.6 && mgr.ramBreak()) {
            double maxRes = mgr.ramMaxResistance();
            int n = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        Block b = tip.clone().add(f.getX() * 0.6 + dx, dy, f.getZ() * 0.6 + dz).getBlock();
                        if (b.isEmpty() || b.isLiquid() || b.getType().getBlastResistance() > maxRes) continue;
                        if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) > 2) continue;
                        b.breakNaturally();
                        n++;
                    }
                }
            }
        }
    }

    // ----- вежа -----

    private void toggleBridge(Player p) {
        if (busy) return;
        busy = true;
        bridgeOpen = !bridgeOpen;
        double from = bridgeOpen ? -90 : 0, to = bridgeOpen ? 0 : -90;
        for (int i = 1; i <= 10; i++) {
            Frame f = frame("bridge", from + (to - from) * i / 10.0);
            if (i == 10) f.event = () -> world.playSound(toWorld(new Vector3f(0, 9, 2)), Sound.BLOCK_WOOD_PLACE, 1.2f, 0.5f);
            frames.add(f);
        }
        world.playSound(toWorld(new Vector3f(0, 9, 2)), Sound.BLOCK_CHAIN_STEP, 1.2f, 0.6f);
        frames.add(frame());
    }

    private void climb(Player p, boolean up) {
        Location to = up ? toWorld(new Vector3f(0, 8.75f, -0.3f)) : toWorld(new Vector3f(0, 0.1f, -2.4f));
        to.setYaw(p.getLocation().getYaw());
        to.setPitch(p.getLocation().getPitch());
        p.teleport(to);
        world.playSound(to, Sound.BLOCK_LADDER_STEP, 1f, 1f);
        if (up && bridgeOpen) {
            // підказка: перейти по мосту
            plugin.msg(p, Component.text("Міст опущено: ПКМ на мості, щоб перейти", NamedTextColor.GRAY));
        }
    }

    /** Перехід по мосту (кнопка BRIDGE коли відкрито і гравець на вежі). */
    void crossBridge(Player p) {
        Location to = toWorld(new Vector3f(0, 8.9f, 4.4f));
        to.setYaw(p.getLocation().getYaw());
        to.setPitch(p.getLocation().getPitch());
        p.teleport(to);
    }

    // ===================== збереження =====================

    Map<String, Object> save() {
        Map<String, Object> m = new HashMap<>();
        m.put("type", def.id);
        m.put("world", world.getName());
        m.put("x", x);
        m.put("y", y);
        m.put("z", z);
        m.put("yaw", (double) yaw);
        m.put("armed", armed);
        m.put("latched", latched);
        m.put("loaded", loaded);
        m.put("stage", stage);
        m.put("elev", elev);
        m.put("bridge", bridgeOpen);
        return m;
    }
}
