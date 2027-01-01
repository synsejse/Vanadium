package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.combat.CombatGate;
import com.synsenetwork.vanadium.combat.CombatProgress;
import com.synsenetwork.vanadium.combat.CombatTurns;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.damagesource.CombatRules;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players fight over TCP: with a zombie, with each other at the same time, against armour, and as
 * members of one team, also when they join it between the click and the blow. While one player's turn is held, a third
 * player breaks a flower and hits a zombie. At last one of the two dies with a diamond, and the other disconnects with
 * an open strike on them. Each time health, wear, statistics, loot and deaths agree with hits that happened once or not
 * at all, and with vanilla's own arithmetic.
 *
 * <p>As in {@link CombatChecks}, whether clicks arrive together or a worker answers in time is not for the checks to
 * say. Every try has to end well, and is repeated up to {@value #MAX_TRIES} times until one was about it.
 */
final class PlayerCombatChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. The two reach each other and the zombie, and the bystander reaches all. */
    private static final Vec3 DUELIST = new Vec3(44.5, 0, 50.5);
    private static final Vec3 OPPONENT = new Vec3(46.5, 0, 50.5);
    private static final Vec3 BYSTANDER = new Vec3(48.5, 0, 53.5);
    private static final Vec3 ZOMBIE = new Vec3(46.5, 0, 53.5);
    private static final BlockPos FLOWER = new BlockPos(49, 0, 55);

    /** Keeps the zombie from burning. In blocks from the floor, both inclusive. */
    private static final BlockPos ROOF_START = new BlockPos(45, 3, 52);
    private static final BlockPos ROOF_END = new BlockPos(47, 3, 54);

    private static final String DUELIST_NAME = "Duelist";
    private static final String OPPONENT_NAME = "Opponent";
    private static final String TEAM = "vanadium_duel";

    /** Sweeps nobody, unlike a sword, so that every blow is on who was clicked. */
    private static final Item WEAPON = Items.IRON_PICKAXE;

    /** Of a player and a zombie. Either bears several hits, and with the low health not even one. */
    private static final float HEALTH = 20.0F;
    private static final float LOW_HEALTH = 1.0F;

    /** Too little to heal by itself, and enough not to starve. */
    private static final int FOOD = 17;

    /** What vanilla gives for a grown zombie. */
    private static final int ZOMBIE_EXPERIENCE = 5;

    /** Around the fighters, for what the dead drop. In blocks. */
    private static final double DROP_DISTANCE = 8.0;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;
    private static final float SAME_HEALTH = 1.0E-4F;

    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_player_combat_checks", "release");

    /** How far a try is. */
    private enum Stage {
        /** A weapon or armour isn't ready yet. */
        PREPARING,
        /** The players have clicked. */
        STRIKING
    }

    private record Fighter(TestClient client, ServerPlayer player) {
        /** Unhurt, and with nothing but a weapon. */
        void reset() {
            this.player.getInventory().clearContent();
            this.player.getInventory().setItem(this.player.getInventory().getSelectedSlot(), new ItemStack(WEAPON));
            this.player.setHealth(HEALTH);
            this.player.damageCooldownTime = 0;
            this.player.getFoodData().setFoodLevel(FOOD);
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

        /** The player's own tick has found the weapon and the armour, and the weapon has charged since. */
        boolean isReady() {
            this.client.view().checkConnected();
            boolean wearsArmor = !this.player.getItemBySlot(EquipmentSlot.CHEST).isEmpty();
            return this.damage() > this.player.getAttributeBaseValue(Attributes.ATTACK_DAMAGE)
                    && this.player.getAttackStrengthScale(0.0F) >= 1.0F && this.player.onGround()
                    && (this.player.getArmorValue() > 0) == wearsArmor;
        }

        /** Of a charged hit, before armour. */
        float damage() {
            return (float) this.player.getAttributeValue(Attributes.ATTACK_DAMAGE);
        }

        /** How many hits have worn the weapon out. */
        int wear() {
            int perHit = Objects.requireNonNull(new ItemStack(WEAPON).get(DataComponents.WEAPON)).itemDamagePerAttack();
            return this.player.getMainHandItem().getDamageValue() / perHit;
        }

        int statistic(Identifier statistic) {
            return this.player.getStats().getValue(Stats.CUSTOM, statistic);
        }

        int zombiesKilled() {
            return this.player.getStats().getValue(Stats.ENTITY_KILLED, EntityTypes.ZOMBIE);
        }
    }

    /**
     * @param attackers who clicks. Known from {@link #begin} on
     * @param prepare   what is there besides unhurt players with weapons
     * @param click     has all attackers click
     * @param change    what happens to the open strikes, or null
     * @param outcome   checks the fighters once all strikes have ended. False if the try missed what it is about
     */
    private record Trial(String name, Supplier<List<Fighter>> attackers, Runnable prepare, Runnable click,
                         @Nullable Runnable change, BooleanSupplier outcome) {
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;

    /** From the steps that place them on. */
    private TestClient duelistClient;
    private TestClient opponentClient;
    private Fighter duelist;
    private Fighter opponent;
    private Fighter bystander;

    /** What to give back to the bystander, whom other checks use, too. */
    private Vec3 home = Vec3.ZERO;
    private int food;
    private final List<ItemStack> items = new ArrayList<>();

    /** Of the current try. */
    private Stage stage = Stage.PREPARING;
    private int tries;
    private @Nullable Zombie zombie;

    /** Whether two strikes were open at the start of the same tick of the level. */
    private boolean openTogether;

    /** Whose click has arrived, in the order of {@link Trial#attackers}. */
    private final boolean[] clicked = new boolean[2];

    /** What happens at the start of the level's tick once a strike is open, or null. */
    private @Nullable Runnable interference;

    /** How things were before the clicks, and what has happened since. */
    private CombatProgress before = new CombatProgress(0, 0, 0, 0, 0, 0, 0);
    private int zombiesKilledBefore;
    private int zombieDeaths;
    private int droppedExperience;
    private int droppedDiamonds;
    private int deathsBefore;
    private int playerKillsBefore;

    private @Nullable HeldBlow hold;
    private int breaking;
    private long mark;

    /** @param independence has the bystander */
    PlayerCombatChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;

        ServerTickEvents.START_LEVEL_TICK.register(this::startLevelTick);
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, _) -> {
            if (entity == this.zombie) {
                this.zombieDeaths++;
            }
        });
        ServerEntityEvents.ENTITY_LOAD.register(this::noteDrop);
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
    }

    /** After the steps of {@link CombatChecks}, in the same place. */
    void schedule(TickedChecks checks) {
        this.scheduleBegin(checks);

        Supplier<List<Fighter>> one = () -> List.of(this.duelist);
        Supplier<List<Fighter>> both = () -> List.of(this.duelist, this.opponent);
        Runnable hitOpponent = () -> this.hit(this.duelist, this.opponent.player());
        this.scheduleTrial(checks, new Trial("a zombie", one, () -> this.addZombie(HEALTH),
                () -> this.hit(this.duelist, this.zombie()), null, this::zombieHitByTurn));
        this.scheduleTrial(checks, new Trial("last hit of two on a zombie", both, () -> this.addZombie(LOW_HEALTH),
                () -> {
                    this.hit(this.duelist, this.zombie());
                    this.hit(this.opponent, this.zombie());
                }, null, this::zombieKilledOnce));
        this.scheduleTrial(checks, new Trial("each other", both, () -> { }, () -> {
            this.hit(this.duelist, this.opponent.player());
            this.hit(this.opponent, this.duelist.player());
        }, null, this::bothHit));
        this.scheduleTrial(checks, new Trial("an armored player", one, () ->
                this.opponent.player().setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE)),
                hitOpponent, null, this::armorWornOnce));
        this.scheduleTrial(checks, new Trial("a member of the team", one, this::ally, hitOpponent, null, () -> {
            this.checkUnhurt();
            check(this.combat().progress().submitted() == this.before.submitted(),
                    "a strike that vanilla refuses was given to a turn");
            return true;
        }));
        this.scheduleTrial(checks, new Trial("a member of the team since the click", one, () -> { }, hitOpponent,
                this::ally, () -> {
            this.checkUnhurt();
            return this.combat().progress().handedOver() == this.before.handedOver() + 1;
        }));

        this.scheduleHeldTurn(checks);
        this.scheduleDeath(checks);
        this.scheduleDisconnect(checks);
        this.scheduleEnd(checks);
    }

    private void scheduleBegin(TickedChecks checks) {
        checks.then("player combat: connect two players", () -> {
            this.duelistClient = TestClient.connect(DUELIST_NAME, this.server.getPort(), this.server.registryAccess());
            this.opponentClient =
                    TestClient.connect(OPPONENT_NAME, this.server.getPort(), this.server.registryAccess());
        });
        checks.await("player combat: both are in the game", LIMIT, () -> {
            this.duelistClient.view().checkConnected();
            this.opponentClient.view().checkConnected();
            return this.duelistClient.view().status() == ClientView.Status.READY
                    && this.opponentClient.view().status() == ClientView.Status.READY;
        });
        checks.then("player combat: place the players and a roof", this::begin);
        checks.await("player combat: everyone is there, and it is dark below the roof", LIMIT, () ->
                this.duelist.isAt(this.onGround(DUELIST)) && this.opponent.isAt(this.onGround(OPPONENT))
                        && this.bystander.isAt(this.onGround(BYSTANDER))
                        && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(ZOMBIE)))
                        && !this.level.canSeeSky(BlockPos.containing(this.onGround(ZOMBIE)).above()));
        checks.then("player combat: the players stand on the ground", () -> {
            // Nobody falls, so no hit is critical.
            this.duelist.client().move(this.onGround(DUELIST), 0, 0, true);
            this.opponent.client().move(this.onGround(OPPONENT), 0, 0, true);
            this.bystander.client().move(this.onGround(BYSTANDER), 0, 0, true);
        });
    }

    private void begin() {
        this.duelist = this.fighter(this.duelistClient);
        this.opponent = this.fighter(this.opponentClient);
        this.bystander = this.fighter(this.independence.clients().get(0));
        for (Fighter fighter : List.of(this.duelist, this.opponent, this.bystander)) {
            check(fighter.player().level() == this.level && fighter.player().gameMode.isSurvival(),
                    () -> fighter.player() + " is not in survival mode in the overworld");
        }

        ServerPlayer shared = this.bystander.player();
        this.home = shared.position();
        this.food = shared.getFoodData().getFoodLevel();
        for (int i = 0; i < shared.getInventory().getContainerSize(); i++) {
            this.items.add(shared.getInventory().getItem(i).copy());
        }
        this.duelist.goTo(this.onGround(DUELIST));
        this.opponent.goTo(this.onGround(OPPONENT));
        this.bystander.goTo(this.onGround(BYSTANDER));
        this.fillRoof(Blocks.STONE);
    }

    private Fighter fighter(TestClient client) {
        int id = client.view().player();
        return new Fighter(client, this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow());
    }

    /** One worker is held with a blow on a player, and nobody waits for it: neither they nor the bystander. */
    private void scheduleHeldTurn(TickedChecks checks) {
        BlockPos flower = FLOWER.above(this.groundY);
        checks.then("player combat, held turn: add a zombie and a flower", () -> {
            this.reset();
            this.addZombie(HEALTH);
            check(this.level.setBlockAndUpdate(flower, Blocks.POPPY.defaultBlockState()), "the flower was not placed");
        });
        checks.await("player combat, held turn: everyone is ready", LIMIT, () ->
                this.duelist.isReady() && this.bystander.isReady() && this.opponent.isReady());
        checks.then("player combat, held turn: the duelist hits", () -> {
            this.holdFirstBlowOf(this.duelist);
            this.hit(this.duelist, this.opponent.player());
        });
        checks.await("player combat, held turn: vanilla hits without the turn", LIMIT, () ->
                this.hold().held.get() != null && this.combat().progress().handedOver() > this.before.handedOver());
        checks.then("player combat, held turn: the bystander breaks a flower and hits a zombie", () -> {
            this.hold().checkHeld();
            this.checkHurtOnce(this.opponent.player(), HEALTH, this.duelist);

            this.noteBefore();
            this.mark = this.bystander.client().view().mark();
            this.breaking = this.bystander.client().startBreaking(flower, Direction.UP);
            this.hit(this.bystander, this.zombie());
        });
        checks.await("player combat, held turn: both happen", LIMIT, () -> {
            this.hold().checkHeld();
            CombatProgress now = this.combat().progress();
            return this.level.getBlockState(flower).isAir() && this.zombie().getHealth() < HEALTH
                    && now.submitted() > this.before.submitted() && now.submitted() == now.finished()
                    && this.bystander.client().view().find(this.mark, ActionsAcknowledged.class, answer ->
                            answer.sequence() >= this.breaking) != null;
        });
        checks.then("player combat, held turn: release it", () -> {
            this.hold().checkHeld();
            this.checkHurtOnce(this.zombie(), HEALTH, this.bystander);
            this.noteBefore();
            this.release();
        });
        checks.await("player combat, held turn: its blow finds that the strike has ended", LIMIT, () ->
                this.combat().progress().retried() > this.before.retried());
        checks.then("player combat, held turn: the late blow hurt nobody", () -> {
            CombatProgress now = this.combat().progress();
            check(now.decided() == this.before.decided() && now.finished() == this.before.finished(),
                    () -> "the late blow was published: " + this.before + " became " + now);
            this.checkHurtOnce(this.opponent.player(), HEALTH, this.duelist);
        });
    }

    /** The opponent hits back at the same time. Which click comes first is open, but not that a player dies once. */
    private void scheduleDeath(TickedChecks checks) {
        checks.then("player combat, death: weaken the opponent", () -> {
            this.reset();
            this.opponent.player().setHealth(LOW_HEALTH);
            check(this.opponent.player().getInventory().add(new ItemStack(Items.DIAMOND)), "there was no room");
        });
        checks.await("player combat, death: both are ready", LIMIT, () ->
                this.duelist.isReady() && this.opponent.isReady());
        checks.then("player combat, death: both hit", () -> {
            this.noteBefore();
            this.hit(this.duelist, this.opponent.player());
            this.hit(this.opponent, this.duelist.player());
        });
        checks.await("player combat, death: the opponent dies and all strikes end", LIMIT, () -> {
            CombatProgress now = this.combat().progress();
            return this.opponent.player().isDeadOrDying() && now.submitted() == now.finished();
        });
        checks.then("player combat, death: it happened once", () -> {
            int deaths = this.opponent.statistic(Stats.DEATHS) - this.deathsBefore;
            int kills = this.duelist.statistic(Stats.PLAYER_KILLS) - this.playerKillsBefore;
            check(deaths == 1 && kills == 1 && this.droppedDiamonds == 1, () -> deaths + " deaths, " + kills
                    + " kills and " + this.droppedDiamonds + " diamonds instead of one each");
            check(this.opponent.player().getInventory().isEmpty(), "the dead player kept something");
            if (this.duelist.player().getHealth() != HEALTH) {
                // The opponent's weapon is among the drops, and was the same as the duelist's.
                this.checkHurtOnce(this.duelist.player(), HEALTH, this.duelist);
            }
        });
    }

    /** With a turn that gives no answer, so that only the disconnecting or the time limit can end the strike. */
    private void scheduleDisconnect(TickedChecks checks) {
        checks.then("player combat, disconnect: heal the duelist", () -> {
            this.duelist.reset();
            this.bystander.reset();
        });
        checks.await("player combat, disconnect: both are ready", LIMIT, () ->
                this.duelist.isReady() && this.bystander.isReady());
        checks.then("player combat, disconnect: the bystander hits the duelist", () -> {
            this.holdFirstBlowOf(this.bystander);
            this.hit(this.bystander, this.duelist.player());
        });
        checks.await("player combat, disconnect: the duelist leaves while the turn is held", LIMIT, () -> {
            if (this.hold().held.get() == null) {
                return false;
            }
            this.duelist.player().connection.disconnect(Component.literal("The duel has ended"));
            return true;
        });
        checks.await("player combat, disconnect: the duelist is gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(DUELIST_NAME) == null);
        checks.then("player combat, disconnect: the strike hit before that", () -> {
            this.hold().checkHeld();
            CombatProgress now = this.combat().progress();
            check(now.handedOver() == this.before.handedOver() + 1 && now.submitted() == now.finished(),
                    () -> "the strike did not hit who left: " + this.before + " became " + now);
            this.checkHurtOnce(this.duelist.player(), HEALTH, this.bystander);
            this.noteBefore();
            this.release();
        });
        checks.await("player combat, disconnect: the late blow finds nobody", LIMIT, () ->
                this.combat().progress().retried() > this.before.retried());
        checks.then("player combat, disconnect: and was not published", () ->
                check(this.combat().progress().decided() == this.before.decided(), "the late blow was published"));
    }

    private void scheduleEnd(TickedChecks checks) {
        checks.then("player combat: put everything back", () -> {
            this.combat().setGate(CombatGate.OPEN);
            this.clearScene();
            this.fillRoof(Blocks.AIR);
            this.duelistClient.close();
            this.opponentClient.close();

            ServerPlayer shared = this.bystander.player();
            for (int i = 0; i < this.items.size(); i++) {
                shared.getInventory().setItem(i, this.items.get(i));
            }
            shared.getFoodData().setFoodLevel(this.food);
            this.bystander.goTo(this.home);
        });
        checks.await("player combat: the bystander is back and the others are gone", LIMIT, () ->
                this.bystander.isAt(this.home) && this.server.getPlayerList().getPlayerByName(OPPONENT_NAME) == null);
    }

    private void scheduleTrial(TickedChecks checks, Trial trial) {
        checks.then("player combat, " + trial.name() + ": begin", () -> {
            this.tries = 0;
            this.prepare(trial);
        });
        checks.await("player combat, " + trial.name() + ": a try that is about it ends well", LIMIT, () ->
                this.advance(trial));
    }

    private void prepare(Trial trial) {
        this.stage = Stage.PREPARING;
        this.reset();
        trial.prepare().run();
    }

    /** Takes the try a stage further if it is ready for that. True once a try was about what it should be about. */
    private boolean advance(Trial trial) {
        if (this.stage == Stage.PREPARING) {
            if (this.duelist.isReady() && this.opponent.isReady()) {
                this.noteBefore();
                this.openTogether = false;
                Arrays.fill(this.clicked, false);
                this.interference = trial.change();
                this.stage = Stage.STRIKING;
                trial.click().run();
            }
            return false;
        }
        if (!this.haveStrikesEnded(trial)) {
            return false;
        }

        // A strike that was never open had nothing happen to it. Vanilla did it at the click.
        boolean wasAboutIt = this.interference == null && trial.outcome().getAsBoolean();
        this.interference = null;
        this.stage = Stage.PREPARING;
        this.tries++;
        if (!wasAboutIt) {
            check(this.tries < MAX_TRIES, () -> "none of " + MAX_TRIES + " tries was about '" + trial.name() + "'");
            this.prepare(trial);
        }
        return wasAboutIt;
    }

    /** A click uses the charge up when it arrives, whether a turn or vanilla works it out. */
    private boolean haveStrikesEnded(Trial trial) {
        boolean arrived = true;
        List<Fighter> attackers = trial.attackers().get();
        for (int i = 0; i < attackers.size(); i++) {
            Fighter fighter = attackers.get(i);
            fighter.client().view().checkConnected();
            this.clicked[i] |= fighter.player().getAttackStrengthScale(0.0F) < 1.0F;
            arrived &= this.clicked[i];
        }
        CombatProgress now = this.combat().progress();
        return arrived && now.submitted() == now.finished();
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

    /** About the turns if the blow was one that a turn had decided. */
    private boolean zombieHitByTurn() {
        this.checkHurtOnce(this.zombie(), HEALTH, this.duelist);
        check(this.duelist.wear() == 1, () -> this.duelist.wear() + " hits on the weapon instead of 1");
        return this.combat().progress().landed() == this.before.landed() + 1;
    }

    /** About a race if both were open together, and the later one found the zombie dead. */
    private boolean zombieKilledOnce() {
        int wear = this.duelist.wear() + this.opponent.wear();
        int killed = this.duelist.zombiesKilled() + this.opponent.zombiesKilled() - this.zombiesKilledBefore;
        check(this.zombie().isDeadOrDying() && this.zombieDeaths == 1 && wear == 1 && killed == 1,
                () -> this.zombieDeaths + " deaths, " + wear + " hits on the weapons and " + killed
                        + " kills instead of one each");
        // Small orbs can merge before they are in the level.
        check(this.droppedExperience > 0 && this.droppedExperience <= ZOMBIE_EXPERIENCE,
                () -> "the zombie left " + this.droppedExperience + " points of experience");

        CombatProgress now = this.combat().progress();
        return this.openTogether && now.landed() == this.before.landed() + 1
                && now.refused() == this.before.refused() + 1;
    }

    /** About an exchange if both were open together, and a turn had decided each. */
    private boolean bothHit() {
        this.checkHurtOnce(this.duelist.player(), HEALTH, this.opponent);
        this.checkHurtOnce(this.opponent.player(), HEALTH, this.duelist);
        check(this.duelist.wear() == 1 && this.opponent.wear() == 1, "a weapon was not worn by one hit");
        return this.openTogether && this.combat().progress().landed() == this.before.landed() + 2;
    }

    /** Vanilla wears the armour out while it carries out what the turn has decided. */
    private boolean armorWornOnce() {
        this.checkHurtOnce(this.opponent.player(), HEALTH, this.duelist);
        int wear = this.opponent.player().getItemBySlot(EquipmentSlot.CHEST).getDamageValue();
        check(wear == 1, () -> "the armour was worn by " + wear + " instead of 1");
        return this.combat().progress().landed() == this.before.landed() + 1;
    }

    private void checkUnhurt() {
        check(this.opponent.player().getHealth() == HEALTH && this.duelist.wear() == 0,
                "a player hurt a member of the same team");
    }

    /** The victim has lost what vanilla's arithmetic says for one charged hit. */
    private void checkHurtOnce(LivingEntity victim, float healthBefore, Fighter attacker) {
        DamageSource source = attacker.player().damageSources().playerAttack(attacker.player());
        float dealt = CombatRules.getDamageAfterAbsorb(victim, attacker.damage(), source, victim.getArmorValue(),
                (float) victim.getAttributeValue(Attributes.ARMOR_TOUGHNESS));
        float health = victim.getHealth();
        check(Math.abs(health - (healthBefore - dealt)) < SAME_HEALTH,
                () -> victim + " has a health of " + health + " instead of " + (healthBefore - dealt));
    }

    private void noteBefore() {
        this.before = this.combat().progress();
        this.zombiesKilledBefore = this.duelist.zombiesKilled() + this.opponent.zombiesKilled();
        this.deathsBefore = this.opponent.statistic(Stats.DEATHS);
        this.playerKillsBefore = this.duelist.statistic(Stats.PLAYER_KILLS);
        this.zombieDeaths = 0;
        this.droppedExperience = 0;
        this.droppedDiamonds = 0;
    }

    /** As it comes into the level, before anybody can pick it up. */
    private void noteDrop(Entity entity, ServerLevel loaded) {
        if (loaded != this.level) {
            return;
        }
        if (entity instanceof ExperienceOrb orb && this.scene().contains(orb.position())) {
            this.droppedExperience += orb.getValue();
        } else if (entity instanceof ItemEntity item && item.getItem().is(Items.DIAMOND)
                && this.scene().contains(item.position())) {
            this.droppedDiamonds += item.getItem().getCount();
        }
    }

    private void hit(Fighter attacker, Entity target) {
        attacker.client().attack(target.getId());
    }

    private void holdFirstBlowOf(Fighter attacker) {
        this.noteBefore();
        this.hold = new HeldBlow(attacker.player().getUUID());
        this.combat().setGate(this.hold);
    }

    private void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
        }
    }

    private void reset() {
        this.clearScene();
        this.duelist.reset();
        this.opponent.reset();
        this.bystander.reset();
    }

    private void clearScene() {
        PlayerTeam team = this.level.getScoreboard().getPlayerTeam(TEAM);
        if (team != null) {
            this.level.getScoreboard().removePlayerTeam(team);
        }
        if (this.zombie != null) {
            this.zombie.discard();
            this.zombie = null;
        }
        this.level.getEntitiesOfClass(ItemEntity.class, this.scene()).forEach(Entity::discard);
        this.level.getEntitiesOfClass(ExperienceOrb.class, this.scene()).forEach(Entity::discard);
    }

    private AABB scene() {
        return new AABB(this.onGround(DUELIST), this.onGround(BYSTANDER)).inflate(DROP_DISTANCE);
    }

    /** Puts both into a team whose members can't hurt each other. */
    private void ally() {
        Scoreboard scoreboard = this.level.getScoreboard();
        PlayerTeam team = scoreboard.addPlayerTeam(TEAM);
        team.setAllowFriendlyFire(false);
        scoreboard.addPlayerToTeam(this.duelist.player().getScoreboardName(), team);
        scoreboard.addPlayerToTeam(this.opponent.player().getScoreboardName(), team);
    }

    /** Without behaviour or equipment. It stays where it is, whoever hits it. */
    private void addZombie(float health) {
        Zombie added = Objects.requireNonNull(EntityTypes.ZOMBIE.create(this.level, EntitySpawnReason.COMMAND));
        Vec3 spot = this.onGround(ZOMBIE);
        added.snapTo(spot.x, spot.y, spot.z, 0, 0);
        added.setNoAi(true);
        added.setHealth(health);
        check(this.level.addFreshEntity(added), () -> added + " was not added");
        this.zombie = added;
    }

    private void fillRoof(Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(ROOF_START.above(this.groundY), ROOF_END.above(this.groundY))) {
            this.level.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private Zombie zombie() {
        return Objects.requireNonNull(this.zombie);
    }

    private HeldBlow hold() {
        return Objects.requireNonNull(this.hold);
    }

    private CombatTurns combat() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level").combat();
    }
}
