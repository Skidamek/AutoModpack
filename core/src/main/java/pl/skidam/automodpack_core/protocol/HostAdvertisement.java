package pl.skidam.automodpack_core.protocol;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;

/** Builds the host advertisement served by GET /advertise and the host half of the login query. */
public final class HostAdvertisement {
	private HostAdvertisement() {}

	public static WireJsons.AdvertiseFields build(GenerationHosting hosting) {
		WireJsons.AdvertiseFields ad = new WireJsons.AdvertiseFields();
		describeHost(ad);
		GenerationHosting.HostedCatalogue catalogue = hosting == null ? null : hosting.catalogue();
		if (catalogue == null) return ad;

		GroupManifest manifest = catalogue.manifest();
		ModpackJsons.ModpackContentFields composed = SelectedModpackTarget.composeDefault(manifest, null);
		long size = 0L;
		for (var item : composed.list) {
			if (item != null) size += Math.max(0L, item.size);
		}
		ad.pack = new WireJsons.PackSummaryFields(
				manifest.modpackId(), manifest.modpackName(), composed.list.size(), size);
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.installed();
		ad.route = config == null ? null : WireJsons.RouteFields.fromServerConfig(config);
		return ad;
	}

	/** Fills the top level from the running host, so it never goes stale across a config reload. */
	public static void describeHost(WireJsons.AdvertiseFields ad) {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.installed();
		Environment env = Environment.installed();
		ad.version = env == null ? null : env.modVersion();
		ad.mcVersion = env == null ? null : nullIfBlank(env.mcVersion());
		boolean advertiseVersions = config == null || config.advertiseVersionsToSync;
		ad.loader = env == null || !advertiseVersions ? null : nullIfBlank(env.loader());
		ad.loaderVersion = env == null || !advertiseVersions ? null : nullIfBlank(env.loaderVersion());
		ad.required = config != null && config.requireModpack;
		ad.secretRequired = config != null && config.validateSecrets;
	}

	private static String nullIfBlank(String value) {
		return value == null || value.isBlank() ? null : value;
	}
}
