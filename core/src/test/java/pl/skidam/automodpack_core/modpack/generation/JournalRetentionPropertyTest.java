package pl.skidam.automodpack_core.modpack.generation;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The one-pass retention folds agree with replaying every version, including groups that serve different bytes at one path. */
class JournalRetentionPropertyTest {
	@TempDir
	Path dir;

	@Test
	void theFoldsMatchAFullReplayOfEveryVersion() throws Exception {
		for (int seed = 0; seed < 60; seed++) {
			Random random = new Random(seed);
			Journal journal = Journal.open(dir.resolve("journal-" + seed + ".jsonl"));
			ContentTree previous = ContentTree.empty();
			for (int seq = 1; seq <= 8; seq++) {
				ContentTree next = randomTree(random);
				journal.append(
						new JournalEntry(
								seq, next.token(), sha1(900 + seq), TestPacks.CREATED.plusSeconds(seq), "",
								JournalEntry.NO_RESTORE, previous.diff(next)));
				previous = next;
			}
			Set<String> stored = new HashSet<>();
			for (int object = 0; object < 6; object++) {
				if (random.nextInt(4) != 0) stored.add(sha1(object));
			}

			Set<Long> complete = new HashSet<>();
			Set<String> served = new HashSet<>();
			for (int index = journal.length() - 1; index >= 0; index--) {
				Set<String> objects = journal.treeAt(index + 1).objectHashes();
				served.addAll(objects);
				if (stored.containsAll(objects)) complete.add(index + 1L);
				assertEquals(served, journal.objectsFrom(index), "seed " + seed + ", from entry " + index);
			}
			assertEquals(complete, journal.versionsStored(stored::contains), "seed " + seed);
		}
	}

	private static ContentTree randomTree(Random random) {
		ContentTree.Builder tree = ContentTree.builder();
		int files = 1 + random.nextInt(5);
		for (int file = 0; file < files; file++) {
			int object = random.nextInt(6);
			tree.add("mods/" + random.nextInt(3) + ".jar", new ContentRef(sha1(object), object + 1));
		}
		return tree.build();
	}

	private static String sha1(int object) {
		return String.format(Locale.ROOT, "%040x", object + 1);
	}
}
