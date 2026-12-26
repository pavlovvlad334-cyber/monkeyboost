package com.monkeyboost;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;

/**
 * Extra behaviour for monkeys of "Monkeys and Others".
 * Works only through vanilla classes, no code of the original mod is used.
 */
public final class MonkeyBrain {
    // ===== settings =====
    private static final boolean MINING_ENABLED = true;   // ore
    private static final boolean WOOD_ENABLED = true;     // logs of natural trees
    private static final boolean CHESTS_ENABLED = true;   // only unopened loot chests (dungeons, mineshafts, ...)
    private static final int RX = 16;                     // search radius horizontally
    private static final int RY = 8;                      // search radius vertically
    private static final int FORTUNE_LEVEL = 3;           // ore drops as with Fortune III
    private static final int DELIVER_AT_ITEMS = 20;       // bring loot to the player after this many items
    private static final int LOGS_PER_TRIP = 6;           // logs per wood trip
    private static final int WOOD_PAUSE_TICKS = 2400;     // pause between wood trips (2 minutes)
    private static final int CHEST_STACKS = 4;            // stacks taken from one chest

    private static final Map<EntityType<?>, Boolean> IS_MONKEY = new HashMap<>();
    private static final Map<PathfinderMob, Brain> BRAINS = new WeakHashMap<>();

    private enum Mode { IDLE, PERCH_MOVE, PERCH_REST, BANANA, JOB_MOVE, JOB_WORK, DELIVER }

    private enum JobType { ORE, WOOD, CHEST }

    private record Job(JobType type, BlockPos pos, BlockPos stand) {
    }

    private static final class Brain {
        Mode mode = Mode.IDLE;
        int cooldown = 40;
        int timer = 0;
        int leapCooldown = 0;
        int scanPause = 0;
        int woodPause = 0;
        int logsThisTrip = 0;
        Vec3 perch;
        ItemEntity banana;
        JobType jobType;
        BlockPos jobPos;
        BlockPos standPos;
        final List<ItemStack> carried = new ArrayList<>();
        final Set<Long> bad = new HashSet<>();
    }

    private MonkeyBrain() {
    }

    // ---------- helpers ----------

    private static boolean isMonkey(Entity e) {
        return IS_MONKEY.computeIfAbsent(e.getType(), type -> {
            ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            return id.getNamespace().equals("monkeysandothers")
                    && (id.getPath().equals("monkey") || id.getPath().equals("alpha_monkey"));
        });
    }

    private static boolean isBanana(ItemStack stack) {
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id.getNamespace().equals("monkeysandothers") && id.getPath().equals("banana");
    }

    private static boolean isOre(BlockState s) {
        return s.is(BlockTags.COAL_ORES) || s.is(BlockTags.IRON_ORES) || s.is(BlockTags.COPPER_ORES)
                || s.is(BlockTags.GOLD_ORES) || s.is(BlockTags.LAPIS_ORES) || s.is(BlockTags.REDSTONE_ORES)
                || s.is(BlockTags.DIAMOND_ORES) || s.is(BlockTags.EMERALD_ORES);
    }

    private static boolean chestHasLoot(Level level, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        return be instanceof RandomizableContainerBlockEntity rc && rc.getLootTable() != null;
    }

