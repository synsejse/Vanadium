package com.synsenetwork.vanadium.crowdbench;

import com.synsenetwork.vanadium.live.BotClient;
import com.synsenetwork.vanadium.live.BotTraffic;
import com.synsenetwork.vanadium.live.ClientProtocol;
import com.synsenetwork.vanadium.live.WindowCounters;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static com.synsenetwork.vanadium.live.Checks.check;

/** The fenced square, the mobs and items in it, and the bots who walk and fight there. */
final class Crowd {
    /** Walking height of the live runs' flat world. */
    static final int GROUND = -60;

    /** Ticks from one attack of a bot to its next. */
    private static final int ATTACK_INTERVAL = 20;

    /** Four animals, three villagers and three monsters in ten: wandering, fleeing and fighting. */
    private static final List<EntityType<? extends Mob>> MOBS = List.of(EntityTypes.COW, EntityTypes.SHEEP,
            EntityTypes.PIG, EntityTypes.CHICKEN, EntityTypes.VILLAGER, EntityTypes.VILLAGER, EntityTypes.VILLAGER,
            EntityTypes.ZOMBIE, EntityTypes.ZOMBIE, EntityTypes.SKELETON);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final CrowdBenchRun.Settings settings;
    private final BotTraffic traffic;
    private final SplittableRandom random = new SplittableRandom(4711);
    private final List<Mob> population = new ArrayList<>();
    private final List<ItemEntity> litter = new ArrayList<>();
    private final List<BotClient> bots = new ArrayList<>();

    /** The bots' own threads. */
    private final EventLoopGroup group;

    /** @param traffic where the bots count what they receive and feel */
    Crowd(MinecraftServer server, CrowdBenchRun.Settings settings, BotTraffic traffic) {
        this.server = server;
        this.level = server.overworld();
        this.settings = settings;
        this.traffic = traffic;
        this.group = new MultiThreadIoEventLoopGroup(settings.clientThreads(),
                Thread.ofPlatform().daemon().name(WindowCounters.CLIENT_THREADS, 0).factory(),
                NioIoHandler.newFactory());
    }

    ServerLevel level() {
        return this.level;
    }

    /** Half the side of the square, whose middle is the origin. */
    int radius() {
        return this.settings.radius();
    }

    /** Fences the square and lets the mobs in. */
    void build() {
        // Without players the area would unload, and the mobs replaced for that would be too many once it is back.
        int edge = this.radius() + 1;
        for (int x = SectionPos.blockToSectionCoord(-edge); x <= SectionPos.blockToSectionCoord(edge); x++) {
            for (int z = SectionPos.blockToSectionCoord(-edge); z <= SectionPos.blockToSectionCoord(edge); z++) {
                this.level.setChunkForced(x, z, true);
            }
        }
        this.fence();
        this.fill();
    }

    /** Keeps the crowd together: two rows of fence around the area. */
    private void fence() {
        int edge = this.radius() + 1;
        List<BlockPos> fence = new ArrayList<>();
        for (int i = -edge; i <= edge; i++) {
            for (int y = GROUND; y < GROUND + 2; y++) {
                fence.add(new BlockPos(i, y, -edge));
                fence.add(new BlockPos(-edge, y, i));
                fence.add(new BlockPos(i, y, edge));
                fence.add(new BlockPos(edge, y, i));
            }
        }
        for (BlockPos pos : fence) {
            this.level.setBlock(pos, Blocks.OAK_FENCE.defaultBlockState(), Block.UPDATE_ALL);
        }
        for (BlockPos pos : fence) {
            this.level.setBlock(pos, Block.updateFromNeighbourShapes(this.level.getBlockState(pos), this.level, pos),
                    Block.UPDATE_ALL);
        }
    }

