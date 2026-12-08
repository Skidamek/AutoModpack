package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.client.JoinVersionPolicy.Action;
import pl.skidam.automodpack_core.client.JoinVersionPolicy.Contract;

class JoinVersionPolicyTest {

	@ParameterizedTest(name = "{0} required={1} syncedHere={2} versionDiffers={3} -> {4}")
	@MethodSource("joinVersionRows")
	void decideFollowsTheJoinVersionTable(
			Contract contract,
			boolean required,
			boolean syncedHere,
			boolean versionDiffers,
			Action expected) {
		assertEquals(expected, JoinVersionPolicy.decide(contract, required, syncedHere, versionDiffers));
	}

	static Stream<Arguments> joinVersionRows() {
		return Stream.of(
				Arguments.of(Contract.LEGACY, true, true, true, Action.JOIN_WITHOUT),
				Arguments.of(Contract.LEGACY, true, true, false, Action.JOIN_WITHOUT),
				Arguments.of(Contract.LEGACY, true, false, true, Action.JOIN_WITHOUT),
				Arguments.of(Contract.LEGACY, true, false, false, Action.JOIN_WITHOUT),
				Arguments.of(Contract.LEGACY, false, true, true, Action.JOIN_WITHOUT),
				Arguments.of(Contract.LEGACY, false, true, false, Action.JOIN_WITHOUT),
				Arguments.of(Contract.LEGACY, false, false, true, Action.JOIN_WITHOUT),
				Arguments.of(Contract.LEGACY, false, false, false, Action.JOIN_WITHOUT),
				Arguments.of(Contract.MATCH, true, true, true, Action.SYNC_VERSION_OR_JOIN),
				Arguments.of(Contract.MATCH, true, true, false, Action.JOIN),
				Arguments.of(Contract.MATCH, true, false, true, Action.SYNC_VERSION_OR_JOIN),
				Arguments.of(Contract.MATCH, true, false, false, Action.JOIN),
				Arguments.of(Contract.MATCH, false, true, true, Action.SYNC_VERSION_OR_JOIN),
				Arguments.of(Contract.MATCH, false, true, false, Action.JOIN),
				Arguments.of(Contract.MATCH, false, false, true, Action.JOIN),
				Arguments.of(Contract.MATCH, false, false, false, Action.JOIN),
				Arguments.of(Contract.MISMATCH, true, true, true, Action.SYNC_VERSION_OR_REFUSE),
				Arguments.of(Contract.MISMATCH, true, true, false, Action.SYNC_VERSION_OR_REFUSE),
				Arguments.of(Contract.MISMATCH, true, false, true, Action.SYNC_VERSION_OR_REFUSE),
				Arguments.of(Contract.MISMATCH, true, false, false, Action.SYNC_VERSION_OR_REFUSE),
				Arguments.of(Contract.MISMATCH, false, true, true, Action.SYNC_VERSION_OR_JOIN_WITHOUT),
				Arguments.of(Contract.MISMATCH, false, true, false, Action.SYNC_VERSION_OR_JOIN_WITHOUT),
				Arguments.of(Contract.MISMATCH, false, false, true, Action.SHORT_OFFER),
				Arguments.of(Contract.MISMATCH, false, false, false, Action.SHORT_OFFER));
	}

	@Test
	void versionDiffersNeedsBothServerVersionsForThisGameVersion() {
		assertFalse(JoinVersionPolicy.versionDiffers(null, "1.20.1", "5.0.0", "1.20.1"));
		assertFalse(JoinVersionPolicy.versionDiffers(" ", "1.20.1", "5.0.0", "1.20.1"));
		assertFalse(JoinVersionPolicy.versionDiffers("5.0.0", null, "5.0.0", "1.20.1"));
		assertFalse(JoinVersionPolicy.versionDiffers("5.0.0", "", "5.0.0", "1.20.1"));
		assertFalse(JoinVersionPolicy.versionDiffers("5.0.0", "1.20.2", "5.0.0", "1.20.1"));
		assertFalse(JoinVersionPolicy.versionDiffers("5.0.0", "1.20.1", "5.0.0", "1.20.1"));
		assertTrue(JoinVersionPolicy.versionDiffers("5.0.1", "1.20.1", "5.0.0", "1.20.1"));
	}
}
