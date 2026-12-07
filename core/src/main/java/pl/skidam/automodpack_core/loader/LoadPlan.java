package pl.skidam.automodpack_core.loader;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/** The projection jars this launch hands to a directory-less loader's locators, in the request's order (real-path spelling, deduplicated, sorted). Never serialized. */
public record LoadPlan(List<Path> mods) {
	public static final LoadPlan EMPTY = new LoadPlan(List.of());

	public LoadPlan {
		mods = List.copyOf(mods);
	}

	/** The request's jars that {@code loads} accepts, keeping the request's order. */
	public static LoadPlan select(ModpackLoadRequest request, Predicate<Path> loads) {
		return new LoadPlan(request.modpackMods().stream().filter(loads).toList());
	}
}
