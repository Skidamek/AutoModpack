package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.env.Environment;

class ConfigUtilsTest {
	@Test
	void acceptedLoadersIsTheServerLoaderOnlyWhileVersionsAreAdvertised() {
		Environment previous = TestEnvironment.swap("fabric", "1.21.1", "5.0.0", "0.16.10");
		try {
			ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
			assertEquals(Set.of("fabric"), ConfigUtils.acceptedLoaders(config));
			assertEquals(Set.of("fabric"), ConfigUtils.acceptedLoaders(null));
			config.advertiseVersionsToSync = false;
			assertNull(ConfigUtils.acceptedLoaders(config), "turning version sync off accepts any loader");
		} finally {
			TestEnvironment.restore(previous);
		}
	}

	@Test
	void aBlankServerLoaderLeavesTheAcceptedSetOpen() {
		Environment previous = TestEnvironment.swap("", "1.21.1", "5.0.0", "0.16.10");
		try {
			assertNull(ConfigUtils.acceptedLoaders(new ServerConfigFieldsV3()));
		} finally {
			TestEnvironment.restore(previous);
		}
	}
}
