package pl.skidam.automodpack_core.config.merge;

import java.util.Locale;

import pl.skidam.automodpack_core.storage.LogicalPath;

/** Config file formats supported by {@code merge = [...]} partial config patching. */
public enum MergeFormat {
	/** Minecraft {@code options.txt} ({@code key:value} lines, with JSON string-array list merge). */
	OPTIONS_TXT,
	/** {@code key=value} properties files ({@code *.properties}, {@code optionsof.txt}), preserving comments. */
	PROPERTIES,
	/** Standard JSON object configs ({@code *.json}). */
	JSON,
	/** TOML configs ({@code *.toml}), comment-preserving via {@code toml-edit}. */
	TOML;

	/** Returns the merge format for {@code logicalPath}, or {@code null} when the file type is not mergeable. */
	public static MergeFormat forPath(String logicalPath) {
		if (logicalPath == null || logicalPath.isBlank()) return null;
		String normalized = LogicalPath.normalize(logicalPath).toLowerCase(Locale.ROOT);
		if (normalized.equals("options.txt") || normalized.equals("optionsof.txt")) return OPTIONS_TXT;
		if (normalized.equals("optionsshaders.txt") || normalized.endsWith(".properties")) return PROPERTIES;
		if (normalized.endsWith(".json")) return JSON;
		if (normalized.endsWith(".toml")) return TOML;
		return null;
	}

	public static boolean isSupported(String logicalPath) {
		return forPath(logicalPath) != null;
	}
}
