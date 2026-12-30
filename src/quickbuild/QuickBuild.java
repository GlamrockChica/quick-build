package quickbuild;

import java.util.*;
import java.util.function.Supplier;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.Container;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.core.Direction;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** The half that really places and breaks. It runs wherever the world is, so in singleplayer that's your own game. */
public class QuickBuild implements ModInitializer {
    public static final int MAX_BLOCKS = 32768;      // 32 x 32 x 32
    public static final int MAX_AWAY = 96;           // how far from you a corner can be
    private static final int PLACE_PER_TICK = 200, BREAK_PER_TICK = 100, LOOK_PER_TICK = 4096;

    /** "Do this box": from corner a to corner b. face, the hit spot and yaw and pitch say how you clicked and looked, so stairs, logs and slabs turn the way they would by hand. */
    public record Go(boolean breaking, boolean hollow, boolean replace, BlockPos a, BlockPos b, Direction face, float hx, float hy, float hz, float yaw, float pitch) implements CustomPacketPayload {
        public static final Type<Go> TYPE = new Type<>(Identifier.fromNamespaceAndPath("quickbuild", "go4"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Go> CODEC = CustomPacketPayload.codec(Go::write, Go::read);
        private void write(RegistryFriendlyByteBuf b) {
            b.writeBoolean(breaking); b.writeBoolean(hollow); b.writeBoolean(replace); b.writeBlockPos(a); b.writeBlockPos(this.b); b.writeEnum(face);
            b.writeFloat(hx); b.writeFloat(hy); b.writeFloat(hz); b.writeFloat(yaw); b.writeFloat(pitch);
        }
        private static Go read(RegistryFriendlyByteBuf b) {
            return new Go(b.readBoolean(), b.readBoolean(), b.readBoolean(), b.readBlockPos(), b.readBlockPos(), b.readEnum(Direction.class), b.readFloat(), b.readFloat(), b.readFloat(), b.readFloat(), b.readFloat());
        }
        @Override public Type<Go> type() { return TYPE; }
    }

    /** "Undo the last one." */
    public record Undo() implements CustomPacketPayload {
        public static final Type<Undo> TYPE = new Type<>(Identifier.fromNamespaceAndPath("quickbuild", "undo"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Undo> CODEC = StreamCodec.unit(new Undo());
        @Override public Type<Undo> type() { return TYPE; }
    }

    /** True for blocks inside the box that aren't part of its walls, floor or roof. */
    public static boolean inside(BlockPos p, BlockPos lo, BlockPos hi) {
        return p.getX() > lo.getX() && p.getX() < hi.getX() && p.getY() > lo.getY() && p.getY() < hi.getY() && p.getZ() > lo.getZ() && p.getZ() < hi.getZ();
    }

    /** Does something as if the player was looking that way, then puts their head back. Blocks decide which way to face from it. */
    public static <T> T looking(Player p, float yaw, float pitch, Supplier<T> what) {
        float y = p.getYRot(), x = p.getXRot(), h = p.yHeadRot;
        try { p.setYRot(yaw); p.setXRot(pitch); p.yHeadRot = yaw; return what.get(); }
        finally { p.setYRot(y); p.setXRot(x); p.yHeadRot = h; }
    }

    /** What you'd break that block with: whatever's in your hand if that'll do, or else the right tool from your inventory. Null if you haven't got one. */
    public static ItemStack tool(Player p, BlockState s) {
        ItemStack held = p.getMainHandItem();
        if (p.hasInfiniteMaterials() || !s.requiresCorrectToolForDrops()) return held;
        if (held.isCorrectToolForDrops(s) && !low(held)) return held;
        for (ItemStack t : p.getInventory().getNonEquipmentItems()) if (!t.isEmpty() && t.isCorrectToolForDrops(s) && !low(t)) return t;
        return null;
    }
    private static boolean low(ItemStack t) { return t.isDamageableItem() && t.getMaxDamage() - t.getDamageValue() <= 2; }

    /** Whether the replace option may swap this block for another. Chests and anything else that keeps things inside are always left alone. */
    public static boolean canSwap(Player p, Level l, BlockPos pos, BlockState s) {
        return !s.hasBlockEntity() && (p.hasInfiniteMaterials() || s.getDestroySpeed(l, pos) >= 0 && tool(p, s) != null);
    }

    private static final Map<UUID, Job> jobs = new HashMap<>();

    @Override public void onInitialize() {
        PayloadTypeRegistry.serverboundPlay().register(Go.TYPE, Go.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Undo.TYPE, Undo.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(Undo.TYPE, (u, c) -> undo(c.player()));
        ServerEntityEvents.ENTITY_LOAD.register((e, level) -> {
            if (catching == null) return;
            if (e instanceof ItemEntity i) catching.add(new Drop(i.blockPosition(), i.getItem().copy()));
        });
        ServerPlayNetworking.registerGlobalReceiver(Go.TYPE, (go, c) -> start(c.player(), go));
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (jobs.isEmpty()) return;
            for (var it = jobs.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                ServerPlayer p = server.getPlayerList().getPlayer(e.getKey());
                boolean done;
                try { done = p == null || !p.isAlive() || p.level() != e.getValue().level || e.getValue().tick(p); if (done && p != null) e.getValue().remember(p); }
                catch (Throwable t) { System.err.println("[quick-build] stopped: " + t); t.printStackTrace(); done = true; }
                if (done) it.remove();
            }
        });
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(s -> { jobs.clear(); past.clear(); });
    }

    private static void say(ServerPlayer p, ChatFormatting colour, String s) { p.sendOverlayMessage(Component.literal(s).withStyle(colour)); }

    private static void start(ServerPlayer p, Go go) {
        BlockPos lo = BlockPos.min(go.a, go.b), hi = BlockPos.max(go.a, go.b);
        long n = (long) (hi.getX() - lo.getX() + 1) * (hi.getY() - lo.getY() + 1) * (hi.getZ() - lo.getZ() + 1);
        if (n > MAX_BLOCKS || n < 1) { say(p, ChatFormatting.RED, "That's too big: " + MAX_BLOCKS + " blocks at most"); return; }
        if (go.a.distManhattan(p.blockPosition()) > MAX_AWAY * 2 || go.b.distManhattan(p.blockPosition()) > MAX_AWAY * 2) { say(p, ChatFormatting.RED, "That's too far away"); return; }
        if (!p.mayBuild() || p.isSpectator()) { say(p, ChatFormatting.RED, "You can't build in this game mode"); return; }
        if (!(Float.isFinite(go.hx) && Float.isFinite(go.hy) && Float.isFinite(go.hz) && Float.isFinite(go.yaw) && Float.isFinite(go.pitch))) return;
        if (jobs.containsKey(p.getUUID())) { say(p, ChatFormatting.YELLOW, "Still busy with the last one"); return; }
        ItemStack like = ItemStack.EMPTY;
        InteractionHand hand = InteractionHand.MAIN_HAND;
        if (!go.breaking) {
            if (!(p.getMainHandItem().getItem() instanceof BlockItem)) hand = InteractionHand.OFF_HAND;
            if (!(p.getItemInHand(hand).getItem() instanceof BlockItem)) { say(p, ChatFormatting.YELLOW, "Hold the block you want to place"); return; }
            like = p.getItemInHand(hand).copy();
        }
        jobs.put(p.getUUID(), new Job(p.level(), go, lo, hi, hand, like));
    }

    // ---- undo -------------------------------------------------------------------------------------------------------

    private static final int REMEMBER = 10;
    private record Drop(BlockPos pos, ItemStack item) { }
    private static List<Drop> catching;         // set while a block's being broken, to see what it drops
    private static int caughtXp;
    public static void gaveXp(int n) { if (catching != null) caughtXp += n; }

    /** One block that changed: what it was and had in it, what it became, what it dropped, and whether it used up one of your blocks. */
    private record Change(BlockPos pos, BlockState before, BlockState after, List<ItemStack> drops, int xp, boolean used, CompoundTag inside, CompoundTag since) { }
    private record Done(ServerLevel level, List<Change> changes, ItemStack like) { }

    /** The things you can add more of to a block that's already there. */
    private static final List<Property<?>> AMOUNTS = List.of(BlockStateProperties.SLAB_TYPE, BlockStateProperties.LAYERS, BlockStateProperties.CANDLES, BlockStateProperties.PICKLES, BlockStateProperties.EGGS);

    /** What's written on it or put in it, for signs, lecterns and so on. Chests and other containers are looked at separately. */
    private static CompoundTag extra(ServerLevel l, BlockPos pos) {
        BlockEntity e = l.getBlockEntity(pos);
        return e == null || e instanceof Container ? null : e.saveWithoutMetadata(l.registryAccess());
    }

    /** True if you've done something to that block since, so undo should leave it be. */
    private static boolean touched(ServerLevel l, Change c) {
        BlockState now = l.getBlockState(c.pos);
        if (!now.is(c.after.getBlock())) return c.used || !(now.canBeReplaced() && c.after.canBeReplaced());
        for (Property<?> a : AMOUNTS) if (now.hasProperty(a) && c.after.hasProperty(a) && !now.getValue(a).equals(c.after.getValue(a))) return true;
        if (l.getBlockEntity(c.pos) instanceof Container k && !k.isEmpty()) return true;
        return !Objects.equals(extra(l, c.pos), c.since);
    }
    private static final Map<UUID, Deque<Done>> past = new HashMap<>();

    /** Puts the last box back how it was. In survival it's a straight swap: you get the blocks you placed back, and hand over what the broken ones dropped. */
    private static void undo(ServerPlayer p) {
        Deque<Done> mine = past.get(p.getUUID());
        if (jobs.containsKey(p.getUUID())) { say(p, ChatFormatting.YELLOW, "Still busy, try again in a second"); return; }
        if (mine == null || mine.isEmpty()) { say(p, ChatFormatting.YELLOW, "Nothing to undo"); return; }
        if (!p.mayBuild() || p.isSpectator()) { say(p, ChatFormatting.RED, "You can't build in this game mode"); return; }
        Done d = mine.peek();
        ServerLevel level = d.level;
        if (level != p.level()) { say(p, ChatFormatting.YELLOW, "That was in another dimension"); return; }
        List<Change> todo = new ArrayList<>();
        AABB box = null;
        for (Change c : d.changes) {
            if (!level.isLoaded(c.pos)) { say(p, ChatFormatting.YELLOW, "That's too far away to undo"); return; }
            box = box == null ? new AABB(c.pos) : box.minmax(new AABB(c.pos));
            if (!p.mayInteract(level, c.pos) || touched(level, c)) continue;
            todo.add(c);
        }
        if (todo.isEmpty()) { mine.pop(); say(p, ChatFormatting.YELLOW, "Nothing left there to undo"); return; }

        // gather up what the blocks dropped, from the ground and from your inventory
        boolean free = p.hasInfiniteMaterials();
        List<ItemStack> need = new ArrayList<>();
        for (Change c : todo) for (ItemStack s : c.drops) {
            ItemStack same = null;
            for (ItemStack n : need) if (ItemStack.isSameItemSameComponents(n, s)) { same = n; break; }
            if (same != null) same.grow(s.getCount()); else need.add(s.copy());
        }
        List<ItemEntity> ground = need.isEmpty() ? List.of() : level.getEntitiesOfClass(ItemEntity.class, box.inflate(16), ItemEntity::isAlive);
        if (!free) for (ItemStack n : need) {
            int got = 0;
            for (ItemEntity i : ground) if (ItemStack.isSameItemSameComponents(i.getItem(), n)) got += i.getItem().getCount();
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) if (ItemStack.isSameItemSameComponents(p.getInventory().getItem(i), n)) got += p.getInventory().getItem(i).getCount();
            if (got < n.getCount()) { p.sendOverlayMessage(Component.literal("To undo that you need " + (n.getCount() - got) + " more ").append(n.getHoverName()).withStyle(ChatFormatting.YELLOW)); return; }
        }
        for (ItemStack n : need) {
            int left = n.getCount();
            for (ItemEntity i : ground) if (left > 0 && ItemStack.isSameItemSameComponents(i.getItem(), n)) {
                ItemStack s = i.getItem().copy();
                int take = Math.min(left, s.getCount());
                left -= take; s.shrink(take);
                if (s.isEmpty()) i.discard(); else i.setItem(s);
            }
            if (!free) for (int i = 0; i < p.getInventory().getContainerSize() && left > 0; i++) {
                ItemStack s = p.getInventory().getItem(i);
                if (ItemStack.isSameItemSameComponents(s, n)) { int take = Math.min(left, s.getCount()); left -= take; s.shrink(take); }
            }
        }

        int back = 0;
        for (Change c : todo) {                                              // all of them first, so nothing falls off its neighbour
            level.setBlock(c.pos, c.before, Block.UPDATE_CLIENTS | (level.getBlockState(c.pos).hasBlockEntity() ? Block.UPDATE_KNOWN_SHAPE : Block.UPDATE_SKIP_ALL_SIDEEFFECTS));
            if (c.inside != null) {
                BlockEntity e = BlockEntity.loadStatic(c.pos, c.before, c.inside, level.registryAccess());
                if (e != null) level.setBlockEntity(e);
            }
            if (c.used) back++;
        }
        for (Change c : todo) {                                              // then let what's around them join up or let go
            c.before.updateNeighbourShapes(level, c.pos, Block.UPDATE_CLIENTS);
            level.updateNeighborsAt(c.pos, c.before.getBlock(), null);
        }
        while (back > 0) {
            ItemStack s = d.like.copyWithCount(Math.min(back, d.like.getMaxStackSize()));
            back -= s.getCount();
            if (!p.getInventory().add(s) && !s.isEmpty()) Block.popResource(level, p.blockPosition(), s);
        }
        int owed = 0;
        for (Change c : todo) owed += c.xp;
        if (owed > 0 && !free) {                                            // the xp too: orbs you haven't picked up yet first, then your own
            for (ExperienceOrb o : level.getEntitiesOfClass(ExperienceOrb.class, box.inflate(16), ExperienceOrb::isAlive)) if (o.getValue() <= owed) { owed -= o.getValue(); o.discard(); }
            p.giveExperiencePoints(-owed);
        }
        mine.pop();
        int skipped = d.changes.size() - todo.size();
        say(p, skipped > 0 ? ChatFormatting.YELLOW : ChatFormatting.GREEN, "Undone" + (skipped > 0 ? ", but " + skipped + (skipped == 1 ? " block had" : " blocks had") + " changed since" : ""));
    }

    private static final class Job {
        final ServerLevel level; final Go go; final BlockPos lo, hi; final InteractionHand hand; final ItemStack like;
        final int sx, sy, sz, total;
        int cut = -1, at, done, missing, needTool, couldnt, inWay, swapped;
        boolean toolLow;
        final BlockState[] before;                    // the whole box as it was, for undo
        final Map<BlockPos, Note> notes = new HashMap<>();

        /** What happened to one block. was is only set for ones outside the box, like a torch on the far side of the wall or the other half of a bed. */
        private static final class Note { BlockState was; final List<ItemStack> drops = new ArrayList<>(); CompoundTag inside; int xp; Block placed; }
        private Note note(BlockPos p) { return notes.computeIfAbsent(p.immutable(), k -> new Note()); }
        private boolean inBox(BlockPos p) { return p.getX() >= lo.getX() && p.getX() <= hi.getX() && p.getY() >= lo.getY() && p.getY() <= hi.getY() && p.getZ() >= lo.getZ() && p.getZ() <= hi.getZ(); }

        Job(ServerLevel level, Go go, BlockPos lo, BlockPos hi, InteractionHand hand, ItemStack like) {
            this.level = level; this.go = go; this.lo = lo; this.hi = hi; this.hand = hand; this.like = like;
            sx = hi.getX() - lo.getX() + 1; sy = hi.getY() - lo.getY() + 1; sz = hi.getZ() - lo.getZ() + 1; total = sx * sy * sz;
            before = new BlockState[total];
            for (int i = 0; i < total; i++) { BlockPos p = cell(i); if (level.isLoaded(p)) before[i] = level.getBlockState(p); }
        }

        /** Breaks a block, noting what it dropped and what was in it, and the same for anything next to it that came off with it. */
        private boolean smash(ServerPlayer p, BlockPos pos) {
            Map<BlockPos, BlockState> was = new HashMap<>();
            Map<BlockPos, CompoundTag> had = new HashMap<>();
            for (int i = -1; i < 6; i++) {
                BlockPos n = i < 0 ? pos : pos.relative(Direction.values()[i]);
                was.put(n, level.getBlockState(n));
                BlockEntity e = level.getBlockEntity(n);
                if (e != null) had.put(n, e.saveWithFullMetadata(level.registryAccess()));
            }
            catching = new ArrayList<>(); caughtXp = 0;
            try {
                if (!p.gameMode.destroyBlock(pos)) return false;
                for (var e : was.entrySet()) {
                    if (level.getBlockState(e.getKey()).is(e.getValue().getBlock())) continue;
                    Note n = note(e.getKey());
                    if (had.containsKey(e.getKey())) n.inside = had.get(e.getKey());
                    if (!inBox(e.getKey()) && n.was == null) n.was = e.getValue();
                }
                for (Drop d : catching) if (inBox(d.pos) || notes.containsKey(d.pos)) note(d.pos).drops.add(d.item);   // anything else isn't coming back, so you keep what it dropped
                note(pos).xp += caughtXp;
                return true;
            } finally { catching = null; }
        }

        void remember(ServerPlayer p) {
            List<Change> list = new ArrayList<>();
            int upTo = cut >= 0 ? cut : Math.min(at, total);
            for (int i = 0; i < total; i++) {
                BlockPos pos = cell(i);
                if (before[i] != null && (i < upTo || notes.containsKey(pos))) remember(list, pos, before[i], notes.get(pos));
            }
            notes.forEach((pos, n) -> { if (n.was != null) remember(list, pos, n.was, n); });
            if (list.isEmpty()) return;
            Deque<Done> mine = past.computeIfAbsent(p.getUUID(), k -> new ArrayDeque<>());
            mine.push(new Done(level, list, like));
            while (mine.size() > REMEMBER) mine.removeLast();
        }

        private void remember(List<Change> list, BlockPos pos, BlockState was, Note n) {
            if (!level.isLoaded(pos)) return;
            BlockState now = level.getBlockState(pos);
            boolean used = n != null && n.placed != null;
            if (used && !now.is(n.placed)) return;                           // it's gone already, like sand that's fallen, so there's nothing to give back
            if (now == was && !used && (n == null || n.drops.isEmpty())) return;
            list.add(new Change(pos, was, now, n == null ? List.of() : n.drops, n == null ? 0 : n.xp, used, n == null ? null : n.inside, extra(level, pos)));
        }

        /** Building goes from the bottom up so things have something to stand on; breaking goes from the top down so sand doesn't fall in. */
        BlockPos cell(int i) {
            int y = i / (sx * sz), r = i % (sx * sz);
            return new BlockPos(lo.getX() + r % sx, go.breaking ? hi.getY() - y : lo.getY() + y, lo.getZ() + r / sx);
        }

        boolean tick(ServerPlayer p) {
            int acted = 0, limit = go.breaking ? BREAK_PER_TICK : PLACE_PER_TICK;
            for (int looked = 0; at < total && acted < limit && looked < LOOK_PER_TICK; looked++) {
                BlockPos pos = cell(at++);
                if (go.hollow && inside(pos, lo, hi)) continue;
                if (!level.isLoaded(pos) || level.isOutsideBuildHeight(pos) || !p.mayInteract(level, pos)) continue;
                if (go.breaking ? breakOne(p, pos, acted) : placeOne(p, pos, acted)) { acted++; done++; }
                if (toolLow) { cut = at; at = total; }
            }
            if (at < total) return false;
            report(p);
            return true;
        }

        private boolean placeOne(ServerPlayer p, BlockPos pos, int acted) {
            BlockState old = level.getBlockState(pos);
            Block block = ((BlockItem) like.getItem()).getBlock();
            boolean blocked = !old.canBeReplaced();
            if (blocked && old.is(block)) return false;                             // it's that block already
            if (blocked && !(go.replace && canSwap(p, level, pos, old))) { inWay++; return false; }
            ItemStack from = find(p);
            if (from.isEmpty()) { missing++; return false; }
            if (blocked) {
                if (!block.defaultBlockState().canSurvive(level, pos)) { couldnt++; return false; }   // don't break it for nothing
                if (!swapOut(p, pos, old)) { inWay++; return false; }
                swapped++;
            }
            BlockHitResult hit = new BlockHitResult(new Vec3(pos.getX() + go.hx, pos.getY() + go.hy, pos.getZ() + go.hz), go.face, pos, false);
            int before = from.getCount();
            Map<BlockPos, BlockState> beside = new HashMap<>();                       // beds and doors take up a second space, maybe outside the box
            for (Direction d : Direction.values()) { BlockPos n = pos.relative(d); if (!inBox(n)) beside.put(n, level.getBlockState(n)); }
            boolean ok = looking(p, go.yaw, go.pitch, () -> ((BlockItem) from.getItem()).place(new BlockPlaceContext(p, hand, from, hit)).consumesAction());
            if (p.hasInfiniteMaterials() && from.getCount() != before) from.setCount(before);
            if (!ok) { couldnt++; return false; }
            if (!p.hasInfiniteMaterials()) note(pos).placed = level.getBlockState(pos).getBlock();
            for (var e : beside.entrySet()) if (!level.getBlockState(e.getKey()).is(e.getValue().getBlock())) note(e.getKey()).was = e.getValue();
            if (acted == 0) {                                                       // the game leaves out your own sounds, so send you one
                BlockState now = level.getBlockState(pos);
                var set = now.getSounds(level);
                set.placeSound().ifPresent(s -> p.connection.send(new ClientboundSoundPacket(s, SoundSource.BLOCKS, pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5,
                    (set.volume() + 1) / 2, set.pitch() * .8f, level.getRandom().nextLong())));
            }
            return true;
        }

        /** Breaks the old block the normal way, so it drops and wears the tool. The tool's only in your hand for that moment. */
        private boolean swapOut(ServerPlayer p, BlockPos pos, BlockState old) {
            ItemStack held = p.getMainHandItem(), tool = tool(p, old);
            if (tool == held) return smash(p, pos);
            var inv = p.getInventory();
            int hand = inv.getSelectedSlot(), slot = -1;
            for (int i = 0; i < inv.getNonEquipmentItems().size(); i++) if (inv.getNonEquipmentItems().get(i) == tool) slot = i;
            if (slot < 0) return false;
            inv.setItem(hand, tool); inv.setItem(slot, held);
            try { return smash(p, pos); }
            finally { ItemStack after = inv.getItem(hand); inv.setItem(hand, held); inv.setItem(slot, after); }
        }

        /** The next stack to use. In creative it's always the one in your hand. In survival your hand is used last, so you're left holding the block. */
        private ItemStack find(ServerPlayer p) {
            if (p.hasInfiniteMaterials()) {
                ItemStack held = p.getItemInHand(hand);
                return ItemStack.isSameItemSameComponents(held, like) ? held : like;
            }
            ItemStack held = p.getItemInHand(hand);
            for (ItemStack s : p.getInventory().getNonEquipmentItems())
                if (s != held && !s.isEmpty() && ItemStack.isSameItemSameComponents(s, like)) return s;
            return ItemStack.isSameItemSameComponents(held, like) ? held : ItemStack.EMPTY;
        }

        private boolean breakOne(ServerPlayer p, BlockPos pos, int acted) {
            BlockState s = level.getBlockState(pos);
            if (s.isAir() || s.liquid()) return false;
            if (!p.hasInfiniteMaterials()) {
                if (s.getDestroySpeed(level, pos) < 0) return false;                // bedrock and the like
                if (!p.hasCorrectToolForDrops(s)) { needTool++; return false; }     // it would drop nothing, so leave it
                ItemStack tool = p.getMainHandItem();
                if (tool.isDamageableItem() && tool.getMaxDamage() - tool.getDamageValue() <= 2 && s.getDestroySpeed(level, pos) > 0) { toolLow = true; return false; }
            }
            if (!smash(p, pos)) return false;
            if (acted < 6) p.connection.send(new ClientboundLevelEventPacket(2001, pos, Block.getId(s), false));   // crumbs and the noise
            return true;
        }

        private void say(ServerPlayer p, ChatFormatting colour, String s) {
            var m = Component.literal(s);
            if (done > 0) m.append("  |  ").append(Component.keybind("key.quickbuild.undo")).append(" to undo");
            p.sendOverlayMessage(m.withStyle(colour));
        }

        private void report(ServerPlayer p) {
            String what = (go.breaking ? "Broke " : "Placed ") + done;
            if (go.breaking) {
                if (toolLow) say(p, ChatFormatting.YELLOW, what + ". Stopped so your tool doesn't break");
                else if (needTool > 0) say(p, ChatFormatting.YELLOW, what + ". " + needTool + " need a better tool");
                else if (done == 0) say(p, ChatFormatting.YELLOW, "Nothing to break there");
                else say(p, ChatFormatting.GREEN, what);
            } else {
                if (swapped > 0) what += " (" + swapped + " replaced)";
                if (missing > 0) say(p, ChatFormatting.YELLOW, what + ". You need " + missing + " more");
                else if (inWay > 0) say(p, ChatFormatting.YELLOW, what + ". " + inWay + (inWay == 1 ? " block was" : " blocks were") + " in the way");
                else if (couldnt > 0) say(p, ChatFormatting.YELLOW, what + ". " + couldnt + " wouldn't fit");
                else if (done == 0) say(p, ChatFormatting.YELLOW, "It's already full");
                else say(p, ChatFormatting.GREEN, what);
            }
        }
    }
}
