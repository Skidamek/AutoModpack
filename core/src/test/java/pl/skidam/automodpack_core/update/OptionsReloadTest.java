package pl.skidam.automodpack_core.update;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** options.txt reloads the running game's options only when the transaction actually writes or removes that file. */
class OptionsReloadTest {
	@TempDir
	Path temporaryDirectory;

	@AfterEach
	void clearReloader() {
		LoaderServices.installOptionsReloader(null);
	}

	@Test
	void reloadsAfterWritingOptions() throws Exception {
		Fixture fixture = fixture("options.txt", "version:1\n");
		AtomicInteger reloads = installReloader(true);
		UpdateCommit.Applied applied = commit(fixture);

		assertEquals(1, reloads.get());
		assertTrue(applied.optionsReloaded());
		assertArrayEquals(fixture.content(), Files.readAllBytes(fixture.storage.gamePath("options.txt")));
	}

	@Test
	void doesNotReloadForANonOptionsWrite() throws Exception {
		Fixture fixture = fixture("config/a.toml", "a = 1\n");
		AtomicInteger reloads = installReloader(true);
		UpdateCommit.Applied applied = commit(fixture);

		assertEquals(0, reloads.get());
		assertFalse(applied.optionsReloaded());
	}

	@Test
	void doesNotReloadWhenOptionsAlreadyHoldsTheTargetBytes() throws Exception {
		Fixture fixture = fixture("options.txt", "version:1\n");
		Files.write(fixture.storage.gamePath("options.txt"), fixture.content());
		AtomicInteger reloads = installReloader(true);
		UpdateCommit.Applied applied = commit(fixture);

		assertEquals(0, reloads.get(), "nothing was written to options.txt");
		assertFalse(applied.optionsReloaded());
	}

	@Test
	void reloadFailureLeavesOptionsUnhandled() throws Exception {
		Fixture fixture = fixture("options.txt", "version:1\n");
		AtomicInteger reloads = installReloader(false);
		UpdateCommit.Applied applied = commit(fixture);

		assertEquals(1, reloads.get());
		assertFalse(applied.optionsReloaded());
	}

	@Test
	void reloadsAfterRemovingOptions() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] oldBytes = "version:1\n".getBytes(UTF_8);
		String oldHash = UpdateTestFixtures.store(storage, oldBytes);
		Path options = storage.gamePath("options.txt");
		Files.write(options, oldBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "options.txt", "other", false, oldHash, oldBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(PlanRows.operation(Root.GAME_DIR, "options.txt", OperationType.DELETE, null, -1, oldHash)),
				List.of(PlanRows.projected(Root.PROJECTION, "options.txt", true, oldHash, oldBytes.length)),
				Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(), List.of(), List.of(), List.of(),
				ChangeSet.empty());
		AtomicInteger reloads = installReloader(true);
		UpdateCommit.Applied applied = commit(storage, target, plan);

		assertFalse(Files.exists(options));
		assertEquals(1, reloads.get());
		assertTrue(applied.optionsReloaded());
	}

	private record Fixture(ClientStorage storage, SelectedModpackTarget target, UpdatePlan plan, byte[] content) {}

	private Fixture fixture(String path, String text) throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] content = text.getBytes(UTF_8);
		String hash = UpdateTestFixtures.store(storage, content);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, path, "other", false, hash, content.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				rows(
						PlanRows.operation(
								Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, content.length, null),
						PlanRows.operation(
								Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, content.length, null)),
				rows(
						PlanRows.projected(Root.PROJECTION, path, true, hash, content.length),
						PlanRows.projected(Root.GAME_DIR, path, true, hash, content.length)));
		return new Fixture(storage, target, plan, content);
	}

	private static AtomicInteger installReloader(boolean result) {
		AtomicInteger reloads = new AtomicInteger();
		LoaderServices.installOptionsReloader(() -> {
			reloads.incrementAndGet();
			return result;
		});
		return reloads;
	}

	private static UpdateCommit.Applied commit(Fixture fixture) throws IOException {
		return commit(fixture.storage, fixture.target, fixture.plan);
	}

	private static UpdateCommit.Applied commit(ClientStorage storage, SelectedModpackTarget target, UpdatePlan plan)
			throws IOException {
		UpdateCommit.Outcome outcome = new UpdateCommit(storage).run(
				new UpdateCommit.Fresh(
						() -> new UpdateCommit.Built(
								UpdateTestFixtures.createTransaction(storage, plan, target), target),
						null));
		return assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
	}

	private static List<FileEdit> rows(FileEdit... rows) {
		return Arrays.stream(rows)
				.sorted(
						Comparator.comparing((FileEdit row) -> row.root().ordinal())
								.thenComparing(FileEdit::relativePath))
				.toList();
	}
}
