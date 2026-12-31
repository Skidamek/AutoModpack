package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
import java.util.List;

/** Thrown when a fetched head declares a {@code requires} feature this AutoModpack build does not implement. */
public final class HeadRequirementsException extends IOException {
	private final List<String> unknownFeatures;
	private final String serverAutomodpackVersion;
	private final String modpackName;

	public HeadRequirementsException(List<String> unknownFeatures, String serverAutomodpackVersion,
			String modpackName) {
		super("This modpack needs a newer AutoModpack (unknown features: " + String.join(", ", unknownFeatures) + ")");
		this.unknownFeatures = List.copyOf(unknownFeatures);
		this.serverAutomodpackVersion = serverAutomodpackVersion == null ? "" : serverAutomodpackVersion;
		this.modpackName = modpackName == null ? "" : modpackName;
	}

	public List<String> unknownFeatures() {
		return unknownFeatures;
	}

	public String serverAutomodpackVersion() {
		return serverAutomodpackVersion;
	}

	public String modpackName() {
		return modpackName;
	}
}
