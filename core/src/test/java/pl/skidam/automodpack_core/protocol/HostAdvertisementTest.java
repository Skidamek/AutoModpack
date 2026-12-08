package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/** The public advertisement's auth flag and its target fallback for files-only packs. */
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
	void authRequiredFollowsValidateSecretsAndIsOffWithoutAConfig() {
		TestEnvironment.swap("fabric", "1.21.1", "5.0.0-rc.8", "0.16.10");
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigStore.install(config);
		assertTrue(HostAdvertisement.build(null, null).authRequired);

		config.validateSecrets = false;
		assertFalse(HostAdvertisement.build(null, null).authRequired);

		ServerConfigStore.install(null);
		assertFalse(HostAdvertisement.build(null, null).authRequired, "there is no config that could require auth");
	}

	@Test
	void blankManifestVersionsFallBackToTheRunningServerTarget() {
		TestEnvironment.swap("fabric", "1.21.1", "5.0.0-rc.8", "0.16.10");
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		config.advertiseVersionsToSync = false;
		ServerConfigStore.install(config);

		WireJsons.AdvertiseFields ad = HostAdvertisement.build(hosting(null, null, null), null);
		assertEquals("1.21.1", ad.target.mc);
		assertEquals("fabric", ad.target.loader);
		assertEquals("0.16.10", ad.target.loaderVersion);

		ad = HostAdvertisement.build(hosting("1.21.4", "neoforge", "21.1.80"), null);
		assertEquals("1.21.4", ad.target.mc, "manifest versions win when the pack advertises them");
		assertEquals("neoforge", ad.target.loader);
		assertEquals("21.1.80", ad.target.loaderVersion);
	}

	private static GenerationHosting hosting(String mcVersion, String loader, String loaderVersion) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "My Pack";
		fields.mcVersion = mcVersion;
		fields.loader = loader;
		fields.loaderVersion = loaderVersion;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of();
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		return new GenerationHosting(Map.of(), new GenerationHosting.HostedCatalogue(manifest, "token"));
	}
}
