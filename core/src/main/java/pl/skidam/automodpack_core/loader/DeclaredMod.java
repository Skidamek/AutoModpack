package pl.skidam.automodpack_core.loader;

import java.util.List;
import java.util.Set;

/**
 * One mod a jar brings, declared by the jar itself or, when {@code nested}, by a jar inside it. {@code loader} is the
 * loader whose metadata file declared it, so a loader ignores the mods another one's file declares.
 */
public record DeclaredMod(
		String loader,
		String id,
		String version,
		Set<String> provides,
		ModEnvironment environment,
		boolean nested,
		List<ModRequirement> requirements) {
	public DeclaredMod {
		provides = provides == null ? Set.of() : Set.copyOf(provides);
		requirements = requirements == null ? List.of() : List.copyOf(requirements);
	}

	DeclaredMod asNested() {
		return nested ? this : new DeclaredMod(loader, id, version, provides, environment, true, requirements);
	}
}
