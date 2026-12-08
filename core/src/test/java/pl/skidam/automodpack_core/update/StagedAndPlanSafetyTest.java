package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** The invariants behind a trustworthy staged flip and a plan row's identity. */
class StagedAndPlanSafetyTest {
	@TempDir
	Path temporaryDirectory;

	// ---- StagedProjection ----

	@Test
	void stagingDropsTheMarkerBeforeTouchingTheStagedTree() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory.resolve("marker-first"));
		Path marker = storage.activeNextMarkerFile();
		Path next = storage.activeNextDirectory();
		Path locked = next.resolve("locked");
		Files.createDirectories(locked);
		Files.writeString(locked.resolve("held.txt"), "held", StandardCharsets.UTF_8);
		Files.writeString(marker, "stale marker", StandardCharsets.UTF_8);

		Assumptions.assumeTrue(Files.getFileStore(locked).supportsFileAttributeView("posix"));
		Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
		try {
			// Root and Windows ignore the mode; only a filesystem that actually refuses the delete proves the order.
			Assumptions.assumeFalse(Files.isWritable(locked));
			try (FileCache cache = new FileCache(storage.fileCacheFile())) {
				assertThrows(
						IOException.class,
						() -> new StagedProjection(storage, cache, null).stage(List.of(), StagedProjection.Hooks.NONE));
			}
			assertFalse(Files.exists(marker), "the marker is gone even though deleting active.next/ failed");
		} finally {
			Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
		}
	}

	@Test
	void aManifestWithATamperedTreeDigestIsRejected() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory.resolve("tampered-digest"));
		Path marker = storage.activeNextMarkerFile();
		Files.createDirectories(marker.getParent());
		String rowSha1 = "a".repeat(40);
		List<StagedProjection.Row> rows = List.of(new StagedProjection.Row("config/a.toml", rowSha1, 7));

		StagedProjection.ManifestFields fields = new StagedProjection.ManifestFields();
		fields.treeDigest = "b".repeat(40);
		StagedProjection.ManifestFields.RowFields row = new StagedProjection.ManifestFields.RowFields();
		row.path = "config/a.toml";
		row.sha1 = rowSha1;
		row.size = 7;
		fields.files.add(row);
		Files.writeString(marker, ConfigTools.COMPACT.toJson(fields), StandardCharsets.UTF_8);
		assertNull(
				StagedProjection.readManifest(marker), "a digest that does not bind the rows is not a complete stage");

		fields.treeDigest = StagedProjection.digest(rows);
		Files.writeString(marker, ConfigTools.COMPACT.toJson(fields), StandardCharsets.UTF_8);
		assertNotNull(StagedProjection.readManifest(marker), "the same rows with their real digest are accepted");
	}

	// ---- UpdatePlan row identity ----

	@Test
	void aDeferredPlanMarksLandedConsentAndProjectionRowsDoneAndKeepsTheirProof() {
		Content before = new Content("a".repeat(40), 4);
		Content after = new Content("b".repeat(40), 5);
		FileEdit consent = new FileEdit(
				Root.GAME_DIR, "config/options.txt", before, after, Boolean.TRUE,
				UpdatePlan.PreservationProof.PLAYER_CONSENT, null, null);
		FileEdit projection = new FileEdit(
				Root.PROJECTION, "mods/pack.jar", null, new Content("c".repeat(40), 6), Boolean.TRUE, null, null, null);
		FileEdit owed = new FileEdit(
				Root.GAME_DIR, "mods/held.jar", null, new Content("d".repeat(40), 7), Boolean.TRUE, null, null, null);
		UpdatePlan plan = UpdatePlan
				.forTimelineRestore("abc1234", List.of(consent, projection, owed), Set.of(), ChangeSet.empty());

		UpdatePlan remaining = plan.withOperations(List.of(owed));

		assertEquals(
				List.of(owed.key()), remaining.operations().stream().map(FileEdit::key).toList(),
				"only the held row stays owed");
		FileEdit keptConsent = remaining.files()
				.stream()
				.filter(file -> file.key().equals(consent.key()))
				.findFirst()
				.orElseThrow();
		assertTrue(keptConsent.landed(), "a landed consent row must not be replayed over the player's edit");
		assertEquals(
				UpdatePlan.PreservationProof.PLAYER_CONSENT, keptConsent.preservation(),
				"the consent proof survives so a replay still clears its tombstone");
		assertTrue(
				remaining.files()
						.stream()
						.filter(file -> file.key().equals(projection.key()))
						.findFirst()
						.orElseThrow()
						.landed(),
				"a landed projection row must not be restaged by a replay");
	}

	@Test
	void overlayRowsFromDifferentPacksHaveDistinctKeysAndSurviveWithOperations() {
		Content after = new Content("1".repeat(40), 3);
		FileEdit packA = new FileEdit(
				Root.OVERLAY, "packA", "config/a.toml", null, after, Boolean.TRUE, null, null, null);
		FileEdit packB = new FileEdit(
				Root.OVERLAY, "packB", "config/a.toml", null, after, Boolean.TRUE, null, null, null);
		assertNotEquals(packA.key(), packB.key());

		UpdatePlan plan = UpdatePlan.forTimelineRestore("abc1234", List.of(packA, packB), Set.of(), ChangeSet.empty());
		UpdatePlan remaining = plan.withOperations(List.of(packA, packB));
		Set<FileKey> keys = remaining.files().stream().map(FileEdit::key).collect(Collectors.toSet());
		assertEquals(Set.of(packA.key(), packB.key()), keys);
	}

	@Test
	void contentEqualityIsStrictTransitiveAndConsistentWithHashCode() {
		String sha1 = "2".repeat(40);
		Content first = new Content(sha1, 4);
		Content same = new Content(sha1, 4);
		Content third = new Content(sha1, 4);
		Content differentSize = new Content(sha1, 5);
		Content unknownSize = new Content(sha1, -1);

		assertEquals(first, same);
		assertEquals(first.hashCode(), same.hashCode());
		assertEquals(same, third);
		assertEquals(first, third);
		assertNotEquals(first, differentSize);
		assertNotEquals(first, unknownSize);
		assertTrue(first.matches(unknownSize));
		assertTrue(unknownSize.matches(first));
		assertFalse(first.matches(differentSize));

		Set<Content> contents = new HashSet<>(List.of(first, same, third, differentSize, unknownSize));
		assertEquals(3, contents.size());
	}

	@Test
	void fileEditEqualityMatchesItsHashCode() {
		Content after = new Content("3".repeat(40), 2);
		FileEdit row = new FileEdit(Root.GAME_DIR, "config/a.toml", null, after, Boolean.TRUE, null, null, null);
		FileEdit same = new FileEdit(Root.GAME_DIR, "config/a.toml", null, after, Boolean.TRUE, null, null, null);
		FileEdit otherPack = new FileEdit(
				Root.OVERLAY, "packA", "config/a.toml", null, after, Boolean.TRUE, null, null, null);
		FileEdit otherAfter = new FileEdit(
				Root.GAME_DIR, "config/a.toml", null, new Content("4".repeat(40), 2), Boolean.TRUE, null, null, null);

		assertEquals(row, same);
		assertEquals(row.hashCode(), same.hashCode());
		assertNotEquals(row, otherPack);
		assertNotEquals(row, otherAfter);
		assertTrue(new HashSet<>(List.of(row, same)).contains(row));
	}
}
