package pl.skidam.automodpack_core.config;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.annotations.SerializedName;

import pl.skidam.automodpack_core.loader.PinnedMods;

public class ClientConfigJsons {

	public static class ClientConfigFieldsV3 {
		@SerializedName("update-selected-modpack-on-launch")
		public boolean updateSelectedModpackOnLaunch = true;
		@SerializedName("load-packs-only-on-their-server")
		public boolean loadPacksOnlyOnTheirServer = false;
		@SerializedName("self-updater")
		public boolean selfUpdater = false;
		@SerializedName("sync-automodpack-version")
		public boolean syncAutoModpackVersion = true;
		@SerializedName(value = "sync-versions", alternate = {"sync-loader-version", "syncLoaderVersion"})
		public boolean syncVersions = true;
		@SerializedName("play-music")
		public boolean playMusic = true;
		@SerializedName("show-modpack-settings-button")
		public boolean showModpackSettingsButton = true;
		@SerializedName("share-generated-modpack")
		public boolean shareGeneratedModpack = true;
		@SerializedName("auto-prune-storage")
		public boolean autoPruneStorage = true;
		@SerializedName("auto-prune-days")
		public int autoPruneDays = 30;
		@SerializedName("pinned-mod-ids")
		public List<String> pinnedModIds = new ArrayList<>();

		public ClientConfigFieldsV3() {}

		public ClientConfigFieldsV3(ClientConfigFieldsV3 source) {
			this.updateSelectedModpackOnLaunch = source.updateSelectedModpackOnLaunch;
			this.loadPacksOnlyOnTheirServer = source.loadPacksOnlyOnTheirServer;
			this.selfUpdater = source.selfUpdater;
			this.syncAutoModpackVersion = source.syncAutoModpackVersion;
			this.syncVersions = source.syncVersions;
			this.playMusic = source.playMusic;
			this.showModpackSettingsButton = source.showModpackSettingsButton;
			this.shareGeneratedModpack = source.shareGeneratedModpack;
			this.autoPruneStorage = source.autoPruneStorage;
			this.autoPruneDays = source.autoPruneDays;
			this.pinnedModIds = new ArrayList<>(PinnedMods.normalize(source.pinnedModIds));
		}

		public ClientConfigFieldsV3 withAutoPruneStorage(boolean autoPruneStorage) {
			ClientConfigFieldsV3 copy = new ClientConfigFieldsV3(this);
			copy.autoPruneStorage = autoPruneStorage;
			return copy;
		}

		public ClientConfigFieldsV3 withPlayMusic(boolean playMusic) {
			ClientConfigFieldsV3 copy = new ClientConfigFieldsV3(this);
			copy.playMusic = playMusic;
			return copy;
		}

		public ClientConfigFieldsV3 withShareGeneratedModpack(boolean shareGeneratedModpack) {
			ClientConfigFieldsV3 copy = new ClientConfigFieldsV3(this);
			copy.shareGeneratedModpack = shareGeneratedModpack;
			return copy;
		}

		public ClientConfigFieldsV3 withPinnedModIds(List<String> pinnedModIds) {
			ClientConfigFieldsV3 copy = new ClientConfigFieldsV3(this);
			copy.pinnedModIds = new ArrayList<>(PinnedMods.normalize(pinnedModIds));
			return copy;
		}
	}

	public static class PendingInstallFields {
		public String modpackId = "";
	}
}