    /** Replaces the mobs that died and the items that were picked up, so every window measures the same crowd. */
    private void fill() {
        this.population.removeIf(Entity::isRemoved);
        while (this.population.size() < this.settings.mobs()) {
            EntityType<? extends Mob> type = MOBS.get(this.random.nextInt(MOBS.size()));
            Mob mob = type.create(this.level, EntitySpawnReason.COMMAND);
            check(mob != null, () -> "could not create " + type);
            mob.snapTo(this.coordinate(), GROUND, this.coordinate(), (float) this.random.nextDouble(360), 0);
            mob.setPersistenceRequired();
            this.level.addFreshEntity(mob);
            // Villagers live through the night; players kill the rest.
            if (!(mob instanceof Enemy)) {
                protect(mob);
            }
            this.population.add(mob);
        }

        this.litter.removeIf(Entity::isRemoved);
        while (this.litter.size() < this.settings.items()) {
            ItemEntity item = new ItemEntity(this.level, this.coordinate(), GROUND + 0.5, this.coordinate(),
                    new ItemStack(Items.WHEAT));
            this.level.addFreshEntity(item);
            this.litter.add(item);
        }
    }

    private double coordinate() {
        return this.random.nextDouble(1 - this.radius(), this.radius() - 1);
    }

    private static void protect(LivingEntity entity) {
        entity.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, MobEffectInstance.INFINITE_DURATION, 4, false,
                false));
    }

    /** Makes bots for so many players, who join when they are told to. */
    void addBots(int count) {
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", this.server.getPort());
        ClientProtocol protocol = ClientProtocol.of(this.server.registryAccess());
        for (int i = 0; i < count; i++) {
            this.bots.add(new BotClient(i, protocol, this.traffic, this.radius() - 1, address));
        }
    }

    /** Lets a bot join, by its index. */
    void connect(int bot) {
        this.bots.get(bot).connect(this.group);
    }

    /** Lets those join as well who are more than the crowd's number. */
    void connectOthers() {
        for (int i = this.settings.players(); i < this.bots.size(); i++) {
            this.connect(i);
        }
    }

    /** Gives those who have just joined their place in the square. */
    void placeArrivals() {
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            if (player.tickCount == 1) {
                this.place(player);
            }
        }
    }

    /** The crowd fights back, but no player dies, starves or leaves. */
    private void place(ServerPlayer player) {
        protect(player);
        player.addEffect(new MobEffectInstance(MobEffects.SATURATION, MobEffectInstance.INFINITE_DURATION, 0, false,
                false));
        player.connection.teleport(this.coordinate(), GROUND, this.coordinate(), 0, 0);
    }

    /** Whether everyone has joined, loaded the square and been there for a second. */
    boolean isComplete() {
        List<ServerPlayer> players = this.server.getPlayerList().getPlayers();
        if (players.size() < this.settings.players()) {
            return false;
        }

        for (ServerPlayer player : players) {
            if (!player.connection.hasClientLoaded() || player.tickCount < 20) {
                return false;
            }
        }
        return true;
    }

    /** What the crowd needs after every tick. Fails if a bot has lost its connection. */
    void keepUp() {
        for (BotClient bot : this.bots) {
            bot.checkConnection();
        }
        this.fill();
        this.aim();
    }

    /** Points a twentieth of the bots at an enemy in reach, so each bot attacks about once a second. */
    private void aim() {
        for (int i = this.server.getTickCount() % ATTACK_INTERVAL; i < this.bots.size(); i += ATTACK_INTERVAL) {
            BotClient bot = this.bots.get(i);
            ServerPlayer player = this.server.getPlayerList().getPlayerByName(bot.name());
            if (player == null) {
                continue;
            }

            List<Entity> enemies = this.level.getEntities(player, player.getBoundingBox().inflate(2),
                    entity -> entity instanceof Enemy && entity.isAlive());
            if (!enemies.isEmpty()) {
                bot.attack(enemies.getFirst().getId());
            }
        }
    }

    /** Whether the player is still in the square. */
    boolean contains(ServerPlayer player) {
        int edge = this.radius() + 1;
        return player.level() == this.level && Math.abs(player.getX()) < edge && Math.abs(player.getZ()) < edge;
    }

    /** The player goes elsewhere: what they feel from now on says nothing about the crowd. */
    void leave(ServerPlayer player) {
        String name = player.getGameProfile().name();
        this.bots.stream().filter(bot -> bot.name().equals(name)).findFirst().orElseThrow().leaveCrowd();
    }
}
