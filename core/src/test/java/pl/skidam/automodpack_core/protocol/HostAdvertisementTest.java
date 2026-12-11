package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;

class HostAdvertisementTest {
	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;
	private Environment previousEnvironment;

	@BeforeEach
	void captureProcessState() {
		previousConfig = ServerConfigStore.installed();
		previousEnvironment = Environment.installed();
	}

	@AfterEach
	void restoreProcessState() {
		ServerConfigStore.install(previousConfig);
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void secretRequiredFollowsValidateSecretsAndIsOffWithoutAConfig() {
		TestEnvironment.swap("fabric", "1.21.1", "5.0.0-rc.8", "0.16.10");
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigStore.install(config);
		assertTrue(HostAdvertisement.build(null).secretRequired);

		config.validateSecrets = false;
		assertFalse(HostAdvertisement.build(null).secretRequired);

		ServerConfigStore.install(null);
		assertFalse(HostAdvertisement.build(null).secretRequired, "there is no config that could require a secret");
	}

	@Test
	void loaderIsAdvertisedOnlyWhileVersionsAreSynced() {
		TestEnvironment.swap("fabric", "1.21.1", "5.0.0-rc.8", "0.16.10");
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigStore.install(config);

		WireJsons.AdvertiseFields ad = HostAdvertisement.build(hosting());
		assertEquals("1.21.1", ad.mcVersion);
		assertEquals("fabric", ad.loader);
		assertEquals("0.16.10", ad.loaderVersion);
		assertEquals("abc1234", ad.pack.modpackId);

		config.advertiseVersionsToSync = false;
		ad = HostAdvertisement.build(hosting());
		assertEquals(
				"1.21.1", ad.mcVersion, "the frozen header keeps the host version for same-version AutoModpack sync");
		assertNull(ad.loader, "a files-only pack never asks the client to switch loaders");
		assertNull(ad.loaderVersion);
	}

	private static GenerationHosting hosting() {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "My Pack";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of();
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		return new GenerationHosting(Map.of(), new GenerationHosting.HostedCatalogue(manifest, "token"));
	}
}
