package pl.skidam.automodpack_core.update;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.UpdateRecovery;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/**
 * The persisted transaction is the planner's own output sealed by a digest and read back through one phase journal.
 * Recovery trusts the persisted file only when paths, CAS objects, delete baselines and the seal all hold.
 */
class TransactionTest {
	private static final String MOD = "mods/a.jar";
	private static final String SEALED_MOD = "mods/sealed.jar";
	private static final String CONFIG = "config/b.toml";
	private static final byte[] SEALED_BYTES = "sealed payload".getBytes(StandardCharsets.UTF_8);
	private static final String TOKEN = "a".repeat(40);

	@TempDir
	Path temporaryDirectory;

	// ---- phase journal ----

	private record Installed(ClientStorage storage, SelectedModpackTarget target, UpdatePlan plan) {}

	private static UpdateCommit.Built built(Installed installed) throws IOException {
		return new UpdateCommit.Built(
				UpdateTestFixtures.createTransaction(installed.storage(), installed.plan(), installed.target()),
				installed.target());
	}

	private Installed install() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		String hash = UpdateTestFixtures.store(storage, SEALED_BYTES);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, SEALED_MOD, "mod", false, hash, SEALED_BYTES.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, SEALED_MOD, OperationType.INSTALL_OBJECT, hash, SEALED_BYTES.length,
								null)),
				List.of(PlanRows.projected(Root.PROJECTION, SEALED_MOD, true, hash, SEALED_BYTES.length)));
		return new Installed(storage, target, plan);
	}

	private static UpdateCommit.Probe crashAt(UpdateCommit.Step step) {
		return new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step reached) {
				if (reached == step) throw new Crash();
			}
		};
	}

	private static final class Crash extends Error {}

	@Test
	void aWholeApplyWritesThePlanOnceAppendsItsPhasesAndRetiresTheJournal() throws Exception {
		Installed installed = install();
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commits(installed.storage())
						.run(new UpdateCommit.Fresh(() -> built(installed), null)));
		assertFalse(Files.exists(installed.storage().transactionFile()));
		assertArrayEquals(SEALED_BYTES, Files.readAllBytes(installed.storage().activePath(SEALED_MOD)));
	}

	@ParameterizedTest
	@EnumSource(UpdateCommit.Step.class)
	void everyPhaseBoundaryReplaysToTheSameState(UpdateCommit.Step step) throws Exception {
		Installed installed = install();
		UpdateCommit crashing = new UpdateCommit(installed.storage(), crashAt(step));
		boolean crashed = false;
		try {
			crashing.run(new UpdateCommit.Fresh(() -> built(installed), null));
		} catch (Crash expected) {
			crashed = true;
		}
		assertTrue(crashed, "the probe must stop this apply at " + step);
		UpdateTransaction.Phase expected = switch (step) {
			case JOURNALED -> UpdateTransaction.Phase.PLANNED;
			case LIVE_APPLIED -> UpdateTransaction.Phase.PREPARING;
			case PROJECTION_CONVERGED, FINALIZED -> UpdateTransaction.Phase.LIVE_APPLIED;
			case COMMITTED -> UpdateTransaction.Phase.COMMITTED;
		};
		Path journal = installed.storage().transactionFile();
		assertEquals(expected, new UpdateJournal(installed.storage()).read().phase());
		assertFalse(document(journal).has("phase"));
		assertEquals(switch (step) {
			case JOURNALED -> 0;
			case LIVE_APPLIED -> 1;
			case PROJECTION_CONVERGED, FINALIZED -> 2;
			case COMMITTED -> 3;
		}, recordCount(journal));
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commits(installed.storage()).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(SEALED_BYTES, Files.readAllBytes(installed.storage().activePath(SEALED_MOD)));
		assertFalse(Files.exists(journal));
	}

	@Test
	void aCommittedJournalIsRetiredByTheNextFreshApplyWithItsRecords() throws Exception {
		Installed installed = install();
		try {
			new UpdateCommit(installed.storage(), crashAt(UpdateCommit.Step.COMMITTED))
					.run(new UpdateCommit.Fresh(() -> built(installed), null));
		} catch (Crash expected) {
			// the tail has not run
		}
		assertEquals(UpdateTransaction.Phase.COMMITTED, new UpdateJournal(installed.storage()).read().phase());
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commits(installed.storage())
						.run(new UpdateCommit.Fresh(() -> built(installed), null)));
		assertFalse(Files.exists(installed.storage().transactionFile()));
	}

	@Test
	void quarantiningAStartedJournalCarriesItsRecordsWithIt() throws Exception {
		Installed installed = install();
		try {
			new UpdateCommit(installed.storage(), crashAt(UpdateCommit.Step.LIVE_APPLIED))
					.run(new UpdateCommit.Fresh(() -> built(installed), null));
		} catch (Crash expected) {
			// a started journal, quarantined by the next review
		}
		Path quarantined = PublicationSweep.retireJournal(installed.storage());
		assertNotNull(quarantined);
		assertFalse(Files.exists(installed.storage().transactionFile()));
		assertEquals(UpdateTransaction.Phase.PREPARING, new UpdateJournal(quarantined).read().phase());
	}

	@Test
	void aReplanRequiredOutcomeAfterAPreparingRecordCannotRetireTheJournal() throws Exception {
		Installed installed = install();
		try {
			new UpdateCommit(installed.storage(), crashAt(UpdateCommit.Step.LIVE_APPLIED))
					.run(new UpdateCommit.Fresh(() -> built(installed), null));
		} catch (Crash expected) {
			// the started journal is what this test recovers
		}
		UpdateTransaction pending = new UpdateJournal(installed.storage()).read().transaction();
		UpdateCommit.ReplanRequired replan = new UpdateCommit.ReplanRequired(pending, null, null, "an input moved");
		assertThrows(
				IllegalStateException.class,
				() -> UpdateRecovery.blockedRecovery(installed.storage(), pending, replan, () -> replan));
		assertTrue(Files.exists(installed.storage().transactionFile()));
		assertEquals(UpdateTransaction.Phase.PREPARING, new UpdateJournal(installed.storage()).read().phase());
	}

	@Test
	void aTornPartialRecordIsIgnored() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.LIVE_APPLIED);
		fixture.appendRaw("{\"schemaVersion\":1,\"transac");
		assertEquals(UpdateTransaction.Phase.PREPARING, fixture.cursor().phase());
		assertStillRecovers(fixture);
	}

	@Test
	void aTornRecordWithAPartialUtf8SequenceIsIgnored() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.LIVE_APPLIED);
		byte[] fragment = ("\n{\"schemaVersion\":1,\"transactionId\":\"" + fixture.transactionId()
				+ "\",\"phase\":\"LIVE_APPLIED\",\"pad\":\"").getBytes(StandardCharsets.UTF_8);
		byte[] truncatedEuro = {(byte) 0xE2, (byte) 0x82};
		fixture.appendBytes(fragment, truncatedEuro);
		assertEquals(UpdateTransaction.Phase.PREPARING, fixture.cursor().phase());
		assertStillRecovers(fixture);
	}

	@Test
	void aCompleteRecordWithoutItsTrailingNewlineIsReadAndItsNewlineRestored() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.LIVE_APPLIED);
		fixture.appendRaw(
				"\n{\"schemaVersion\":1,\"transactionId\":\"" + fixture.transactionId()
						+ "\",\"phase\":\"LIVE_APPLIED\"}");
		assertEquals(UpdateTransaction.Phase.LIVE_APPLIED, fixture.cursor().phase());
		assertTrue(Files.readString(fixture.journal(), StandardCharsets.UTF_8).endsWith("\n"));
		assertStillRecovers(fixture);
	}

	@Test
	void aTerminatedGarbageLineSetsTheJournalAside() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.PROJECTION_CONVERGED);
		fixture.appendRaw("\n{\"schemaVersion\":1\n");
		assertNull(fixture.cursor());
		assertSetAside(fixture.journal());
	}

	@Test
	void anUnknownPhaseNameSetsTheJournalAsideInsteadOfReadingAnEarlierPhase() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.PROJECTION_CONVERGED);
		fixture.appendRaw(
				"\n{\"schemaVersion\":1,\"transactionId\":\"" + fixture.transactionId() + "\",\"phase\":\"EXPLODED\"}");
		assertNull(fixture.cursor());
		assertSetAside(fixture.journal());
	}

	@Test
	void aRecordOfAnotherTransactionSetsTheJournalAside() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.PROJECTION_CONVERGED);
		fixture.appendRaw(
				"\n{\"schemaVersion\":1,\"transactionId\":\"00000000-0000-0000-0000-000000000000\",\"phase\":\"COMMITTED\"}\n");
		assertNull(fixture.cursor());
		assertSetAside(fixture.journal());
	}

	@Test
	void aRecordWithAnUnknownRecordSchemaSetsTheJournalAside() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.PROJECTION_CONVERGED);
		fixture.appendRaw(
				"\n{\"schemaVersion\":9,\"transactionId\":\"" + fixture.transactionId()
						+ "\",\"phase\":\"COMMITTED\"}\n");
		assertNull(fixture.cursor());
		assertSetAside(fixture.journal());
	}

	@Test
	void aDocumentWithoutRecordsReadsAsThePlannedPhase() throws Exception {
		Installed installed = install();
		new UpdateJournal(installed.storage())
				.write(UpdateTestFixtures.createTransaction(installed.storage(), installed.plan(), installed.target()));
		UpdateJournal.Cursor cursor = new UpdateJournal(installed.storage()).read();
		assertNotNull(cursor);
		assertEquals(UpdateTransaction.Phase.PLANNED, cursor.phase());
		assertFalse(cursor.started());
		assertFalse(cursor.published());
	}

	@Test
	void aSchemaOneJournalIsSetAsideAndTheNextApplyReplansInsteadOfMisreadingIt() throws Exception {
		Installed installed = install();
		UpdateTransaction transaction = UpdateTestFixtures
				.createTransaction(installed.storage(), installed.plan(), installed.target());
		transaction.schemaVersion = 1;
		new UpdateJournal(installed.storage()).write(transaction);
		assertNull(new UpdateJournal(installed.storage()).read());
		assertSetAside(installed.storage().transactionFile());
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commit(installed.storage(), installed.plan(), installed.target()));
		assertArrayEquals(SEALED_BYTES, Files.readAllBytes(installed.storage().activePath(SEALED_MOD)));
	}

	@Test
	void aSchemaFourJournalFromTheRowModelIsSetAsideAndTheNextApplyReplans() throws Exception {
		Installed installed = install();
		Path journal = installed.storage().transactionFile();
		String plan = "{\"modpackId\":\"packaa1\",\"contentToken\":\"" + TOKEN + "\",\"policySha1\":\"" + TOKEN
				+ "\",\"ledgerDigest\":\"" + TOKEN + "\","
				+ "\"operations\":[{\"root\":\"PROJECTION\",\"relativePath\":\"mods/sealed.jar\",\"operation\":\"INSTALL_OBJECT\",\"expectedObjectHash\":\""
				+ TOKEN + "\",\"expectedSize\":1}],"
				+ "\"projectedFinalState\":[{\"root\":\"PROJECTION\",\"relativePath\":\"mods/sealed.jar\",\"present\":true,\"expectedHash\":\""
				+ TOKEN + "\",\"expectedSize\":1}],"
				+ "\"restartReasons\":[\"SELECTED_MODPACK\"],\"preservations\":[],\"baselineCaptures\":[],\"conflicts\":[],\"generatedCopies\":[],"
				+ "\"plannedClientConfig\":null,\"consequences\":{\"changes\":[],\"effects\":[]}}";
		Files.writeString(
				journal,
				"{\"schemaVersion\":4,\"transactionId\":\"t1\",\"purpose\":\"MODPACK_UPDATE\",\"phase\":\"PLANNED\",\"planDigest\":\""
						+ TOKEN + "\",\"plan\":" + plan + "}");
		assertNull(new UpdateJournal(installed.storage()).read());
		assertSetAside(journal);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commit(installed.storage(), installed.plan(), installed.target()));
	}

	@Test
	void anObserverReadsTheSamePhasesButNeverSetsACorruptJournalAside() throws Exception {
		Fixture fixture = Fixture.crashedAt(install(), UpdateCommit.Step.COMMITTED);
		assertEquals(UpdateTransaction.Phase.COMMITTED, new UpdateJournal(fixture.storage()).observe().phase());
		Files.writeString(fixture.journal(), "{not json", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> new UpdateJournal(fixture.storage()).observe());
		assertTrue(Files.exists(fixture.journal()));
	}

	@Test
	void corruptTransactionIsSetAsideAndStartupSeesNoTransaction() throws Exception {
		Path file = temporaryDirectory.resolve("update-transaction.json");
		Files.writeString(
				file, "{\"schemaVersion\":" + UpdateTransaction.CURRENT_SCHEMA_VERSION
						+ ",\"plan\":{\"restartReasons\":[\"GONE_REASON\"]}}");
		assertNull(new UpdateJournal(file).read());
		assertTrue(Files.notExists(file));
		try (var leftovers = Files.list(temporaryDirectory)) {
			List<Path> aside = leftovers
					.filter(path -> path.getFileName().toString().startsWith("update-transaction.json.corrupt-"))
					.toList();
			assertEquals(1, aside.size());
			assertTrue(Files.readString(aside.get(0)).contains("GONE_REASON"));
		}
		assertNull(new UpdateJournal(file).read());
	}

	@Test
	void emptyPlanObjectIsSetAsideAndStartupSeesNoTransaction() throws Exception {
		Path file = temporaryDirectory.resolve("update-transaction.json");
		Files.writeString(
				file, "{\"schemaVersion\":" + UpdateTransaction.CURRENT_SCHEMA_VERSION
						+ ",\"purpose\":\"MODPACK_UPDATE\",\"phase\":\"PLANNED\",\"plan\":{}}");
		assertNull(new UpdateJournal(file).read());
		assertTrue(Files.notExists(file));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(
					1,
					leftovers.filter(
							path -> path.getFileName().toString().startsWith("update-transaction.json.corrupt-"))
							.toList()
							.size());
		}
	}

	@Test
	void incompleteTransactionIsSetAsideAndStartupSeesNoTransaction() throws Exception {
		Path file = temporaryDirectory.resolve("update-transaction.json");
		Files.writeString(
				file, "{\"schemaVersion\":" + UpdateTransaction.CURRENT_SCHEMA_VERSION
						+ ",\"purpose\":\"MODPACK_UPDATE\",\"phase\":\"PLANNED\"}");
		assertNull(new UpdateJournal(file).read());
		assertTrue(Files.notExists(file));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(
					1,
					leftovers.filter(
							path -> path.getFileName().toString().startsWith("update-transaction.json.corrupt-"))
							.toList()
							.size());
		}
	}

	@Test
	void aTransactionFromAnotherSchemaGenerationIsSetAsideAndStartupSeesNoTransaction() throws Exception {
		Path file = temporaryDirectory.resolve("update-transaction.json");
		Files.writeString(
				file,
				"{\"schemaVersion\":" + (UpdateTransaction.CURRENT_SCHEMA_VERSION + 1)
						+ ",\"transactionId\":\"t1\",\"purpose\":\"MODPACK_UPDATE\",\"phase\":\"PLANNED\",\"targetPlatform\":\"linux\","
						+ "\"plan\":{\"modpackId\":\"packaa1\",\"contentToken\":\"" + TOKEN + "\",\"policySha1\":\""
						+ TOKEN + "\",\"ledgerDigest\":\"" + TOKEN + "\","
						+ "\"operations\":[],\"projectedFinalState\":[],\"restartReasons\":[\"SELECTED_MODPACK\"],\"preservations\":[],\"baselineCaptures\":[],\"conflicts\":[],\"generatedCopies\":[],"
						+ "\"plannedClientConfig\":null,\"consequences\":{\"changes\":[],\"effects\":[]}}}");
		assertNull(new UpdateJournal(file).read());
		assertTrue(Files.notExists(file));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(
					1,
					leftovers.filter(
							path -> path.getFileName().toString().startsWith("update-transaction.json.corrupt-"))
							.toList()
							.size());
		}
	}

	@Test
	void validTransactionStillLoads() throws Exception {
		Path file = temporaryDirectory.resolve("update-transaction.json");
		String plan = "{\"modpackId\":\"packaa1\",\"contentToken\":\"" + TOKEN + "\",\"policySha1\":\"" + TOKEN
				+ "\",\"ledgerDigest\":\"" + TOKEN + "\","
				+ "\"files\":[],\"restartReasons\":[\"SELECTED_MODPACK\"],\"conflicts\":[],"
				+ "\"plannedClientConfig\":null,\"consequences\":{\"changes\":[],\"effects\":[]}}";
		String digest = UpdateTransaction.planDigest(ConfigTools.COMPACT.fromJson(plan, UpdatePlan.class));
		Files.writeString(
				file,
				"{\"schemaVersion\":" + UpdateTransaction.CURRENT_SCHEMA_VERSION
						+ ",\"transactionId\":\"t1\",\"purpose\":\"MODPACK_UPDATE\",\"phase\":\"PLANNED\",\"targetPlatform\":\"linux\","
						+ "\"planDigest\":\"" + digest + "\",\"plan\":" + plan + "}");
		UpdateJournal.Cursor cursor = new UpdateJournal(file).read();
		assertNotNull(cursor);
		assertEquals(UpdateTransaction.Purpose.MODPACK_UPDATE, cursor.transaction().purpose);
		assertEquals(Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), cursor.transaction().plan().restartReasons());
		assertTrue(Files.exists(file));
	}

	private record Fixture(ClientStorage storage, String transactionId) {
		static Fixture crashedAt(Installed installed, UpdateCommit.Step step) throws Exception {
			UpdateCommit crashing = new UpdateCommit(installed.storage(), crashAt(step));
			try {
				crashing.run(new UpdateCommit.Fresh(() -> built(installed), null));
			} catch (Crash expected) {
				// the boundary is now durable
			}
			return new Fixture(
					installed.storage(), new UpdateJournal(installed.storage()).read().transaction().transactionId);
		}

		Path journal() {
			return storage.transactionFile();
		}

		UpdateJournal.Cursor cursor() throws IOException {
			return new UpdateJournal(storage).read();
		}

		void appendRaw(String text) throws Exception {
			Files.write(journal(), text.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
		}

		void appendBytes(byte[]... chunks) throws Exception {
			try (var channel = Files.newOutputStream(journal(), StandardOpenOption.APPEND)) {
				for (byte[] chunk : chunks) channel.write(chunk);
			}
		}
	}

	private void assertStillRecovers(Fixture fixture) throws Exception {
		assertInstanceOf(
				UpdateCommit.Applied.class,
				UpdateTestFixtures.commits(fixture.storage()).run(new UpdateCommit.Recover(null)));
		assertFalse(Files.exists(fixture.journal()));
	}

	private static void assertSetAside(Path journal) throws Exception {
		assertFalse(Files.exists(journal));
		try (var siblings = Files.list(journal.getParent())) {
			assertTrue(
					siblings.anyMatch(
							path -> path.getFileName().toString().startsWith(journal.getFileName() + ".corrupt-")));
		}
	}

	private static JsonObject document(Path journal) throws Exception {
		return JsonParser.parseString(Files.readString(journal, StandardCharsets.UTF_8).split("\n", 2)[0])
				.getAsJsonObject();
	}

	private static int recordCount(Path journal) throws Exception {
		String[] lines = Files.readString(journal, StandardCharsets.UTF_8).split("\n", -1);
		int count = 0;
		for (int index = 1; index < lines.length - 1; index++) {
			if (!lines[index].isBlank()) count++;
		}
		return count;
	}

	// ---- plan seal ----

	@Test
	void aCurrentSchemaJournalWithAWrongDigestIsSetAside() throws Exception {
		SealFixture fixture = sealFixture();
		new UpdateJournal(fixture.storage)
				.write(UpdateTestFixtures.createTransaction(fixture.storage, fixture.plan, fixture.target));
		Path journal = fixture.storage.transactionFile();
		String text = Files.readString(journal, StandardCharsets.UTF_8);
		String wrong = text
				.replaceFirst("\"planDigest\":\"[0-9a-f]{40}\"", "\"planDigest\":\"" + "0".repeat(40) + "\"");
		assertFalse(wrong.equals(text));
		Files.writeString(journal, wrong, StandardCharsets.UTF_8);
		assertNull(new UpdateJournal(fixture.storage).read());
		assertFalse(Files.exists(journal));
		try (var siblings = Files.list(journal.getParent())) {
			assertTrue(
					siblings.anyMatch(
							path -> path.getFileName().toString().startsWith(journal.getFileName() + ".corrupt-")));
		}
		assertFalse(Files.exists(fixture.storage.activePath(SEALED_MOD)));
	}

	@Test
	void anRc7InFlightJournalDoesNotBlockAFreshApply() throws Exception {
		SealFixture fixture = sealFixture();
		Path journal = fixture.storage.transactionFile();
		try (InputStream fixtureFile = TransactionTest.class
				.getResourceAsStream("journals/rc.7-in-flight-update-transaction.json")) {
			assertNotNull(fixtureFile);
			Files.write(journal, fixtureFile.readAllBytes());
		}
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commit(fixture.storage, fixture.plan, fixture.target));
		assertArrayEquals(SEALED_BYTES, Files.readAllBytes(fixture.storage.activePath(SEALED_MOD)));
		try (var siblings = Files.list(journal.getParent())) {
			Path aside = siblings
					.filter(path -> path.getFileName().toString().startsWith(journal.getFileName() + ".corrupt-"))
					.findFirst()
					.orElseThrow();
			assertTrue(Files.readString(aside).contains("\"schemaVersion\":1"));
		}
	}

	@Test
	void anRc7InFlightJournalIsSetAsideAsBeforeAndTheNextApplyReplans() throws Exception {
		SealFixture fixture = sealFixture();
		Path journal = fixture.storage.transactionFile();
		try (InputStream fixtureFile = TransactionTest.class
				.getResourceAsStream("journals/rc.7-in-flight-update-transaction.json")) {
			assertNotNull(fixtureFile);
			Files.write(journal, fixtureFile.readAllBytes());
		}
		assertNull(new UpdateJournal(fixture.storage).read());
		assertFalse(Files.exists(journal));
		try (var siblings = Files.list(journal.getParent())) {
			Path aside = siblings
					.filter(path -> path.getFileName().toString().startsWith(journal.getFileName() + ".corrupt-"))
					.findFirst()
					.orElseThrow();
			assertTrue(Files.readString(aside).contains("\"schemaVersion\":1"));
		}
		assertInstanceOf(
				UpdateCommit.Applied.class, UpdateTestFixtures.commit(fixture.storage, fixture.plan, fixture.target));
		assertArrayEquals(SEALED_BYTES, Files.readAllBytes(fixture.storage.activePath(SEALED_MOD)));
	}

	private record SealFixture(ClientStorage storage, SelectedModpackTarget target, UpdatePlan plan) {}

	private SealFixture sealFixture() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		String hash = UpdateTestFixtures.store(storage, SEALED_BYTES);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, SEALED_MOD, "mod", false, hash, SEALED_BYTES.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, SEALED_MOD, OperationType.INSTALL_OBJECT, hash, SEALED_BYTES.length,
								null)),
				List.of(PlanRows.projected(Root.PROJECTION, SEALED_MOD, true, hash, SEALED_BYTES.length)));
		return new SealFixture(storage, target, plan);
	}

	// ---- validator mutations ----

	private record MutationFixture(
			ClientStorage storage,
			SelectedModpackTarget target,
			UpdatePlan plan,
			String modHash,
			String modContent,
			String configContent) {
		UpdateTransaction transaction() throws IOException {
			return UpdateTestFixtures.createTransaction(storage, plan, target);
		}

		UpdatePlan planWithOperation(FileEdit operation) {
			return UpdateTestFixtures.plan(
					plan.modpackId(), plan.packTarget(), List.of(operation), plan.files(), plan.restartReasons(),
					PlanRows.preservations(plan), PlanRows.baselineCaptures(plan), plan.conflicts(),
					plan.generatedCopies(), plan.consequences());
		}
	}

	@Test
	void aMutatedPolicyRecordCannotChangeWhatApplyWrites() throws Exception {
		MutationFixture fixture = mutationFixture();
		UpdateTransaction transaction = fixture.transaction();
		UpdatePlan plan = fixture.plan;
		transaction.plan = UpdateTestFixtures.plan(
				plan.modpackId(), plan.packTarget(), plan.operations(), plan.files(), plan.restartReasons(), List.of(),
				List.of(), List.of(), plan.generatedCopies(), plan.consequences());
		new UpdateJournal(fixture.storage).write(transaction);
		UpdateCommit.Outcome outcome = UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null));
		assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
		assertEquals(fixture.modContent, Files.readString(fixture.storage.activePath(MOD), StandardCharsets.UTF_8));
		assertEquals(
				fixture.configContent, Files.readString(fixture.storage.activePath(CONFIG), StandardCharsets.UTF_8));
		assertEquals(fixture.configContent, Files.readString(fixture.storage.gamePath(CONFIG), StandardCharsets.UTF_8));
		assertFalse(Files.exists(fixture.storage.transactionFile()));
	}

	@Test
	void anOperationPathThatEscapesConfinementIsStillRefused() throws Exception {
		MutationFixture fixture = mutationFixture();
		UpdatePlan mutated = fixture.planWithOperation(
				PlanRows.operation(
						Root.PROJECTION, "../escape.jar", OperationType.INSTALL_OBJECT, fixture.modHash,
						fixture.modContent.length(), null));
		new UpdateJournal(fixture.storage)
				.write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));
		assertThrows(
				IOException.class,
				() -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));
		assertFalse(Files.exists(fixture.storage.gameDirectory().getParent().resolve("escape.jar")));
		assertTrue(Files.exists(fixture.storage.transactionFile()));
	}

	@Test
	void anInstallWhoseCasObjectIsMissingIsStillRefused() throws Exception {
		MutationFixture fixture = mutationFixture();
		UpdatePlan mutated = fixture.planWithOperation(
				PlanRows.operation(
						Root.PROJECTION, "mods/missing.jar", OperationType.INSTALL_OBJECT, "0".repeat(40), 1, null));
		new UpdateJournal(fixture.storage)
				.write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));
		IOException refused = assertThrows(
				IOException.class,
				() -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));
		assertTrue(
				refused.getMessage().contains("CAS object")
						|| refused.getMessage().contains("Invalid update transaction"),
				refused.getMessage());
		assertFalse(Files.exists(fixture.storage.activePath("mods/missing.jar")));
	}

	@Test
	void aPhysicalDeleteWithoutItsBaselineIsStillRefused() throws Exception {
		MutationFixture fixture = mutationFixture();
		UpdatePlan plan = fixture.plan;
		List<FileEdit> withoutConfig = new ArrayList<>(
				plan.files().stream().filter(row -> row.root() != Root.GAME_DIR).toList());
		withoutConfig.add(PlanRows.projected(Root.GAME_DIR, CONFIG, false, null, -1));
		withoutConfig.sort(
				Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		UpdatePlan mutated = UpdateTestFixtures.plan(
				plan.modpackId(), plan.packTarget(),
				List.of(PlanRows.operation(Root.GAME_DIR, CONFIG, OperationType.DELETE, null, -1, null)), withoutConfig,
				plan.restartReasons(), PlanRows.preservations(plan), PlanRows.baselineCaptures(plan), plan.conflicts(),
				plan.generatedCopies(), plan.consequences());
		new UpdateJournal(fixture.storage)
				.write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));
		IOException refused = assertThrows(
				IOException.class,
				() -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));
		assertTrue(refused.getMessage().contains("Delete operation has no baseline"), refused.getMessage());
		assertTrue(Files.exists(fixture.storage.transactionFile()));
	}

	private MutationFixture mutationFixture() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		String modContent = "mod-bytes";
		String configContent = "a = 1\n";
		String modHash = UpdateTestFixtures.store(storage, modContent.getBytes(StandardCharsets.UTF_8));
		String configHash = UpdateTestFixtures.store(storage, configContent.getBytes(StandardCharsets.UTF_8));
		SelectedModpackTarget target = mutationTarget(
				storage, modHash, modContent.length(), configHash, configContent.length());
		List<FileEdit> operations = List
				.of(
						PlanRows.operation(
								Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, modHash, modContent.length(), null),
						PlanRows.operation(
								Root.PROJECTION, CONFIG, OperationType.INSTALL_OBJECT, configHash,
								configContent.length(), null),
						PlanRows.operation(
								Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, configHash, configContent.length(),
								null))
				.stream()
				.sorted(FileEdit.ORDER)
				.toList();
		List<FileEdit> finalState = List
				.of(
						PlanRows.projected(Root.PROJECTION, MOD, true, modHash, modContent.length()),
						PlanRows.projected(Root.PROJECTION, CONFIG, true, configHash, configContent.length()),
						PlanRows.projected(Root.GAME_DIR, CONFIG, true, configHash, configContent.length()))
				.stream()
				.sorted(
						Comparator.comparing((FileEdit row) -> row.root().ordinal())
								.thenComparing(FileEdit::relativePath))
				.toList();
		return new MutationFixture(
				storage, target, UpdateTestFixtures.plan(target, operations, finalState), modHash, modContent,
				configContent);
	}

	private static SelectedModpackTarget mutationTarget(
			ClientStorage storage,
			String modHash,
			long modSize,
			String configHash,
			long configSize) throws IOException {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(
				MOD,
				new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(modSize), false, modHash, "0"),
				CONFIG, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(configSize), false, configHash, "0"));
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = TestPacks.document(manifest);
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	// ---- validator confinement ----

	private record ConfinementFixture(
			ClientStorage storage,
			SelectedModpackTarget target,
			UpdateTransaction transaction) {
		void validate() throws IOException {
			try (FileCache cache = new FileCache(storage.fileCacheFile())) {
				UpdateTransactionValidator validator = new UpdateTransactionValidator(storage);
				UpdateJournal.Cursor cursor = new UpdateJournal.Cursor(transaction, UpdateTransaction.Phase.PLANNED);
				validator.validate(transaction, validator.mutableInputDrift(transaction, cursor, cache), cache, null);
			}
		}
	}

	@Test
	void linkedDirectoryPrefixIsRefusedBeforeAnyOperation() throws Exception {
		ConfinementFixture fixture = confinementFixture();
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("a.toml"), "outside");
		Path linked = fixture.storage.gameDirectory().resolve("config");
		Files.createSymbolicLink(linked, outside);
		IOException refused = assertThrows(IOException.class, fixture::validate);
		assertEquals("Transaction target contains a symbolic link: " + linked, refused.getMessage());
	}

	@Test
	void leafSymlinkIsRefusedBeforeAnyOperation() throws Exception {
		ConfinementFixture fixture = confinementFixture();
		Path config = Files.createDirectories(fixture.storage.gameDirectory().resolve("config"));
		Path elsewhere = Files.writeString(temporaryDirectory.resolve("elsewhere.toml"), "elsewhere");
		Path leaf = config.resolve("a.toml");
		Files.createSymbolicLink(leaf, elsewhere);
		IOException refused = assertThrows(IOException.class, fixture::validate);
		assertEquals("Transaction target contains a symbolic link: " + leaf, refused.getMessage());
	}

	@Test
	void aRelocatedGameDirectoryIsCanonicalizedAndItsInnerJunctionStillRefused() throws Exception {
		Assumptions.assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"junctions are a Windows reparse-point feature");
		Path real = Files.createDirectories(temporaryDirectory.resolve("real-game"));
		Path linked = temporaryDirectory.resolve("linked-game");
		assertEquals(0, mklinkJunction(linked, real));
		ClientStorage storage = TestDataRoot.open(linked, temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		assertEquals(linked.toRealPath(), storage.gameDirectory());
		assertDoesNotThrow(confinementFixture(storage)::validate);
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("a.toml"), "outside");
		assertEquals(0, mklinkJunction(real.resolve("config"), outside));
		IOException refused = assertThrows(IOException.class, confinementFixture(storage)::validate);
		assertEquals(
				"Transaction target contains a symbolic link: " + storage.gameDirectory().resolve("config"),
				refused.getMessage());
	}

	@Test
	void canonicalPathsAreReturnedUnchanged() throws IOException {
		for (String path : List.of(
				"mods/a.jar", "config/x.toml", ".hidden", "dir.with.dots/file-1_2.jar", "Mods/UPPER.JAR", "a",
				"a/b/c/d.txt")) {
			assertEquals(path, UpdateTransactionValidator.normalizeOperationPath(path));
		}
	}

	@Test
	void backslashSeparatedPathsStillNormalize() throws IOException {
		assertEquals("mods/a.jar", UpdateTransactionValidator.normalizeOperationPath("mods\\a.jar"));
		assertEquals("a/b", UpdateTransactionValidator.normalizeOperationPath("a\\b"));
	}

	@Test
	void nonCanonicalPathsAreRefused() {
		for (String path : List.of("mods//a.jar", "mods/./a.jar", "mods/../a.jar", "mods/", ".")) {
			assertRefused("Path is not normalized: " + path, path);
		}
	}

	@Test
	void absoluteAndDrivePathsAreRefusedAsRelative() {
		for (String path : List.of("/mods/a.jar", "\\mods\\a.jar", "C:/mods/a.jar", "c:\\mods\\a.jar")) {
			assertRefused("Operation path must be relative", path);
		}
	}

	@Test
	void unsafePathsAreRefused() {
		for (String path : List.of("..", "", "C:relative", "a\0b")) assertRefused("Unsafe operation path", path);
	}

	private static void assertRefused(String expectedPrefix, String path) {
		IOException refused = assertThrows(
				IOException.class, () -> UpdateTransactionValidator.normalizeOperationPath(path));
		assertTrue(refused.getMessage().startsWith(expectedPrefix), path + " -> " + refused.getMessage());
	}

	private ConfinementFixture confinementFixture() throws Exception {
		return confinementFixture(UpdateTestFixtures.storage(temporaryDirectory));
	}

	private ConfinementFixture confinementFixture(ClientStorage storage) throws Exception {
		byte[] content = "a".getBytes(UTF_8);
		String hash = UpdateTestFixtures.store(storage, content);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/a.toml", "config", false, hash, content.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.GAME_DIR, "config/a.toml", OperationType.INSTALL_OBJECT, hash, content.length,
								null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, "config/a.toml", true, hash, content.length),
						PlanRows.projected(Root.GAME_DIR, "config/a.toml", true, hash, content.length)));
		return new ConfinementFixture(storage, target, UpdateTestFixtures.createTransaction(storage, plan, target));
	}

	private static int mklinkJunction(Path link, Path target) throws Exception {
		Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
				.redirectErrorStream(true)
				.start();
		process.getInputStream().readAllBytes();
		return process.waitFor();
	}

	// ---- plan outcome identity ----

	@Test
	void equivalentPlansHaveAStableOrderIndependentOutcome() {
		UpdatePlan first = outcomePlan(
				List.of(
						outcomeOperation("mods/a.jar", "1".repeat(40)),
						outcomeOperation("config/a.json", "2".repeat(40))));
		UpdatePlan reordered = outcomePlan(
				List.of(
						outcomeOperation("config/a.json", "2".repeat(40)),
						outcomeOperation("mods/a.jar", "1".repeat(40))));
		assertTrue(first.sameOutcome(reordered));
	}

	@Test
	void anAppliedPrefixOfTheSameOutcomeStaysCompatible() {
		UpdatePlan reviewed = outcomePlan(
				List.of(
						outcomeOperation("mods/a.jar", "1".repeat(40)),
						outcomeOperation("config/a.json", "2".repeat(40))),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, "1".repeat(40), 1),
						PlanRows.projected(Root.PROJECTION, "config/a.json", true, "2".repeat(40), 1)),
				ChangeSet.of(
						List.of(
								new ChangeSet.Change(
										"mods/a.jar", ChangeSet.Kind.ADDED,
										List.of(
												new ChangeSet.Occurrence(
														"PROJECTION", "mods/a.jar", 1, null, null, "1".repeat(40),
														"mod", List.of(), List.of()))))));
		UpdatePlan replanned = outcomePlan(
				List.of(outcomeOperation("mods/a.jar", "1".repeat(40))),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, "1".repeat(40), 1),
						PlanRows.projected(Root.PROJECTION, "config/a.json", true, "2".repeat(40), 1)),
				ChangeSet.empty());
		assertTrue(reviewed.sameOutcome(replanned));
	}

	@Test
	void alreadyAppliedDeletesAreNotAChangedOutcome() {
		UpdatePlan reviewed = outcomePlan(
				List.of(outcomeOperation("mods/keep.jar", "1".repeat(40))),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, "1".repeat(40), 1),
						PlanRows.projected(Root.PROJECTION, "mods/gone.jar", false, null, -1)));
		UpdatePlan rebuilt = outcomePlan(
				List.of(), List.of(PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, "1".repeat(40), 1)));
		assertTrue(reviewed.sameOutcome(rebuilt));
	}

	@Test
	void generatedCopiesArePartOfTheApprovedOutcome() {
		UpdatePlan.NestedCopy first = new UpdatePlan.NestedCopy("mods/b.jar", "2".repeat(40), 2);
		UpdatePlan.NestedCopy second = new UpdatePlan.NestedCopy("mods/a.jar", "1".repeat(40), 1);
		UpdatePlan approved = outcomePlan(List.of(), List.of(), ChangeSet.empty(), List.of(first, second));
		UpdatePlan reordered = outcomePlan(
				List.of(), List.of(), ChangeSet.empty(),
				List.of(new UpdatePlan.NestedCopy("mods/a.jar", "1".repeat(40), 1), first));
		assertTrue(approved.sameOutcome(reordered));
		UpdatePlan drifted = outcomePlan(
				List.of(), List.of(), ChangeSet.empty(),
				List.of(new UpdatePlan.NestedCopy("mods/c.jar", "1".repeat(40), 1)));
		assertFalse(approved.sameOutcome(drifted));
	}

	@Test
	void aDriftedProjectedFinalStateIsNotTheSameOutcome() {
		UpdatePlan reviewed = outcomePlan(
				List.of(outcomeOperation("mods/a.jar", "1".repeat(40))),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, "1".repeat(40), 1)));
		UpdatePlan drifted = outcomePlan(
				List.of(outcomeOperation("mods/a.jar", "2".repeat(40))),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, "2".repeat(40), 1)));
		assertFalse(reviewed.sameOutcome(drifted));
	}

	@Test
	void untouchedGameDirEditableChangesDoNotInvalidateSameOutcome() {
		FileEdit noWorkFirst = new FileEdit(
				Root.GAME_DIR, "config/options.txt", new UpdatePlan.Content("1".repeat(40), 5),
				new UpdatePlan.Content("1".repeat(40), 5), Boolean.TRUE, null, null, null);
		FileEdit noWorkSecond = new FileEdit(
				Root.GAME_DIR, "config/options.txt", new UpdatePlan.Content("2".repeat(40), 6),
				new UpdatePlan.Content("2".repeat(40), 6), Boolean.TRUE, null, null, null);
		UpdatePlan reviewed = outcomePlan(
				List.of(outcomeOperation("mods/a.jar", "3".repeat(40))),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, "3".repeat(40), 1), noWorkFirst));
		UpdatePlan replanned = outcomePlan(
				List.of(outcomeOperation("mods/a.jar", "3".repeat(40))),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, "3".repeat(40), 1), noWorkSecond));
		assertTrue(reviewed.sameOutcome(replanned));

		// When the reviewed plan actually writes that game-dir file, changing its destination still fails sameOutcome.
		FileEdit writtenFirst = new FileEdit(
				Root.GAME_DIR, "config/options.txt", new UpdatePlan.Content("1".repeat(40), 5),
				new UpdatePlan.Content("4".repeat(40), 7), Boolean.TRUE, null, null, null);
		UpdatePlan reviewedWrite = outcomePlan(
				List.of(writtenFirst),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, "3".repeat(40), 1), writtenFirst));
		assertFalse(reviewedWrite.sameOutcome(replanned));
	}

	private static UpdatePlan outcomePlan(List<FileEdit> operations) {
		return outcomePlan(operations, List.of(), ChangeSet.empty(), List.of());
	}

	private static UpdatePlan outcomePlan(List<FileEdit> operations, List<FileEdit> projected) {
		return outcomePlan(operations, projected, ChangeSet.empty(), List.of());
	}

	private static UpdatePlan outcomePlan(List<FileEdit> operations, List<FileEdit> projected, ChangeSet consequences) {
		return outcomePlan(operations, projected, consequences, List.of());
	}

	private static UpdatePlan outcomePlan(
			List<FileEdit> operations,
			List<FileEdit> projected,
			ChangeSet consequences,
			List<UpdatePlan.NestedCopy> generatedCopies) {
		return UpdateTestFixtures.plan(
				"packaa1", new PackTarget("packaa1", "a".repeat(40), "b".repeat(40), "c".repeat(40)), operations,
				projected, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(), List.of(), List.of(),
				generatedCopies, consequences);
	}

	private static FileEdit outcomeOperation(String path, String objectHash) {
		return PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, objectHash, 1, null);
	}
}