    /** A log that is the top of a natural tree (leaves nearby), so player builds are left alone. */
    private static boolean isChoppableLog(Level level, BlockPos pos) {
        if (!level.getBlockState(pos).is(BlockTags.LOGS) || level.getBlockState(pos.above()).is(BlockTags.LOGS)) {
            return false;
        }
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (level.getBlockState(pos.offset(dx, dy, dz)).is(BlockTags.LEAVES)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean jobValid(Level level, JobType type, BlockPos pos) {
        return switch (type) {
            case ORE -> isOre(level.getBlockState(pos));
            case WOOD -> isChoppableLog(level, pos);
            case CHEST -> level.getBlockState(pos).is(Blocks.CHEST) && chestHasLoot(level, pos);
        };
    }

    private static BlockPos standFor(Level level, BlockPos p) {
        Direction[] order = { Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST,
                Direction.DOWN, Direction.UP };
        for (Direction d : order) {
            BlockPos n = p.relative(d);
            if (level.getBlockState(n).isAir()) {
                return n;
            }
        }
        return null;
    }

    private static int countItems(List<ItemStack> list) {
        int n = 0;
        for (ItemStack s : list) {
            n += s.getCount();
        }
        return n;
    }

    private static ItemStack fortunePick(ServerLevel level) {
        ItemStack pick = new ItemStack(Items.DIAMOND_PICKAXE);
        Holder<Enchantment> fortune = level.registryAccess()
                .lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.FORTUNE);
        pick.enchant(fortune, FORTUNE_LEVEL);
        return pick;
    }

    // ---------- main tick ----------

    public static void onEntityTick(EntityTickEvent.Post event) {
        Entity entity = event.getEntity();
        if (!(entity instanceof PathfinderMob mob)) {
            return;
        }
        if (mob.level().isClientSide() || !mob.isAlive() || !isMonkey(mob)) {
            return;
        }
        // monkeys bound to a place (camp captives, temple monkeys) keep the original behaviour
        if (mob.hasRestriction()) {
            return;
        }

        ServerLevel level = (ServerLevel) mob.level();
        Brain b = BRAINS.computeIfAbsent(mob, m -> new Brain());

        mob.resetFallDistance();
        climb(mob);

        boolean scared = mob.isInWaterOrBubble() || mob.isPassenger() || mob.isOnFire()
                || mob.getTarget() != null
                || (mob.getLastHurtByMob() != null && mob.tickCount - mob.getLastHurtByMobTimestamp() < 200);
        if (scared) {
            if (b.mode != Mode.IDLE) {
                dropCarried(mob, b);
                b.logsThisTrip = 0;
            }
            b.mode = Mode.IDLE;
            b.cooldown = 60;
            return;
        }

        if (b.leapCooldown > 0) {
            b.leapCooldown--;
        }
        if (b.woodPause > 0) {
            b.woodPause--;
        }

        switch (b.mode) {
            case IDLE -> think(level, mob, b);
            case PERCH_MOVE -> tickPerchMove(mob, b);
            case PERCH_REST -> tickPerchRest(mob, b);
            case BANANA -> tickBanana(level, mob, b);
            case JOB_MOVE -> tickJobMove(level, mob, b);
            case JOB_WORK -> tickJobWork(level, mob, b);
            case DELIVER -> tickDeliver(level, mob, b);
        }
    }

    /** Whatever a monkey carries is not lost when it dies. */
    public static void onDrops(LivingDropsEvent event) {
        if (!(event.getEntity() instanceof PathfinderMob mob)) {
            return;
        }
        Brain b = BRAINS.get(mob);
        if (b == null || b.carried.isEmpty()) {
            return;
        }
        for (ItemStack stack : b.carried) {
            event.getDrops().add(new ItemEntity(mob.level(), mob.getX(), mob.getY(), mob.getZ(), stack));
        }
        b.carried.clear();
    }

    /** Monkeys climb trunks and leaves when they push against them. */
    private static void climb(PathfinderMob mob) {
        if (!mob.horizontalCollision) {
            return;
        }
        Level level = mob.level();
        BlockPos pos = mob.blockPosition();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockState s = level.getBlockState(pos.relative(dir));
            if (s.is(BlockTags.LOGS) || s.is(BlockTags.LEAVES)) {
                Vec3 m = mob.getDeltaMovement();
                if (m.y < 0.2) {
                    mob.setDeltaMovement(m.x, 0.2, m.z);
                }
                mob.resetFallDistance();
                return;
            }
        }
    }

    // ---------- decision ----------

    private static void think(ServerLevel level, PathfinderMob mob, Brain b) {
        if (b.cooldown > 0) {
            b.cooldown--;
            return;
        }
        RandomSource r = mob.getRandom();
        b.cooldown = 20;

        ItemEntity banana = findBanana(level, mob);
        if (banana != null) {
            b.banana = banana;
            b.mode = Mode.BANANA;
            b.timer = 0;
            return;
        }

        if (!mob.isBaby()) {
            boolean underground = !level.canSeeSky(mob.blockPosition()) && mob.getY() < 55;
            boolean wantWood = WOOD_ENABLED && !underground && b.woodPause <= 0
                    && (b.logsThisTrip > 0 || r.nextInt(4) == 0);

            if (b.scanPause > 0) {
                b.scanPause--;
            } else {
                Job job = findJob(level, mob, b, wantWood);
                if (job != null) {
                    b.jobType = job.type();
                    b.jobPos = job.pos();
                    b.standPos = job.stand();
                    b.mode = Mode.JOB_MOVE;
                    b.timer = 0;
                    b.cooldown = 0;
                    return;
                }
                b.scanPause = 2;
            }

            if (!b.carried.isEmpty()) {
                b.mode = Mode.DELIVER;
                b.timer = 0;
                return;
            }
        }

        if (r.nextInt(3) == 0) {
            Vec3 perch = findPerch(level, mob);
            if (perch != null) {
                b.perch = perch;
                b.mode = Mode.PERCH_MOVE;
                b.timer = 0;
                return;
            }
        }
        b.cooldown = 30 + r.nextInt(60);
    }

