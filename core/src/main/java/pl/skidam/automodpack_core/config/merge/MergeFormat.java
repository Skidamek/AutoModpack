package pl.skidam.automodpack_core.config.merge;

import java.util.Locale;

import pl.skidam.automodpack_core.storage.LogicalPath;

/** Config file formats supported by {@code merge = [...]} partial config patching. */
public enum MergeFormat {
	/**
	 * Line-oriented key-value files ({@code *.txt}, {@code *.properties}, {@code *.cfg}). Auto-detects
	 * {@code :} vs {@code =} separators from the file content, with JSON string-array list splicing on
	 * {@code :} files such as Minecraft's {@code options.txt}.
	 */
	KEY_VALUE,
	/** JSON, JSONC, and JSON5 object configs ({@code *.json}, {@code *.jsonc}, {@code *.json5}), lossless via {@code json-edit}. */
	JSON,
	/** TOML configs ({@code *.toml}), lossless via {@code toml-edit}. */
	TOML;

	/** Returns the merge format for {@code logicalPath}, or {@code null} when the extension is not mergeable. */
	public static MergeFormat forPath(String logicalPath) {
		if (logicalPath == null || logicalPath.isBlank()) return null;
		String normalized = LogicalPath.normalize(logicalPath).toLowerCase(Locale.ROOT);
		if (normalized.endsWith(".json") || normalized.endsWith(".jsonc") || normalized.endsWith(".json5")) return JSON;
		if (normalized.endsWith(".toml")) return TOML;
		if (normalized.endsWith(".properties") || normalized.endsWith(".txt") || normalized.endsWith(".cfg")) {
			return KEY_VALUE;
		}
		return null;
	}

	public static boolean isSupported(String logicalPath) {
		return forPath(logicalPath) != null;
	}
}
