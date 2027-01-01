package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.combat.CombatGate;
import com.synsenetwork.vanadium.combat.CombatProgress;
import com.synsenetwork.vanadium.combat.CombatTurns;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.EntityMotion;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players hit cows over TCP: one alone, both the same one at once, and both one that only bears one more
 * hit. A cow is healed, killed or moved away between the click and the blow, and a weapon is taken. Each time health,
 * weapon, statistics and deaths agree with hits that happened once or not at all. At last one player's turn is held on
 * its worker while the other's blow lands.
 *
 * <p>Clicks arrive before the level's tick and blows land during it, so what {@link #interference} does at the start of
 * the level's tick always comes between the two, however fast the worker is. Whether two clicks arrive together, or a
 * worker answers in time, is not for the checks to say. Every try has to end well, and is repeated up to
 * {@value #MAX_TRIES} times until one was about it.
 */
final class CombatChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. Both players reach the first cow, and only the rival the second. */
    private static final Vec3 MINER = new Vec3(44.5, 0, 50.5);
    private static final Vec3 RIVAL = new Vec3(48.5, 0, 50.5);
    private static final Vec3 COW = new Vec3(46.5, 0, 50.5);
    private static final Vec3 OTHER_COW = new Vec3(50.5, 0, 50.5);
    private static final Vec3 OUT_OF_REACH = new Vec3(46.5, 0, 62.5);

    /** Sweeps nobody, unlike a sword, so that every blow is on the cow that was clicked. */
    private static final Item WEAPON = Items.IRON_PICKAXE;

    /** A cow bears one hit but not two, and with the low health not even one. */
    private static final float HEALTH = 8.0F;
    private static final float LOW_HEALTH = 2.0F;
    private static final float HEALED = 10.0F;

    /** Long enough for a cow on the ground to have turns of its own, in its ticks. */
    private static final int SETTLED_TICKS = 20;

    /** How far a cow with behaviour may walk before another takes its place, in blocks. Well within reach. */
    private static final double MAX_STROLL = 1.5;

    /** Around the cows, for what a dead one drops. In blocks. */
    private static final double DROP_DISTANCE = 8.0;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;
    private static final float SAME_HEALTH = 1.0E-4F;

    /** Statistics count damage in tenths. */
    private static final float DAMAGE_SCALE = 10.0F;

    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_combat_checks", "release");

    /** How far a try is. */
    private enum Stage {
        /** The cow or a weapon isn't ready yet. */
        PREPARING,
        /** The players have clicked. */
        STRIKING,
        /** All strikes have ended, and the clients haven't heard of the blow yet. */
        HEARING
    }

    /** Holds the first blow that a turn works out for one attacker, and lets all others pass. */
    private static final class HeldBlow implements CombatGate {
        private final UUID attacker;
        private final AtomicReference<@Nullable Thread> held = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldBlow(UUID attacker) {
            this.attacker = attacker;
        }

        @Override
        public void decided(UUID attacker, UUID target) {
            if (!attacker.equals(this.attacker) || !this.held.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held blow was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held blow was interrupted", e);
            }
        }
    }

    /**
     * A connected player, and what to give back at the end.
     *
     * @param items copies of all slots
     */
    private record Fighter(TestClient client, ServerPlayer player, Vec3 home, List<ItemStack> items) {
        static Fighter of(MinecraftServer server, TestClient client) {
            int id = client.view().player();
            ServerPlayer player = server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            List<ItemStack> items = new ArrayList<>();
            for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
                items.add(player.getInventory().getItem(i).copy());
            }
            return new Fighter(client, player, player.position(), items);
        }

        void restoreItems() {
            for (int i = 0; i < this.items.size(); i++) {
                this.player.getInventory().setItem(i, this.items.get(i));
            }
        }

        void goTo(Vec3 spot) {
            check(this.player.teleportTo(this.player.level(), spot.x, spot.y, spot.z, Set.of(),
                    this.player.getYRot(), this.player.getXRot(), false), () -> this.player + " was not placed");
        }

        boolean isAt(Vec3 spot) {
            ClientView view = this.client.view();
            view.checkConnected();
            return view.status() == ClientView.Status.READY
                    && view.placement().position().distanceTo(spot) < SAME_PLACE
                    && this.player.position().distanceTo(spot) < SAME_PLACE;
        }

        void takeWeapon() {
            this.player.getInventory().clearContent();
            this.player.getInventory().setItem(this.player.getInventory().getSelectedSlot(), new ItemStack(WEAPON));
        }

        /** The player's own tick has found the weapon, and it has charged since. */
        boolean isArmed() {
            return this.damage() > this.player.getAttributeBaseValue(Attributes.ATTACK_DAMAGE)
                    && this.player.getAttackStrengthScale(0.0F) >= 1.0F && this.player.onGround();
        }

        /** Of a charged hit. */
        float damage() {
            return (float) this.player.getAttributeValue(Attributes.ATTACK_DAMAGE);
        }

        /** How many hits have worn the weapon out. */
        int wear() {
            ItemStack held = this.player.getMainHandItem();
            int perHit = Objects.requireNonNull(new ItemStack(WEAPON).get(DataComponents.WEAPON)).itemDamagePerAttack();
            return held.getDamageValue() / perHit;
        }

        /** In tenths of a point of health, ever. */
        int damageDealt() {
            return this.player.getStats().getValue(Stats.CUSTOM, Stats.DAMAGE_DEALT);
        }

        int cowsKilled() {
            return this.player.getStats().getValue(Stats.ENTITY_KILLED, EntityTypes.COW);
        }
    }

    /**
     * @param spot      where the cow is, in blocks from the floor
     * @param standing  whether the cow has no behaviour and so no turns of its own
     * @param health    what the cow begins with
     * @param attackers who clicks on it, at once. Known from {@link #begin} on
     * @param change    what happens to the open strikes, or null
     * @param outcome   checks the cow, the weapons and the statistics once all strikes have ended. False if the try
     *                  missed what it is about
     */
    private record Trial(String name, Vec3 spot, boolean standing, float health, Supplier<List<Fighter>> attackers,
                         @Nullable Runnable change, BooleanSupplier outcome) {
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;

    /** From {@link #begin} on. */
    private Fighter miner;
    private Fighter rival;
    private List<Fighter> fighters = List.of();

    /** Of the current try. */
    private Stage stage = Stage.PREPARING;
    private int tries;
    private @Nullable Cow cow;

    /** What one charged hit takes, and how far the strikes were before the click. */
    private float damage;
    private CombatProgress before = new CombatProgress(0, 0, 0, 0, 0, 0, 0);

    /** Whether two strikes were open at the start of the same tick of the level. */
    private boolean openTogether;

    /** Whose click has arrived, in the order of {@link #fighters}. */
    private final boolean[] clicked = new boolean[2];

    /** What {@link Trial#outcome} said. */
    private boolean wasAboutIt;

    /** What the players had dealt and killed before, in the order of {@link #fighters}. */
    private final int[] dealtBefore = new int[2];
    private final int[] killedBefore = new int[2];

    /** What the clients are asked about came after these, in the same order. */
    private final long[] marks = new long[2];

    /** What happens at the start of the level's tick once a strike is open, or null. */
    private @Nullable Runnable interference;

    /** Of the part with a held turn, whose strike is on a cow of its own. */
    private @Nullable HeldBlow hold;
    private @Nullable Cow heldCow;

    /** @param independence has the players */
    CombatChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;

        ServerTickEvents.START_LEVEL_TICK.register(this::startLevelTick);
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
    }

    void schedule(TickedChecks checks) {
        checks.then("combat: bring the players to the cows", this::begin);
        checks.await("combat: the players are there", LIMIT, () -> this.miner.isAt(this.onGround(MINER))
                && this.rival.isAt(this.onGround(RIVAL))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(COW)))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(OTHER_COW))));
        checks.then("combat: the players stand on the ground", () -> {
            // Nobody falls, so no hit is critical.
            this.miner.client().move(this.onGround(MINER), 0, 0, true);
            this.rival.client().move(this.onGround(RIVAL), 0, 0, true);
        });

        Supplier<List<Fighter>> one = () -> List.of(this.miner);
        Supplier<List<Fighter>> both = () -> this.fighters;
        this.scheduleTrial(checks, new Trial("one hit", COW, true, HEALTH, one, null, this::hitByTurn));
        this.scheduleTrial(checks, new Trial("cow with behaviour", COW, false, HEALTH, one, null,
                this::hitByTurn));
        this.scheduleTrial(checks, new Trial("one cow for two", COW, true, HEALTH, both, null, this::hitTogether));
        this.scheduleTrial(checks, new Trial("last hit of two", COW, true, LOW_HEALTH, both, null, this::killedOnce));
        this.scheduleTrial(checks, new Trial("healed cow", COW, true, HEALTH, one, () ->
                this.cow().setHealth(HEALED), this::hitAsHealed));
        this.scheduleTrial(checks, new Trial("taken weapon", COW, true, HEALTH, one, () ->
                this.miner.player().getInventory().clearContent(), () -> this.refused(HEALTH)));
        this.scheduleTrial(checks, new Trial("moved cow", COW, true, HEALTH, one, () -> {
            Vec3 away = this.onGround(OUT_OF_REACH);
            this.cow().teleportTo(away.x, away.y, away.z);
        }, () -> this.refused(HEALTH)));
        this.scheduleTrial(checks, new Trial("dead cow", COW, true, HEALTH, one, () ->
                this.cow().kill(this.level), () -> this.refused(0)));
        this.scheduleHeldTurn(checks);

        checks.then("combat: give the players back what they had", this::end);
        checks.await("combat: the players are back", LIMIT, () -> this.miner.isAt(this.miner.home())
                && this.rival.isAt(this.rival.home()));
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.miner = Fighter.of(this.server, clients.get(0));
        this.rival = Fighter.of(this.server, clients.get(1));
        this.fighters = List.of(this.miner, this.rival);
        for (Fighter fighter : this.fighters) {
            check(fighter.player().level() == this.level && fighter.player().gameMode.isSurvival(),
                    () -> fighter.player() + " is not in survival mode in the overworld");
        }
        this.miner.goTo(this.onGround(MINER));
        this.rival.goTo(this.onGround(RIVAL));
    }

    private void end() {
        this.combat().setGate(CombatGate.OPEN);
        for (Fighter fighter : this.fighters) {
            fighter.restoreItems();
            fighter.goTo(fighter.home());
        }
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private void scheduleTrial(TickedChecks checks, Trial trial) {
        checks.then("combat, " + trial.name() + ": begin", () -> {
            this.tries = 0;
            this.prepare(trial);
        });
        checks.await("combat, " + trial.name() + ": a try that is about it ends well", LIMIT, () ->
                this.advance(trial));
    }

    /** One worker is held with the miner's blow, and nobody waits for it: neither that cow nor the rival. */
    private void scheduleHeldTurn(TickedChecks checks) {
        checks.then("combat, held turn: add a cow", () -> {
            this.heldCow = this.addCow(COW, true, HEALTH);
            this.fighters.forEach(Fighter::takeWeapon);
        });
        checks.await("combat, held turn: the miner is ready", LIMIT, () ->
                this.miner.isArmed() && this.isKnown(this.heldCow()));
        checks.then("combat, held turn: the miner hits", () -> {
            this.hold = new HeldBlow(this.miner.player().getUUID());
            this.combat().setGate(this.hold);
            this.noteBefore();
            this.miner.client().attack(this.heldCow().getId());
        });
        checks.await("combat, held turn: vanilla hits without the turn", LIMIT, () ->
                this.hold().held.get() != null && this.combat().progress().handedOver() > this.before.handedOver());
        checks.then("combat, held turn: the cow was hurt once", () -> {
            this.checkHeld();
            this.checkBlows(this.heldCow(), HEALTH, HEALTH - this.damage, 1);
        });

        // The gate lets everybody else pass.
        this.scheduleTrial(checks, new Trial("another player during a held turn", OTHER_COW, true, HEALTH,
                () -> List.of(this.rival), null, () -> {
            this.checkHeld();
            return this.hitByTurn();
        }));

        checks.then("combat, held turn: release it", () -> {
            this.checkHeld();
            this.before = this.combat().progress();
            this.release();
        });
        checks.await("combat, held turn: its blow finds that the strike has ended", LIMIT, () ->
                this.combat().progress().retried() > this.before.retried());
        checks.then("combat, held turn: the late blow hurt nobody", () -> {
            CombatProgress now = this.combat().progress();
            check(now.decided() == this.before.decided() && now.finished() == this.before.finished(),
                    () -> "the late blow was published: " + this.before + " became " + now);
            float health = this.heldCow().getHealth();
            check(Math.abs(health - (HEALTH - this.damage)) < SAME_HEALTH, () -> "the cow has a health of " + health);
            this.heldCow().discard();
        });
    }

    /** The turn is still at the gate, on a worker of Vanadium. */
    private void checkHeld() {
        HeldBlow hold = this.hold();
        Thread worker = hold.held.get();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(hold.released.getCount() == 1, "the turn was released");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                "the blow isn't held in a turn");
    }

    private void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
        }
    }

    /** Takes the try a stage further if it is ready for that. True once a try was about what it should be about. */
    private boolean advance(Trial trial) {
        switch (this.stage) {
            case PREPARING -> {
                if (this.isReady(trial)) {
                    this.strike(trial);
                }
            }
            case STRIKING -> {
                if (this.haveStrikesEnded(trial)) {
                    // A strike that was never open had nothing happen to it. Vanilla did it at the click.
                    this.wasAboutIt = this.interference == null && trial.outcome().getAsBoolean();
                    this.stage = Stage.HEARING;
                }
            }
            case HEARING -> {
                if (this.isBlowHeard(trial)) {
                    return this.finish(trial);
                }
            }
        }
        return false;
    }

    private void prepare(Trial trial) {
        this.stage = Stage.PREPARING;
        this.cow = this.addCow(trial.spot(), trial.standing(), trial.health());
        this.fighters.forEach(Fighter::takeWeapon);
    }

    private boolean isReady(Trial trial) {
        if (!trial.standing()) {
            if (this.cow().position().distanceTo(this.onGround(trial.spot())) > MAX_STROLL) {
                this.cow().discard();
                this.cow = this.addCow(trial.spot(), false, trial.health());
            }
            if (this.cow().tickCount < SETTLED_TICKS) {
                return false;
            }
        }
        return trial.attackers().get().stream().allMatch(Fighter::isArmed) && this.isKnown(this.cow());
    }

    /** Whether the clients have the cow, and so hear of it. */
    private boolean isKnown(Cow cow) {
        boolean known = true;
        for (Fighter fighter : this.fighters) {
            fighter.client().view().checkConnected();
            known &= fighter.client().view().entity(cow.getId()) != null;
        }
        return known;
    }

    private void strike(Trial trial) {
        this.noteBefore();
        this.openTogether = false;
        Arrays.fill(this.clicked, false);
        this.interference = trial.change();
        this.stage = Stage.STRIKING;
        for (Fighter fighter : trial.attackers().get()) {
            fighter.client().attack(this.cow().getId());
        }
    }

    private void noteBefore() {
        this.before = this.combat().progress();
        this.damage = this.miner.damage();
        for (int i = 0; i < this.fighters.size(); i++) {
            Fighter fighter = this.fighters.get(i);
            this.dealtBefore[i] = fighter.damageDealt();
            this.killedBefore[i] = fighter.cowsKilled();
            this.marks[i] = fighter.client().view().mark();
        }
    }

    /** A click uses the charge up when it arrives, whether a turn or vanilla works it out. */
    private boolean haveStrikesEnded(Trial trial) {
        boolean arrived = true;
        for (Fighter fighter : trial.attackers().get()) {
            fighter.client().view().checkConnected();
            int index = this.fighters.indexOf(fighter);
            this.clicked[index] |= fighter.player().getAttackStrengthScale(0.0F) < 1.0F;
            arrived &= this.clicked[index];
        }
        CombatProgress now = this.combat().progress();
        return arrived && now.submitted() == now.finished();
    }

    /** Whether both clients saw the cow pushed, if it was. One with behaviour also moves by itself. */
    private boolean isBlowHeard(Trial trial) {
        if (!trial.standing() || !this.cow().isAlive() || this.cow().getHealth() == trial.health()) {
            return true;
        }

        boolean heard = true;
        int id = this.cow().getId();
        for (int i = 0; i < this.fighters.size(); i++) {
            ClientView view = this.fighters.get(i).client().view();
            view.checkConnected();
            heard &= view.find(this.marks[i], EntityMotion.class, motion ->
                    motion.entity() == id && motion.movement().horizontalDistanceSqr() > 0) != null;
        }
        return heard;
    }

    private boolean finish(Trial trial) {
        this.cow().discard();
        this.interference = null;
        AABB area = new AABB(this.onGround(MINER), this.onGround(OTHER_COW)).inflate(DROP_DISTANCE);
        this.level.getEntitiesOfClass(ItemEntity.class, area).forEach(Entity::discard);
        this.level.getEntitiesOfClass(ExperienceOrb.class, area).forEach(Entity::discard);

        this.tries++;
        if (!this.wasAboutIt) {
            check(this.tries < MAX_TRIES, () -> "none of " + MAX_TRIES + " tries was about '" + trial.name() + "'");
            this.prepare(trial);
        }
        return this.wasAboutIt;
    }

    /** About the turns if the blow was one that a turn had decided. */
    private boolean hitByTurn() {
        this.checkBlows(this.cow(), HEALTH, HEALTH - this.damage, 1);
        return this.combat().progress().landed() == this.before.landed() + 1;
    }

    /**
     * The cow's cooldown swallows the second of two equal hits, unless the clicks came too far apart for that. About a
     * race if both were open together.
     */
    private boolean hitTogether() {
        int hits = this.openTogether || this.cow().isAlive() ? 1 : 2;
        this.checkBlows(this.cow(), HEALTH, HEALTH - hits * this.damage, hits);
        return this.openTogether && this.combat().progress().landed() == this.before.landed() + 2;
    }

    /** About a race if both were open together, and the later one found the cow dead. */
    private boolean killedOnce() {
        this.checkBlows(this.cow(), LOW_HEALTH, 0, 1);
        CombatProgress now = this.combat().progress();
        return this.openTogether && now.landed() == this.before.landed() + 1
                && now.refused() == this.before.refused() + 1;
    }

    /** The turn's blow was for a weaker cow, so vanilla hits the one that is there. */
    private boolean hitAsHealed() {
        this.checkBlows(this.cow(), HEALED, HEALED - this.damage, 1);
        CombatProgress now = this.combat().progress();
        check(now.landed() == this.before.landed(), "a blow for a cow with another health landed");
        return now.handedOver() == this.before.handedOver() + 1;
    }

    /** @param health what the cow has without a hit */
    private boolean refused(float health) {
        this.checkBlows(this.cow(), health, health, 0);
        return this.combat().progress().refused() == this.before.refused() + 1;
    }

    /**
     * The cow's health, and what both players' weapons and statistics say together.
     *
     * @param hits how many hits hurt the cow since {@link #noteBefore}
     */
    private void checkBlows(Cow cow, float healthBefore, float healthAfter, int hits) {
        float health = cow.getHealth();
        check(Math.abs(health - healthAfter) < SAME_HEALTH,
                () -> "the cow has a health of " + health + " instead of " + healthAfter);

        int wear = 0;
        int dealt = 0;
        int killed = 0;
        for (int i = 0; i < this.fighters.size(); i++) {
            Fighter fighter = this.fighters.get(i);
            wear += fighter.wear();
            dealt += fighter.damageDealt() - this.dealtBefore[i];
            killed += fighter.cowsKilled() - this.killedBefore[i];
        }
        int expectedDealt = Math.round((healthBefore - healthAfter) * DAMAGE_SCALE);
        int expectedKilled = hits > 0 && healthAfter <= 0 ? 1 : 0;
        String counted = wear + " hits on the weapons, " + dealt + " tenths of damage and " + killed + " cows killed";
        check(wear == hits && dealt == expectedDealt && killed == expectedKilled, () -> counted + " instead of "
                + hits + ", " + expectedDealt + " and " + expectedKilled);
    }

    /** Behind the packets, and before the level's strikes are settled. */
    private void startLevelTick(ServerLevel ticked) {
        if (ticked != this.level || this.stage != Stage.STRIKING) {
            return;
        }
        CombatProgress now = this.combat().progress();
        long open = now.submitted() - now.finished();
        this.openTogether |= open == 2;
        if (open > 0 && this.interference != null) {
            this.interference.run();
            this.interference = null;
        }
    }

    /** @param standing without behaviour, and so without turns. It stays where it is, whoever hits it */
    private Cow addCow(Vec3 spot, boolean standing, float health) {
        Cow cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        cow.snapTo(this.onGround(spot), 0, 0);
        cow.setNoAi(standing);
        cow.setHealth(health);
        check(this.level.addFreshEntity(cow), () -> cow + " was not added");
        return cow;
    }

    private Cow cow() {
        return Objects.requireNonNull(this.cow);
    }

    private Cow heldCow() {
        return Objects.requireNonNull(this.heldCow);
    }

    private HeldBlow hold() {
        return Objects.requireNonNull(this.hold);
    }

    private CombatTurns combat() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level").combat();
    }
}
