package pl.skidam.automodpack_core.loader;

import java.util.List;
import java.util.Set;

/**
 * One mod a jar brings, declared by the jar itself or, when {@code nested}, by a jar inside it. {@code loader} is the
 * loader whose metadata file declared it, so a loader ignores the mods another one's file declares. {@code name} is what
 * players know the mod by, its id when it declares none.
 */
public record DeclaredMod(
		String loader,
		String id,
		String name,
		String version,
		Set<String> provides,
		ModEnvironment environment,
		boolean nested,
		List<ModRequirement> requirements) {
	public DeclaredMod {
		name = name == null || name.isBlank() ? id : name.strip();
		provides = provides == null ? Set.of() : Set.copyOf(provides);
		requirements = requirements == null ? List.of() : List.copyOf(requirements);
	}

	public DeclaredMod(String loader, String id, String version, Set<String> provides, ModEnvironment environment,
			boolean nested, List<ModRequirement> requirements) {
		this(loader, id, null, version, provides, environment, nested, requirements);
	}

	DeclaredMod asNested() {
		return nested ? this : new DeclaredMod(loader, id, name, version, provides, environment, true, requirements);
	}
}
