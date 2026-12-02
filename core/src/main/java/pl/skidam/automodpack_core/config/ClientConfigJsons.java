package pl.skidam.automodpack_core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.google.gson.annotations.SerializedName;

import pl.skidam.automodpack_core.loader.PinnedMods;

public class ClientConfigJsons {

	public static class ClientConfigFieldsV3 {
		@SerializedName("update-selected-modpack-on-launch")
		public boolean updateSelectedModpackOnLaunch = true;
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
		@SerializedName("auto-prune-storage")
		public boolean autoPruneStorage = true;
		@SerializedName("auto-prune-days")
		public int autoPruneDays = 30;
		@SerializedName("pinned-mod-ids")
		public List<String> pinnedModIds = new ArrayList<>();

		public ClientConfigFieldsV3() {}

		public ClientConfigFieldsV3(ClientConfigFieldsV3 source) {
			this.updateSelectedModpackOnLaunch = source.updateSelectedModpackOnLaunch;
			this.selfUpdater = source.selfUpdater;
			this.syncAutoModpackVersion = source.syncAutoModpackVersion;
			this.syncVersions = source.syncVersions;
			this.playMusic = source.playMusic;
			this.showModpackSettingsButton = source.showModpackSettingsButton;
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

		public ClientConfigFieldsV3 withPinnedModIds(List<String> pinnedModIds) {
			ClientConfigFieldsV3 copy = new ClientConfigFieldsV3(this);
			copy.pinnedModIds = new ArrayList<>(PinnedMods.normalize(pinnedModIds));
			return copy;
		}

		/** Reapplies a pending plan only to settings that the user has not changed since planning. */
		public ClientConfigFieldsV3 rebase(ClientConfigFieldsV3 expected, ClientConfigFieldsV3 planned) {
			Objects.requireNonNull(expected, "expected config");
			Objects.requireNonNull(planned, "planned config");
			ClientConfigFieldsV3 rebased = new ClientConfigFieldsV3(this);
			if (updateSelectedModpackOnLaunch == expected.updateSelectedModpackOnLaunch)
				rebased.updateSelectedModpackOnLaunch = planned.updateSelectedModpackOnLaunch;
			if (selfUpdater == expected.selfUpdater) rebased.selfUpdater = planned.selfUpdater;
			if (syncAutoModpackVersion == expected.syncAutoModpackVersion) rebased.syncAutoModpackVersion = planned.syncAutoModpackVersion;
			if (syncVersions == expected.syncVersions) rebased.syncVersions = planned.syncVersions;
			if (playMusic == expected.playMusic) rebased.playMusic = planned.playMusic;
			if (showModpackSettingsButton == expected.showModpackSettingsButton) rebased.showModpackSettingsButton = planned.showModpackSettingsButton;
			if (autoPruneStorage == expected.autoPruneStorage) rebased.autoPruneStorage = planned.autoPruneStorage;
			if (autoPruneDays == expected.autoPruneDays) rebased.autoPruneDays = planned.autoPruneDays;
			if (Objects.equals(PinnedMods.normalize(pinnedModIds), PinnedMods.normalize(expected.pinnedModIds)))
				rebased.pinnedModIds = new ArrayList<>(PinnedMods.normalize(planned.pinnedModIds));
			return rebased;
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof ClientConfigFieldsV3 other)) return false;
			return updateSelectedModpackOnLaunch == other.updateSelectedModpackOnLaunch && selfUpdater == other.selfUpdater
					&& syncAutoModpackVersion == other.syncAutoModpackVersion && syncVersions == other.syncVersions && playMusic == other.playMusic
					&& showModpackSettingsButton == other.showModpackSettingsButton && autoPruneStorage == other.autoPruneStorage
					&& autoPruneDays == other.autoPruneDays
					&& Objects.equals(PinnedMods.normalize(pinnedModIds), PinnedMods.normalize(other.pinnedModIds));
		}

		@Override
		public int hashCode() {
			return Objects.hash(updateSelectedModpackOnLaunch, selfUpdater, syncAutoModpackVersion, syncVersions, playMusic, showModpackSettingsButton, autoPruneStorage, autoPruneDays,
					PinnedMods.normalize(pinnedModIds));
		}

		@Override
		public String toString() {
			return "ClientConfigFieldsV3[updateSelectedModpackOnLaunch=" + updateSelectedModpackOnLaunch + ", selfUpdater=" + selfUpdater
					+ ", syncAutoModpackVersion=" + syncAutoModpackVersion + ", syncVersions=" + syncVersions + ", playMusic=" + playMusic
					+ ", showModpackSettingsButton=" + showModpackSettingsButton + ", autoPruneStorage=" + autoPruneStorage
					+ ", autoPruneDays=" + autoPruneDays + ", pinnedModIds=" + PinnedMods.normalize(pinnedModIds) + "]";
		}
	}

	public static class PendingInstallFields {
		public String modpackId = "";
	}
}
