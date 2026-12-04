package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.StorageJsons;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.InstanceTree.LiveIdentity;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

class ClientStorageOwnershipTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aSlowOpenPublishCannotOverwriteANewerCommitReceipt() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		String openHash = store(storage, "open-scan");
		InstanceTree openTree = InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.PROJECTION, "", "mods/open.jar", openHash, "open-scan".length())));
		ClientStateJournal.open(storage).append(openTree, Kind.LIVE, "", "open");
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
				if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("The open publish was never released");
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			Thread opener = new Thread(() -> publish(storage, failure), "open-publish");
			opener.start();
			assertTrue(collected.await(10, TimeUnit.SECONDS), "The open publish never scanned its state");

			Thread committer = new Thread(() -> commit(storage, commitHash, failure), "commit-publish");
			committer.start();
			// Unfixed, the commit publishes while the opener waits and the opener then overwrites it. Fixed, the
			// commit cannot enter the mutation lock until the opener finishes, so this wait expires instead.
			committer.join(2_000);

			release.countDown();
			opener.join(10_000);
			committer.join(10_000);
			assertTrue(!opener.isAlive() && !committer.isAlive(), "Both publishers must finish");
			assertNull(failure.get(), () -> "A publisher failed: " + failure.get());

			Set<String> receipt = receipt(storage);
			assertTrue(receipt.contains(openHash), "The receipt keeps the opener's object: " + receipt);
			assertTrue(receipt.containsAll(Set.of(openHash, commitHash)), "An open publish must never replace a newer commit receipt: " + receipt);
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
				InstanceTree tree = InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.PROJECTION, "", "mods/commit.jar", hash, "commit".length())));
				ClientStateJournal.open(storage).append(tree, Kind.UPDATE, "", "commit");
				ClientObjectStore.publishOwnership(storage);
				return null;
			});
		} catch (Throwable e) {
			failure.set(e);
		}
	}

	private static Set<String> receipt(ClientStorage storage) throws Exception {
		Path receipt = storage.dataLocation().layout().objectOwnersDirectory().resolve(storage.dataLocation().ownerId() + ".client.json");
		StorageJsons.ObjectOwnershipFields fields = ConfigTools.read(receipt, StorageJsons.ObjectOwnershipFields.class).orElseThrow();
		return Set.copyOf(fields.objectHashes);
	}

	private static String store(ClientStorage storage, String text) throws Exception {
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		Path temporary = Files.createTempFile(storage.stagingDirectory(), "object-", ".tmp");
		Files.write(temporary, bytes);
		String hash = HashUtils.getHash(temporary);
		Path destination = storage.objectFile(hash);
		Files.createDirectories(destination.getParent());
		Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
		return hash;
	}
}
