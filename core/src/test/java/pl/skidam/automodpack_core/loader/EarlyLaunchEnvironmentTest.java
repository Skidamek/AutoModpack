package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EarlyLaunchEnvironmentTest {
	@AfterEach
	void forget() {
		EarlyLaunchEnvironment.MC_VERSION = null;
		EarlyLaunchEnvironment.LOADER_VERSION = null;
		EarlyLaunchEnvironment.IS_CLIENT = null;
		EarlyLaunchEnvironment.IS_DEVELOPMENT = null;
	}

	/** The launch targets Forge 40 to 47 and NeoForge 21.1 register, with what their handlers report later. */
	@ParameterizedTest
	@CsvSource({"forgeclient, true, false", "forgeserver, false, false", "fmlclient, true, false",
			"fmlserver, false, false", "forgeclientdev, true, true", "forgeserverdev, false, true",
			"forgeclientuserdev, true, true", "forgeserveruserdev, false, true",
			"forgegametestserveruserdev, false, true", "fmlclientuserdev, true, true"})
	void launchTargetTellsProductionFromDevelopment(String target, boolean client, boolean development) {
		forget();
		EarlyLaunchEnvironment.captureFromArguments(
				new String[]{"--launchTarget", target, "--fml.mcVersion", "1.20.1", "--fml.forgeVersion", "47.4.26"},
				"--fml.forgeVersion");
		assertEquals(client, EarlyLaunchEnvironment.IS_CLIENT);
		assertEquals(development, EarlyLaunchEnvironment.IS_DEVELOPMENT);
	}
}
