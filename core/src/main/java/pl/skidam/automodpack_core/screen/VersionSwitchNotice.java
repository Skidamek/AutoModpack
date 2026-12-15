package pl.skidam.automodpack_core.screen;

import java.util.Locale;
import java.util.Set;

import pl.skidam.automodpack_core.update.UpdatePlan;

/** The game or loader switch a pack review names before the player confirms it, so one screen carries the warning. */
public enum VersionSwitchNotice {
	NONE, AUTOMATIC, MANUAL;

	public static VersionSwitchNotice of(Set<UpdatePlan.RestartReason> reasons) {
		if (reasons == null) return NONE;
		if (reasons.contains(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH)) return MANUAL;
		if (reasons.contains(UpdatePlan.RestartReason.CHANGED_GAME_VERSION)
				|| reasons.contains(UpdatePlan.RestartReason.CHANGED_LOADER_TYPE)) {
			return AUTOMATIC;
		}
		return NONE;
	}

	/** A player-facing version name such as {@code "Minecraft 1.21.1, Fabric 0.16.5"}; blank parts are left out. */
	public static String describe(String mcVersion, String loader, String loaderVersion) {
		StringBuilder text = new StringBuilder();
		if (mcVersion != null && !mcVersion.isBlank()) text.append("Minecraft ").append(mcVersion.trim());
		if (loader != null && !loader.isBlank()) {
			if (text.length() > 0) text.append(", ");
			text.append(loaderName(loader));
			if (loaderVersion != null && !loaderVersion.isBlank()) text.append(' ').append(loaderVersion.trim());
		}
		return text.toString();
	}

	/** A loader id as its project spells it ({@code neoforge} is "NeoForge"); an id we do not know shows as sent. */
	public static String loaderName(String loader) {
		String id = loader.trim();
		return switch (id.toLowerCase(Locale.ROOT)) {
			case "fabric" -> "Fabric";
			case "forge" -> "Forge";
			case "neoforge" -> "NeoForge";
			default -> id;
		};
	}
}
