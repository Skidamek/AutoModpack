package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** The invariants behind a clean legacy cleanup and a plan row's identity. */
class ProjectionAndPlanSafetyTest {
	@TempDir
	Path temporaryDirectory;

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
				"a landed projection row must not be converged again by a replay");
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
