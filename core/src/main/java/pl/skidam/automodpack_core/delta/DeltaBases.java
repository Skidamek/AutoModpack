package pl.skidam.automodpack_core.delta;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Which installed object each missing archive most likely updates: the same path first (packs and statically named
 * files), else the one installed file in the same directory sharing its name stem, which catches the version bump in
 * {@code create-6.0.8.jar -> create-6.0.9.jar}. A wrong guess only costs the tail request; the SHA-1 judges the rest.
 */
public final class DeltaBases {
	private DeltaBases() {}

	/** Target sha1 to base sha1 for every {@code targets} path (logical path to sha1) an {@code installed} file can seed. */
	public static Map<String, String> choose(Map<String, String> targets, Map<String, String> installed) {
		Map<String, String> byStem = new HashMap<>();
		for (String path : installed.keySet()) {
			// A stem two installed files share names neither, so it maps to nothing.
			byStem.merge(stemKey(path), path, (first, second) -> "");
		}
		Map<String, String> bases = new HashMap<>();
		targets.forEach((path, sha1) -> {
			String basePath = installed.containsKey(path) ? path : byStem.getOrDefault(stemKey(path), "");
			String base = installed.get(basePath);
			if (base != null && !base.equals(sha1)) bases.put(sha1, base);
		});
		return bases;
	}

	/** The directory plus the file name up to its first version-looking part: {@code mods/create-fabric-6.0.8+mc1.20.1.jar -> mods/create-fabric}. */
	static String stemKey(String path) {
		int slash = path.lastIndexOf('/');
		String name = path.substring(slash + 1).toLowerCase(Locale.ROOT);
		int dot = name.lastIndexOf('.');
		if (dot > 0) name = name.substring(0, dot);
		for (int i = 1; i < name.length() - 1; i++) {
			char separator = name.charAt(i);
			char next = name.charAt(i + 1);
			boolean version = Character.isDigit(next)
					|| (next == 'v' && i + 2 < name.length() && Character.isDigit(name.charAt(i + 2)));
			if ("-_+. ".indexOf(separator) >= 0 && version) {
				name = name.substring(0, i);
				break;
			}
		}
		return path.substring(0, slash + 1) + name;
	}
}