    // ---------- moving ----------

    private static void approach(PathfinderMob mob, Brain b, Vec3 t, int timer) {
        mob.getLookControl().setLookAt(t.x, t.y, t.z);
        double dy = t.y - mob.getY();
        double dx = t.x - mob.getX();
        double dz = t.z - mob.getZ();
        double hd = Math.sqrt(dx * dx + dz * dz);

        if (timer % 10 == 1) {
            boolean path = mob.getNavigation().moveTo(t.x, t.y, t.z, 1.35);
            if (!path) {
                mob.getMoveControl().setWantedPosition(t.x, t.y, t.z, 1.25);
            }
        }
        if (mob.onGround() && b.leapCooldown <= 0 && hd < 7.5
                && (mob.getNavigation().isDone() || dy > 1.0)) {
            leap(mob, t);
            b.leapCooldown = 25;
        }
    }

    private static void leap(PathfinderMob mob, Vec3 t) {
        Vec3 d = t.subtract(mob.position());
        double hd = Math.sqrt(d.x * d.x + d.z * d.z);
        if (hd < 0.4 && d.y < 0.5) {
            return;
        }
        double h = Math.max(d.y, 0.0) + 0.9;
        double vy = Math.sqrt(2.0 * 0.08 * h) + 0.12;
        double apex = vy * vy / (2.0 * 0.08);
        double flight = vy / 0.08 + Math.sqrt(2.0 * Math.max(apex - d.y, 0.1) / 0.08);
        double reach = (1.0 - Math.pow(0.91, flight)) / 0.09;
        double speed = Math.min(hd / reach, 0.85);
        double nx = hd > 0.001 ? d.x / hd : 0.0;
        double nz = hd > 0.001 ? d.z / hd : 0.0;
        mob.getNavigation().stop();
        mob.setDeltaMovement(nx * speed, vy, nz * speed);
        mob.playSound(SoundEvents.RABBIT_JUMP, 0.8F, 1.3F);
    }

    // ---------- trees (perching) ----------

