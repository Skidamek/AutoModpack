package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Sha1CollisionFixture;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

class Sha512CollisionDefenseTest {

	@TempDir
	Path tempDir;

	@Test
	void verifiedFileTransferRefusesToReplaceStoredObjectWithSha1TwinEvenUnderAlwaysReplace() throws Exception {
		Path dataRoot = tempDir.resolve("data");
		Identity identity = Identity.of(dataRoot);
		Path target = DataRootResolver.objectFile(dataRoot.resolve("objects"), Sha1CollisionFixture.SHA1);
		Path sourceA = tempDir.resolve("a.bin");
		Path sourceB = tempDir.resolve("b.bin");
		Files.write(sourceA, Sha1CollisionFixture.A);
		Files.write(sourceB, Sha1CollisionFixture.B);

		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								sourceA, target, Sha1CollisionFixture.A.length, Sha1CollisionFixture.SHA1,
								VerifiedFileTransfer.How.COPY, VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
								VerifiedFileTransfer.Protection.IMMUTABLE)
						.cache(identity.files)
						.expectedSha512(Sha1CollisionFixture.SHA512_A)
						.sha512Cache(identity.sha512)
						.fileName("mods/a.jar"));

		assertThrows(
				Sha1CollisionException.class,
				() -> VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request
								.of(
										sourceB, target, Sha1CollisionFixture.B.length, Sha1CollisionFixture.SHA1,
										VerifiedFileTransfer.How.COPY, VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
										VerifiedFileTransfer.Protection.IMMUTABLE)
								.cache(identity.files)
								.expectedSha512(Sha1CollisionFixture.SHA512_B)
								.sha512Cache(identity.sha512)
								.fileName("mods/b.jar")));
		assertArrayEquals(Sha1CollisionFixture.A, Files.readAllBytes(target));

		// Also refuses MOVE with ALWAYS_REPLACE when target already holds the twin.
		Path moveB = tempDir.resolve("move-b.bin");
		Files.write(moveB, Sha1CollisionFixture.B);
		assertThrows(
				Sha1CollisionException.class,
				() -> VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request
								.of(
										moveB, target, Sha1CollisionFixture.B.length, Sha1CollisionFixture.SHA1,
										VerifiedFileTransfer.How.MOVE, VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
										VerifiedFileTransfer.Protection.IMMUTABLE)
								.cache(identity.files)
								.expectedSha512(Sha1CollisionFixture.SHA512_B)
								.sha512Cache(identity.sha512)
								.fileName("mods/b.jar")));
		assertArrayEquals(Sha1CollisionFixture.A, Files.readAllBytes(target));
	}

	@Test
	void clientObjectStoreRefusesStoredTwinAndSkipsCandidateTwinWithoutEvicting() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("client"));
		Path object = storage.objectFile(Sha1CollisionFixture.SHA1);
		ClientObjectStore.storeObject(storage, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.A);

		// Attack C: another pack already put A in the CAS; this pack wants B.
		assertThrows(
				Sha1CollisionException.class,
				() -> ClientObjectStore.acquireVerified(
						object, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_B, Sha1CollisionFixture.B.length,
						List.of(), storage.identity().files, storage.identity().sha512, "mods/expected-b.jar",
						ClientObjectStore.CorruptObjectPolicy.EVICT_AND_REPORT));
		assertArrayEquals(Sha1CollisionFixture.A, Files.readAllBytes(object), "must never evict or replace A");

		assertThrows(
				Sha1CollisionException.class,
				() -> ClientObjectStore.storeObject(storage, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.B));
		assertArrayEquals(Sha1CollisionFixture.A, Files.readAllBytes(object));

		// Candidate copy holding twin B must be skipped when store lacks object and expected is A.
		ClientStorage empty = ClientStorage.open(tempDir.resolve("empty"));
		Path candidateB = tempDir.resolve("candidate-b.bin");
		Files.write(candidateB, Sha1CollisionFixture.B);
		ClientObjectStore.Acquisition acquired = ClientObjectStore.acquireVerified(
				empty.objectFile(Sha1CollisionFixture.SHA1), Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_A,
				Sha1CollisionFixture.A.length, List.of(candidateB), empty.identity().files, empty.identity().sha512,
				"mods/expected-a.jar", ClientObjectStore.CorruptObjectPolicy.KEEP);
		assertTrue(acquired.missing(), "candidate twin must be ignored");
	}

	@Test
	void objectBatchAdoptHeldAndPromoteRefuseSha1Twin() throws Exception {
		Path dataRoot = tempDir.resolve("batch-data");
		DataRootResolver.Layout layout = new DataRootResolver.Layout(dataRoot);
		Path staging = layout.stagingDirectory();
		Files.createDirectories(staging);
		ObjectBatch batch = new ObjectBatch(layout);

		// Held copy is twin A; task expects B -> dropped and not adopted.
		Path sliceDir = PartialResume.directory(staging, Sha1CollisionFixture.SHA1);
		Files.createDirectories(sliceDir);
		Path heldA = PartialResume.newHeldFile(sliceDir);
		Files.write(heldA, Sha1CollisionFixture.A);
		QueuedDownload task = new QueuedDownload(
				Sha1CollisionFixture.SHA1, "mods/target.jar", List.of(), null, "mod", Sha1CollisionFixture.B.length, 0,
				() -> {}, c -> {});
		task.expectedSha512 = Sha1CollisionFixture.SHA512_B;
		assertFalse(batch.adoptHeld(task));
		assertFalse(Files.exists(heldA), "colliding held file must be dropped");

		// Promote twin A when task expects B -> fails with collision.
		Path partial = batch.preparePartial(task);
		Files.write(PartialResume.dataFile(partial), Sha1CollisionFixture.A);
		PartialResume.commit(partial, 0, Sha1CollisionFixture.A.length);
		assertFalse(batch.promote(task, partial));
		assertInstanceOf(Sha1CollisionException.class, task.collision);
		assertEquals(DownloadManager.FailureCategory.COLLISION, task.lastFailureCategory);
	}

	@Test
	void waitingMusicRefusesCachedAndDownloadedSha1Twin() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("music-client"));
		ClientObjectStore.storeObject(storage, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.A);

		// Cached object is A; head expects B -> bundled track, never loops A.
		WaitingMusic.Session cached = WaitingMusic
				.bundled(storage, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_B);
		assertEquals(WaitingMusic.Kind.BUNDLED, cached.kind(() -> false));
		assertNull(cached.loopFile());
		WaitingMusic.endRun();

		// Empty store; server serves twin A when head expects B -> stream fails with collision, never stores A.
		ClientStorage empty = ClientStorage.open(tempDir.resolve("music-empty"));
		PackTransport servingA = new StubTransport(Sha1CollisionFixture.A);
		WaitingMusic.Session downloaded = WaitingMusic
				.start(servingA, empty, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_B);
		IOException streamFailure = assertThrows(IOException.class, () -> {
			try (var audio = downloaded.audio(() -> false)) {
				audio.readAllBytes();
			}
		});
		assertInstanceOf(Sha1CollisionException.class, streamFailure.getCause());
		assertNull(downloaded.loopFile());
		assertFalse(Files.exists(empty.objectFile(Sha1CollisionFixture.SHA1)), "twin must not enter CAS");
		WaitingMusic.endRun();
	}

	@Test
	void censusAndOwnersHoldingDetectStoredTwinBeforePlanning() throws Exception {
		Path dataRoot = tempDir.resolve("shared-data");
		ClientStorage ownerOne = TestDataRoot.open(tempDir.resolve("instance-alpha"), dataRoot);
		ClientStorage ownerTwo = TestDataRoot.open(tempDir.resolve("instance-beta"), dataRoot);

		ClientObjectStore.storeObject(ownerOne, Sha1CollisionFixture.SHA1, Sha1CollisionFixture.A);
		SharedObjectOwnership.publish(ownerOne.dataLocation(), "client", Set.of(Sha1CollisionFixture.SHA1));
		List<String> holders = SharedObjectOwnership.ownersHolding(ownerTwo.dataLocation(), Sha1CollisionFixture.SHA1);
		assertEquals(1, holders.size());
		assertTrue(holders.get(0).contains("instance-alpha"), holders.toString());

		// Instance beta's pack expects B under the same SHA-1 -> census refuses before planning/review.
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
		assertEquals("mods/good.jar", collision.fileName());
		assertArrayEquals(Sha1CollisionFixture.A, Files.readAllBytes(ownerOne.objectFile(Sha1CollisionFixture.SHA1)));
	}

	@Test
	void oneFileUnderSeveralNamesSharesOneStoredObject() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("dedup-client"));
		byte[] shared = "shared-bytes".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(shared);
		String sha512 = HashUtils.sha512(shared);

		ModpackJsons.CompleteModpackContentFields policy = new ModpackJsons.CompleteModpackContentFields();
		policy.modpackId = ModpackId.generate();
		policy.modpackName = "Dedup Pack";
		ModpackGroupFields group = new ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(
				"config/one.txt", new GroupFileFields(String.valueOf(shared.length), false, sha1, null),
				"config/two.txt", new GroupFileFields(String.valueOf(shared.length), false, sha1, null));
		policy.groups = Map.of("main", group);
		GenerationJsons.HeadDocumentFields head = TestPacks.head(GroupManifestValidator.validate(policy));
		head.sha512 = Map.of(sha1, sha512);

		ClientObjectStore.storeObject(storage, sha1, shared);
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(head, ClientPlatform.current());
		ClientGenerationDiff.ObjectCensus census = ClientGenerationDiff.objects(storage, target).objects();
		assertEquals(Set.of(sha1), census.present());
		assertTrue(census.missing().isEmpty());
	}

	private static final class StubTransport implements PackTransport {
		private final byte[] bytes;

		StubTransport(byte[] bytes) {
			this.bytes = bytes;
		}

		@Override
		public CompletableFuture<Path> downloadObject(
				byte[] sha1Hex,
				Path destination,
				long fileSize,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("unused"));
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(
				byte[] sha1Hex,
				Path destination,
				long maxBytes,
				OutputStream tap) {
			try {
				Files.write(destination, bytes);
				if (tap != null) tap.write(bytes);
				return CompletableFuture.completedFuture(destination);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				DocumentConditional conditional,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("unused"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				DocumentConditional conditional,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("unused"));
		}

		@Override
		public void abortTransfers() {}

		@Override
		public String windowSummary() {
			return "stub";
		}

		@Override
		public void close() {}
	}
}
