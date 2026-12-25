package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.HeldFiles;
import pl.skidam.automodpack_core.update.InGameSession;
import pl.skidam.automodpack_core.update.OfflineRepair;
import pl.skidam.automodpack_core.update.StateRecorder;
import pl.skidam.automodpack_core.update.StateRestore;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One client process on its own game and data root: the real plan and commit pipeline behind the small verbs a scenario
 * needs (install, update, switch, remove, deactivate, write, read, tree, ownership). The scenario never re-implements a
 * decision and never shares state with another test.
 */
final class ClientScenario {
	final Path root;
	final ClientStorage storage;
	final ModpackLoaderService loader;
	private final Map<String, SelectedModpackTarget> targets = new LinkedHashMap<>();
	private boolean gameRunning;
	private Predicate<Path> held;

	private ClientScenario(Path root, ClientStorage storage, ModpackLoaderService loader) {
		this.root = root;
		this.storage = storage;
		this.loader = loader;
	}

	static ClientScenario open(Path root) throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(root.resolve("game"), root.resolve("data"));
		return new ClientScenario(root, storage, TestEnvironment.noopLoader());
	}

	/**
	 * Waits out every session's background work. A session shows its last screen before it closes and saves its caches, so
	 * a test that stops at the screen would delete its directories under those writes, which Windows refuses.
	 */
	static void awaitSessions() throws InterruptedException {
		ThreadPoolExecutor sessions = (ThreadPoolExecutor) PackSession.executor();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (sessions.getActiveCount() > 0) {
			assertTrue(System.nanoTime() < deadline, "a modpack session is still working");
			Thread.sleep(5);
		}
	}

	SelectedModpackTarget apply(SelectedModpackTarget target) throws Exception {
		String modpackId = target.manifest().modpackId();
		commit(new UpdateCommit.Fresh(() -> updating(target), cause -> updating(target)));
		targets.put(modpackId, target);
		return target;
	}

	ClientScenario remove() throws Exception {
		removeOrDeactivate(true);
		return this;
	}

	ClientScenario deactivate() throws Exception {
		removeOrDeactivate(false);
		return this;
	}

	/** Goes back to timeline snapshot {@code seq}. */
	ClientScenario restore(long seq) throws Exception {
		commit(new UpdateCommit.Fresh(() -> restoring(seq), cause -> restoring(seq)));
		return this;
	}

	/** Puts one file of timeline snapshot {@code seq} back; true when it still waits. */
	boolean restoreFile(long seq, String path) throws Exception {
		return HeldFiles.restoreFile(storage, engine(), seq, path);
	}

	/** Puts the pack files that changed back, as the check at a launch or a join does. */
	ClientScenario putBackDrift() throws Exception {
		SelectedModpackTarget active = new ClientGenerationStore(storage).readActiveTarget().orElseThrow();
		HeldFiles.putBackDrift(storage, engine(), active);
		return this;
	}

	private UpdateCommit engine() {
		return (held == null ? new UpdateCommit(storage) : HeldFiles.inGame(storage, held)).gameRunning(gameRunning);
	}

	private UpdateCommit.Built updating(SelectedModpackTarget target) throws IOException {
		try {
			return new UpdateCommit.Built(
					TestApplyPath.updateTransaction(storage, target, ExistingMods.NONE, loader, "fabric"), target);
		} catch (IOException | RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException(e);
		}
	}

	private UpdateCommit.Built restoring(long seq) throws IOException {
		return UpdateCommit.Built.of(StateRestore.buildRestoreTransaction(storage, seq));
	}

	private void removeOrDeactivate(boolean remove) throws Exception {
		UpdateTransaction transaction = TestApplyPath.removalTransaction(storage, loader, "fabric", remove);
		commit(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));
	}

	private void commit(UpdateCommit.Fresh work) throws Exception {
		UpdateCommit.Outcome outcome = engine().run(work);
		if (held != null && outcome instanceof UpdateCommit.Deferred) return;
		assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
	}

	/** Starts a game that keeps every file {@code held} accepts open until {@link #restart}, so changes to those wait. */
	ClientScenario playing(Predicate<Path> held) {
		this.held = held;
		return gameRunning(true);
	}

	/** Closes the game and starts it again up to where the mods load, which finishes every waiting change. */
	ClientScenario restart() throws Exception {
		held = null;
		gameRunning(false);
		InGameSession.settle(storage);
		new UpdateCommit(storage).run(new UpdateCommit.Recover());
		assertFalse(Files.exists(storage.transactionFile()), "a restart finishes every waiting change");
		InGameSession.settle(storage);
		StateRecorder.recordModsFolder(storage);
		return this;
	}

	OfflineRepair.Receipt repair() throws Exception {
		SelectedModpackTarget active = new ClientGenerationStore(storage).readActiveTarget().orElseThrow();
		OfflineRepair repair = HeldFiles.repair(storage, held == null ? path -> false : held);
		return repair.apply(repair.inspect(new OfflineRepair.Request(active, Set.of(), null, Set.of())));
	}

	/** Whether the next commits run in a game process that keeps what it loaded at launch. */
	ClientScenario gameRunning(boolean running) {
		gameRunning = running;
		return this;
	}

	ClientScenario write(String path, String content) throws Exception {
		Path file = storage.gamePath(path);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content, StandardCharsets.UTF_8);
		return this;
	}

	ClientScenario delete(String path) throws Exception {
		Files.delete(storage.gamePath(path));
		return this;
	}

	/** The logical path of a file, the same in the game directory and in the active pack. */
	String logical(Path file) {
		Path root = file.startsWith(storage.activeDirectory()) ? storage.activeDirectory() : storage.gameDirectory();
		return root.relativize(file).toString().replace('\\', '/');
	}

	String read(String path) throws Exception {
		Path file = storage.gamePath(path);
		return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : null;
	}

	boolean exists(String path) {
		return Files.exists(storage.gamePath(path));
	}

	/** Every regular game file, logical path to text; AutoModpack's own runtime state is not part of the projection. */
	Map<String, String> tree() throws Exception {
		Path game = storage.gameDirectory();
		Map<String, String> files = new TreeMap<>();
		try (Stream<Path> walk = Files.walk(game)) {
			for (Path file : walk.filter(Files::isRegularFile).toList()) {
				String logical = game.relativize(file).toString().replace('\\', '/');
				if (logical.startsWith("automodpack/")) continue;
				files.put(logical, Files.readString(file, StandardCharsets.UTF_8));
			}
		}
		return files;
	}

	boolean owned(String path, String content) throws Exception {
		return new ClientGenerationStore(storage).packOwnedFiles()
				.owns(path, HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8)));
	}

	SelectedModpackTarget pack(String modpackId, Map<String, String> files) throws Exception {
		return pack(modpackId, files, Set.of());
	}

	SelectedModpackTarget pack(String modpackId, Map<String, String> files, String... editable) throws Exception {
		return pack(modpackId, files, Set.of(editable));
	}

	SelectedModpackTarget pack(String modpackId, Map<String, String> files, Set<String> editable) throws Exception {
		return TestPacks.generation(storage, modpackId, files, editable, null, TestPacks.CREATED);
	}

	SelectedModpackTarget next(SelectedModpackTarget parent, Map<String, String> files) throws Exception {
		return next(parent, files, Set.of());
	}

	SelectedModpackTarget next(SelectedModpackTarget parent, Map<String, String> files, String... editable)
			throws Exception {
		return next(parent, files, Set.of(editable));
	}

	SelectedModpackTarget next(SelectedModpackTarget parent, Map<String, String> files, Set<String> editable)
			throws Exception {
		return TestPacks.generation(
				storage, parent.manifest().modpackId(), files, editable, parent,
				parent.document().createdAt().plusSeconds(1));
	}

	SelectedModpackTarget target(String modpackId) {
		return targets.get(modpackId);
	}
}
