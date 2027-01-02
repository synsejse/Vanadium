package com.synsenetwork.vanadium.integration;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.playerfile.HeldAdvancementRead;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.CriterionProgress;
import net.minecraft.advancements.triggers.ConsumeItemTrigger;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The advancements are reloaded while the disk doesn't answer for a player's file. The server thread doesn't wait, and
 * the player has what they had in the game, which isn't what the file has. What they haven't earned can still be
 * earned, an advancement that is gone is forgotten, and a reload within a reload loses nothing.
 */
final class AdvancementReloadChecks {
    private static final String NAME = "ReloadedPlayer";
    private static final UUID ID = UUIDUtil.createOfflinePlayerUUID(NAME);

    /** An advancement with one criterion, which the player completes. */
    private static final Identifier COMPLETED = Identifier.withDefaultNamespace("story/root");
    private static final String COMPLETED_CRITERION = "crafting_table";

    /** An advancement with a criterion per food, of which the player completes some. */
    private static final Identifier DIET = Identifier.withDefaultNamespace("husbandry/balanced_diet");

    /** In the file and in the game. */
    private static final String KEPT = "apple";

    /** Only in the file, because it is revoked after the save. */
    private static final String REVOKED = "beef";

    /** Only in the game, because it is earned after the save. */
    private static final String UNSAVED = "bread";

    /** Earned after the reload. */
    private static final String LATER = "golden_carrot";

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** The server's advancements without {@link #DIET}, as after the data pack that had it was removed. */
    private static final class WithoutDiet extends ServerAdvancementManager {
        private WithoutDiet(MinecraftServer server) {
            super(server.reloadableRegistries().lookup());
        }

        @Override
        public @Nullable AdvancementHolder get(Identifier id) {
            return id.equals(DIET) ? null : super.get(id);
        }

        @Override
        public Collection<AdvancementHolder> getAllAdvancements() {
            return super.getAllAdvancements().stream().filter(holder -> !holder.id().equals(DIET)).toList();
        }
    }

    /**
     * Reloads once more when Minecraft looks for advancements that are earned by themselves. Their rewards can run a
     * function that does the same.
     */
    private static final class ReloadingAgain extends ServerAdvancementManager {
        private final PlayerAdvancements advancements;
        private final ServerAdvancementManager inner;
        private boolean hasReloaded;

        private ReloadingAgain(MinecraftServer server, PlayerAdvancements advancements) {
            super(server.reloadableRegistries().lookup());
            this.advancements = advancements;
            this.inner = server.getAdvancements();
        }

        @Override
        public Collection<AdvancementHolder> getAllAdvancements() {
            if (!this.hasReloaded) {
                this.hasReloaded = true;
                this.advancements.reload(this.inner);
            }
            return super.getAllAdvancements();
        }
    }

    private final MinecraftServer server;
    private final Path file;
    private TestClient client;
    private CompletableFuture<Void> flush;
    private @Nullable HeldAdvancementRead read;

