package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The stored-record round trip a launcher switch relies on: a foreign address asks, Allow remembers it, and the original address stays approved. */
class OriginApprovalTest {
	private static final InetSocketAddress ORIGINAL = InetSocketAddress.createUnresolved("original.example", 25565);
	private static final InetSocketAddress IMITATOR = InetSocketAddress.createUnresolved("imitator.example", 25565);

	@Test
	void allowingANewAddressRemembersItAndKeepsTheOriginal(@TempDir Path game, @TempDir Path data) throws Exception {
		ClientStorage storage = TestDataRoot.open(game, data);
		String modpackId = ModpackId.generate();
		assertFalse(OriginApproval.needed(ConnectionStore.getConnection(storage, modpackId), IMITATOR));

		ConnectionStore.saveConnection(storage, modpackId, connection(ORIGINAL));
		ConnectionJsons.ConnectionInfo stored = ConnectionStore.getConnection(storage, modpackId);
		assertFalse(OriginApproval.needed(stored, ORIGINAL));
		assertTrue(OriginApproval.needed(stored, IMITATOR), "another address claiming the pack must ask");
		assertEquals("original.example:25565", OriginApproval.approvedList(stored));

		ConnectionStore.saveConnection(storage, modpackId, connection(IMITATOR));
		stored = ConnectionStore.getConnection(storage, modpackId);
		assertFalse(OriginApproval.needed(stored, IMITATOR), "an allowed address is never asked about again");
		assertFalse(OriginApproval.needed(stored, ORIGINAL), "allowing a new address never revokes the original");
		assertEquals("original.example:25565, imitator.example:25565", OriginApproval.approvedList(stored));
	}

	private static ConnectionJsons.ConnectionInfo connection(InetSocketAddress origin) {
		return new ConnectionJsons.ConnectionInfo(origin, origin, ModpackConnectionMode.HOLEPUNCH, null);
	}
}
