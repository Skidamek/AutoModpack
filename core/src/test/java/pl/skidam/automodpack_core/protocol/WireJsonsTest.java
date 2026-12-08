package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Set;

import org.junit.jupiter.api.Test;

class WireJsonsTest {

	private static final String FUTURE_OPTIONAL = "{\"v\":2,\"amVersion\":\"9.0.0\",\"mcVersion\":\"1.21.1\",\"require\":false,\"route\":{\"mode\":\"FUTURE_MODE\"}}";

	@Test
	void aFutureContractOnAnOptionalServerJoinsWithoutSync() {
		assertEquals(WireJsons.Contract.MISMATCH_OPTIONAL, WireJsons.ConnectHeader.read(FUTURE_OPTIONAL).contract());
		assertThrows(RuntimeException.class, () -> WireJsons.ConnectDataFields.fromJson(FUTURE_OPTIONAL));
	}

	@Test
	void aFutureContractOnARequiredServerIsRefused() {
		String json = "{\"v\":2,\"amVersion\":\"9.0.0\",\"mcVersion\":\"1.21.1\",\"require\":true}";
		assertEquals(WireJsons.Contract.MISMATCH_REQUIRED, WireJsons.ConnectHeader.read(json).contract());
	}

	@Test
	void aMissingOrMistypedRequireCountsAsRequired() {
		assertEquals(WireJsons.Contract.MISMATCH_REQUIRED, WireJsons.ConnectHeader.read("{\"v\":2}").contract());
		assertEquals(
				WireJsons.Contract.MISMATCH_REQUIRED,
				WireJsons.ConnectHeader.read("{\"v\":2,\"require\":\"false\"}").contract());
	}

	@Test
	void thisBuildsPacketMatches() {
		WireJsons.ConnectHeader header = WireJsons.ConnectHeader.read(
				new WireJsons.ConnectDataFields("5.0.0", "1.21.1", Set.of("fabric"), false, false, null, null)
						.toJson());
		assertEquals(WireJsons.Contract.MATCH, header.contract());
		assertFalse(header.require());
		assertEquals("5.0.0", header.amVersion());
	}

	@Test
	void aNonObjectIsUnreadable() {
		assertThrows(RuntimeException.class, () -> WireJsons.ConnectHeader.read("[]"));
	}
}
