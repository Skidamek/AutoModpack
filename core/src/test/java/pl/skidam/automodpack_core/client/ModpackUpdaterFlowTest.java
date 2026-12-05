package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Drives the shared pipeline through the public entry points: removal and an inline switch, with the real commit engine. */
class ModpackUpdaterFlowTest {
	private static final String PACK = "flowabc";
	private static final String CONFIG = "config/flow.toml";

	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;
	private RecordingScreens screens;

	@BeforeEach
	void install() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
		screens = new RecordingScreens();
		ScreenManager.install(screens);
	}

	@AfterEach
	void reset() {
		ScreenManager.install(new ScreenService() {
		});
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void removalCommitsFromThePreviewAndRunsReleasedAndRemoved() throws Exception {
		ClientStorage storage = storage();
		installTarget(storage, "v1");
		assertNotNull(storage.readActiveState());
		boolean[] released = new boolean[1];
		boolean[] removed = new boolean[1];

		new ModpackUpdater(storage, loader(), null, ModpackUpdater.Source.offline()).removeOrDeactivate(false, "Flow", () -> released[0] = true, () -> removed[0] = true);

		await(() -> screens.preview != null || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		screens.preview.continueAction().run();

		await(() -> released[0] || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertTrue(released[0]);
		assertFalse(removed[0], "a removal that changes a game file offers the restart instead of navigating away");
		assertTrue(screens.restart);
		assertNull(storage.readActiveState());
		assertTrue(storage.selections().get(PACK).isEmpty());
		assertFalse(screens.completed, "removal keeps the caller's navigation instead of completing the update screen");
	}

	@Test
	void anUngatedSwitchAppliesInlineAndOffersTheRestart() throws Exception {
		ClientStorage storage = storage();
		SelectedModpackTarget installed = installTarget(storage, "v1");
		SelectedModpackTarget next = target(storage, installed.document(), "v2", 1);
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(PACK).orElse(null);
		storage.selections().put(PACK, next.selection().intent());
		boolean[] released = new boolean[1];

		ModpackUpdater.switchInstalled(storage, next.document(), applied, next.selection().intent(), "Flow", () -> released[0] = true, loader());

		await(() -> screens.restart || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertNull(screens.preview, "nothing unverified or unowned asks the player first");
		assertFalse(released[0], "a committed switch owns the screen instead of releasing it");
		assertTrue(screens.restart);
		assertEquals(next.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	private ClientStorage storage() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private SelectedModpackTarget installTarget(ClientStorage storage, String content) throws Exception {
		SelectedModpackTarget target = target(storage, null, content, 0);
		try (ModpackApply apply = ModpackApply.open(target, storage, null, null, null, false, loader())) {
			ModpackApply.Prepared prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
		return target;
	}

	private SelectedModpackTarget target(ClientStorage storage, PackDocument parent, String content, int version) throws Exception {
		byte[] bytes = (CONFIG + " " + content).getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(bytes), bytes);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Flow";
		fields.loader = "fabric";
		fields.loaderVersion = "0.16.0";
		fields.mcVersion = "1.20.1";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(CONFIG, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(bytes.length), false, HashUtils.sha1(bytes), "0"));
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null
				? TestPacks.document(manifest)
				: TestPacks.document(manifest, parent.ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, parent == null ? null : SelectionIntent.DEFAULTS, SelectionIntent.DEFAULTS, ClientPlatform.LINUX);
	}

	private static ModpackLoaderService loader() {
		return new ModpackLoaderService() {
			@Override
			public void loadModpack(ModpackLoadRequest request) {}
		};
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 30_000;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) return;
			Thread.sleep(20);
		}
		fail("condition did not become true in time");
	}

	private static final class RecordingScreens implements ScreenService {
		volatile PreviewPayload preview;
		volatile boolean completed;
		volatile boolean restart;
		volatile Throwable failure;

		@Override
		public boolean preview(PreviewPayload payload) {
			preview = payload;
			return true;
		}

		@Override
		public void failure(FailureRequest request) {
			failure = request.cause();
		}

		@Override
		public void completeWithoutRestart() {
			completed = true;
		}

		@Override
		public void restart(UpdateType updateType, Changelogs changelogs) {
			restart = true;
		}
	}
}
