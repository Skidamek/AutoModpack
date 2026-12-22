package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientOverlaySnapshot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PlanInputs;
import pl.skidam.automodpack_core.update.PlanRows;
import pl.skidam.automodpack_core.update.PlannedAgainst;
import pl.skidam.automodpack_core.update.SelfUpdateSwap;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.SemanticVersion;

/**
 * The boot and self-update seams: config defaults and bootstrap, pending-transaction recovery and its restart budget, the
 * instance-level self-update record, the runtime jar copy, the detached helper process, and the preload window's text.
 */
class BootSelfUpdateTest {
	@TempDir
	Path temporaryDirectory;

	// --- clean boot ---

	@Test
	void emptyStorageRecoversToDefaultsAndClearsAStaleGuard() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		UpdateRecovery.deferredGuard(storage).evaluateAndRecord("stale");
		Path guardFile = storage.runtimeFile();
		assertTrue(Files.exists(guardFile));

		BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

		assertNotNull(storage.clientConfig().current());
		assertTrue(storage.activeModpackId().isBlank());
		assertTrue(storage.pendingInstallId().isBlank());
		assertFalse(decision.trustedBootstrapApply());
		assertFalse(decision.bootAsIs());
		assertFalse(Files.exists(guardFile));
	}

	@Test
	void installBootstrapWithoutSecretIsATrustedApply() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		ConnectionJsons.KnownHostsBootstrapFields fields = BootstrapConfig.install(
				AddressHelpers.parseOrigin("play.example.com"), null, "abc1234",
				AddressHelpers.parseEndpoint("downloads.example.com:25564"), ModpackConnectionMode.HTTP, null, null);
		Files.createDirectories(storage.bootstrapFile().getParent());
		Durable.rebuildable(
				storage.bootstrapFile(), ConnectionJsons.KnownHostsBootstrapFields.class, "Bootstrap export")
				.write(fields);

		BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

		assertTrue(decision.trustedBootstrapApply());
		assertEquals("abc1234", storage.pendingInstallId());
		assertFalse(Files.exists(storage.bootstrapFile()));
	}

	@Test
	void pinOnlyBootstrapIsNotATrustedApply() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		ConnectionJsons.KnownHostsBootstrapFields fields = new ConnectionJsons.KnownHostsBootstrapFields();
		fields.origin = "play.example.com";
		Files.createDirectories(storage.bootstrapFile().getParent());
		Durable.rebuildable(
				storage.bootstrapFile(), ConnectionJsons.KnownHostsBootstrapFields.class, "Bootstrap export")
				.write(fields);

		BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

		assertFalse(decision.trustedBootstrapApply());
		assertTrue(storage.pendingInstallId().isBlank());
	}

	@Test
	void aPendingUpdateWhoseReviewedGroupsChangedRevertsInsteadOfCrashingTheBoot() throws Exception {
		ModpackLoaderService previousLoader = LoaderServices.modpackLoaderOrNull();
		Environment previousEnvironment = TestEnvironment.swap("fabric", "test", "test", "test");
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
		}
		try {
			ClientStorage storage = TestDataRoot
					.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
			GroupManifest manifest = TestPacks.manifest("test pack", "config/a.txt", "hello");
			String modpackId = manifest.modpackId();
			TestPacks.stageGeneration(storage, TestPacks.document(manifest));
			SelectionIntent selected = SelectionIntent.ofEnabled(Set.of("main"));
			storage.selections().put(modpackId, selected);
			SelectedModpackTarget target = SelectedModpackTarget
					.prepare(TestPacks.document(manifest), selected, selected, ClientPlatform.LINUX);
			String hash = HashUtils.sha1("hello".getBytes(StandardCharsets.UTF_8));
			UpdatePlan plan = new UpdatePlan(
					modpackId, target.packTarget(),
					List.of(
							PlanRows.operation(
									UpdatePlan.Root.PROJECTION, "config/a.txt", UpdatePlan.OperationType.INSTALL_OBJECT,
									hash, 5L, null)),
					Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(), ChangeSet.empty());
			new UpdateJournal(storage).write(
					UpdateTransaction.create(
							plan, target, storage.overlayDigest(modpackId),
							new PlannedAgainst(PlanInputs.of(storage.clientConfig().current()), null)));

			storage.selections().remove(modpackId);
			BootRecovery.BootDecision decision = new BootRecovery(storage, TestEnvironment.noopLoader()).recover();

			assertTrue(decision.bootAsIs());
			assertFalse(Files.exists(storage.transactionFile()));
			try (Stream<Path> files = Files.list(storage.clientDirectory())) {
				assertTrue(
						files.anyMatch(path -> path.getFileName().toString().startsWith("update-transaction.stuck-")));
			}
		} finally {
			LoaderServices.installModpackLoader(previousLoader);
			TestEnvironment.restore(previousEnvironment);
		}
	}

	@Test
	void forgettingAnUnresolvableModpackClearsOnlyTheActivePointerAndKeepsTheRestOfState() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		GroupManifest activeManifest = TestPacks.manifest("active pack", "config/active.txt", "active");
		PackDocument activeDocument = TestPacks.document(activeManifest);
		TestPacks.stageGeneration(storage, activeDocument);
		storage.writeActiveState(new ActivePointer(activeDocument, SelectionIntent.ofEnabled(Set.of("main"))));

		String otherPack = "def5678";
		SelectionIntent otherSelection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.selections().put(otherPack, otherSelection);
		byte[] editBytes = "player edit".getBytes(StandardCharsets.UTF_8);
		String editHash = HashUtils.sha1(editBytes);
		ClientObjectStore.storeObject(storage, editHash, editBytes);
		byte[] baseBytes = "base".getBytes(StandardCharsets.UTF_8);
		storage.applyOverlayRows(
				otherPack,
				List.of(
						new ClientOverlaySnapshot.Row(
								"config/player.txt", HashUtils.sha1(baseBytes), baseBytes.length,
								new UpdatePlan.FileState(editHash, editBytes.length, true))),
				List.of());
		storage.writePendingInstall(otherPack);

		JsonObject before = JsonParser.parseString(Files.readString(storage.stateFile(), StandardCharsets.UTF_8))
				.getAsJsonObject();
		JsonObject retiredPointer = before.getAsJsonObject("active");
		assertNotNull(retiredPointer, "the fixture starts with an active pointer");
		Set<String> preservedSections = new TreeSet<>(before.keySet());
		preservedSections.remove("active");

		BootRecovery.forgetUnresolvableModpack(storage, new MissingGenerationContentException("missing"));

		assertTrue(Files.exists(storage.stateFile()), "state.json stays in place");
		assertNull(storage.activePointer(), "only the active pointer is cleared");
		assertEquals(
				otherSelection, storage.selections().get(otherPack).orElseThrow(), "the other pack's selection stays");
		assertEquals(otherPack, storage.pendingInstallId(), "the other pack's pending install stays");
		assertEquals(1, storage.readOverlayRows(otherPack).size(), "the overlay row stays");
		JsonObject after = JsonParser.parseString(Files.readString(storage.stateFile(), StandardCharsets.UTF_8))
				.getAsJsonObject();
		Set<String> afterSections = new TreeSet<>(after.keySet());
		afterSections.remove("active");
		assertEquals(preservedSections, afterSections);
		for (String section : preservedSections) {
			assertEquals(
					ConfigTools.GSON.toJson(before.get(section)), ConfigTools.GSON.toJson(after.get(section)),
					section + " is preserved byte for byte");
		}

		List<Path> evidence;
		try (Stream<Path> siblings = Files.list(storage.stateFile().getParent())) {
			evidence = siblings.filter(path -> path.getFileName().toString().startsWith("state.json.active-pointer-"))
					.toList();
		}
		assertEquals(1, evidence.size(), "the retired pointer is saved as its own evidence file");
		String evidenceJson = Files.readString(evidence.get(0), StandardCharsets.UTF_8);
		assertEquals(ConfigTools.GSON.toJson(retiredPointer), evidenceJson, "the evidence holds only the pointer JSON");
		ClientStorageJsons.ClientGenerationStateFields savedPointer = ConfigTools.GSON
				.fromJson(evidenceJson, ClientStorageJsons.ClientGenerationStateFields.class);
		assertEquals(activeManifest.modpackId(), savedPointer.modpackId);
		assertEquals(activeDocument.contentToken(), savedPointer.contentToken);

		ClientObjectStore.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertTrue(Files.exists(storage.objectFile(editHash)), "the overlay CAS object stays a GC root");

		BootRecovery.forgetUnresolvableModpack(storage, new MissingGenerationContentException("missing again"));
		try (Stream<Path> siblings = Files.list(storage.stateFile().getParent())) {
			assertEquals(
					1, siblings.filter(path -> path.getFileName().toString().startsWith("state.json.active-pointer-"))
							.count(),
					"a repeated forget writes no second evidence file");
		}
	}

	// --- the two-restarts-then-boot-as-installed guard and its notice ---

	@Test
	void deferredGuardStopsRestartingOnTheThirdFailedRecover() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		UpdateLoopDetector guard = UpdateRecovery.deferredGuard(storage);
		assertSame(UpdateLoopDetector.Decision.RESTART, guard.evaluateAndRecord("tx").decision());
		assertSame(UpdateLoopDetector.Decision.RESTART, guard.evaluateAndRecord("tx").decision());
		assertSame(UpdateLoopDetector.Decision.SUPPRESS, guard.evaluateAndRecord("tx").decision());

		UpdateLoopDetector fresh = UpdateRecovery.deferredGuard(storage);
		assertSame(UpdateLoopDetector.Decision.RESTART, fresh.evaluateAndRecord("other").decision());
	}

	@Test
	void pastItsRestartsAStillHeldUpdateBootsAsInstalledAndStaysOwed() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		UpdateTransaction owed = new UpdateTransaction();
		owed.transactionId = "tx";
		Files.createDirectories(storage.transactionFile().getParent());
		Files.writeString(storage.transactionFile(), "{}");
		UpdateRecovery.deferredGuard(storage).evaluateAndRecord("tx");
		UpdateRecovery.deferredGuard(storage).evaluateAndRecord("tx");
		UpdateCommit.Deferred held = new UpdateCommit.Deferred(
				owed, "INSTALL_OBJECT", storage.gamePath("config/held.toml"), "held", null);

		for (int launch = 0; launch < 2; launch++) {
			assertTrue(UpdateRecovery.blockedRecovery(storage, owed, held, () -> held).bootAsIs());
		}

		assertTrue(Files.isRegularFile(storage.transactionFile()));
		assertSame(
				UpdateLoopDetector.Decision.SUPPRESS,
				UpdateRecovery.deferredGuard(storage).evaluateAndRecord("tx").decision());
	}

	@Test
	void failedHelperLaunchBootsAsInstalledInsteadOfRestarting() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("helper-fail-game"), temporaryDirectory.resolve("helper-fail-data"));
		UpdateTransaction owed = new UpdateTransaction();
		owed.transactionId = "tx-helper-fail";
		Files.createDirectories(storage.transactionFile().getParent());
		Files.writeString(storage.transactionFile(), "{}");
		UpdateCommit.Deferred held = new UpdateCommit.Deferred(
				owed, "INSTALL_OBJECT", storage.gamePath("config/held.toml"), "held", null);

		UpdateRecovery.RecoveryAttempt failed = UpdateRecovery
				.blockedRecovery(storage, owed, held, () -> held, () -> new IOException("spawn denied"));
		assertTrue(failed.bootAsIs(), "cannot promise a deferred restart when no helper started");
		assertTrue(Files.isRegularFile(storage.transactionFile()), "pending journal must stay owed");

		UpdateRecovery.RecoveryAttempt started = UpdateRecovery
				.blockedRecovery(storage, owed, held, () -> held, () -> null);
		assertFalse(started.bootAsIs(), "a launched helper owns the deferred restart");
	}

	@Test
	void thePlayerIsToldFromTheThirdLaunchThatBootsAsInstalled() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		UpdateTransaction owed = new UpdateTransaction();
		owed.transactionId = "tx";
		UpdateRecovery.deferredGuard(storage).evaluateAndRecord("tx");
		UpdateRecovery.deferredGuard(storage).evaluateAndRecord("tx");
		UpdateCommit.Deferred held = new UpdateCommit.Deferred(
				owed, "INSTALL_OBJECT", storage.gamePath("config/held.toml"), "held", null);
		SessionNotices.take();

		for (int launch = 1; launch <= 4; launch++) {
			assertTrue(UpdateRecovery.blockedRecovery(storage, owed, held, () -> held).bootAsIs());
			List<SessionNotices.Notice> notices = SessionNotices.take();
			assertEquals(
					launch >= UpdateRecovery.BOOTS_AS_INSTALLED_BEFORE_NOTICE ? 1 : 0, notices.size(),
					"launch " + launch);
			if (!notices.isEmpty()) assertTrue(notices.get(0).message().contains(launch + " launches"));
		}
	}

	// --- the self-update record recovered before either role wakes up ---

	@Test
	void aPendingSwapInstallsTheTargetAndClearsItsRecord() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("swap-game"), temporaryDirectory.resolve("swap-data"));
		byte[] target = "new jar".getBytes(StandardCharsets.UTF_8);
		Path object = storage.objectFile(HashUtils.sha1(target));
		Files.createDirectories(object.getParent());
		Files.write(object, target);
		Path current = Files.writeString(storage.modsDirectory().resolve("automodpack-4.0.0.jar"), "old jar");
		SelfUpdateSwap.commit(
				storage.gameDirectory(), storage.dataLocation(), "mods/automodpack-4.0.0.jar",
				"mods/automodpack-5.0.0.jar", HashUtils.sha1(target), target.length,
				HashUtils.sha1("old jar".getBytes(StandardCharsets.UTF_8)));

		SelfUpdateSwap.Recovery recovery = SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation());

		assertSame(SelfUpdateSwap.Recovery.COMPLETE, recovery);
		assertArrayEquals(target, Files.readAllBytes(storage.modsDirectory().resolve("automodpack-5.0.0.jar")));
		assertFalse(Files.exists(current));
		assertFalse(Files.exists(storage.gameDirectory().resolve(StoragePaths.SELF_UPDATE_FILE)));
	}

	// --- the runtime jar copy and cleanup ---

	@Test
	void runtimeJarSurvivesDeletingTheSourceJar() throws Exception {
		Path source = temporaryDirectory.resolve("runtime/mods/automodpack.jar");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "loaded jar");
		Path runtime = RuntimeJar.ensure(source, temporaryDirectory.resolve("runtime/helper"));
		Files.delete(source);
		assertTrue(Files.isRegularFile(runtime));
		assertEquals("loaded jar", Files.readString(runtime));
	}

	@Test
	void cleanupKeepsTheCurrentJarAndDeletesTheRest() throws Exception {
		Path dir = temporaryDirectory.resolve("runtime-cleanup");
		Files.createDirectories(dir);
		Path sourceA = temporaryDirectory.resolve("a.jar");
		Path sourceB = temporaryDirectory.resolve("b.jar");
		Files.writeString(sourceA, "a");
		Files.writeString(sourceB, "b");
		Path jarA = RuntimeJar.ensure(sourceA, dir);
		Path jarB = RuntimeJar.ensure(sourceB, dir);
		Path leftoverRuntime = dir.resolve("automodpack-runtime-old.jar");
		Path leftoverLock = dir.resolve("automodpack-runtime-old.jar.lock");
		Path leftoverUuid = dir.resolve("automodpack-update-helper-deadbeef.jar");
		Path retiredStatus = dir.resolve("last-helper-status.json");
		Files.writeString(leftoverRuntime, "old");
		Files.writeString(leftoverLock, "lock");
		Files.writeString(leftoverUuid, "uuid");
		Files.writeString(retiredStatus, "{}");

		RuntimeJar.cleanup(dir, jarB);
		assertFalse(Files.exists(jarA));
		assertTrue(Files.exists(jarB));
		assertFalse(Files.exists(leftoverRuntime));
		assertFalse(Files.exists(leftoverLock));
		assertFalse(Files.exists(leftoverUuid));
		assertFalse(Files.exists(retiredStatus));
	}

	// --- the planner's self-update floor ---

	@Test
	void aSameNameUpdateGetsADistinctTarget() throws Exception {
		Path modsDirectory = Files.createDirectories(temporaryDirectory.resolve("mods")).toAbsolutePath().normalize();
		Path currentJar = modsDirectory.resolve("automodpack-5.0.0.jar");
		String targetSha1 = "0123456789abcdef0123456789abcdef01234567";

		Path target = SelfUpdater.plannedTarget(modsDirectory, currentJar, "automodpack-5.0.0.jar", targetSha1);

		assertTrue(!currentJar.equals(target));
		assertEquals(modsDirectory, target.getParent());
		assertTrue(target.getFileName().toString().startsWith("automodpack-5.0.0-"));
		assertTrue(target.getFileName().toString().endsWith(".jar"));
		assertEquals(
				modsDirectory.resolve("automodpack-5.1.0.jar"),
				SelfUpdater.plannedTarget(modsDirectory, currentJar, "automodpack-5.1.0.jar", targetSha1));
	}

	@Test
	void unadvertisedPackVersionsFallBackToTheRunningGameVersion() {
		Environment previous = TestEnvironment.swap("fabric", "1.20.1", "test", "test");
		try {
			assertEquals("1.20.1", SelfUpdater.lookupMcVersion(""));
			assertEquals("1.20.1", SelfUpdater.lookupMcVersion(null));
			assertEquals("1.21.1", SelfUpdater.lookupMcVersion("1.21.1"));
		} finally {
			TestEnvironment.restore(previous);
		}
	}

	@Test
	void floorAllowsUpdatesTowardStable() {
		assertTrue(SelfUpdater.validUpdate(SemanticVersion.parse("5.0.0-rc.1"), SemanticVersion.parse("5.0.0-beta.3")));
		assertTrue(SelfUpdater.validUpdate(SemanticVersion.parse("5.0.0-rc.2"), SemanticVersion.parse("5.0.0-rc.1")));
		assertTrue(SelfUpdater.validUpdate(SemanticVersion.parse("5.0.0"), SemanticVersion.parse("5.0.0-rc.1")));
		assertTrue(SelfUpdater.validUpdate(SemanticVersion.parse("5.1.0-rc.1"), SemanticVersion.parse("5.0.0")));
	}

	@Test
	void floorStillBlocksLandingBelowStableWithoutProgress() {
		assertFalse(SelfUpdater.validUpdate(SemanticVersion.parse("5.0.0-beta.9"), SemanticVersion.parse("5.0.0")));
		assertFalse(
				SelfUpdater.validUpdate(SemanticVersion.parse("5.0.0-beta.1"), SemanticVersion.parse("5.0.0-rc.1")));
		assertFalse(SelfUpdater.validUpdate(SemanticVersion.parse("5.0.0-rc.1"), SemanticVersion.parse("5.0.0-rc.1")));
		assertFalse(SelfUpdater.validUpdate(SemanticVersion.parse("5.0.0-rc.1"), SemanticVersion.parse("5.0.0-rc.2")));
	}

	// --- the detached helper outlives the game on every OS CI runs ---

	@Test
	void nativeAccessFlagMatchesTheRuntime() {
		List<String> args = new ArrayList<>();
		DetachedProcesses.addNativeAccess(args);
		if (Runtime.version().feature() >= 22) assertEquals(List.of("--enable-native-access=ALL-UNNAMED"), args);
		else assertTrue(args.isEmpty());
	}

	@Test
	void parentGoneWhenThePidWasReused() {
		ProcessHandle self = ProcessHandle.current();
		Assumptions.assumeTrue(self.info().startInstant().isPresent());
		long start = self.info().startInstant().orElseThrow().toEpochMilli();
		assertFalse(UpdateHelperMain.parentGone(self, start));
		assertTrue(UpdateHelperMain.parentGone(self, start - 1));
		assertFalse(UpdateHelperMain.parentGone(self, null));
	}

	@Test
	void grandchildSurvivesParentExit() throws Exception {
		Path marker = temporaryDirectory.resolve("alive.txt");
		Path childPid = temporaryDirectory.resolve("child.pid");
		Path parentExited = temporaryDirectory.resolve("parent-exited");
		Path stopChild = temporaryDirectory.resolve("stop-child");
		Path childLog = temporaryDirectory.resolve("child.log");
		Path parentLog = temporaryDirectory.resolve("parent.log");
		String classpath = System.getProperty("java.class.path");
		Path java = DetachedProcesses.javaExecutable();
		Process parent = null;
		ProcessHandle child = null;
		try {
			parent = new ProcessBuilder(
					java.toString(), "-Xmx64M", "-cp", classpath, ParentExits.class.getName(),
					marker.toAbsolutePath().toString(), childPid.toAbsolutePath().toString(),
					parentExited.toAbsolutePath().toString(), stopChild.toAbsolutePath().toString(),
					childLog.toAbsolutePath().toString(), temporaryDirectory.toAbsolutePath().toString(), classpath)
					.directory(temporaryDirectory.toFile())
					.redirectErrorStream(true)
					.redirectOutput(parentLog.toFile())
					.start();
			assertTrue(parent.waitFor(30, TimeUnit.SECONDS), "parent spawn timed out");
			assertEquals(0, parent.exitValue(), () -> readIfPresent(parentLog) + readIfPresent(childLog));
			String pidText = awaitNonEmpty(childPid, 10);
			assertTrue(
					!pidText.isEmpty(), "detached child did not start; parent=" + readIfPresent(parentLog) + " child="
							+ readIfPresent(childLog));
			child = ProcessHandle.of(Long.parseLong(pidText)).orElseThrow();
			assertTrue(child.isAlive(), "detached child exited before the parent");
			Files.writeString(parentExited, "exit", StandardCharsets.UTF_8);
			String alive = awaitNonEmpty(marker, 10);
			assertEquals(
					"alive",
					alive.isEmpty()
							? "missing; parent=" + readIfPresent(parentLog) + " child=" + readIfPresent(childLog)
							: alive);
			Files.writeString(stopChild, "stop", StandardCharsets.UTF_8);
			child.onExit().get(10, TimeUnit.SECONDS);
		} finally {
			if (parent != null && parent.isAlive()) {
				parent.destroyForcibly();
				parent.waitFor(10, TimeUnit.SECONDS);
			}
			Files.writeString(parentExited, "exit", StandardCharsets.UTF_8);
			Files.writeString(stopChild, "stop", StandardCharsets.UTF_8);
			if (child != null && child.isAlive()) child.onExit().get(10, TimeUnit.SECONDS);
		}
	}

	/** Windows can expose a 0-byte file after create and before the write lands; wait for bytes, not existence. */
	private static String awaitNonEmpty(Path file, long seconds) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
		while (System.nanoTime() < deadline) {
			try {
				if (Files.isRegularFile(file)) {
					String text = Files.readString(file, StandardCharsets.UTF_8).trim();
					if (!text.isEmpty()) return text;
				}
			} catch (IOException ignored) {
				// The writer may still hold the file; poll again.
			}
			Thread.sleep(50);
		}
		return "";
	}

	private static String readIfPresent(Path file) {
		try {
			return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
		} catch (Exception e) {
			return e.toString();
		}
	}

	private static List<Path> classpath(String value) {
		return Arrays.stream(value.split(File.pathSeparator)).map(Path::of).toList();
	}

	public static final class ParentExits {
		public static void main(String[] args) throws Exception {
			Path marker = Path.of(args[0]);
			Path childPid = Path.of(args[1]);
			Path parentExited = Path.of(args[2]);
			Path stopChild = Path.of(args[3]);
			Path log = Path.of(args[4]);
			Path dir = Path.of(args[5]);
			DetachedProcesses.start(
					ChildLives.class, List.of("-Xmx64M"),
					List.of(marker.toString(), childPid.toString(), parentExited.toString(), stopChild.toString()), dir,
					log, classpath(args[6]));
		}
	}

	public static final class ChildLives {
		public static void main(String[] args) throws Exception {
			DetachedProcesses.ignoreHangup();
			Files.writeString(Path.of(args[1]), Long.toString(ProcessHandle.current().pid()), StandardCharsets.UTF_8);
			while (!Files.exists(Path.of(args[2]))) Thread.sleep(50);
			Files.writeString(Path.of(args[0]), "alive", StandardCharsets.UTF_8);
			while (!Files.exists(Path.of(args[3]))) Thread.sleep(50);
		}
	}

	// --- the preload window text ---

	@Test
	void aLongErrorKeepsItsFinalSurrogatePairWhole() {
		String error = "a".repeat(239) + "\uD83D\uDE00";
		String line = shownLine(List.of(error));

		assertEquals(error, line);
		assertFalse(hasUnpairedSurrogate(line));
	}

	@Test
	void truncationCountsCodePointsRatherThanUtf16Units() {
		String error = "a".repeat(239) + "\uD83D\uDE00" + "z";
		String line = shownLine(List.of(error));

		assertEquals("a".repeat(239) + "\uD83D\uDE00" + "...", line);
		assertFalse(hasUnpairedSurrogate(line));
	}

	private static String shownLine(List<String> errors) {
		RestartWindowText text = PreloadText
				.withErrors(new RestartWindowText("title", "heading", "ok", "message"), errors);
		String message = text.message();
		return message.substring(message.indexOf("- ") + 2);
	}

	private static boolean hasUnpairedSurrogate(String value) {
		for (int index = 0; index < value.length(); index++) {
			char current = value.charAt(index);
			if (Character.isHighSurrogate(current)) {
				if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) return true;
				index++;
			} else if (Character.isLowSurrogate(current)) {
				return true;
			}
		}
		return false;
	}
}
