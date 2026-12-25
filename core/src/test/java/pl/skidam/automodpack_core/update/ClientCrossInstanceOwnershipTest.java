package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.StorageJsons;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;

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

	@Test
	void onlyAChosenMissingInstanceLosesItsFilesAndOnlyTheOnesNobodyElseNeeds() throws Exception {
		ClientStorage here = instance("here");
		ClientStorage deleted = instance("deleted");
		ClientStorage unplugged = instance("unplugged");
		String shared = keep(here, "in both");
		keep(deleted, "in both");
		String leaving = keep(deleted, "only in the deleted one");
		String waiting = keep(unplugged, "only in the unplugged one");
		String slice = ClientStoreFixtures.sha1("a download that never finished");
		Path unfinished = Files.createDirectories(deleted.stagingDirectory().resolve(slice)).resolve("0");
		Files.writeString(unfinished, "half");
		Files.writeString(deleted.stagingDirectory().resolve("manifest.temp"), "m");

		assertEquals(List.of(), missing(here));
		FileTrees.delete(deleted.gameDirectory());
		FileTrees.delete(unplugged.gameDirectory());
		assertEquals(List.of(deleted.gameDirectory().toString(), unplugged.gameDirectory().toString()), missing(here));

		assertEquals(0, StorageCleanUp.cleanUp(here, CleanUpChoice.ONLY_UNNEEDED).deletedBytes());
		assertTrue(Files.exists(here.objectFile(leaving)), "missing alone never costs an instance its files");

		CleanUpChoice choice = new CleanUpChoice(null, Set.of(deleted.gameDirectory().toString()));
		assertEquals(
				List.of(leaving), StorageCleanUp.cleanUpFiles(here, choice).stream().map(FreeableFile::sha1).toList());
		long announced = StorageCleanUp.cleanUpBytes(here, choice);
		assertEquals("only in the deleted one".length() + "half".length() + "m".length(), announced);
		assertEquals(announced, StorageCleanUp.cleanUp(here, choice).deletedBytes());

		assertFalse(Files.exists(here.objectFile(leaving)));
		assertFalse(Files.exists(deleted.stagingDirectory()));
		assertTrue(Files.exists(here.objectFile(shared)));
		assertTrue(Files.exists(here.objectFile(waiting)));
		assertEquals(List.of(unplugged.gameDirectory().toString()), missing(here));
	}

	@Test
	void anInstanceThatIsBackBeforeTheCleanUpKeepsItsFiles() throws Exception {
		ClientStorage here = instance("here");
		ClientStorage away = instance("away");
		String kept = keep(away, "still needed");
		Path elsewhere = temporaryDirectory.resolve("elsewhere");
		Files.move(away.gameDirectory(), elsewhere);
		CleanUpChoice choice = new CleanUpChoice(null, Set.copyOf(missing(here)));
		assertEquals(Set.of(away.gameDirectory().toString()), choice.missingInstances());
		Files.move(elsewhere, away.gameDirectory());

		StorageCleanUp.cleanUp(here, choice);

		assertTrue(Files.exists(here.objectFile(kept)));
	}

	@Test
	void anInstanceStartedInItsNewFolderKeepsItsFilesWhenTheOldFolderIsCleanedUp() throws Exception {
		ClientStorage here = instance("here");
		ClientStorage moving = instance("old-folder");
		String kept = keep(moving, "moved along");
		String oldFolder = moving.gameDirectory().toString();
		Files.move(moving.gameDirectory(), temporaryDirectory.resolve("new-folder"));
		instance("new-folder");

		assertEquals(List.of(oldFolder), missing(here));
		StorageCleanUp.cleanUp(here, new CleanUpChoice(null, Set.of(oldFolder)));

		assertTrue(Files.exists(here.objectFile(kept)));
	}

	@Test
	void anEarlierInstanceInAFolderIsListedOnlyOnceTheOneThereNowHasStarted() throws Exception {
		ClientStorage here = instance("here");
		ClientStorage earlier = instance("reused");
		String leaving = keep(earlier, "only the earlier one");
		String folder = earlier.gameDirectory().toString();
		Files.move(earlier.gameDirectory(), temporaryDirectory.resolve("aside"));
		Files.createDirectory(earlier.gameDirectory());
		assertEquals(List.of(), missing(here), "this could still be the same instance under an older ID");

		ClientStorage.forget(earlier.gameDirectory());
		ClientStorage now = instance("reused");
		String staying = keep(now, "the one there now");

		List<SharedObjectOwnership.MissingInstance> missing = StorageCleanUp.missingInstances(here);
		assertEquals(List.of(folder), missing.stream().map(SharedObjectOwnership.MissingInstance::folder).toList());
		assertTrue(missing.get(0).replaced());
		StorageCleanUp.cleanUp(here, new CleanUpChoice(null, Set.of(folder)));
		assertFalse(Files.exists(here.objectFile(leaving)));
		assertTrue(Files.exists(here.objectFile(staying)));
	}

	@Test
	void theReceiptWrittenUnderTheOldIdGoesWhenTheInstanceStarts() throws Exception {
		ClientStorage upgraded = instance("upgraded");
		Object fileKey = Files.readAttributes(upgraded.gameDirectory(), BasicFileAttributes.class).fileKey();
		// The ID formula of rc.10 and before.
		DataRootResolver.Location old = new DataRootResolver.Location(
				upgraded.dataLocation().root(),
				ClientStoreFixtures
						.sha1(fileKey == null ? "real-path\n" + upgraded.gameDirectory() : "file-key\n" + fileKey),
				upgraded.gameDirectory());
		String outdated = store(upgraded, "an old version nothing needs");
		SharedObjectOwnership.publish(old, "client", Set.of(outdated));
		String hosted = store(upgraded, "a version this instance hosted");
		SharedObjectOwnership.publish(old, "host", Set.of(hosted));

		ClientStorage.forget(upgraded.gameDirectory());
		instance("upgraded");
		StorageCleanUp.cleanUp(upgraded, CleanUpChoice.ONLY_UNNEEDED);

		assertFalse(Files.exists(upgraded.objectFile(outdated)));
		assertTrue(Files.exists(upgraded.objectFile(hosted)), "hosting has not published under the new ID yet");
		assertEquals(List.of(), missing(instance("here")));
	}

	@Test
	void aStrayFileAmongTheReceiptsIsSetAsideInsteadOfCrashingTheCleanUp() throws Exception {
		ClientStorage here = instance("here");
		Path stray = Files.createFile(here.dataLocation().layout().objectOwnersDirectory().resolve("stray"));

		assertThrows(IOException.class, () -> StorageCleanUp.cleanUpBytes(here, CleanUpChoice.ONLY_UNNEEDED));

		assertFalse(Files.exists(stray));
	}

	private static List<String> missing(ClientStorage storage) throws Exception {
		return StorageCleanUp.missingInstances(storage)
				.stream()
				.map(SharedObjectOwnership.MissingInstance::folder)
				.toList();
	}

	private ClientStorage instance(String name) throws Exception {
		return ClientStoreFixtures.storage(temporaryDirectory, name, temporaryDirectory.resolve("data"));
	}

	/** Stores {@code content} and has a timeline point of the instance need it. */
	private static String keep(ClientStorage storage, String content) throws Exception {
		String hash = store(storage, content);
		InstanceTree tree = InstanceTree.of(
				InstanceTree.LiveIdentity.empty(),
				List.of(
						new InstanceTree.TrackedFile(
								UpdatePlan.Root.PROJECTION, "", "config/" + hash + ".txt", hash, content.length())));
		ClientStateJournal.open(storage).append(tree, ClientStateJournal.Kind.UPDATE, "", content);
		ClientObjectStore.publishOwnership(storage);
		return hash;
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
