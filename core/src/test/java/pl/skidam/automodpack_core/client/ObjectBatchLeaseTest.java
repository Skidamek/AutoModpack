package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.InstanceTree;
import pl.skidam.automodpack_core.update.PackLifecycle;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * An ObjectBatch pins every held object with one additive lease before it can reach the CAS. This proves the leases
 * survive the same instance's own collection paths and release their bytes only when the batch closes.
 */
class ObjectBatchLeaseTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void sameInstanceMaintenanceKeepsAnActiveBatchLeaseUntilTheBatchCloses() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		DataRootResolver.Layout layout = storage.dataLocation().layout();
		ObjectBatch batch = new ObjectBatch(
				layout, storage.stagingDirectory(), (step, path) -> {}, false, storage.dataLocation());
		Path object;
		try {
			byte[] bytes = bytes(20_000, 7);
			String hash = HashUtils.sha1(bytes);
			QueuedDownload task = task(hash, bytes.length);
			Path partial = batch.preparePartial(task);
			try (var out = PartialResume.writer(partial, bytes.length, 0)) {
				out.write(bytes);
			}
			assertTrue(batch.promote(task, partial));

			assertEquals(List.of(), batch.flush());
			object = layout.objectFile(hash);
			assertTrue(Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS));

			assertEquals(
					0,
					ClientObjectStore
							.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS))
							.deletedObjectCount(),
					"a same-instance prune must keep the batch's leased object");
			assertTrue(Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS));

			ClientStateJournal journal = ClientStateJournal.open(storage);
			int entries = StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS + 2;
			for (int index = 0; index < entries; index++) {
				journal.append(
						InstanceTree.of(
								new InstanceTree.LiveIdentity("", "", false, null, List.of()),
								List.of(
										new InstanceTree.TrackedFile(
												Root.GAME_DIR, "", "config/state.txt", HashUtils.sha1(bytes(8, index)),
												8))),
						ClientStateJournal.Kind.LIVE, "", "lease-" + index);
			}
			StateHistory.AutoPruneResult pruned = StateHistory
					.autoPrune(storage, Instant.now().plus(StateHistory.AUTO_PRUNE_MAX_AGE).plusSeconds(3600));
			assertEquals(2, pruned.prunedSnapshots());
			assertEquals(0, pruned.collection().deletedObjectCount(), "autoPrune must keep the batch's leased object");
			assertTrue(Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS));

			StateHistory.forgetOlderThan(storage, ClientStateJournal.open(storage).head().seq());
			assertTrue(
					Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS),
					"forgetOlderThan must keep the batch's leased object");

			PackLifecycle.CompactionResult compacted = new PackLifecycle(storage).compact();
			assertEquals(
					0, compacted.collection().deletedObjectCount(), "compaction must keep the batch's leased object");
			assertTrue(Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS));
		} finally {
			batch.close();
		}

		assertEquals(
				1,
				ClientObjectStore
						.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS))
						.deletedObjectCount(),
				"closing the batch releases its lease and the unreferenced object");
		assertFalse(Files.exists(object, LinkOption.NOFOLLOW_LINKS));
	}

	private static QueuedDownload task(String sha1, long size) {
		return new QueuedDownload(sha1, sha1 + ".jar", List.of(), null, "mods", size, 0, () -> {}, category -> {});
	}

	private static byte[] bytes(int size, long seed) {
		byte[] data = new byte[size];
		new Random(seed).nextBytes(data);
		return data;
	}
}
