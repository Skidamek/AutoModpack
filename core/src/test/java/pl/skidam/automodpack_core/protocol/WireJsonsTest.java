package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class WireJsonsTest {

	private static final String FUTURE_OPTIONAL = "{\"contract\":3,\"version\":\"9.0.0\",\"mcVersion\":\"1.21.1\",\"required\":false,\"route\":{\"mode\":\"FUTURE_MODE\"}}";

	@Test
	void contractOneAndTwoMatchWhileServersKeepSendingOne() {
		assertEquals(1, WireJsons.WIRE_CONTRACT_VERSION);
		assertTrue(WireJsons.acceptsContract(1));
		assertTrue(WireJsons.acceptsContract(2));
		assertFalse(WireJsons.acceptsContract(0));
		assertFalse(WireJsons.acceptsContract(3));
		assertEquals(WireJsons.Contract.MATCH, WireJsons.ConnectHeader.read("{\"contract\":1}").match());
		assertEquals(WireJsons.Contract.MATCH, WireJsons.ConnectHeader.read("{\"contract\":2}").match());
	}

	@Test
	void aFutureContractOnAnOptionalServerJoinsWithoutSync() {
		assertEquals(WireJsons.Contract.MISMATCH_OPTIONAL, WireJsons.ConnectHeader.read(FUTURE_OPTIONAL).match());
		assertThrows(RuntimeException.class, () -> WireJsons.ConnectFields.fromJson(FUTURE_OPTIONAL));
	}

	@Test
	void aFutureContractOnARequiredServerIsRefused() {
		String json = "{\"contract\":3,\"version\":\"9.0.0\",\"mcVersion\":\"1.21.1\",\"required\":true}";
		assertEquals(WireJsons.Contract.MISMATCH_REQUIRED, WireJsons.ConnectHeader.read(json).match());
	}

	@Test
	void aMissingOrMistypedRequireCountsAsRequired() {
		assertEquals(WireJsons.Contract.MISMATCH_REQUIRED, WireJsons.ConnectHeader.read("{\"contract\":3}").match());
		assertEquals(
				WireJsons.Contract.MISMATCH_REQUIRED,
				WireJsons.ConnectHeader.read("{\"contract\":3,\"required\":\"false\"}").match());
	}

	@Test
	void thisBuildsPacketMatches() {
		WireJsons.ConnectFields connect = new WireJsons.ConnectFields();
		connect.version = "5.0.0";
		connect.mcVersion = "1.21.1";
		WireJsons.ConnectHeader header = WireJsons.ConnectHeader.read(connect.toJson());
		assertEquals(WireJsons.Contract.MATCH, header.match());
		assertFalse(header.required());
		assertEquals("5.0.0", header.version());
		assertEquals("1.21.1", header.mcVersion());
	}

	@Test
	void aProxyProbeIsReadInAnyContract() {
		assertTrue(WireJsons.ConnectHeader.read("{\"probe\":true}").probe());
		assertFalse(WireJsons.ConnectHeader.read(FUTURE_OPTIONAL).probe());
	}

	@Test
	void aNonObjectIsUnreadable() {
		assertThrows(RuntimeException.class, () -> WireJsons.ConnectHeader.read("[]"));
	}
}
