package pl.skidam.automodpack_core.modpack.group;

/** Best-effort drop of jars a joining client does not need. */
public enum ServerSideModExclusion {
	DISABLED, METADATA, PLATFORMS, PLATFORMS_STRICT;

	/** Drop Fabric {@code environment: server}. */
	public boolean dropsJarMetadata() {
		return this != DISABLED;
	}

	/** Ask Modrinth about leftover universal jars. */
	public boolean asksPlatforms() {
		return this == PLATFORMS || this == PLATFORMS_STRICT;
	}

	/** STRICT also drops what Modrinth says the server alone runs in full, so players lack it in singleplayer. */
	public boolean dropsModrinthEnvironment(String environment) {
		if (environment == null) return false;
		return switch (environment) {
			case "dedicated_server_only" -> asksPlatforms();
			case "server_only", "client_or_server" -> this == PLATFORMS_STRICT;
			default -> false;
		};
	}

	public static ServerSideModExclusion orDefault(ServerSideModExclusion value) {
		return value == null ? METADATA : value;
	}
}
