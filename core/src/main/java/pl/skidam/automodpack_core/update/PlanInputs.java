package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.loader.PinnedMods;

/**
 * The client settings an update plan reads: pinned mods decide which local jars stay, and sync-versions decides the
 * launcher switch. Every other setting is a preference the player may change while an update runs. A class, not a
 * record: the Gson shipped in Minecraft 1.18 cannot deserialize records, and this rides on {@link UpdateTransaction}.
 */
public final class PlanInputs {
	public List<String> pinnedModIds = new ArrayList<>();
	public boolean syncVersions = true;

	public PlanInputs() {}

	public static PlanInputs of(ClientConfigFieldsV3 config) {
		ClientConfigFieldsV3 source = config == null ? new ClientConfigFieldsV3() : config;
		PlanInputs inputs = new PlanInputs();
		inputs.pinnedModIds = new ArrayList<>(PinnedMods.normalize(source.pinnedModIds));
		inputs.syncVersions = source.syncVersions;
		return inputs;
	}

	@Override
	public boolean equals(Object object) {
		if (this == object) return true;
		if (!(object instanceof PlanInputs other)) return false;
		return syncVersions == other.syncVersions
				&& PinnedMods.index(pinnedModIds).equals(PinnedMods.index(other.pinnedModIds));
	}

	@Override
	public int hashCode() {
		return Objects.hash(PinnedMods.index(pinnedModIds), syncVersions);
	}
}
