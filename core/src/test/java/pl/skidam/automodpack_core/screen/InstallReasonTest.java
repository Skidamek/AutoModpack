package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class InstallReasonTest {

	@Test
	void namesTheVersionTheLoaderAndATypeableAddress() {
		assertEquals(
				"Install it!\n\nMinecraft 1.21.1 with NeoForge\nmodrinth.com/mod/automodpack",
				InstallReason.of("Install it!", "1.21.1", "neoforge", " https://modrinth.com/mod/automodpack "));
	}

	@Test
	void leavesOutWhatTheOwnerTurnedOff() {
		assertEquals("Install it!\n\nMinecraft 1.21.1", InstallReason.of("Install it!", "1.21.1", null, ""));
	}
}
