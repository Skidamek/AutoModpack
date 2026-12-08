package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.json.AppendLog;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Stateful property tests for the three seams a crash or a corrupt byte can reach: the staged swap must expose exactly
 * one complete tree, a durable document must never lose evidence its kind calls irreplaceable, and a plan row's
 * identity must behave as a real equivalence relation at any random shape. Every schedule is seeded, and a failing
 * assertion names the seed, so a failure replays byte for byte.
 */
class CrashAndMonotonicityPropertyTest {
	@TempDir
	Path temporaryDirectory;

	private static final int CRASH_SCHEDULES = 104;
	private static final int DAMAGE_ROUNDS = 8;
	private static final int ALGEBRA_TRIPLES = 500;
	private static final long CRASH_MASTER_SEED = 0x5EED_C0DE_2026_0001L;
	private static final long DAMAGE_MASTER_SEED = 0xDA7A_2026_0002L;
	private static final long ALGEBRA_MASTER_SEED = 0xA19E_B4A0_0003L;

	private static final String[] TREE_PATHS = {"mods/alpha.jar", "mods/beta.jar", "config/alpha.toml",
			"config/beta.toml", "resourcepacks/pack/assets/x.json", "options.txt"};

	// ---- Property 1: staged projection crash atomicity ----

	@Test
	void stagedProjectionCrashSchedulesAlwaysRecoverToOneCompleteTree() throws Exception {
		SplittableRandom master = new SplittableRandom(CRASH_MASTER_SEED);
		for (int schedule = 0; schedule < CRASH_SCHEDULES; schedule++) {
			long seed = master.nextLong();
			runCrashSchedule(schedule, seed);
		}
	}

