package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.change.GenerationDiff;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;

/** Manifest diffs and the ownership ledger digest rules. */

class GenerationDiffAndLedgerTest extends ServerGenerationFixtures {

	@Test
	void diffReportsAllFileClassesMetadataAndCanonicalOrder() {
		GroupManifest parent = manifestWithFiles(
				"parent",
				Map.of(
						"z-removed", file("1", HASH_A, null), "b-modified", file("1", HASH_A, null), "a-metadata",
						file("1", HASH_A, "old")),
				"old description", "", HASH_A);
		GroupManifest child = manifestWithFiles(
				"child",
				Map.of(
						"a-added", file("1", HASH_B, null), "b-modified", file("1", HASH_B, null), "a-metadata",
						file("1", HASH_A, "new")),
				"new description", "", HASH_B);
		GenerationDiff diff = GenerationDiff.between(parent, child);
		assertEquals(
				List.of("a-added", "a-metadata", "b-modified", "z-removed"),
				diff.files().stream().map(GenerationDiff.FileChange::logicalPath).toList());
		assertEquals(
				List.of(
						GenerationDiff.FileClassification.ADDED, GenerationDiff.FileClassification.METADATA_ONLY,
						GenerationDiff.FileClassification.MODIFIED, GenerationDiff.FileClassification.REMOVED),
				diff.files().stream().map(GenerationDiff.FileChange::classification).toList());
		assertEquals(List.of("main"), diff.groupMetadata().modified());
		assertEquals(new GenerationDiff.Summary(1, 1, 1, 1, 2), diff.summary());
		assertEquals(List.of("modpackName"), diff.packMetadata().modified());
		assertEquals(
				List.of(
						"Changed pack metadata 'modpackName'", "Changed group 'main'", "Added file 'main/a-added'",
						"Changed metadata for file 'main/a-metadata'", "Changed file 'main/b-modified'",
						"Removed file 'main/z-removed'"),
				diff.humanReadableChanges());
		assertEquals(4, diff.changeSet().changes().size());
		assertEquals(
				List.of("catalogue"),
				diff.changeSet()
						.changes()
						.get(0)
						.occurrences()
						.stream()
						.map(occurrence -> occurrence.location())
						.toList());
		assertEquals(
				List.of("main"),
				diff.changeSet()
						.changes()
						.get(0)
						.occurrences()
						.stream()
						.flatMap(occurrence -> occurrence.featureIds().stream())
						.toList());
		assertEquals(2, diff.changeSet().effects().size());
	}

	@Test
	void diffReportsCategoryMetadataMovesAndEmptyManifests() {
		GroupManifest parent = categorizedManifest("cat-a", "Old Category");
		GroupManifest child = categorizedManifest("cat-b", "New Category");
		GenerationDiff diff = GenerationDiff.between(parent, child);
		assertEquals(List.of("cat-a"), diff.categoryMetadata().removed());
		assertEquals(List.of("cat-b"), diff.categoryMetadata().added());
		assertEquals(List.of("main"), diff.groupMetadata().modified());
		assertNotEquals(new GenerationDiff.Summary(0, 0, 0, 0, 0), diff.summary());
		GroupManifest same = manifestWithFiles("same", Map.of("moved.txt", file("1", HASH_A, null)), "", "", "");
		GroupManifest moved = manifestWithGroups(
				"same", Map.of("main", Map.of(), "optional", Map.of("moved.txt", file("1", HASH_A, null))));
		GenerationDiff move = GenerationDiff.between(same, moved);
		assertEquals(2, move.files().size());
		assertTrue(
				move.files()
						.stream()
						.allMatch(
								change -> change.classification() == GenerationDiff.FileClassification.ADDED
										|| change.classification() == GenerationDiff.FileClassification.REMOVED));
		assertEquals(new GenerationDiff.Summary(0, 0, 0, 0, 0), GenerationDiff.between(same, same).summary());
	}

