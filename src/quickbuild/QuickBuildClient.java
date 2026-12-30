package quickbuild;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.level.*;
import net.fabricmc.fabric.api.event.client.player.ClientHotbarScrollEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.*;

/** Your half: the keys, picking the corners, and drawing it all. */
public class QuickBuildClient implements ClientModInitializer {
    enum Mode { BUILD, BREAK }
    private static final int GREEN = 0xFF40FF60, RED = 0xFFFF4040, ORANGE = 0xFFFFA020;   // can place, can't place, breaking
    private static final int REACH = 8, REACH_MAX = 48, GHOSTS = 2048, SPECIAL_GHOSTS = 256, FULL_GRID = 2000, MARKS = 512;

    private static KeyMapping buildKey, breakKey, settingsKey, hollowKey, undoKey;

    private static Mode mode;                 // what the corners below are for
    private static Mode held;                 // which one is on now, by holding its key or tapping it on
    private static Mode on;                   // only for tapped keys
    private static KeyMapping letGo;          // a key that does its thing when you let go of it, unless you scroll first
    private static boolean spent;             // for held keys: just used, so off until you let go
    private static boolean buildWas, breakWas;
    private static BlockPos a, b, hover;      // the two corners, and where you're pointing
    private static BlockPos base;             // with "flat, then height": the second corner, level with the first, before it has a height
    private static int lift;                  // how much scrolling has added to the height
    private static BlockHitResult aim;
    private static boolean airAim;            // nothing was in the way
    private static int reach = REACH, quiet;
    private static ClientLevel in;

    /** A block already there: red if it's in the way, green if it'll be replaced. */
    private record Mark(BlockPos pos, boolean ok) { }
    private static List<Mark> marks = List.of();
    private static int inWay;

    /** Blocks that would be placed, or if not ok, that you haven't got enough for. walls has a bit for each side that shouldn't be drawn because something's against it. */
    private record Ghost(BlockPos pos, BlockState state, byte walls, boolean ok) { }
    /** One way of placing the block: where you'd look and click, and what you'd get. */
    private record Turn(float yaw, float pitch, Direction face, Vec3 hit, BlockState state) { }
    private static Turn turned;               // the way you've turned it, or null to go by where you're looking
    private static Item turnedFor;
    private static final List<Property<?>> TURNS = List.of(BlockStateProperties.HORIZONTAL_FACING, BlockStateProperties.FACING, BlockStateProperties.FACING_HOPPER,
        BlockStateProperties.AXIS, BlockStateProperties.HORIZONTAL_AXIS, BlockStateProperties.ORIENTATION);
    private static final List<Property<?>> FLIPS = List.of(BlockStateProperties.HALF, BlockStateProperties.SLAB_TYPE, BlockStateProperties.ATTACH_FACE);
    private static List<Ghost> ghosts = List.of();
    private static BlockState ghostState;
    private static int needed;