	private void runCrashSchedule(int schedule, long seed) throws Exception {
		SplittableRandom random = new SplittableRandom(seed);
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory.resolve("crash-" + schedule));
		Path game = storage.gameDirectory();
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			Tree current = randomTree(random);
			String context = context(seed, schedule, -1, "initial");
			assertTrue(
					ProjectionTestFixtures.stage(storage, cache, current.files()).flipped(),
					context + ": the initial tree stages");
			assertTree(storage, current, context);
			int steps = 2 + (random.nextInt(4) == 0 ? 1 : 0);
			for (int step = 0; step < steps; step++) {
				Tree next = randomTree(random);
				current = runCrashStep(storage, cache, game, current, next, random, context(seed, schedule, step, ""));
			}
		}
	}

	/** One random transition: stage {@code next} through a seeded crash point, recover, and demand one whole tree. */
	private Tree runCrashStep(
			ClientStorage storage,
			FileCache cache,
			Path game,
			Tree current,
			Tree next,
			SplittableRandom random,
			String context) throws Exception {
		Mode mode = Mode.values()[random.nextInt(Mode.values().length)];
		context = context + " mode=" + mode;
		if (mode == Mode.NONE) {
			assertTrue(
					ProjectionTestFixtures.stage(storage, cache, next.files()).flipped(),
					context + ": an unobstructed stage swaps in");
			assertFalse(StagedProjection.recover(game), context + ": recovery has nothing to do after a clean swap");
			assertFalse(StagedProjection.hasPending(game), context + ": a clean swap leaves no pending tree");
			assertTree(storage, next, context + " after recovery");
			return next;
		}

		if (mode == Mode.WRITE) {
			int rows = ProjectionTestFixtures.rows(storage, next.files()).size();
			int crashAt = random.nextInt(rows);
			context = context + " crashAt=" + crashAt;
			AtomicInteger seen = new AtomicInteger();
			boolean crashed = false;
			try {
				new StagedProjection(storage, cache, null)
						.stage(ProjectionTestFixtures.rows(storage, next.files()), new StagedProjection.Hooks() {
							@Override
							public void beforeWrite(Path target) {
								if (seen.getAndIncrement() == crashAt) throw new Crash();
							}
						});
			} catch (Crash expected) {
				crashed = true;
			}
			assertTrue(crashed, context + ": the crash probe must stop staging");
			assertFalse(
					Files.exists(storage.activeNextMarkerFile(), LinkOption.NOFOLLOW_LINKS),
					context + ": an unfinished stage has no completion marker");
			assertTree(storage, current, context + " before recovery");
			assertFalse(StagedProjection.recover(game), context + ": an unfinished stage moves nothing");
			assertFalse(StagedProjection.hasPending(game), context + ": the unfinished stage is discarded");
			assertTree(storage, current, context + " after recovery");
			return current;
		}

		if (mode == Mode.STALE_PREVIOUS || mode == Mode.PARTIAL_NEXT) {
			if (mode == Mode.STALE_PREVIOUS) {
				Path stale = storage.activePrevDirectory().resolve("mods/deep/stale.jar");
				Files.createDirectories(stale.getParent());
				Files.writeString(stale, "stale", StandardCharsets.UTF_8);
			} else {
				Path partial = storage.activeNextDirectory().resolve("mods/partial.jar");
				Files.createDirectories(partial.getParent());
				Files.writeString(partial, "partial", StandardCharsets.UTF_8);
			}
			StagedProjection.recover(game);
			assertFalse(StagedProjection.hasPending(game), context + ": recovery never leaves a pending tree");
			assertTree(storage, current, context + " after recovery");
			return current;
		}

		// Every remaining mode leaves a complete stage beside the live tree before recovery runs.
		boolean crashed = false;
		try {
			new StagedProjection(storage, cache, null)
					.stage(ProjectionTestFixtures.rows(storage, next.files()), new StagedProjection.Hooks() {
						@Override
						public void staged(Path nextDirectory) {
							if (mode == Mode.STAGED || mode == Mode.HALF_SWAP
									|| mode == Mode.PARTIAL_PREVIOUS_WITH_STAGE || mode == Mode.TAMPERED_MARKER) {
								throw new Crash();
							}
						}

						@Override
						public void beforeFlip(Path activeDirectory) {
							if (mode == Mode.BEFORE_FLIP) throw new Crash();
						}
					});
		} catch (Crash expected) {
			crashed = true;
		}
		assertTrue(crashed, context + ": the crash probe must stop the swap");
		assertEquals(
				next.files(), ProjectionTestFixtures.files(storage.activeNextDirectory()),
				context + ": the stage is complete without touching active/");
		assertTree(storage, current, context + " before recovery");
		assertNotNull(
				StagedProjection.readManifest(storage.activeNextMarkerFile()),
				context + ": the complete stage has its manifest");

		if (mode == Mode.PARTIAL_PREVIOUS_WITH_STAGE) {
			Path stale = storage.activePrevDirectory().resolve("mods/deep/stale.jar");
			Files.createDirectories(stale.getParent());
			Files.writeString(stale, "stale", StandardCharsets.UTF_8);
			assertTrue(
					StagedProjection.recover(game),
					context + ": a complete stage is promoted over a half-deleted predecessor");
			assertFalse(StagedProjection.hasPending(game), context + ": the half-deleted predecessor is gone");
			assertTree(storage, next, context + " after recovery");
			return next;
		}

		if (mode == Mode.TAMPERED_MARKER) {
			StagedProjection.ManifestFields fields = ConfigTools.COMPACT.fromJson(
					Files.readString(storage.activeNextMarkerFile(), StandardCharsets.UTF_8),
					StagedProjection.ManifestFields.class);
			String tampered = randomSha1(random);
			while (tampered.equals(fields.treeDigest)) tampered = randomSha1(random);
			fields.treeDigest = tampered;
			Files.writeString(
					storage.activeNextMarkerFile(), ConfigTools.COMPACT.toJson(fields), StandardCharsets.UTF_8);
			assertNull(
					StagedProjection.readManifest(storage.activeNextMarkerFile()),
					context + ": a tampered tree digest is rejected");
			assertFalse(StagedProjection.recover(game), context + ": an untrustworthy stage moves nothing");
			assertFalse(StagedProjection.hasPending(game), context + ": the tampered stage is discarded");
			assertTree(storage, current, context + " after recovery");
			return current;
		}

		if (mode == Mode.HALF_SWAP) {
			Files.move(storage.activeDirectory(), storage.activePrevDirectory(), StandardCopyOption.ATOMIC_MOVE);
		}

		assertTrue(StagedProjection.recover(game), context + ": the complete stage is promoted");
		assertFalse(StagedProjection.hasPending(game), context + ": recovery leaves no pending tree");
		assertTree(storage, next, context + " after recovery");
		return next;
	}

	private static Tree randomTree(SplittableRandom random) {
		List<String> paths = new ArrayList<>(List.of(TREE_PATHS));
		int count = 2 + random.nextInt(TREE_PATHS.length - 2);
		Map<String, String> files = new TreeMap<>();
		for (int index = 0; index < count; index++) {
			int pick = index + random.nextInt(paths.size() - index);
			String path = paths.set(pick, paths.get(index));
			paths.set(index, path);
			files.put(path, "payload-" + random.nextInt(4));
		}
		return new Tree(files);
	}

	private static void assertTree(ClientStorage storage, Tree expected, String context) throws IOException {
		Map<String, String> actual = ProjectionTestFixtures.tree(storage);
		assertEquals(expected.files(), actual, context + ": active/ holds exactly the expected file set and bytes");
		assertEquals(sha1s(expected.files()), sha1s(actual), context + ": every active file has the expected SHA-1");
	}

	private static Map<String, String> sha1s(Map<String, String> files) {
		Map<String, String> hashes = new TreeMap<>();
		for (Map.Entry<String, String> entry : files.entrySet()) {
			hashes.put(entry.getKey(), HashUtils.sha1(entry.getValue()));
		}
		return hashes;
	}

	private static String context(long seed, int schedule, int step, String detail) {
		return "seed=" + seed + " schedule=" + schedule + (step < 0 ? "" : " step=" + step)
				+ (detail.isEmpty() ? "" : " " + detail);
	}

	private enum Mode {
		NONE,
		WRITE,
		STAGED,
		BEFORE_FLIP,
		HALF_SWAP,
		STALE_PREVIOUS,
		PARTIAL_NEXT,
		PARTIAL_PREVIOUS_WITH_STAGE,
		TAMPERED_MARKER
	}

	private record Tree(Map<String, String> files) {}

	private static final class Crash extends Error {}

	// ---- Property 2: durable and append-log fates are monotone ----

	@Test
	void durableAndAppendLogFatesAreMonotoneAcrossDamage() throws Exception {
		SplittableRandom random = new SplittableRandom(DAMAGE_MASTER_SEED);
		for (int round = 0; round < DAMAGE_ROUNDS; round++) {
			long seed = random.nextLong();
			Payload first = new Payload(1 + random.nextInt(10_000), "note-" + random.nextInt(1_000));
			Payload second = new Payload(1 + random.nextInt(10_000), "note-" + random.nextInt(1_000));
			for (Damage damage : Damage.values()) {
				for (Fate fate : Fate.values()) {
					String context = "seed=" + seed + " round=" + round + " damage=" + damage + " fate=" + fate;
					Path directory = temporaryDirectory.resolve("damage/r" + round + "/" + damage + "-" + fate);
					Files.createDirectories(directory);
					assertDurableFate(directory.resolve("durable.json"), damage, fate, first, context);
					assertAppendLogFate(directory.resolve("journal.jsonl"), damage, fate, first, second, context);
				}
			}
		}
	}

	private static void assertDurableFate(Path file, Damage damage, Fate fate, Payload payload, String context)
			throws Exception {
		byte[] valid = ConfigTools.COMPACT.toJson(payload).getBytes(StandardCharsets.UTF_8);
		byte[] damaged = durableDamage(damage, valid);
		Files.write(file, damaged);
		if (fate == Fate.UNIQUE) {
			Durable.Unique<Payload> document = Durable
					.unique(file, Payload.class, "Test unique", Payload::valid, Durable.Options.compact());
			assertThrows(IOException.class, document::read, context + ": UNIQUE fails in place");
			assertEquals(List.of(), asides(file), context + ": UNIQUE never moves the evidence aside");
			assertArrayEquals(
					damaged, Files.readAllBytes(file), context + ": UNIQUE never deletes or shrinks the evidence");
			return;
		}
		Durable.Rebuildable<Payload> document = Durable
				.rebuildable(file, Payload.class, "Test rebuildable", Payload::valid, Durable.Options.compact());
		assertTrue(document.read().isEmpty(), context + ": REBUILDABLE reads unusable content as empty");
		assertFalse(
				Files.exists(file, LinkOption.NOFOLLOW_LINKS), context + ": REBUILDABLE consumes the unusable file");
		List<Path> evidence = asides(file);
		assertEquals(1, evidence.size(), context + ": REBUILDABLE sets the unusable bytes aside once");
		assertArrayEquals(
				damaged, Files.readAllBytes(evidence.get(0)), context + ": the set-aside evidence is byte-identical");
	}

	private static void assertAppendLogFate(
			Path file,
			Damage damage,
			Fate fate,
			Payload first,
			Payload second,
			String context) throws Exception {
		String firstLine = ConfigTools.COMPACT.toJson(first);
		String secondLine = ConfigTools.COMPACT.toJson(second);
		DamageShape shape = appendLogDamage(damage, firstLine, secondLine);
		Files.write(file, shape.damaged());
		int intact = shape.intactLines();
		List<String> expected = (intact >= 1 ? List.of(firstLine) : List.<String>of());
		if (intact >= 2) expected = List.of(firstLine, secondLine);
		Function<String, Payload> parser = line -> {
			Payload payload = ConfigTools.COMPACT.fromJson(line, Payload.class);
			if (payload == null) throw new IllegalArgumentException("Missing payload");
			return payload;
		};
		AppendLog log = new AppendLog(
				file, "Test journal", fate == Fate.UNIQUE ? AppendLog.Fate.UNIQUE : AppendLog.Fate.REBUILDABLE);
		List<Payload> entries = log.read(parser);
		boolean corrupt = damage == Damage.CORRUPT_HEAD || damage == Damage.CORRUPT_MIDDLE
				|| damage == Damage.INVALID_UTF8;
		if (corrupt && (fate == Fate.REBUILDABLE || intact == 0)) {
			assertEquals(List.of(), entries, context + ": unusable content is set aside whole");
			assertFalse(Files.exists(file, LinkOption.NOFOLLOW_LINKS), context + ": the log is consumed");
			List<Path> evidence = asides(file);
			assertEquals(1, evidence.size(), context + ": the unusable log bytes are kept aside once");
			assertArrayEquals(
					shape.damaged(), Files.readAllBytes(evidence.get(0)),
					context + ": the set-aside log is byte-identical");
			return;
		}
		assertEquals(
				expected, entries.stream().map(ConfigTools.COMPACT::toJson).toList(),
				context + ": every intact entry survives in order");
		if (damage == Damage.CORRUPT_MIDDLE || damage == Damage.INVALID_UTF8) {
			assertArrayEquals(
					shape.intactPrefix(), Files.readAllBytes(file),
					context + ": UNIQUE keeps the intact prefix and shrinks only the corrupt tail");
			List<Path> evidence = asides(file);
			assertEquals(1, evidence.size(), context + ": the whole corrupt log is also kept as evidence");
			assertArrayEquals(
					shape.damaged(), Files.readAllBytes(evidence.get(0)),
					context + ": the evidence copy is byte-identical");
			return;
		}
		assertEquals(List.of(), asides(file), context + ": no evidence is moved aside for a repairable tail");
		assertArrayEquals(shape.repaired(), Files.readAllBytes(file), context + ": the tail repair is the only write");
	}

	private static byte[] durableDamage(Damage damage, byte[] valid) {
		int half = valid.length / 2;
		return switch (damage) {
			case CORRUPT_HEAD -> concat(utf8("@@@"), valid);
			case CORRUPT_MIDDLE -> {
				String text = new String(valid, StandardCharsets.UTF_8);
				int field = text.indexOf(",\"note\"");
				yield concat(utf8(text.substring(0, field + 1)), utf8("{"), utf8(text.substring(field + 1)));
			}
			case TORN_TAIL -> slice(valid, 0, valid.length - 3);
			case UNTERMINATED_LINE -> concat(valid, utf8("\n{\"value\":"));
			case INVALID_UTF8 ->
				concat(slice(valid, 0, half), new byte[]{(byte) 0xC3, 0x28}, slice(valid, half, valid.length));
		};
	}

	private static DamageShape appendLogDamage(Damage damage, String first, String second) {
		byte[] firstLine = utf8(first + "\n");
		byte[] secondLine = utf8(second + "\n");
		return switch (damage) {
			case CORRUPT_HEAD -> new DamageShape(concat(utf8("{\"value\":\n"), firstLine), new byte[0], new byte[0], 0);
			case CORRUPT_MIDDLE ->
				new DamageShape(concat(firstLine, utf8("{\"note\":\n"), secondLine), firstLine, firstLine, 1);
			case INVALID_UTF8 -> new DamageShape(
					concat(firstLine, new byte[]{(byte) 0xC3, 0x28, '\n'}, secondLine), firstLine, firstLine, 1);
			case TORN_TAIL -> new DamageShape(
					concat(firstLine, secondLine, utf8("{\"value\":")), concat(firstLine, secondLine),
					concat(firstLine, secondLine), 2);
			case UNTERMINATED_LINE -> new DamageShape(
					concat(firstLine, utf8(second)), concat(firstLine, utf8(second + "\n")),
					concat(firstLine, utf8(second + "\n")), 2);
		};
	}

	private static List<Path> asides(Path file) throws IOException {
		String prefix = file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER;
		return listing(file, candidate -> candidate.getFileName().toString().startsWith(prefix));
	}

	private static List<Path> listing(Path file, Predicate<Path> filter) throws IOException {
		try (var entries = Files.list(file.getParent())) {
			return entries.filter(filter).toList();
		}
	}

	private enum Damage {
		CORRUPT_HEAD, CORRUPT_MIDDLE, TORN_TAIL, UNTERMINATED_LINE, INVALID_UTF8
	}

	private enum Fate {
		UNIQUE, REBUILDABLE
	}

	private record DamageShape(byte[] damaged, byte[] intactPrefix, byte[] repaired, int intactLines) {}

	public static class Payload {
		public int value;
		public String note;

		public Payload() {}

		Payload(int value, String note) {
			this.value = value;
			this.note = note;
		}

		static Payload valid(Payload payload) {
			if (payload.value < 0) throw new IllegalArgumentException("Payload value must not be negative");
			return payload;
		}
	}

	// ---- Property 3: plan row identity is an equivalence relation ----

	@Test
	void planRowEqualityIsAnEquivalenceRelationWithConsistentHashes() {
		SplittableRandom random = new SplittableRandom(ALGEBRA_MASTER_SEED);
		String context = "seed=" + ALGEBRA_MASTER_SEED;
		for (int triple = 0; triple < ALGEBRA_TRIPLES; triple++) {
			Content content = randomContent(random);
			Content twinContent = twin(content);
			List<Content> contents = switch (random.nextInt(4)) {
				case 0 -> List.of(content, twinContent, twin(twinContent));
				case 1 -> List.of(content, twinContent, mutant(content, random));
				case 2 -> {
					Content mutant = mutant(content, random);
					yield List.of(content, mutant, twin(mutant));
				}
				default -> List.of(content, mutant(content, random), content);
			};
			assertEqualityLaws(
					contents.get(0), contents.get(1), contents.get(2), context + " Content triple " + triple);
			assertEquals(
					contentModel(contents.get(0), contents.get(1)), contents.get(0).equals(contents.get(1)),
					context + " Content model " + triple);

			FileEdit edit = randomEdit(random);
			FileEdit twinEdit = twin(edit, random);
			List<FileEdit> edits = switch (random.nextInt(4)) {
				case 0 -> List.of(edit, twinEdit, twin(twinEdit, random));
				case 1 -> List.of(edit, twinEdit, mutant(edit, random));
				case 2 -> {
					FileEdit mutant = mutant(edit, random);
					yield List.of(edit, mutant, twin(mutant, random));
				}
				default -> List.of(edit, mutant(edit, random), edit);
			};
			assertEqualityLaws(edits.get(0), edits.get(1), edits.get(2), context + " FileEdit triple " + triple);
			assertEquals(
					editModel(edits.get(0), edits.get(1)), edits.get(0).equals(edits.get(1)),
					context + " FileEdit model " + triple);

			String path = "config/triple-" + triple + ".toml";
			FileKey packA = new FileKey(Root.OVERLAY, "pack-a", path);
			FileKey packB = new FileKey(Root.OVERLAY, "pack-b", path);
			FileKey emptyPack = new FileKey(Root.OVERLAY, null, path);
			FileKey emptyPackText = new FileKey(Root.OVERLAY, "", path);
			assertNotEquals(packA, packB, context + ": two overlay packs never share a key");
			assertEquals(2, Set.of(packA, packB).size(), context + ": distinct overlay keys stay distinct in a set");
			assertEquals(emptyPack, emptyPackText, context + ": a null pack id is the empty pack id");
			assertEquals(emptyPack.hashCode(), emptyPackText.hashCode(), context + ": equal keys share a hash");
			assertNotEquals(packA, emptyPack, context + ": a named overlay pack is not the empty pack");
			assertEqualityLaws(packA, packB, new FileKey(Root.GAME_DIR, path), context + " FileKey triple " + triple);
			assertEqualityLaws(emptyPack, emptyPackText, packA, context + " FileKey equal triple " + triple);
		}
	}

	private static <T> void assertEqualityLaws(T first, T second, T third, String context) {
		assertEquals(first, first, context + ": reflexivity");
		assertEquals(first.equals(second), second.equals(first), context + ": symmetry");
		if (first.equals(second)) {
			assertEquals(first.hashCode(), second.hashCode(), context + ": equal values share a hash");
		}
		if (second.equals(third)) {
			assertEquals(second.hashCode(), third.hashCode(), context + ": equal values share a hash");
		}
		if (first.equals(third)) {
			assertEquals(first.hashCode(), third.hashCode(), context + ": equal values share a hash");
		}
		if (first.equals(second) && second.equals(third)) {
			assertTrue(first.equals(third), context + ": transitivity forward");
		}
		if (first.equals(third) && third.equals(second)) {
			assertTrue(first.equals(second), context + ": transitivity backward");
		}
	}

	private static Content randomContent(SplittableRandom random) {
		return new Content(randomSha1(random), random.nextInt(5) - 1);
	}

	private static Content twin(Content content) {
		return new Content(content.sha1(), content.size());
	}

	private static Content mutant(Content content, SplittableRandom random) {
		if (!random.nextBoolean()) return new Content(content.sha1(), content.size() + 1 + random.nextInt(3));
		String other = randomSha1(random);
		while (other.equals(content.sha1())) other = randomSha1(random);
		return new Content(other, content.size());
	}

	private static boolean contentModel(Content first, Content second) {
		return first.size() == second.size() && Objects.equals(first.sha1(), second.sha1());
	}

	private static FileEdit randomEdit(SplittableRandom random) {
		Root root = Root.values()[random.nextInt(Root.values().length)];
		String packId = root == Root.OVERLAY ? "pack-" + random.nextInt(3) : "";
		return new FileEdit(
				root, packId, randomPath(random), random.nextBoolean() ? randomContent(random) : null,
				random.nextBoolean() ? randomContent(random) : null, random.nextBoolean() ? Boolean.TRUE : null,
				UpdatePlan.PreservationProof.values()[random.nextInt(UpdatePlan.PreservationProof.values().length)],
				random.nextBoolean() ? Boolean.TRUE : null, random.nextBoolean() ? Boolean.TRUE : null);
	}

	/** Same identity fields, different everything else: this row must equal its source. */
	private static FileEdit twin(FileEdit edit, SplittableRandom random) {
		return new FileEdit(
				edit.root(), edit.overlayPackId(), edit.relativePath(),
				random.nextBoolean() ? randomContent(random) : null,
				edit.after() == null ? null : new Content(edit.after().sha1(), edit.after().size()),
				random.nextBoolean() ? Boolean.TRUE : Boolean.FALSE,
				random.nextBoolean() ? UpdatePlan.PreservationProof.SERVER_LEDGER : null,
				random.nextBoolean() ? Boolean.TRUE : null, random.nextBoolean() ? Boolean.TRUE : null);
	}

	/** One identity field changes, so this row must never equal its source. */
	private static FileEdit mutant(FileEdit edit, SplittableRandom random) {
		return switch (random.nextInt(4)) {
			case 0 -> new FileEdit(
					edit.root() == Root.GAME_DIR ? Root.OVERLAY : Root.GAME_DIR, edit.overlayPackId(),
					edit.relativePath(), null, edit.after(), null, null, null, null);
			case 1 -> new FileEdit(
					edit.root(), edit.overlayPackId() + "-other", edit.relativePath(), null, edit.after(), null, null,
					null, null);
			case 2 -> new FileEdit(
					edit.root(), edit.overlayPackId(), edit.relativePath() + "-other", null, edit.after(), null, null,
					null, null);
			default -> new FileEdit(
					edit.root(), edit.overlayPackId(), edit.relativePath(), null,
					differentContent(edit.after(), random), null, null, null, null);
		};
	}

	private static Content differentContent(Content content, SplittableRandom random) {
		if (content == null) return new Content(randomSha1(random), random.nextInt(4));
		String other = randomSha1(random);
		while (other.equals(content.sha1())) other = randomSha1(random);
		return new Content(other, content.size());
	}

	private static boolean editModel(FileEdit first, FileEdit second) {
		return first.root() == second.root() && first.overlayPackId().equals(second.overlayPackId())
				&& Objects.equals(first.relativePath(), second.relativePath())
				&& Objects.equals(first.after(), second.after());
	}

	private static String randomPath(SplittableRandom random) {
		return "config/row-" + random.nextInt(8) + ".toml";
	}

	private static String randomSha1(SplittableRandom random) {
		char[] hex = new char[40];
		for (int index = 0; index < hex.length; index++) hex[index] = "0123456789abcdef".charAt(random.nextInt(16));
		return new String(hex);
	}

	// ---- byte helpers ----

	private static byte[] utf8(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	private static byte[] concat(byte[] first, byte[]... rest) {
		int length = first.length;
		for (byte[] part : rest) length += part.length;
		byte[] joined = new byte[length];
		System.arraycopy(first, 0, joined, 0, first.length);
		int offset = first.length;
		for (byte[] part : rest) {
			System.arraycopy(part, 0, joined, offset, part.length);
			offset += part.length;
		}
		return joined;
	}

	private static byte[] slice(byte[] bytes, int from, int to) {
		byte[] copy = new byte[to - from];
		System.arraycopy(bytes, from, copy, 0, copy.length);
		return copy;
	}
}
