package com.monkeyboost;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.tick.EntityTickEvent;

/**
 * Extra behaviour for monkeys of "Monkeys and Others".
 * Works only through vanilla classes, no code of the original mod is used.
 */
public final class MonkeyBrain {
    /** Set to false if you do not want monkeys to remove ore blocks. */
    private static final boolean MINING_ENABLED = true;

    private static final Map<EntityType<?>, Boolean> IS_MONKEY = new HashMap<>();
    private static final Map<PathfinderMob, Brain> BRAINS = new WeakHashMap<>();

    private enum Mode { IDLE, PERCH_MOVE, PERCH_REST, BANANA, ORE_MOVE, DELIVER }

    private static final class Brain {
        Mode mode = Mode.IDLE;
        int cooldown = 40;
        int timer = 0;
        int leapCooldown = 0;
        Vec3 perch;
        ItemEntity banana;
        BlockPos orePos;
        BlockPos standPos;
        final List<ItemStack> carried = new ArrayList<>();
    }

    private MonkeyBrain() {
    }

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
            }
            b.mode = Mode.IDLE;
            b.cooldown = 60;
            return;
        }

        if (b.leapCooldown > 0) {
            b.leapCooldown--;
        }

        switch (b.mode) {
            case IDLE -> think(level, mob, b);
            case PERCH_MOVE -> tickPerchMove(mob, b);
            case PERCH_REST -> tickPerchRest(mob, b);
            case BANANA -> tickBanana(level, mob, b);
            case ORE_MOVE -> tickOre(level, mob, b);
            case DELIVER -> tickDeliver(level, mob, b);
        }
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

    private static void think(ServerLevel level, PathfinderMob mob, Brain b) {
        if (b.cooldown > 0) {
            b.cooldown--;
            return;
        }
        b.cooldown = 20;
        RandomSource r = mob.getRandom();

        ItemEntity banana = findBanana(level, mob);
        if (banana != null) {
            b.banana = banana;
            b.mode = Mode.BANANA;
            b.timer = 0;
            return;
        }

        boolean underground = !level.canSeeSky(mob.blockPosition()) && mob.getY() < 55;
        if (MINING_ENABLED && underground && !mob.isBaby() && r.nextInt(4) == 0) {
            BlockPos[] found = findOre(level, mob);
            if (found != null) {
                b.orePos = found[0];
                b.standPos = found[1];
                b.mode = Mode.ORE_MOVE;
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

    // ---------- trees ----------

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
        Vec3 t = b.perch;
        if (mob.distanceToSqr(t) < 2.0) {
            mob.getNavigation().stop();
            b.mode = Mode.PERCH_REST;
            b.timer = 80 + mob.getRandom().nextInt(120);
            return;
        }
        mob.getLookControl().setLookAt(t.x, t.y, t.z);

        double dy = t.y - mob.getY();
        double dx = t.x - mob.getX();
        double dz = t.z - mob.getZ();
        double hd = Math.sqrt(dx * dx + dz * dz);

        if (b.timer % 10 == 1) {
            boolean path = mob.getNavigation().moveTo(t.x, t.y, t.z, 1.3);
            if (!path) {
                mob.getMoveControl().setWantedPosition(t.x, t.y, t.z, 1.2);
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
            mob.getNavigation().moveTo(item, 1.3);
        }
    }

    // ---------- ore in caves ----------

    private static BlockPos[] findOre(ServerLevel level, PathfinderMob mob) {
        RandomSource r = mob.getRandom();
        BlockPos base = mob.blockPosition();
        for (int i = 0; i < 50; i++) {
            BlockPos p = base.offset(r.nextInt(15) - 7, r.nextInt(9) - 4, r.nextInt(15) - 7);
            if (!isOre(level.getBlockState(p))) {
                continue;
            }
            for (Direction d : Direction.values()) {
                BlockPos n = p.relative(d);
                if (level.getBlockState(n).isAir()) {
                    return new BlockPos[] { p, n };
                }
            }
        }
        return null;
    }

    private static void tickOre(ServerLevel level, PathfinderMob mob, Brain b) {
        b.timer++;
        if (b.orePos == null || b.timer > 400 || !isOre(level.getBlockState(b.orePos))) {
            b.mode = Mode.IDLE;
            b.cooldown = 40;
            return;
        }
        Vec3 oreCenter = Vec3.atCenterOf(b.orePos);
        if (mob.distanceToSqr(oreCenter) > 6.25) {
            if (b.timer % 10 == 1) {
                mob.getNavigation().moveTo(b.standPos.getX() + 0.5, b.standPos.getY(), b.standPos.getZ() + 0.5, 1.2);
            }
            return;
        }
        mob.getNavigation().stop();
        mob.getLookControl().setLookAt(oreCenter.x, oreCenter.y, oreCenter.z);
        if (b.timer % 8 == 0) {
            mob.swing(InteractionHand.MAIN_HAND);
            mob.playSound(SoundEvents.STONE_HIT, 0.8F, 1.0F);
        }
        int digTicks = 40;
        if (mob.distanceToSqr(oreCenter) <= 6.25 && b.timer >= digTicks && b.timer % 8 == 0) {
            BlockState st = level.getBlockState(b.orePos);
            List<ItemStack> drops = Block.getDrops(st, level, b.orePos, level.getBlockEntity(b.orePos), mob, ItemStack.EMPTY);
            level.destroyBlock(b.orePos, false, mob);
            b.carried.addAll(drops);
            b.mode = Mode.DELIVER;
            b.timer = 0;
        }
    }

    private static void tickDeliver(ServerLevel level, PathfinderMob mob, Brain b) {
        b.timer++;
        if (b.carried.isEmpty()) {
            b.mode = Mode.IDLE;
            b.cooldown = 40;
            return;
        }
        Player player = level.getNearestPlayer(mob, 48.0);
        if (player == null || player.isSpectator() || b.timer > 600) {
            dropCarried(mob, b);
            b.mode = Mode.IDLE;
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
            b.mode = Mode.IDLE;
            b.cooldown = 100;
            return;
        }
        if (b.timer % 10 == 1) {
            mob.getNavigation().moveTo(player, 1.25);
        }
    }

    private static void dropCarried(PathfinderMob mob, Brain b) {
        for (ItemStack stack : b.carried) {
            mob.spawnAtLocation(stack);
        }
        b.carried.clear();
    }
}
