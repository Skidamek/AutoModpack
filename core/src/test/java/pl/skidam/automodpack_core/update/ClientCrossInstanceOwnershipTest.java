package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.StorageJsons;
import pl.skidam.automodpack_core.storage.TestDataRoot;

/**
 * Cross-instance object ownership receipts and the publish ordering that keeps a newer commit from being
 * overwritten by a slower scan.
 */
class ClientCrossInstanceOwnershipTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aSlowOpenPublishCannotOverwriteANewerCommitReceipt() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		String openHash = store(storage, "open-scan");
		InstanceTree openTree = InstanceTree.of(
				InstanceTree.LiveIdentity.empty(),
				List.of(
						new InstanceTree.TrackedFile(
								UpdatePlan.Root.PROJECTION, "", "mods/open.jar", openHash, "open-scan".length())));
		ClientStateJournal.open(storage).append(openTree, ClientStateJournal.Kind.LIVE, "", "open");
		ClientObjectStore.publishOwnership(storage);
		String commitHash = store(storage, "commit");
		CountDownLatch collected = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicBoolean firstPublish = new AtomicBoolean(true);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		ClientObjectStore.beforePublish = () -> {
			if (!firstPublish.compareAndSet(true, false)) return;
			collected.countDown();
			try {
				if (!release.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("The open publish was never released");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			Thread opener = new Thread(() -> publish(storage, failure), "open-publish");
			opener.start();
			assertTrue(collected.await(10, TimeUnit.SECONDS));
			Thread committer = new Thread(() -> commit(storage, commitHash, failure), "commit-publish");
			committer.start();
			committer.join(2_000);
			release.countDown();
			opener.join(10_000);
			committer.join(10_000);
			assertTrue(!opener.isAlive() && !committer.isAlive());
			assertNull(failure.get(), () -> "A publisher failed: " + failure.get());
			Set<String> receipt = receipt(storage);
			assertTrue(receipt.contains(openHash));
			assertTrue(receipt.containsAll(Set.of(openHash, commitHash)));
			assertTrue(Files.exists(storage.objectFile(commitHash)));
		} finally {
			ClientObjectStore.beforePublish = null;
			release.countDown();
		}
	}

	private static void publish(ClientStorage storage, AtomicReference<Throwable> failure) {
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (Throwable e) {
			failure.set(e);
		}
	}

	private static void commit(ClientStorage storage, String hash, AtomicReference<Throwable> failure) {
		try {
			ClientStorageMutation.run(storage, () -> {
				InstanceTree tree = InstanceTree.of(
						InstanceTree.LiveIdentity.empty(),
						List.of(
								new InstanceTree.TrackedFile(
										UpdatePlan.Root.PROJECTION, "", "mods/commit.jar", hash, "commit".length())));
				ClientStateJournal.open(storage).append(tree, ClientStateJournal.Kind.UPDATE, "", "commit");
				ClientObjectStore.publishOwnership(storage);
				return null;
			});
		} catch (Throwable e) {
			failure.set(e);
		}
	}

	private static Set<String> receipt(ClientStorage storage) throws Exception {
		Path receipt = storage.dataLocation()
				.layout()
				.objectOwnersDirectory()
				.resolve(storage.dataLocation().ownerId() + ".client.json");
		return Set
				.copyOf(ConfigTools.read(receipt, StorageJsons.ObjectOwnershipFields.class).orElseThrow().objectHashes);
	}
}
