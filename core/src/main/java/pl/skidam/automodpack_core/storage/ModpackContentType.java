package pl.skidam.automodpack_core.storage;

import java.util.Locale;

import pl.skidam.automodpack_core.fs.JarUtils;

/** Local labels derived from a logical path. The pack does not persist these. */
public final class ModpackContentType {
	public static final String MOD = "mod";
	public static final String CONFIG = "config";
	public static final String SHADER = "shader";
	public static final String RESOURCEPACK = "resourcepack";
	private static final String DATAPACK = "datapack";
	public static final String MINECRAFT_OPTIONS = "mc_options";
	public static final String OTHER = "other";

	private ModpackContentType() {}

	/** Path-derived kind for inspector counts, change copy, and Modrinth project URLs. */
	public static String kindForPath(String path) {
		if (path == null) return OTHER;
		if (ModpackPathPolicy.isModPath(path)) return MOD;
		return ModpackPathPolicy.typeForPath(path);
	}

	/** Jars and zips anywhere, which covers data packs a mod loads from its own folder, plus shader and resource-pack trees. */
	public static boolean needsPlatformLookup(String path) {
		if (isArchive(path)) return true;
		String kind = kindForPath(path);
		return SHADER.equals(kind) || RESOURCEPACK.equals(kind);
	}

	/** A file Modrinth or CurseForge could list: a jar or a zipped pack, never a pack's loose files. */
	public static boolean isPublishable(String path) {
		return isArchive(path);
	}

	private static boolean isArchive(String path) {
		return JarUtils.hasJarExtension(path) || path.toLowerCase(Locale.ROOT).endsWith(".zip");
	}

	/** Modrinth project-page segment for a looked-up file. */
	public static String platformProjectKind(String path) {
		if (JarUtils.hasJarExtension(path)) return MOD;
		String kind = kindForPath(path);
		return SHADER.equals(kind) || RESOURCEPACK.equals(kind) ? kind : DATAPACK;
	}
}
