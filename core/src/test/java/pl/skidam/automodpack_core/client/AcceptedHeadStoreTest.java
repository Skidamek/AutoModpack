package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.update.ClientStorage;

class AcceptedHeadStoreTest {

	@TempDir
	Path tempDir;

	@Test
	void refusesLowerJournalHeadAndDroppedSha512ThenReArmsOnNewerPack() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("client"));
		String signer = "aa".repeat(32);
		InetSocketAddress origin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		String key = AcceptedHeadStore.keyOf(signer, origin, "abc1234");

		GenerationJsons.HeadDocumentFields v5 = head(5, true);
		AcceptedHeadStore.check(storage, key, v5, true);
		AcceptedHeadStore.recordNormal(storage, key, v5);
		assertTrue(Files.isRegularFile(storage.acceptedHeadsFile()));

		// Normal revert publishes a higher journalHead -> never asks.
		GenerationJsons.HeadDocumentFields v6 = head(6, true);
		AcceptedHeadStore.check(storage, key, v6, true);
		AcceptedHeadStore.recordNormal(storage, key, v6);

		// Lower journalHead -> refused.
		GenerationJsons.HeadDocumentFields v4 = head(4, true);
		HeadMovedBackwardsException lower = assertThrows(
				HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, v4, true));
		assertEquals(6, lower.previousJournalHead());
		assertEquals(4, lower.newJournalHead());
		assertFalse(lower.lostSha512());

		// Dropped sha512 map at equal or higher journalHead -> refused.
		GenerationJsons.HeadDocumentFields v6Unsigned = head(6, false);
		HeadMovedBackwardsException dropped = assertThrows(
				HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, v6Unsigned, true));
		assertTrue(dropped.lostSha512());

		// Accept v4 once -> becomes the new high-water mark: v4 passes, v3 is still refused.
		AcceptedHeadStore.recordAcceptedBackwards(storage, key, 4, true, false);
		AcceptedHeadStore.check(storage, key, v4, true);
		assertThrows(
				HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, head(3, true), true));

		// A backup restore followed by newer publishes stays quiet and re-arms on the next regression.
		GenerationJsons.HeadDocumentFields v5AfterRestore = head(5, true);
		AcceptedHeadStore.check(storage, key, v5AfterRestore, true);
		AcceptedHeadStore.recordNormal(storage, key, v5AfterRestore);
		assertThrows(HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, v4, true));

		// A newer pack (v7) keeps backwards detection armed.
		GenerationJsons.HeadDocumentFields v7 = head(7, true);
		AcceptedHeadStore.check(storage, key, v7, true);
		AcceptedHeadStore.recordNormal(storage, key, v7);
		assertThrows(HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, v4, true));
	}

	@Test
	void downgradedServerWithoutSha512PromptsOnceAndStaysQuietAcrossLaterPublishes() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("client-downgrade"));
		String key = AcceptedHeadStore.keyOf("cc".repeat(32), null, "downgrade");

		// Accepted #10 with SHA-512 map.
		GenerationJsons.HeadDocumentFields v10 = head(10, true);
		AcceptedHeadStore.check(storage, key, v10, true);
		AcceptedHeadStore.recordNormal(storage, key, v10);

		// Server is downgraded and publishes #11 without SHA-512 -> prompts once.
		GenerationJsons.HeadDocumentFields v11Plain = head(11, false);
		assertThrows(HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, v11Plain, true));

		// Player accepts #11 without SHA-512 -> becomes the new high-water mark.
		AcceptedHeadStore.recordAcceptedBackwards(storage, key, 11, false, false);
		AcceptedHeadStore.check(storage, key, v11Plain, true);
		AcceptedHeadStore.recordNormal(storage, key, v11Plain);

		// Later publishes on the downgraded server (#12, #13 without SHA-512) must NOT re-prompt.
		for (long seq : new long[]{12, 13}) {
			GenerationJsons.HeadDocumentFields next = head(seq, false);
			AcceptedHeadStore.check(storage, key, next, true);
			AcceptedHeadStore.recordNormal(storage, key, next);
		}

		// Once the server sends SHA-512 again (#14), dropping it on #15 re-arms and prompts.
		GenerationJsons.HeadDocumentFields v14WithSha512 = head(14, true);
		AcceptedHeadStore.check(storage, key, v14WithSha512, true);
		AcceptedHeadStore.recordNormal(storage, key, v14WithSha512);
		assertThrows(
				HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, head(15, false), true));
	}

	@Test
	void clearingPackOrOriginRemovesStoredState() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("client-clear"));
		InetSocketAddress origin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		String signer = "bb".repeat(32);

		String bySigner = AcceptedHeadStore.keyOf(signer, origin, "packone");
		String byOrigin = AcceptedHeadStore.keyOf(null, origin, "packtwo");
		AcceptedHeadStore.recordNormal(storage, bySigner, head(10, true));
		AcceptedHeadStore.recordNormal(storage, byOrigin, head(10, true));

		AcceptedHeadStore.clearForModpack(storage, "packone");
		// packone is cleared -> lower head is accepted without asking.
		AcceptedHeadStore.check(storage, bySigner, head(1, false), true);
		// packtwo is still tracked.
		assertThrows(
				HeadMovedBackwardsException.class,
				() -> AcceptedHeadStore.check(storage, byOrigin, head(1, true), true));

		OriginTrustStore.remove(storage, origin);
		AcceptedHeadStore.check(storage, byOrigin, head(1, false), true);
	}

	@Test
	void followingOlderVersionsCoversOneSignersPackUntilItIsTurnedOff() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("client-follow"));
		String key = AcceptedHeadStore.keyOf("dd".repeat(32), null, "followed");
		String otherSigner = AcceptedHeadStore.keyOf("ee".repeat(32), null, "followed");
		String otherPack = AcceptedHeadStore.keyOf("dd".repeat(32), null, "another");
		for (String each : new String[]{key, otherSigner, otherPack}) {
			AcceptedHeadStore.recordNormal(storage, each, head(9, true));
		}

		AcceptedHeadStore.recordAcceptedBackwards(storage, key, 6, true, true);
		assertTrue(AcceptedHeadStore.followsOlder(storage, "followed"));
		assertFalse(AcceptedHeadStore.check(storage, key, head(6, true), true), "the accepted version is not older");
		assertTrue(AcceptedHeadStore.check(storage, key, head(5, true), true));
		assertTrue(AcceptedHeadStore.check(storage, key, head(5, false), true), "older than the SHA-512 list itself");

		// Nothing the player did not choose: an unproven signature, a list dropped without going back, another key or pack.
		HeadMovedBackwardsException unproven = assertThrows(
				HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, head(5, true), false));
		assertFalse(unproven.followable());
		assertThrows(
				HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, head(7, false), true));
		for (String each : new String[]{otherSigner, otherPack}) {
			HeadMovedBackwardsException asked = assertThrows(
					HeadMovedBackwardsException.class,
					() -> AcceptedHeadStore.check(storage, each, head(5, true), true));
			assertTrue(asked.followable());
		}

		// Following one older version, or a newer one after it, keeps the answer.
		AcceptedHeadStore.recordAcceptedBackwards(storage, key, 5, true, false);
		AcceptedHeadStore.recordNormal(storage, key, head(8, true));
		assertTrue(AcceptedHeadStore.check(storage, key, head(4, true), true));

		AcceptedHeadStore.askAboutOlder(storage, "followed");
		assertFalse(AcceptedHeadStore.followsOlder(storage, "followed"));
		assertThrows(
				HeadMovedBackwardsException.class, () -> AcceptedHeadStore.check(storage, key, head(4, true), true));
	}

	private static GenerationJsons.HeadDocumentFields head(long seq, boolean withSha512) {
		GenerationJsons.HeadDocumentFields head = TestPacks.head(TestPacks.manifest("test", "config/a.txt", "hello"));
		head.journalHead = seq;
		head.sha512 = withSha512 ? Map.of("0".repeat(40), "1".repeat(128)) : null;
		return head;
	}
}