    private static Vec3 findPerch(ServerLevel level, PathfinderMob mob) {
        RandomSource r = mob.getRandom();
        BlockPos base = mob.blockPosition();
        for (int i = 0; i < 30; i++) {
            BlockPos p = base.offset(r.nextInt(17) - 8, r.nextInt(9) - 2, r.nextInt(17) - 8);
            if (p.getY() < base.getY() - 1) {
                continue;
            }
            BlockState s = level.getBlockState(p);
            if (!(s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS))) {
                continue;
            }
            if (!level.getBlockState(p.above()).isAir() || !level.getBlockState(p.above(2)).isAir()) {
                continue;
            }
            return Vec3.atBottomCenterOf(p.above());
        }
        return null;
    }

    private static void tickPerchMove(PathfinderMob mob, Brain b) {
        b.timer++;
        if (b.perch == null || b.timer > 240) {
            b.mode = Mode.IDLE;
            b.cooldown = 40;
            return;
        }
        if (mob.distanceToSqr(b.perch) < 2.0) {
            mob.getNavigation().stop();
            b.mode = Mode.PERCH_REST;
            b.timer = 80 + mob.getRandom().nextInt(120);
            return;
        }
        approach(mob, b, b.perch, b.timer);
    }

    private static void tickPerchRest(PathfinderMob mob, Brain b) {
        b.timer--;
        mob.getNavigation().stop();
        if (b.timer <= 0) {
            b.mode = Mode.IDLE;
            b.cooldown = 20 + mob.getRandom().nextInt(40);
        }
    }

    // ---------- bananas ----------

    private static ItemEntity findBanana(ServerLevel level, PathfinderMob mob) {
        AABB box = mob.getBoundingBox().inflate(12.0, 6.0, 12.0);
        List<ItemEntity> items = level.getEntitiesOfClass(ItemEntity.class, box,
                ie -> ie.isAlive() && isBanana(ie.getItem()));
        ItemEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (ItemEntity ie : items) {
            double d = mob.distanceToSqr(ie);
            if (d < bestDist) {
                bestDist = d;
                best = ie;
            }
        }
        return best;
    }

    private static void tickBanana(ServerLevel level, PathfinderMob mob, Brain b) {
        b.timer++;
        ItemEntity item = b.banana;
        if (item == null || !item.isAlive() || b.timer > 300) {
            b.mode = Mode.IDLE;
            b.cooldown = 20;
            return;
        }
        if (mob.distanceToSqr(item) < 2.25) {
            ItemStack stack = item.getItem();
            stack.shrink(1);
            if (stack.isEmpty()) {
                item.discard();
            }
            mob.heal(4.0F);
            mob.playSound(SoundEvents.GENERIC_EAT, 1.0F, 1.2F);
            level.sendParticles(ParticleTypes.HEART, mob.getX(), mob.getEyeY(), mob.getZ(), 3, 0.3, 0.3, 0.3, 0.02);
            b.mode = Mode.IDLE;
            b.cooldown = 40;
            return;
        }
        if (b.timer % 10 == 1) {
            mob.getNavigation().moveTo(item, 1.35);
        }
    }

    // ---------- jobs: ore, logs, loot chests ----------

    private static Job findJob(ServerLevel level, PathfinderMob mob, Brain b, boolean wantWood) {
        BlockPos base = mob.blockPosition();
        Job best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.betweenClosed(base.offset(-RX, -RY, -RX), base.offset(RX, RY, RX))) {
            BlockState s = level.getBlockState(p);
            if (s.isAir()) {
                continue;
            }
            JobType type = null;
            if (MINING_ENABLED && isOre(s)) {
                type = JobType.ORE;
            } else if (CHESTS_ENABLED && s.is(Blocks.CHEST) && chestHasLoot(level, p)) {
                type = JobType.CHEST;
            } else if (wantWood && s.is(BlockTags.LOGS)) {
                type = JobType.WOOD;
            }
            if (type == null) {
                continue;
            }
            double d = base.distSqr(p);
            if (d >= bestD || b.bad.contains(p.asLong())) {
                continue;
            }
            if (type == JobType.WOOD && !isChoppableLog(level, p)) {
                continue;
            }
            BlockPos stand = standFor(level, p);
            if (stand == null) {
                continue;
            }
            best = new Job(type, p.immutable(), stand);
            bestD = d;
        }
        return best;
    }

    private static void tickJobMove(ServerLevel level, PathfinderMob mob, Brain b) {
        b.timer++;
        if (b.jobPos == null || b.jobType == null || !jobValid(level, b.jobType, b.jobPos)) {
            b.mode = Mode.IDLE;
            b.cooldown = 0;
            return;
        }
        Vec3 center = Vec3.atCenterOf(b.jobPos);
        double reach = b.jobType == JobType.CHEST ? 9.0 : 6.25;
        if (mob.distanceToSqr(center) <= reach) {
            mob.getNavigation().stop();
            b.mode = Mode.JOB_WORK;
            b.timer = 0;
            return;
        }
        if (b.timer > 300) {
            b.bad.add(b.jobPos.asLong());
            b.mode = Mode.IDLE;
            b.cooldown = 0;
            return;
        }
        approach(mob, b, Vec3.atBottomCenterOf(b.standPos), b.timer);
    }

    private static void tickJobWork(ServerLevel level, PathfinderMob mob, Brain b) {
        b.timer++;
        if (b.jobPos == null || b.jobType == null || !jobValid(level, b.jobType, b.jobPos)) {
            b.mode = Mode.IDLE;
            b.cooldown = 0;
            return;
        }
        Vec3 center = Vec3.atCenterOf(b.jobPos);
        mob.getNavigation().stop();
        mob.getLookControl().setLookAt(center.x, center.y, center.z);
        if (b.timer % 6 == 0) {
            mob.swing(InteractionHand.MAIN_HAND);
            mob.playSound(b.jobType == JobType.ORE ? SoundEvents.STONE_HIT : SoundEvents.WOOD_HIT, 0.8F, 1.0F);
        }
        int need = switch (b.jobType) {
            case ORE -> 20;
            case WOOD -> 25;
            case CHEST -> 30;
        };
        if (b.timer < need) {
            return;
        }
        if (mob.distanceToSqr(center) > 12.0) {
            b.mode = Mode.JOB_MOVE;
            b.timer = 0;
            return;
        }

        BlockPos pos = b.jobPos;
        switch (b.jobType) {
            case ORE -> {
                BlockState st = level.getBlockState(pos);
                List<ItemStack> drops = Block.getDrops(st, level, pos, level.getBlockEntity(pos), mob, fortunePick(level));
                level.destroyBlock(pos, false, mob);
                b.carried.addAll(drops);
            }
            case WOOD -> {
                BlockState st = level.getBlockState(pos);
                List<ItemStack> drops = Block.getDrops(st, level, pos, null, mob, ItemStack.EMPTY);
                level.destroyBlock(pos, false, mob);
                b.carried.addAll(drops);
                b.logsThisTrip++;
            }
            case CHEST -> openChest(level, mob, b, pos);
        }

        boolean enough = countItems(b.carried) >= DELIVER_AT_ITEMS
                || (b.jobType == JobType.WOOD && b.logsThisTrip >= LOGS_PER_TRIP);
        if (enough) {
            b.mode = Mode.DELIVER;
            b.timer = 0;
        } else {
            b.mode = Mode.IDLE;
            b.cooldown = 0;
            b.scanPause = 0;
        }
    }

    private static void openChest(ServerLevel level, PathfinderMob mob, Brain b, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof RandomizableContainerBlockEntity rc) || rc.getLootTable() == null) {
            return;
        }
        rc.unpackLootTable(null);
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < rc.getContainerSize(); i++) {
            if (!rc.getItem(i).isEmpty()) {
                slots.add(i);
            }
        }
        RandomSource r = mob.getRandom();
        for (int k = 0; k < CHEST_STACKS && !slots.isEmpty(); k++) {
            int slot = slots.remove(r.nextInt(slots.size()));
            ItemStack taken = rc.removeItem(slot, rc.getItem(slot).getCount());
            if (!taken.isEmpty()) {
                b.carried.add(taken);
            }
        }
        rc.setChanged();
        level.playSound(null, pos, SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.7F, 1.0F);
        level.sendParticles(ParticleTypes.HAPPY_VILLAGER, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, 6, 0.3, 0.3, 0.3, 0.02);
    }

    // ---------- bring loot to the player ----------

    private static void tickDeliver(ServerLevel level, PathfinderMob mob, Brain b) {
        b.timer++;
        if (b.carried.isEmpty()) {
            finishDeliver(b);
            return;
        }
        Player player = level.getNearestPlayer(mob, 64.0);
        if (player == null || player.isSpectator() || b.timer > 900) {
            dropCarried(mob, b);
            finishDeliver(b);
            b.cooldown = 60;
            return;
        }
        if (mob.distanceToSqr(player) < 9.0) {
            Vec3 dir = player.position().subtract(mob.position()).normalize().scale(0.25);
            for (ItemStack stack : b.carried) {
                ItemEntity ie = mob.spawnAtLocation(stack);
                if (ie != null) {
                    ie.setDeltaMovement(dir.x, 0.2, dir.z);
                }
            }
            b.carried.clear();
            level.sendParticles(ParticleTypes.HAPPY_VILLAGER, mob.getX(), mob.getEyeY(), mob.getZ(), 5, 0.3, 0.3, 0.3, 0.02);
            mob.playSound(SoundEvents.ITEM_PICKUP, 0.8F, 1.0F);
            finishDeliver(b);
            b.cooldown = 60;
            return;
        }
        if (b.timer % 10 == 1) {
            mob.getNavigation().moveTo(player, 1.35);
        }
    }

    private static void finishDeliver(Brain b) {
        if (b.logsThisTrip > 0) {
            b.woodPause = WOOD_PAUSE_TICKS;
            b.logsThisTrip = 0;
        }
        b.bad.clear();
        b.scanPause = 0;
        b.mode = Mode.IDLE;
    }

    private static void dropCarried(PathfinderMob mob, Brain b) {
        for (ItemStack stack : b.carried) {
            mob.spawnAtLocation(stack);
        }
        b.carried.clear();
    }
}
