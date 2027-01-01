package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Sha1CollisionFixture;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.generation.HeadRequirementsException;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

@ExtendWith(FabricEnvironment.class)
class HeadFailureRoutingTest {

	@TempDir
	Path tempDir;

	@BeforeEach
	void reset() {
		SessionNotices.reset();
		ScreenManager.installFailureActions(ScreenManager.FailureActions.NONE);
	}

	@AfterEach
	void restore() {
		SessionNotices.reset();
		ScreenManager.install(new ScreenService() {
		});
		ScreenManager.installFailureActions(ScreenManager.FailureActions.NONE);
	}

	@Test
	void launchQueuesRequiresPromptAndStillLoadsInstalledPack() throws Exception {
		Environment previous = Environment.installed();
		Environment
				.install(EnvironmentType.CLIENT, null, "fabric", "1.20.1", "0.16.0", "5.0.0-rc.12", false, null, true);
		try {
			ClientStorage storage = activePack("launch-req");
			AtomicInteger loads = new AtomicInteger();
			HeadRequirementsException requires = new HeadRequirementsException(
					List.of("future-feature"), "99.0.0", "Req Pack");
			ModpackSync sync = new ModpackSync(
					storage, request -> loads.incrementAndGet(), PreloadProgress.NOOP, (seeded, id, ask) -> {
						throw fetchFailure(requires);
					});

			sync.launch(false, false);

			assertEquals(
					"base", Files.readString(storage.activePath("config/base.toml")),
					"installed pack must still be reconciled and kept when head requires a newer mod");
			SessionNotices.PendingPrompt pending = SessionNotices.takePrompt();
			assertNotNull(pending, "requires prompt must be queued for the title screen");
			assertEquals("automodpack.requires.title", ((Prompt.Text) pending.prompt().title()).key());
			assertTrue(
					hasAnswer(pending.prompt(), Prompts.UPDATE), "launch prompt must offer Update for a newer version");
		} finally {
			Environment.restore(previous);
		}
	}

	@Test
	void launchQueuesBackwardsPromptLoadsInstalledPackAndAcceptRecordsAndRetries() throws Exception {
		Environment previous = Environment.installed();
		Environment
				.install(EnvironmentType.CLIENT, null, "fabric", "1.20.1", "0.16.0", "5.0.0-rc.12", false, null, true);
		try {
			ClientStorage storage = activePack("launch-back");
			String key = AcceptedHeadStore.keyOf("aa".repeat(32), null, storage.activeModpackId());
			GenerationJsons.HeadDocumentFields v10 = TestPacks
					.head(TestPacks.manifest("Back Pack", "config/a.txt", "hello"));
			v10.journalHead = 10;
			v10.sha512 = Map.of("0".repeat(40), "1".repeat(128));
			AcceptedHeadStore.recordNormal(storage, key, v10);

			HeadMovedBackwardsException backwards = new HeadMovedBackwardsException(
					storage.activeModpackId(), "Back Pack", key, 10, 4, true, true, true);
			AtomicInteger loads = new AtomicInteger();
			AtomicInteger fetchCount = new AtomicInteger();
			CountDownLatch retried = new CountDownLatch(1);
			ModpackSync sync = new ModpackSync(
					storage, request -> loads.incrementAndGet(), PreloadProgress.NOOP, (seeded, id, ask) -> {
						if (fetchCount.incrementAndGet() == 1) throw fetchFailure(backwards);
						retried.countDown();
						throw fetchFailure(
								new HeadMovedBackwardsException(
										storage.activeModpackId(), "Back Pack", key, 4, 4, true, true, false));
					});

			sync.launch(false, false);

			assertEquals(
					"base", Files.readString(storage.activePath("config/base.toml")),
					"installed pack must still be reconciled and kept when head moved backwards");
			SessionNotices.PendingPrompt pending = SessionNotices.takePrompt();
			assertNotNull(pending, "backwards prompt must be queued for the title screen");
			assertEquals("automodpack.backwards.title", ((Prompt.Text) pending.prompt().title()).key());
			assertTrue(hasAnswer(pending.prompt(), Prompts.ALLOW));

			assertEquals(Prompts.ALLOW_ALWAYS, pending.prompt().box().tickedAnswer());
			pending.onAnswer().accept(Prompts.ALLOW_ALWAYS);
			assertTrue(retried.await(10, TimeUnit.SECONDS), "Accept must retry the failed sync");
			GenerationJsons.HeadDocumentFields v4 = TestPacks
					.head(TestPacks.manifest("Back Pack", "config/a.txt", "hello"));
			v4.journalHead = 4;
			v4.sha512 = Map.of("0".repeat(40), "1".repeat(128));
			assertTrue(AcceptedHeadStore.followsOlder(storage, storage.activeModpackId()));
			// Check passes without throwing -> accepted #4 became the new high-water mark.
			AcceptedHeadStore.check(storage, key, v4, true);
		} finally {
			Environment.restore(previous);
		}
	}

