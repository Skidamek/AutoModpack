package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** The invariants behind a clean legacy cleanup and a plan row's identity. */
class ProjectionAndPlanSafetyTest {
	@TempDir
	Path temporaryDirectory;

	// ---- UpdatePlan row identity ----

	@Test
	void aDeferredPlanMarksOnlyCompletedRowsLandedAndKeepsTheirProof() {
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

		UpdatePlan remaining = plan.withCompletedRows(List.of(consent, projection));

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
				"a completed projection row must not be converged again by a replay");
		UpdatePlan unfinished = plan.withCompletedRows(List.of(consent));
		assertFalse(
				unfinished.files()
						.stream()
						.filter(file -> file.key().equals(projection.key()))
						.findFirst()
						.orElseThrow()
						.landed(),
				"a row whose stage did not run stays owed");
	}

	@Test
	void anRc7JournalVerifiesWithItsOverlayRowsAndDropsThemAsItIsRead() {
		FileEdit overlay = ConfigTools.COMPACT.fromJson(
				"{\"root\":\"OVERLAY\",\"overlayPackId\":\"abc1234\",\"relativePath\":\"config/a.toml\","
						+ "\"after\":{\"sha1\":\"" + "1".repeat(40) + "\",\"size\":3}}",
				FileEdit.class);
		FileEdit live = new FileEdit(
				Root.GAME_DIR, "config/a.toml", null, new Content("2".repeat(40), 4), Boolean.TRUE, null, null, null);
		UpdatePlan rc7 = UpdatePlan.forTimelineRestore("abc1234", List.of(overlay, live), Set.of(), ChangeSet.empty());
		String persisted = ConfigTools.COMPACT.toJson(UpdateTransaction.createTimelineRestore(rc7, 1, "3".repeat(40)));
		assertTrue(persisted.contains("\"overlayPackId\":\"abc1234\""), "the rc.7 digest covers the overlay row");

		UpdateTransaction read = UpdateTransaction
				.validated(ConfigTools.COMPACT.fromJson(persisted, UpdateTransaction.class));

		assertEquals(List.of(live), read.plan().files());
		UpdateTransaction reread = UpdateTransaction
				.validated(ConfigTools.COMPACT.fromJson(ConfigTools.COMPACT.toJson(read), UpdateTransaction.class));
		assertEquals(read.planDigest, reread.planDigest, "the journal written back verifies without the rows");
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
		FileEdit otherRoot = new FileEdit(
				Root.PROJECTION, "config/a.toml", null, after, Boolean.TRUE, null, null, null);
		FileEdit otherAfter = new FileEdit(
				Root.GAME_DIR, "config/a.toml", null, new Content("4".repeat(40), 2), Boolean.TRUE, null, null, null);

		assertEquals(row, same);
		assertEquals(row.hashCode(), same.hashCode());
		assertNotEquals(row, otherRoot);
		assertNotEquals(row, otherAfter);
		assertTrue(new HashSet<>(List.of(row, same)).contains(row));
	}
}
