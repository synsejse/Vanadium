package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.BotClient;
import com.synsenetwork.vanadium.live.BotTraffic;
import com.synsenetwork.vanadium.live.ClientProtocol;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.WindowCounters;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Clients that connect at the same moment over TCP log in, get their chunks, play and leave, as real ones do. Then the
 * server pauses because it is empty, and the next client wakes it.
 */
final class LoginChecks {
    private static final int CLIENTS = 3;
    private static final double RADIUS = 8;
    private static final int TICKS_PER_SECOND = 20;
    private static final Field EMPTY_TICKS = Reflection.field(MinecraftServer.class, "emptyTicks");

    private final MinecraftServer server;

    private final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1,
            Thread.ofPlatform().daemon().name(WindowCounters.CLIENT_THREADS, 0).factory(), NioIoHandler.newFactory());

    private final BotTraffic traffic = new BotTraffic();
    private final ClientProtocol protocol;
    private final List<BotClient> bots = new ArrayList<>();

    /** Where each of them stood when they began to walk. */
    private final Map<BotClient, Vec3> began = new HashMap<>();

    /** How many of the blocks they touched the server has confirmed. */
    private int confirmed;

    LoginChecks(MinecraftServer server) {
        this.server = server;
        this.protocol = ClientProtocol.of(server.registryAccess());
        for (int i = 0; i < CLIENTS; i++) {
            this.bots.add(this.client(i));
        }
    }

    private BotClient client(int index) {
        return new BotClient(index, this.protocol, this.traffic, RADIUS,
                new InetSocketAddress("127.0.0.1", this.server.getPort()));
    }

    void schedule(TickedChecks checks) {
        checks.then("login: " + CLIENTS + " clients connect at once", () -> {
            for (BotClient bot : this.bots) {
                bot.connect(this.group);
            }
        });

        checks.awaitAsync("login: all of them are in the game", 200, () ->
                this.bots.stream().allMatch(this::hasLoaded));

        checks.then("login: they begin to walk", () -> {
            for (BotClient bot : this.bots) {
                this.began.put(bot, this.inGame(bot).position());
            }
        });

        checks.awaitAsync("login: they get somewhere, and the server confirms what they touch", 100, () -> {
            this.confirmed += this.traffic.take().get("block_ack_count").intValue();
            return this.confirmed >= CLIENTS && this.bots.stream().allMatch(bot ->
                    this.inGame(bot).position().distanceTo(this.began.get(bot)) > 1);
        });

        checks.then("login: they leave", () -> {
            for (BotClient bot : this.bots) {
                bot.disconnect();
            }
        });

        checks.awaitAsync("login: the server lets them go", 100, () -> {
            List<String> online = List.of(this.server.getPlayerNames());
            return this.bots.stream().noneMatch(bot -> online.contains(bot.name()));
        });

        this.schedulePause(checks);

        checks.then("login: done", () -> {
            this.group.shutdownGracefully();
            System.out.println("LOGIN_CHECKS_PASSED clients=" + CLIENTS + " confirmed=" + this.confirmed);
        });
    }

    private void schedulePause(TickedChecks checks) {
        DedicatedServer dedicated = (DedicatedServer) this.server;
        BotClient visitor = this.client(CLIENTS);
        AtomicInteger pausedTick = new AtomicInteger();

        checks.then("login: the empty server may pause", () -> {
            check(this.server.getPlayerCount() == 0, () ->
                    "still here: " + List.of(this.server.getPlayerNames()));
            dedicated.setPauseWhenEmptySeconds(1);
            // No step runs while it is paused.
            Thread.ofPlatform().daemon().start(() -> {
                this.awaitPause();
                pausedTick.set(this.server.getTickCount());
                visitor.connect(this.group);
            });
        });

        checks.awaitAsync("login: a client wakes the paused server", 200, () -> this.hasLoaded(visitor));

        checks.then("login: they leave as well", () -> {
            check(pausedTick.get() > 0, "the server did not pause");
            dedicated.setPauseWhenEmptySeconds(60);
            visitor.disconnect();
        });

        checks.awaitAsync("login: the server is empty again", 100, () -> this.server.getPlayerCount() == 0);
    }

    private void awaitPause() {
        try {
            while (Reflection.<Integer>get(EMPTY_TICKS, this.server) < 2 * TICKS_PER_SECOND) {
                Thread.sleep(10);
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean hasLoaded(BotClient bot) {
        ServerPlayer player = this.player(bot);
        return player != null && player.connection.hasClientLoaded();
    }

    /** Null until the bot has joined, and after it left. */
    private @Nullable ServerPlayer player(BotClient bot) {
        bot.checkConnection();
        return this.server.getPlayerList().getPlayerByName(bot.name());
    }

    private ServerPlayer inGame(BotClient bot) {
        return Objects.requireNonNull(this.player(bot), () -> bot.name() + " left");
    }
}
