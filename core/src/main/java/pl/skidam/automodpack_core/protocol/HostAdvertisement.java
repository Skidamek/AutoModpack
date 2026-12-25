package pl.skidam.automodpack_core.protocol;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;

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

	public static void describeHost(WireJsons.AdvertiseFields ad) {
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.installed();
		Environment env = Environment.installed();
		ad.version = env == null ? null : env.modVersion();
		ad.mcVersion = env == null ? null : nullIfBlank(env.mcVersion());
		boolean versions = env != null && (config == null || config.advertiseVersionsToSync);
		ad.loader = versions ? nullIfBlank(env.loader()) : null;
		ad.loaderVersion = versions ? nullIfBlank(env.loaderVersion()) : null;
		ad.required = config != null && config.requireAutoModpack;
		ad.secretRequired = config != null && config.validateSecrets;
	}

	public static void describeConnect(WireJsons.ConnectFields connect) {
		WireJsons.AdvertiseFields ad = new WireJsons.AdvertiseFields();
		describeHost(ad);
		connect.version = ad.version;
		connect.mcVersion = ad.mcVersion;
		connect.loader = ad.loader;
		connect.required = ad.required;
	}

	private static String nullIfBlank(String value) {
		return value == null || value.isBlank() ? null : value;
	}
}
