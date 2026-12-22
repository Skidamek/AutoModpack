package pl.skidam.automodpack_core.modpack.boot;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import pl.skidam.automodpack_core.loader.JarFacts;

/** What decides whether a client starts, per group: its mod jars, and by path the files that override the mods' own rules. */
public record ShippedMods(
		Map<String, List<JarFacts>> jars,
		Map<String, Map<String, OverrideFile>> overrides,
		OverrideMerger merger) {
	public static final ShippedMods NONE = new ShippedMods(Map.of(), Map.of(), (path, layers) -> layers.get(0));

	public ShippedMods {
		jars = Map.copyOf(jars);
		overrides = Map.copyOf(overrides);
	}

	/** Joins the partial copies of one override file, in group order, the way a client does. */
	@FunctionalInterface
	public interface OverrideMerger {
		byte[] merge(String path, List<byte[]> layers) throws IOException;
	}

	/** One group's copy of the loader's override file; {@code merge} when it ships as a partial config. */
	public record OverrideFile(byte[] content, boolean merge) {}
}