    @Override public void onInitializeClient() {
        Settings.load();
        var cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("quickbuild", "main"));
        buildKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.quickbuild.build", InputConstants.KEY_V, cat));
        breakKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.quickbuild.break", InputConstants.KEY_GRAVE, cat));
        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.quickbuild.settings", InputConstants.UNKNOWN.getValue(), cat));
        hollowKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.quickbuild.solid_hollow", InputConstants.KEY_J, cat));
        undoKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.quickbuild.undo", InputConstants.KEY_BACKSPACE, cat));
        ClientTickEvents.START_CLIENT_TICK.register(QuickBuildClient::tick);
        ClientHotbarScrollEvents.ALLOW.register((inv, x, y, dx, dy) -> {
            if (held == null) return true;
            if (Settings.toggle) {                                        // tapped on: scrolling changes slot as normal, unless you hold the key too
                if (!buildKey.isDown() && !breakKey.isDown()) return true;
                letGo = null;
            }
            if (Settings.flat && base != null && b == null && mode == held) { lift = Math.clamp(lift + (int) Math.signum(dy != 0 ? dy : dx), -REACH_MAX, REACH_MAX); return false; }
            reach = Math.clamp(reach + (int) Math.signum(dy != 0 ? dy : dx), 2, REACH_MAX);
            return false;
        });
        LevelExtractionEvents.END_EXTRACTION.register(c -> {
            try (var g = c.levelRenderer().collectPerFrameRenderThreadGizmos()) { outlines(); }
        });
        LevelRenderEvents.COLLECT_SUBMITS.register(QuickBuildClient::drawGhosts);
    }

    private static void clear() { mode = null; a = b = base = null; lift = 0; turned = null; ghosts = List.of(); marks = List.of(); inWay = 0; ghostState = null; needed = 0; reach = REACH; }

    private static void say(Minecraft mc, ChatFormatting colour, String s) { mc.gui.hud.setOverlayMessage(Component.literal(s).withStyle(colour), false); }

    // ---- the keys -------------------------------------------------------------------------------------------------

    private static void tick(Minecraft mc) {
        if (mc.player == null || mc.level == null) { if (mode != null) clear(); held = on = null; letGo = null; in = null; return; }
        if (in != mc.level) { clear(); on = null; letGo = null; in = mc.level; }
        while (settingsKey.consumeClick()) mc.gui.setScreen(new Settings.Page(null));
        while (hollowKey.consumeClick()) {
            Settings.hollow = !Settings.hollow; Settings.save();
            say(mc, ChatFormatting.WHITE, "Building " + (Settings.hollow ? "hollow" : "solid")); quiet = 20;
        }
        while (undoKey.consumeClick()) {
            if (ClientPlayNetworking.canSend(QuickBuild.Undo.TYPE)) ClientPlayNetworking.send(new QuickBuild.Undo());
            else say(mc, ChatFormatting.RED, "This server doesn't have Quick Build");
            quiet = 50;
        }
        buildWas = tap(buildKey, Mode.BUILD, buildWas);
        breakWas = tap(breakKey, Mode.BREAK, breakWas);
        if (!Settings.toggle) { on = null; letGo = null; }
        if (!buildKey.isDown() && !breakKey.isDown()) spent = false;
        held = mc.player.isSpectator() ? null : Settings.toggle ? on : spent ? null : buildKey.isDown() ? Mode.BUILD : breakKey.isDown() ? Mode.BREAK : null;
        if (quiet > 0) quiet--;
        point(mc);
        if (held != null) {
            KeyMapping pick = held == Mode.BUILD ? mc.options.keyUse : mc.options.keyAttack;
            KeyMapping undo = held == Mode.BUILD ? mc.options.keyAttack : mc.options.keyUse;
            while (pick.consumeClick()) click(mc);
            while (undo.consumeClick()) { if (b != null) b = null; else if (base != null) base = null; else clear(); lift = 0; quiet = 0; }
            if (held == Mode.BUILD && mode == held && a != null && hand(mc.player) != null) {   // otherwise it picks blocks as normal
                while (mc.options.keyPickItem.consumeClick()) turn(mc, mc.player.isShiftKeyDown());
                mc.options.keyPickItem.setDown(false);
            }
            pick.setDown(false); undo.setDown(false);                    // so the game doesn't also mine or place
        }
        work(mc);
        if (held != null && quiet == 0) hint(mc);
    }

    /** Tapping V goes build, break, off. The break key just turns breaking on and off. Turning on happens straight away, the rest as you
     *  let go, so holding the key to scroll doesn't do it. Returns if it's down. */
    private static boolean tap(KeyMapping k, Mode m, boolean was) {
        boolean down = k.isDown(), clicked = false;
        while (k.consumeClick()) clicked = true;
        if (!Settings.toggle) return down;
        if (down && !was) { if (on == null || m == Mode.BREAK && on != m) next(m); else letGo = k; }
        else if (!down && was) { if (letGo == k) next(m); letGo = null; }
        else if (clicked && !down) next(m);                               // down and up again before the game looked
        return down;
    }

    private static void next(Mode m) {
        Mode to = m == Mode.BUILD ? on == null ? Mode.BUILD : on == Mode.BUILD ? Mode.BREAK : null : on == Mode.BREAK ? null : Mode.BREAK;
        if (to != null && mode != null && mode != to) clear();
        if (to == null) clear();
        on = to; quiet = 0;
    }

    /** Works out which block you're pointing at. If nothing's in the way it's a spot in the air, and scrolling moves it nearer or further. */
    private static void point(Minecraft mc) {
        Vec3 eye = mc.player.getEyePosition(), end = eye.add(mc.player.getViewVector(1).scale(reach));
        BlockHitResult hit = mc.level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc.player));
        Mode m = held != null ? held : mode;
        if (hit.getType() == HitResult.Type.MISS) {
            airAim = true;
            hover = BlockPos.containing(end);
            aim = new BlockHitResult(Vec3.atBottomCenterOf(hover), Direction.UP, hover, false);
        } else {
            airAim = false;
            BlockPos p = hit.getBlockPos();
            hover = m == Mode.BREAK || mc.level.getBlockState(p).canBeReplaced() ? p : p.relative(hit.getDirection());
            aim = hit;
        }
    }

    private static void click(Minecraft mc) {
        if (held == null) return;
        quiet = 0;
        if (mode != held) { int r = reach; clear(); reach = r; mode = held; }
        if (a == null) { a = hover; return; }
        if (b == null) {
            BlockPos o = other();
            if (size(a, o) > QuickBuild.MAX_BLOCKS) { say(mc, ChatFormatting.RED, "Too big: " + QuickBuild.MAX_BLOCKS + " blocks at most"); quiet = 40; return; }
            if (Settings.flat && base == null) { base = o; lift = 0; } else b = o;
            return;
        }
        if (!ClientPlayNetworking.canSend(QuickBuild.Go.TYPE)) { say(mc, ChatFormatting.RED, "This server doesn't have Quick Build"); quiet = 60; return; }
        if (mode == Mode.BUILD && hand(mc.player) == null) { say(mc, ChatFormatting.YELLOW, "Hold the block you want to place"); quiet = 40; return; }
        Vec3 f = turned != null ? turned.hit : frac();
        ClientPlayNetworking.send(new QuickBuild.Go(mode == Mode.BREAK, mode == Mode.BUILD && Settings.hollow, Settings.replace, a, b, turned != null ? turned.face : aim.getDirection(), (float) f.x, (float) f.y, (float) f.z,
            turned != null ? turned.yaw : mc.player.getYRot(), turned != null ? turned.pitch : mc.player.getXRot()));
        InteractionHand h = mode == Mode.BUILD ? hand(mc.player) : InteractionHand.MAIN_HAND;
        mc.player.swing(h, mc.player.getItemInHand(h).getInteractAnimation(), false);
        clear();
        if (Settings.autoOff) { held = on = null; letGo = null; spent = !Settings.toggle; }         // one box at a time, unless you've asked for it to stay on
        quiet = 50;                                                       // leaves room for the answer
    }

    /** Where in the block you clicked, from 0 to 1 each way. It decides things like top or bottom slab. */
    private static Vec3 frac() {
        Vec3 l = aim.getLocation();
        return new Vec3(Math.clamp(l.x - hover.getX(), 0, 1), Math.clamp(l.y - hover.getY(), 0, 1), Math.clamp(l.z - hover.getZ(), 0, 1));
    }

    private static InteractionHand hand(Player p) {
        if (p.getMainHandItem().getItem() instanceof BlockItem) return InteractionHand.MAIN_HAND;
        if (p.getOffhandItem().getItem() instanceof BlockItem) return InteractionHand.OFF_HAND;
        return null;
    }

    private static long size(BlockPos p, BlockPos q) {
        return (Math.abs((long) p.getX() - q.getX()) + 1) * (Math.abs((long) p.getY() - q.getY()) + 1) * (Math.abs((long) p.getZ() - q.getZ()) + 1);
    }

    /** The other corner: the one you picked, or where you're pointing while you're still choosing. */
    private static BlockPos other() {
        if (b != null) return b;
        if (held != mode || hover == null) return base != null ? base : a;
        return !Settings.flat ? hover : base == null ? level() : height();
    }

    /** Where you're pointing on the flat, level with the first corner. If no block's in the way it's where your look meets that floor. */
    private static BlockPos level() {
        var p = Minecraft.getInstance().player;
        if (airAim) {
            Vec3 eye = p.getEyePosition(), dir = p.getViewVector(1);
            double y = mode == Mode.BUILD ? a.getY() : a.getY() + 1;
            if (eye.y < y) y = mode == Mode.BUILD ? a.getY() + 1 : a.getY();       // it's above you, so go by its underside
            double t = dir.y == 0 ? -1 : (y - eye.y) / dir.y;
            if (t > 0 && t <= REACH_MAX) { Vec3 at = eye.add(dir.scale(t)); return new BlockPos((int) Math.floor(at.x), a.getY(), (int) Math.floor(at.z)); }
        }
        return new BlockPos(hover.getX(), a.getY(), hover.getZ());
    }

    /** The flat corner moved up or down to where you're looking, plus any scrolling. */
    private static BlockPos height() {
        var p = Minecraft.getInstance().player;
        Vec3 eye = p.getEyePosition(), dir = p.getViewVector(1);
        double away = Math.hypot(base.getX() + .5 - eye.x, base.getZ() + .5 - eye.z), flat = Math.max(Math.hypot(dir.x, dir.z), 1e-3);
        int y = (int) Math.floor(Math.clamp(eye.y + away * dir.y / flat, a.getY() - (double) REACH_MAX, a.getY() + (double) REACH_MAX)) + lift;
        return base.atY(Math.clamp(y, in.getMinY(), in.getMaxY()));
    }

    private static int have(Player p, ItemStack like) {
        int n = 0;
        for (ItemStack s : p.getInventory().getNonEquipmentItems()) if (ItemStack.isSameItemSameComponents(s, like)) n += s.getCount();
        if (ItemStack.isSameItemSameComponents(p.getOffhandItem(), like) && !(p.getMainHandItem().getItem() instanceof BlockItem)) n += p.getOffhandItem().getCount();
        return n;
    }

    /** True if every block in the box can be placed. */
    private static boolean good(Minecraft mc) {
        InteractionHand h = hand(mc.player);
        return h != null && inWay == 0 && (mc.player.hasInfiniteMaterials() || have(mc.player, mc.player.getItemInHand(h)) >= needed);
    }

    private static void hint(Minecraft mc) {
        boolean build = held == Mode.BUILD;
        String btn = build ? "Right-click" : "Left-click";
        if (mode != held || a == null) { say(mc, ChatFormatting.WHITE, (build ? "Build: right-click" : "Break: left-click") + " the first corner"); return; }
        BlockPos o = other();
        String s = (Math.abs(a.getX() - o.getX()) + 1) + " x " + (Math.abs(a.getY() - o.getY()) + 1) + " x " + (Math.abs(a.getZ() - o.getZ()) + 1) + "  |  " + needed + (build ? " to place" : " to break") + (build && Settings.hollow ? "  |  hollow" : "") + (build && inWay > 0 ? "  |  " + inWay + " in the way" : "");
        ChatFormatting c = ChatFormatting.WHITE;
        if (size(a, o) > QuickBuild.MAX_BLOCKS) { s = "Too big: " + QuickBuild.MAX_BLOCKS + " blocks at most"; c = ChatFormatting.RED; }
        else if (build && hand(mc.player) == null) s += "  |  hold a block";
        else {
            if (build && !mc.player.hasInfiniteMaterials()) {
                int n = have(mc.player, mc.player.getItemInHand(hand(mc.player)));
                s += "  |  you have " + n;
            }
            if (build) c = good(mc) ? ChatFormatting.GREEN : ChatFormatting.RED;
            s += "  |  " + btn.toLowerCase(Locale.ROOT) + (b == null ? !Settings.flat ? " the second corner" : base == null ? " the flat corner" : " to set the height" : build ? " to fill" : " to break it all");
            if (build && b != null && ghostState != null && !(values(ghostState, TURNS).isEmpty() && values(ghostState, FLIPS).isEmpty())) s += "  |  middle-click to turn";
        }
        say(mc, c, s);
    }

    // ---- turning the block -------------------------------------------------------------------------------------------

    /** What you'd get by placing the held block there, looking and clicking like that. */
    private static BlockState placed(Player p, InteractionHand h, BlockPos at, float yaw, float pitch, Direction face, Vec3 f) {
        ItemStack s = p.getItemInHand(h);
        try {
            return QuickBuild.looking(p, yaw, pitch, () -> ((BlockItem) s.getItem()).getBlock().getStateForPlacement(new BlockPlaceContext(p, h, s,
                new BlockHitResult(new Vec3(at.getX() + f.x, at.getY() + f.y, at.getZ() + f.z), face, at, false))));
        } catch (RuntimeException e) { return null; }
    }

    private static List<Object> values(BlockState s, List<Property<?>> which) {
        List<Object> v = new ArrayList<>();
        for (Property<?> p : which) if (s.hasProperty(p)) v.add(s.getValue(p));
        return v;
    }

    /** Turns it to face the next way, or flips it (upside-down stairs, top slabs). It tries every way you could look and click, so it's
     *  only ever something you could have placed by hand, and doors and beds come out whole. */
    private static void turn(Minecraft mc, boolean flip) {
        InteractionHand h = hand(mc.player);
        BlockPos at = ghosts.isEmpty() ? a : ghosts.getFirst().pos;         // none if the preview's off
        List<Turn> ways = new ArrayList<>();
        for (float yaw : new float[] { 180, -90, 0, 90 }) for (float pitch : new float[] { 0, 90, -90 }) for (Direction d : Direction.values()) for (double y : new double[] { .2, .8 }) {
            Vec3 f = new Vec3(.5, d == Direction.UP ? 0 : d == Direction.DOWN ? 1 : y, .5);
            BlockState s = placed(mc.player, h, at, yaw, pitch, d, f);
            if (s != null) ways.add(new Turn(yaw, pitch, d, f, s));
        }
        BlockState now = turned != null ? turned.state : placed(mc.player, h, at, mc.player.getYRot(), mc.player.getXRot(), aim.getDirection(), frac());
        if (now == null) now = ((BlockItem) mc.player.getItemInHand(h).getItem()).getBlock().defaultBlockState();
        List<Object> facing = values(now, TURNS), half = values(now, FLIPS);
        List<List<Object>> facings = ways.stream().map(w -> values(w.state, TURNS)).distinct().toList(), halves = ways.stream().map(w -> values(w.state, FLIPS)).distinct().toList();
        if (facings.size() < 2 && !flip) flip = true;                     // slabs only flip
        if (flip && halves.size() < 2) { say(mc, ChatFormatting.YELLOW, facings.size() < 2 ? "This block doesn't turn" : "This block doesn't flip"); quiet = 25; return; }
        List<List<Object>> all = flip ? halves : facings;
        int i = all.indexOf(flip ? half : facing);
        for (int k = 1; k <= all.size(); k++) {                           // the next one that keeps the rest of it the same
            List<Object> want = all.get((i + k) % all.size());
            for (Turn w : ways) if (values(w.state, TURNS).equals(flip ? facing : want) && values(w.state, FLIPS).equals(flip ? want : half)) {
                turned = w; turnedFor = mc.player.getItemInHand(h).getItem();
                List<String> words = new ArrayList<>();
                for (Object o : values(w.state, TURNS)) words.add(o instanceof Direction ? "facing " + o : o instanceof Direction.Axis x ? x == Direction.Axis.Y ? "upright" : "along " + x : String.valueOf(o).replace('_', ' '));
                for (Object o : values(w.state, FLIPS)) words.add(String.valueOf(o));
                say(mc, ChatFormatting.LIGHT_PURPLE, String.join(", ", words)); quiet = 25;
                return;
            }
        }
    }

    // ---- working out what's needed -----------------------------------------------------------------------------------

    private static void work(Minecraft mc) {
        if (a == null) return;
        BlockPos o = other();
        if (size(a, o) > QuickBuild.MAX_BLOCKS) { ghosts = List.of(); marks = List.of(); needed = inWay = 0; return; }
        BlockPos lo = BlockPos.min(a, o), hi = BlockPos.max(a, o);
        ClientLevel l = mc.level;
        needed = inWay = 0; marks = List.of();
        if (mode == Mode.BREAK) {
            for (BlockPos p : BlockPos.betweenClosed(lo, hi)) { BlockState s = l.getBlockState(p); if (!s.isAir() && !s.liquid()) needed++; }
            ghosts = List.of(); return;
        }
        InteractionHand h = hand(mc.player);
        if (h == null) { ghosts = List.of(); for (BlockPos p : BlockPos.betweenClosed(lo, hi)) if (!(Settings.hollow && QuickBuild.inside(p, lo, hi)) && l.getBlockState(p).canBeReplaced()) needed++; return; }
        ItemStack stack = mc.player.getItemInHand(h);
        Block block = ((BlockItem) stack.getItem()).getBlock();
        int most = mc.player.hasInfiniteMaterials() ? Integer.MAX_VALUE : have(mc.player, mc.player.getItemInHand(h));
        List<BlockPos> will = new ArrayList<>();                          // the empty ones, from the bottom up
        Set<BlockPos> lack = new HashSet<>();                             // the ones you'd run out before
        List<Mark> there = new ArrayList<>();
        Map<BlockState, Boolean> swaps = new HashMap<>();
        for (int y = lo.getY(); y <= hi.getY(); y++) for (int z = lo.getZ(); z <= hi.getZ(); z++) for (int x = lo.getX(); x <= hi.getX(); x++) {
            BlockPos p = new BlockPos(x, y, z);
            if (Settings.hollow && QuickBuild.inside(p, lo, hi)) continue;
            BlockState s = l.getBlockState(p);
            if (!s.canBeReplaced()) {
                if (s.is(block)) continue;                                // it's that block already
                boolean swap = Settings.replace && swaps.computeIfAbsent(s, k -> QuickBuild.canSwap(mc.player, l, p, k));
                if (swap) needed++; else inWay++;
                there.add(new Mark(p, swap && needed <= most));
                continue;
            }
            needed++;
            will.add(p);
            if (needed > most) lack.add(p);
        }
        if (there.size() > MARKS) {
            Vec3 eye = mc.player.getEyePosition();
            there.sort(Comparator.comparingDouble(m -> m.pos.distToCenterSqr(eye)));
            there = there.subList(0, MARKS);
        }
        marks = there;
        BlockPos first = will.isEmpty() ? a : will.getFirst();
        if (turned != null && turnedFor != stack.getItem()) turned = null;                      // you've swapped to another block
        ghostState = turned != null ? placed(mc.player, h, first, turned.yaw, turned.pitch, turned.face, turned.hit)
            : placed(mc.player, h, first, mc.player.getYRot(), mc.player.getXRot(), aim.getDirection(), frac());
        if (ghostState == null) ghostState = ((BlockItem) stack.getItem()).getBlock().defaultBlockState();
        if (will.isEmpty() || Settings.ghost == Settings.Ghost.OFF) { ghosts = List.of(); return; }
        if (will.size() > GHOSTS) {                                       // too many to draw them all, so just the nearest
            Vec3 eye = mc.player.getEyePosition();
            will.sort(Comparator.comparingDouble(p -> p.distToCenterSqr(eye)));
            will = will.subList(0, GHOSTS);
        }
        boolean full = Settings.ghost == Settings.Ghost.FAINT;
        Set<BlockPos> set = full ? new HashSet<>(will) : Set.of();
        boolean solid = ghostState.isSolidRender();
        Map<BlockPos, BlockState> joined = solid ? Map.of() : join(l, will);
        List<Ghost> out = new ArrayList<>(will.size());
        for (BlockPos p : will) {
            int walls = 0;
            if (full) for (Direction d : Direction.values()) {
                BlockPos n = p.relative(d);
                if (solid && set.contains(n) || l.getBlockState(n).isSolidRender()) walls |= 1 << d.ordinal();
            }
            out.add(new Ghost(p, joined.getOrDefault(p, ghostState), (byte) walls, !lack.contains(p)));
        }
        ghosts = out;
    }

    /** How the blocks would look once they're all there: fences, walls and panes joined up, stairs turning corners. */
    private static Map<BlockPos, BlockState> join(ClientLevel l, List<BlockPos> will) {
        Map<BlockPos, BlockState> now = new HashMap<>();
        for (BlockPos p : will) now.put(p, ghostState);
        // the world as it'd be with the new blocks in it
        LevelReader with = (LevelReader) Proxy.newProxyInstance(QuickBuildClient.class.getClassLoader(), new Class<?>[] { LevelReader.class }, (me, m, args) -> {
            if (args != null && args.length == 1 && args[0] instanceof BlockPos p && m.getReturnType() == BlockState.class) { BlockState s = now.get(p); return s != null ? s : l.getBlockState(p); }
            try { return m.invoke(l, args); } catch (InvocationTargetException e) { throw e.getCause(); }
        });
        RandomSource r = RandomSource.create(42);
        try {
            for (int pass = 0; pass < 2; pass++) for (BlockPos p : will) {   // twice, as walls go by how the one above has joined
                BlockState s = now.get(p);
                for (Direction d : Direction.values()) {
                    BlockPos n = p.relative(d);
                    BlockState t = s.updateShape(with, l, p, d, n, with.getBlockState(n), r);
                    if (t.is(s.getBlock())) s = t;                        // anything else means it'd fall off, and the server decides that
                }
                now.put(p, s);
            }
        } catch (RuntimeException e) { return Map.of(); }                 // just show them plain
        return now;
    }

    // ---- drawing ---------------------------------------------------------------------------------------------------

    private static void outlines() {
        if (hover == null || in == null) return;
        if (a == null) {
            if (held != null) box(hover, hover, held == Mode.BUILD ? GREEN : ORANGE);
            return;
        }
        BlockPos o = other(), lo = BlockPos.min(a, o), hi = BlockPos.max(a, o);
        int colour = size(a, o) > QuickBuild.MAX_BLOCKS ? 0xFF808080 : mode != Mode.BUILD ? ORANGE : good(Minecraft.getInstance()) ? GREEN : RED;
        box(lo, hi, colour);
        if (Settings.grid && size(a, o) > 1 && size(a, o) <= QuickBuild.MAX_BLOCKS) grid(lo, hi, colour & 0xFFFFFF | 0x50000000);
        for (Mark m : marks) {
            int k = m.ok ? GREEN : RED;
            Gizmos.cuboid(new AABB(m.pos).inflate(0.006), GizmoStyle.strokeAndFill(k, 2f, k & 0xFFFFFF | 0x40000000));
        }
    }

    private static void box(BlockPos lo, BlockPos hi, int colour) {
        AABB box = AABB.encapsulatingFullBlocks(lo, hi).inflate(0.004);
        Gizmos.cuboid(box, GizmoStyle.stroke(colour, 3.5f));
        if (Settings.through) Gizmos.cuboid(box, GizmoStyle.stroke(colour & 0xFFFFFF | 0x60000000, 2f)).setAlwaysOnTop();
    }

    /** The lines between the blocks, drawn as long lines right across so there are far fewer of them. In a big box only the outside gets them. */
    private static void grid(BlockPos lo, BlockPos hi, int colour) {
        int x0 = lo.getX(), y0 = lo.getY(), z0 = lo.getZ(), nx = hi.getX() - x0 + 1, ny = hi.getY() - y0 + 1, nz = hi.getZ() - z0 + 1;
        boolean all = (nx + 1) * (ny + 1) + (ny + 1) * (nz + 1) + (nx + 1) * (nz + 1) <= FULL_GRID;
        for (int i = 0; i <= nx; i++) for (int j = 0; j <= ny; j++) if (line(i, nx, j, ny, all)) Gizmos.line(new Vec3(x0 + i, y0 + j, z0), new Vec3(x0 + i, y0 + j, z0 + nz), colour, 1.5f);
        for (int i = 0; i <= nx; i++) for (int k = 0; k <= nz; k++) if (line(i, nx, k, nz, all)) Gizmos.line(new Vec3(x0 + i, y0, z0 + k), new Vec3(x0 + i, y0 + ny, z0 + k), colour, 1.5f);
        for (int j = 0; j <= ny; j++) for (int k = 0; k <= nz; k++) if (line(j, ny, k, nz, all)) Gizmos.line(new Vec3(x0, y0 + j, z0 + k), new Vec3(x0 + nx, y0 + j, z0 + k), colour, 1.5f);
    }

    private static boolean line(int i, int n, int j, int m, boolean all) {
        boolean ei = i == 0 || i == n, ej = j == 0 || j == m;
        return ei && ej ? false : all || ei || ej;                        // the four corners are the main outline already
    }

    /** What it takes to draw one kind of block. No parts means it's a chest, bed or the like, which aren't made of normal block faces. */
    private record Look(List<BlockStateModelPart> parts, int[] colours) { }

    private static Look look(Minecraft mc, BlockState state, BlockPos at) {
        List<BlockStateModelPart> parts = new ArrayList<>();
        mc.getModelManager().getBlockStateModelSet().get(state).collectParts(RandomSource.create(42), parts);
        boolean any = false;
        for (BlockStateModelPart p : parts) { any |= !p.getQuads(null).isEmpty(); for (Direction d : Direction.values()) any |= !p.getQuads(d).isEmpty(); }
        var tints = mc.getBlockColors().getTintSources(state);
        int[] colours = new int[tints.size()];
        for (int i = 0; i < colours.length; i++) colours[i] = tints.get(i) == null ? -1 : tints.get(i).colorInWorld(state, mc.level, at) | 0xFF000000;
        return new Look(any ? parts : List.of(), colours);
    }

    private static void drawGhosts(LevelSubmitContext c) {
        Minecraft mc = Minecraft.getInstance();
        List<Ghost> list = ghosts;
        if (a == null || mode != Mode.BUILD || list.isEmpty() || mc.level == null || Settings.ghost == Settings.Ghost.OFF) return;
        boolean faint = Settings.ghost == Settings.Ghost.FAINT;
        Vec3 cam = c.levelState().cameraRenderState.pos;
        float turn = Settings.spin ? System.currentTimeMillis() % 4500 / 4500f * 360 : 35, scale = (float) Settings.size;
        PoseStack ps = c.poseStack();

        Map<BlockState, Look> looks = new HashMap<>();
        for (Ghost g : list) if (!looks.containsKey(g.state)) looks.put(g.state, look(mc, g.state, g.pos));
        int special = 0;
        for (Ghost g : list) {
            if (!g.ok || !looks.get(g.state).parts.isEmpty()) continue;
            if (special++ >= SPECIAL_GHOSTS) break;
            BlockModelRenderState m = new BlockModelRenderState();
            new BlockModelResolver(mc.getModelManager()).update(m, g.state, BlockDisplayContext.create());
            if (m.isEmpty()) continue;
            ps.pushPose();
            spinner(ps, g.pos, cam, turn, scale);
            m.submit(ps, c.submitNodeCollector(), LightCoordsUtil.FULL_BRIGHT, OverlayTexture.NO_OVERLAY, 0);
            ps.popPose();
        }
        if (looks.values().stream().allMatch(k -> k.parts.isEmpty())) return;
        int alpha = faint ? (int) (Settings.faint * 255) << 24 : 0xFF000000;
        var type = faint ? RenderTypes.entityTranslucent(TextureAtlas.LOCATION_BLOCKS) : RenderTypes.entityCutoutCull(TextureAtlas.LOCATION_BLOCKS);
        c.submitNodeCollector().submitCustomGeometry(ps, type, (pose, out) -> {
            PoseStack s = new PoseStack();
            s.last().set(pose);
            QuadInstance q = new QuadInstance();
            q.setLightCoords(LightCoordsUtil.FULL_BRIGHT); q.setOverlayCoords(OverlayTexture.NO_OVERLAY);
            for (Ghost g : list) {
                Look k = looks.get(g.state);
                s.pushPose();
                if (faint) s.translate(g.pos.getX() - cam.x, g.pos.getY() - cam.y, g.pos.getZ() - cam.z);
                else spinner(s, g.pos, cam, turn, scale);
                for (BlockStateModelPart p : k.parts) {
                    quads(out, s, q, p.getQuads(null), k.colours, alpha, g.ok);
                    for (Direction d : Direction.values()) if ((g.walls & 1 << d.ordinal()) == 0) quads(out, s, q, p.getQuads(d), k.colours, alpha, g.ok);
                }
                s.popPose();
            }
        });
    }

    /** Small, tilted and turning in the middle of its space, the way a spawner shows its mob. */
    private static void spinner(PoseStack s, BlockPos p, Vec3 cam, float turn, float scale) {
        s.translate(p.getX() + .5 - cam.x, p.getY() + .5 - cam.y, p.getZ() + .5 - cam.z);
        s.rotateDegrees(Axis.YP, turn);
        s.rotateDegrees(Axis.XP, -30);
        s.scale(scale, scale, scale);
        s.translate(-.5, -.5, -.5);
    }

    private static void quads(VertexConsumer out, PoseStack s, QuadInstance q, List<BakedQuad> quads, int[] colours, int alpha, boolean ok) {
        for (BakedQuad k : quads) {
            int t = k.materialInfo().tintIndex();
            int c = t >= 0 && t < colours.length ? colours[t] : -1;
            if (!ok) c = c & 0xFF0000 | (c >> 8 & 0xFF) / 4 << 8 | (c & 0xFF) / 4;   // redder, for the ones you can't place
            q.setColor(c & 0xFFFFFF | alpha);
            out.putBakedQuad(s.last(), k, q);
        }
    }
}
