package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.StateHistory;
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
		storage.selections().put(modpackId, target.selection().intent());
		UpdateTransaction transaction;
		try (FileCache cache = new FileCache(storage.fileCacheFile());
				ModFileCache mods = new ModFileCache(storage.modCacheFile())) {
			transaction = TestApplyPath
					.updateTransaction(storage, target, ExistingMods.NONE, loader, "fabric", cache, mods);
		}
		commit(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, target), null));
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
		commit(
				new UpdateCommit.Fresh(
						() -> UpdateCommit.Built.of(StateHistory.buildRestoreTransaction(storage, seq)), null));
		return this;
	}

	private void removeOrDeactivate(boolean remove) throws Exception {
		UpdateTransaction transaction;
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ApplyPlan.Removal prepared = TestApplyPath.removal(storage, loader, "fabric", cache);
			String modpackId = prepared.installed().modpackId;
			if (remove) storage.selections().remove(modpackId);
			transaction = remove
					? UpdateTransaction.createRemoval(
							prepared.plan(), ClientPlatform.current(), prepared.expectedPriorIntent(),
							storage.overlayDigest(modpackId), prepared.plannedAgainst())
					: UpdateTransaction.createDeactivation(
							prepared.plan(), ClientPlatform.current(), prepared.expectedPriorIntent(),
							storage.overlayDigest(modpackId), prepared.plannedAgainst());
		}
		commit(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));
	}

	private void commit(UpdateCommit.Fresh work) throws Exception {
		UpdateCommit.Outcome outcome = new UpdateCommit(storage).gameRunning(gameRunning).run(work);
		assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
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
