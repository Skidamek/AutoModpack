package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.ProjectedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** The plan seal: old journals replay without one, a mismatching new journal is set aside, and rc.7 stays unreadable. */
class JournalDigestSealTest {
	private static final String MOD = "mods/sealed.jar";
	private static final byte[] BYTES = "sealed payload".getBytes(StandardCharsets.UTF_8);

	@TempDir
	Path temporaryDirectory;

	@Test
	void anOldSchemaJournalWithoutADigestReplaysAsBefore() throws Exception {
		Fixture fixture = fixture();
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(fixture.storage(), fixture.plan(), fixture.target());
		transaction.schemaVersion = 3;
		transaction.planDigest = null;
		Files.writeString(fixture.storage().transactionFile(), ConfigTools.COMPACT.toJson(transaction) + "\n", StandardCharsets.UTF_8);

		UpdateJournal.Cursor cursor = new UpdateJournal(fixture.storage()).read();
		assertNotNull(cursor, "a schema 3 journal still replays without a seal");
		assertEquals(UpdateTransaction.planDigest(cursor.transaction().plan), cursor.transaction().planDigest, "the upgrade seals the plan it read");
		UpdateCommit.Outcome outcome = UpdateTestFixtures.commits(fixture.storage()).run(new UpdateCommit.Recover(null));
		assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
		assertArrayEquals(BYTES, Files.readAllBytes(fixture.storage().activePath(MOD)));
	}

	@Test
	void aCurrentSchemaJournalWithAWrongDigestIsSetAside() throws Exception {
		Fixture fixture = fixture();
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(fixture.storage(), fixture.plan(), fixture.target());
		new UpdateJournal(fixture.storage()).write(transaction);
		Path journal = fixture.storage().transactionFile();
		String text = Files.readString(journal, StandardCharsets.UTF_8);
		String wrong = text.replaceFirst("\"planDigest\":\"[0-9a-f]{40}\"", "\"planDigest\":\"" + "0".repeat(40) + "\"");
		assertFalse(wrong.equals(text));
		Files.writeString(journal, wrong, StandardCharsets.UTF_8);

		assertNull(new UpdateJournal(fixture.storage()).read(), "a plan that does not answer to its seal is not driven");
		assertFalse(Files.exists(journal));
		try (var siblings = Files.list(journal.getParent())) {
			assertTrue(siblings.anyMatch(path -> path.getFileName().toString().startsWith(journal.getFileName() + ".corrupt-")));
		}
		assertFalse(Files.exists(fixture.storage().activePath(MOD)));
	}

	@Test
	void anRc7InFlightJournalIsSetAsideAsBeforeAndTheNextApplyReplans() throws Exception {
		Fixture fixture = fixture();
		Path journal = fixture.storage().transactionFile();
		try (InputStream fixtureFile = JournalDigestSealTest.class.getResourceAsStream("journals/rc.7-in-flight-update-transaction.json")) {
			assertNotNull(fixtureFile);
			Files.write(journal, fixtureFile.readAllBytes());
		}

		assertNull(new UpdateJournal(fixture.storage()).read(), "the rc.7 document schema is not this build's journal");
		assertFalse(Files.exists(journal));
		try (var siblings = Files.list(journal.getParent())) {
			Path aside = siblings.filter(path -> path.getFileName().toString().startsWith(journal.getFileName() + ".corrupt-")).findFirst().orElseThrow();
			assertTrue(Files.readString(aside).contains("\"schemaVersion\":1"));
		}
		assertInstanceOf(UpdateCommit.Applied.class, UpdateTestFixtures.commit(fixture.storage(), fixture.plan(), fixture.target()));
		assertArrayEquals(BYTES, Files.readAllBytes(fixture.storage().activePath(MOD)));
	}

	private record Fixture(ClientStorage storage, SelectedModpackTarget target, UpdatePlan plan) {}

	private Fixture fixture() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		String hash = UpdateTestFixtures.store(storage, BYTES);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, MOD, "mod", false, hash, BYTES.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, List.of(new Operation(Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, hash, BYTES.length, null)),
				List.of(new ProjectedFile(Root.PROJECTION, MOD, true, hash, BYTES.length)));
		return new Fixture(storage, target, plan);
	}
}