	@Test
	void screenManagerHidesDeadButtonsAndDispatchesLiveActions() throws Exception {
		Environment previous = TestEnvironment.swap("fabric", "1.20.1", "5.0.0-rc.12", "0.16.0");
		try {
			AtomicReference<Prompt> shown = new AtomicReference<>();
			ScreenManager.install(new ScreenService() {
				@Override
				public CompletableFuture<String> show(Prompt prompt) {
					shown.set(prompt);
					return CompletableFuture.completedFuture(Prompts.BACK);
				}
			});

			HeadRequirementsException requires = new HeadRequirementsException(List.of("x"), "99.0.0", "Pack");
			HeadMovedBackwardsException backwards = new HeadMovedBackwardsException(
					"id", "Pack", "k", 5, 3, true, true, true);

			// Without installed actions, neither Update nor Accept may appear.
			assertFalse(hasAnswer(Prompts.failure(request(requires, null)), Prompts.UPDATE));
			assertFalse(hasAnswer(Prompts.failure(request(backwards, () -> {})), Prompts.ALLOW));

			// With installed actions: Update appears when newer; Accept appears only with a retry action.
			AtomicReference<String> updatedTo = new AtomicReference<>();
			AtomicBoolean accepted = new AtomicBoolean();
			AtomicBoolean retried = new AtomicBoolean();
			ScreenManager.installFailureActions(new ScreenManager.FailureActions() {
				@Override
				public boolean canUpdateMod() {
					return true;
				}

				@Override
				public void updateMod(String targetVersion) {
					updatedTo.set(targetVersion);
				}

				@Override
				public boolean canAcceptBackwards() {
					return true;
				}

				@Override
				public void acceptBackwards(HeadMovedBackwardsException ex, boolean always, Runnable onAccepted) {
					accepted.set(true);
					if (onAccepted != null) onAccepted.run();
				}
			});

			assertTrue(hasAnswer(Prompts.failure(request(requires, null)), Prompts.UPDATE));
			assertFalse(
					hasAnswer(Prompts.failure(request(backwards, null)), Prompts.ALLOW),
					"Accept must not appear when the caller cannot retry");
			assertTrue(hasAnswer(Prompts.failure(request(backwards, () -> retried.set(true))), Prompts.ALLOW));

			// Dispatching UPDATE calls updateMod.
			ScreenManager.handleFailureAnswer(requires, null, Prompts.UPDATE);
			assertEquals("99.0.0", updatedTo.get());

			// Dispatching ALLOW calls acceptBackwards and then runs the retry action.
			ScreenManager.install(new ScreenService() {
				@Override
				public CompletableFuture<String> show(Prompt prompt) {
					shown.set(prompt);
					return CompletableFuture.completedFuture(Prompts.ALLOW);
				}
			});
			ScreenManager.failure(request(backwards, () -> retried.set(true))).join();
			assertTrue(accepted.get());
			assertTrue(retried.get());
		} finally {
			TestEnvironment.restore(previous);
		}
	}