    AdvancementReloadChecks(MinecraftServer server) {
        this.server = server;
        this.file = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR).resolve(ID + ".json");
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.releaseRead());
    }

    /** Needs room for one player. */
    void schedule(TickedChecks checks) {
        checks.then("advancement reload: connect a player", () ->
                this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("advancement reload: the player is in the game", LIMIT, () -> {
            this.client.view().checkConnected();
            return this.client.view().status() == ClientView.Status.READY;
        });

        checks.then("advancement reload: save some progress", () -> {
            this.award(COMPLETED, COMPLETED_CRITERION);
            this.award(DIET, KEPT);
            this.award(DIET, REVOKED);
            this.save();
        });
        this.awaitSave(checks, "advancement reload: the progress is on the disk");
        checks.await("advancement reload: only the disk has the file", LIMIT, () -> {
            HeldAdvancementRead next = new HeldAdvancementRead(this.files(), this.file);
            if (!next.canBegin()) {
                return false;
            }
            this.read = next;
            next.begin();
            return true;
        });
        checks.await("advancement reload: the read is held", LIMIT, () -> this.held().isHolding());

        checks.then("advancement reload: reload while the read is held", this::reloadDuringRead);
        checks.await("advancement reload: the client has been sent the progress", LIMIT, () ->
                !this.isFirstPacket() && this.changed().isEmpty());
        checks.then("advancement reload: reload within a reload", this::reloadWithinReload);
        checks.then("advancement reload: remove an advancement and bring it back", this::removeAdvancement);

        checks.then("advancement reload: save the reloaded progress", () -> {
            check(this.held().isHolding(), "a later reload waited for the held read");
            this.releaseRead();
            this.save();
        });
        this.awaitSave(checks, "advancement reload: the reloaded progress is on the disk");
        checks.then("advancement reload: the file has the reloaded progress", () -> {
            this.checkFile();
            this.client.close();
        });
        checks.await("advancement reload: the player is gone", LIMIT, () ->
                this.server.getPlayerList().getPlayer(ID) == null);
    }

    /** The game and the file differ by then, and the game counts. */
    private void reloadDuringRead() {
        this.award(DIET, UNSAVED);
        check(this.advancements().revoke(this.holder(DIET), REVOKED), "the saved criterion could not be revoked");
        Instant earned = Objects.requireNonNull(this.criterion(DIET, KEPT).getObtained());

        this.server.getPlayerList().reloadResources();
        check(this.held().isHolding(), "the reload waited for the held read");

        check(this.isEarned(COMPLETED, COMPLETED_CRITERION), "the reload lost a completed advancement");
        check(this.advancements().getOrStartProgress(this.holder(COMPLETED)).isDone(),
                "the completed advancement has not got its requirements back");
        check(earned.truncatedTo(ChronoUnit.SECONDS).equals(this.criterion(DIET, KEPT).getObtained()),
                "the reload changed when a criterion was earned");
        check(this.isEarned(DIET, UNSAVED), "the reload lost progress that was not saved");
        check(!this.isEarned(DIET, REVOKED), "the reload took revoked progress from the file");

        check(this.isFirstPacket(), "the client would keep its old advancements");
        check(this.changed().containsAll(List.of(this.holder(COMPLETED), this.holder(DIET))),
                "the reloaded progress is not marked for the client");

        check(!this.isListening(KEPT) && !this.isListening(UNSAVED), "an earned criterion is listened for");
        check(this.isListening(REVOKED) && this.isListening(LATER), "a missing criterion is not listened for");
        this.eat(Items.GOLDEN_CARROT);
        check(this.isEarned(DIET, LATER) && !this.isListening(LATER), "the reloaded player could not earn a criterion");
    }

    private void reloadWithinReload() {
        ReloadingAgain manager = new ReloadingAgain(this.server, this.advancements());
        this.advancements().reload(manager);
        check(manager.hasReloaded, "there was no inner reload");

        check(this.isEarned(COMPLETED, COMPLETED_CRITERION), "the inner reload lost a completed advancement");
        for (String criterion : List.of(KEPT, UNSAVED, LATER)) {
            check(this.isEarned(DIET, criterion) && !this.isListening(criterion),
                    () -> "the inner reload lost " + criterion);
        }
        check(!this.isEarned(DIET, REVOKED) && this.isListening(REVOKED),
                "the inner reload changed a missing criterion");
    }

    private void removeAdvancement() {
        this.advancements().reload(new WithoutDiet(this.server));
        Map<AdvancementHolder, ?> progress = this.state("progress");
        check(!progress.containsKey(this.holder(DIET)), "the removed advancement has progress");
        check(!this.isListening(REVOKED), "the removed advancement is listened for");
        check(this.isEarned(COMPLETED, COMPLETED_CRITERION), "another advancement was lost with the removed one");

        // The file still has progress for it, which would come back if the reload read it.
        this.advancements().reload(this.server.getAdvancements());
        for (String criterion : List.of(KEPT, REVOKED, UNSAVED, LATER)) {
            check(!this.isEarned(DIET, criterion) && this.isListening(criterion),
                    () -> "the advancement that came back has progress for " + criterion);
        }
        this.eat(Items.APPLE);
        check(this.isEarned(DIET, KEPT), "the advancement that came back could not be earned");
    }

    private void checkFile() {
        try {
            JsonObject saved = JsonParser.parseString(Files.readString(this.file)).getAsJsonObject();
            check(saved.getAsJsonObject(COMPLETED.toString()).get("done").getAsBoolean(),
                    "the file does not have the completed advancement");
            Set<String> diet = saved.getAsJsonObject(DIET.toString()).getAsJsonObject("criteria").keySet();
            check(diet.equals(Set.of(KEPT)), () -> "the file has the criteria " + diet);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void save() {
        this.server.getPlayerList().saveAll();
        this.flush = this.files().startFlush();
    }

    private void awaitSave(TickedChecks checks, String label) {
        checks.await(label, LIMIT, () -> {
            // Throws if a write has failed.
            this.flush.getNow(null);
            return this.flush.isDone();
        });
    }

    private void award(Identifier advancement, String criterion) {
        check(this.advancements().award(this.holder(advancement), criterion),
                () -> criterion + " could not be awarded");
    }

    /** What Minecraft does when a player has eaten. */
    private void eat(Item food) {
        CriteriaTriggers.CONSUME_ITEM.trigger(this.player(), new ItemStack(food));
    }

    private boolean isEarned(Identifier advancement, String criterion) {
        return this.criterion(advancement, criterion).isDone();
    }

    private CriterionProgress criterion(Identifier advancement, String criterion) {
        return Objects.requireNonNull(
                this.advancements().getOrStartProgress(this.holder(advancement)).getCriterion(criterion),
                () -> advancement + " has no criterion " + criterion);
    }

    /** @param criterion of {@link #DIET} */
    private boolean isListening(String criterion) {
        Map<PlayerAdvancements.TriggerInstanceKey, ConsumeItemTrigger.TriggerInstance> listeners =
                this.advancements().getTriggerMapForType(CriteriaTriggers.CONSUME_ITEM);
        return listeners != null
                && listeners.containsKey(new PlayerAdvancements.TriggerInstanceKey(this.holder(DIET), criterion));
    }

    /** Whether the next packet tells the client to forget its advancements. */
    private boolean isFirstPacket() {
        return this.<Boolean>state("isFirstPacket");
    }

    /** Whose progress the next packet has. */
    private Set<AdvancementHolder> changed() {
        return this.state("progressChanged");
    }

    private <T> T state(String field) {
        return Reflection.get(Reflection.field(PlayerAdvancements.class, field), this.advancements());
    }

    private PlayerAdvancements advancements() {
        return this.player().getAdvancements();
    }

    private ServerPlayer player() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayer(ID), "the player is missing");
    }

    private AdvancementHolder holder(Identifier advancement) {
        return Objects.requireNonNull(this.server.getAdvancements().get(advancement),
                () -> "there is no advancement " + advancement);
    }

    private PlayerFiles files() {
        return Objects.requireNonNull(PlayerFilesAccess.current(), "the server has no player files");
    }

    private HeldAdvancementRead held() {
        return Objects.requireNonNull(this.read, "no read has begun");
    }

    /** The held read may not keep the server from stopping after a failure. */
    private void releaseRead() {
        if (this.read != null) {
            this.read.release();
        }
    }
}