	@Test
	void diffSummaryCountsOneEffectivePathWhenGroupsRepeatIt() {
		GroupManifest parent = manifestWithGroups(
				"same",
				Map.of(
						"main", Map.of("shared.txt", file("1", HASH_A, null)), "optional",
						Map.of("shared.txt", file("1", HASH_A, null))));
		GroupManifest child = manifestWithGroups(
				"same",
				Map.of(
						"main", Map.of("shared.txt", file("1", HASH_B, null)), "optional",
						Map.of("shared.txt", file("1", HASH_B, null))));
		GenerationDiff diff = GenerationDiff.between(parent, child);
		assertEquals(2, diff.files().size());
		assertEquals(new GenerationDiff.Summary(0, 1, 0, 0, 0), diff.summary());
	}

	@Test
	void computingConstructorOwnsItsSnapshotAndKeepsCanonicalOrder() {
		TreeMap<String, OwnershipLedger.Entry> source = ledgerSource();
		TreeMap<String, OwnershipLedger.Entry> reversed = new TreeMap<>(Comparator.reverseOrder());
		reversed.putAll(source);
		OwnershipLedger ledger = new OwnershipLedger("abc1234", reversed);
		assertEquals(OwnershipLedger.digest("abc1234", source), ledger.digest());
		assertEquals(List.of("mods/a.jar", "mods/z.jar"), new ArrayList<>(ledger.entries().keySet()));
		reversed.clear();
		assertEquals(2, ledger.entries().size());
		assertThrows(UnsupportedOperationException.class, () -> ledger.entries().clear());
		assertThrows(
				UnsupportedOperationException.class,
				() -> ledger.entries().firstEntry().setValue(ledgerEntry("mods/a.jar", "c")));
	}

	@Test
	void suppliedDigestMustMatchAndWireDeserializationNeverComputesOne() {
		TreeMap<String, OwnershipLedger.Entry> source = ledgerSource();
		String digest = OwnershipLedger.digest("abc1234", source);
		OwnershipLedger ledger = new OwnershipLedger("abc1234", source, digest);
		source.clear();
		assertEquals(2, ledger.entries().size());
		assertEquals(digest, ledger.digest());
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", ledgerSource(), null));
		assertThrows(
				IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", ledgerSource(), "0".repeat(40)));
		GenerationJsons.OwnershipLedgerFields fields = ledger.toFields();
		assertEquals(ledger, OwnershipLedger.fromFields(fields));
		fields.digest = null;
		assertThrows(IllegalArgumentException.class, () -> OwnershipLedger.fromFields(fields));
		fields.digest = "0".repeat(40);
		assertThrows(IllegalArgumentException.class, () -> OwnershipLedger.fromFields(fields));
	}

	@Test
	void ledgerValidationKeepsKeysModpackIdsAndPublishedDigest() {
		TreeMap<String, OwnershipLedger.Entry> wrongKey = ledgerSource();
		wrongKey.put("mods/wrong.jar", ledgerEntry("mods/a.jar", "a"));
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", wrongKey));
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("bad!", ledgerSource()));
		assertEquals(
				OwnershipLedger.empty("abc1234"),
				new OwnershipLedger("abc1234", (Map<String, OwnershipLedger.Entry>) null));
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", null, null));
		OwnershipLedger ledger = new OwnershipLedger("abc1234", ledgerSource());
		GenerationJsons.OwnershipLedgerFields fields = ledger.toFields();
		fields.entries.get(0).historicalHashes.get(0).size++;
		assertThrows(IllegalArgumentException.class, () -> OwnershipLedger.fromFields(fields));
		TreeMap<String, OwnershipLedger.Entry> many = new TreeMap<>();
		for (int i = 0; i < 300; i++) {
			String path = "mods/file-" + i + ".jar";
			many.put(path, ledgerEntry(path, "a"));
		}
		OwnershipLedger large = new OwnershipLedger("abc1234", many);
		assertEquals("419f98b7903e297bd4c695acdc8453a7cc550ea9", large.digest());
		assertEquals(large, OwnershipLedger.fromFields(large.toFields()));
	}
}