	@Test
	void censusCollisionCarriesOwnerFoldersAndRoutesToCollisionPrompt() throws Exception {
		Path dataRoot = tempDir.resolve("collision-data");
		ClientStorage ownerOne = TestDataRoot.open(tempDir.resolve("instance-one"), dataRoot);
		ClientStorage ownerTwo = TestDataRoot.open(tempDir.resolve("instance-two"), dataRoot);

		ClientObjectStore.storeObject(ownerOne, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.A);
		SharedObjectOwnership.publish(ownerOne.dataLocation(), "client", Set.of(Sha1CollisionFixture.SHA1));

		ModpackJsons.CompleteModpackContentFields policy = new ModpackJsons.CompleteModpackContentFields();
		policy.modpackId = ModpackId.generate();
		policy.modpackName = "Pack B";
		ModpackGroupFields group = new ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(
				"mods/good.jar", new GroupFileFields(
						String.valueOf(Sha1CollisionFixture.B.length), false, Sha1CollisionFixture.SHA1, null));
		policy.groups = Map.of("main", group);
		GenerationJsons.HeadDocumentFields head = TestPacks.head(GroupManifestValidator.validate(policy));
		head.sha512 = Map.of(Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_B);
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(head, ClientPlatform.current());

		Sha1CollisionException collision = assertThrows(
				Sha1CollisionException.class, () -> ClientGenerationDiff.objects(ownerTwo, target));
		assertFalse(collision.ownerFolders().isEmpty(), "census collision must include owner folders");
		assertTrue(collision.ownerFolders().get(0).contains("instance-one"), collision.ownerFolders().toString());

		Prompt prompt = Prompts.failure(request(collision, null));
		assertEquals("automodpack.collision.title", ((Prompt.Text) prompt.title()).key());
		assertEquals(
				"mods/good.jar", ((Prompt.Literal) prompt.headers().get(0)).value(),
				"collision prompt must name the colliding file");
		assertTrue(
				prompt.texts()
						.stream()
						.anyMatch(
								text -> text.key().equals("automodpack.collision.owners")
										&& String.valueOf(text.args()).contains("instance-one")),
				"collision prompt must name the holding instance folder");
		assertTrue(
				prompt.texts().stream().anyMatch(text -> text.key().equals("automodpack.collision.waysOut")),
				"collision prompt must explain both ways out");
	}

	private ClientStorage activePack(String name) throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(tempDir.resolve(name + "-game"), tempDir.resolve(name + "-data"));
		SelectedModpackTarget target = TestPacks.generation(
				storage, "route01", "fabric", "0.16.0", "1.20.1", Map.of("config/base.toml", "base"), Set.of(), null,
				TestPacks.CREATED);
		Files.createDirectories(storage.activePath("mods"));
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		InetSocketAddress address = InetSocketAddress.createUnresolved("play.example.com", 25565);
		ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(
				address, address, ModpackConnectionMode.MAGIC, null);
		ConnectionStore.saveConnection(storage, "route01", info);
		return storage;
	}

	private static ModpackSync.FetchFailure fetchFailure(Throwable cause) {
		return new ModpackSync.FetchFailure(ManifestFetcher.ManifestFetchState.OPERATION_FAILED, cause);
	}

	private static FailureRequest request(Throwable cause, Runnable retry) {
		return FailureRequest.of(
				cause, "automodpack.error.update", FailureCategory.UPDATE, FailureDestination.CURRENT_SCREEN, retry);
	}

	private static boolean hasAnswer(Prompt prompt, String answer) {
		return prompt.rows().stream().flatMap(List::stream).anyMatch(action -> answer.equals(action.answer()));
	}
}
