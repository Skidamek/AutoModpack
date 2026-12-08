package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.fs.OsPaths;

/** Windows reserved device names, matched case-insensitively before any extension. */

class OsPathsDeviceNameTest {

	@Test
	void reservedWindowsNamesMatchBeforeAnyExtension() {
		for (String name : List.of("CON", "con", "con.txt", "AUX.tar.gz", "Nul", "lpt0", "lpt9", "com0.tar.gz")) {
			assertTrue(OsPaths.isReservedWindowsDeviceName(name), name);
		}
		for (String name : List.of("com10", "connection", "auxiliary.tar.gz", "normal.txt")) {
			assertFalse(OsPaths.isReservedWindowsDeviceName(name), name);
		}
	}
}
