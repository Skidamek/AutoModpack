package pl.skidam.automodpack_core.update;

import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.modpack.group.LogicalPath;

/** What the plan does with mod files the player already had: keep them, or archive the named paths to the timeline. */
public record ExistingMods(boolean keepExisting, Set<String> archived) {
	public static final ExistingMods NONE = new ExistingMods(false, Set.of());
	public static ExistingMods keep() {
		return new ExistingMods(true, Set.of());
	}

	public static ExistingMods archive(Collection<String> paths) {
		return new ExistingMods(false, new TreeSet<>(paths));
	}

	public ExistingMods {
		Objects.requireNonNull(archived, "archived paths");
		TreeSet<String> normalized = new TreeSet<>();
		for (String path : archived) normalized.add(LogicalPath.normalize(path));
		archived = Collections.unmodifiableSortedSet(normalized);
		if (keepExisting && !archived.isEmpty()) throw new IllegalArgumentException("Existing mods are either kept or archived, never both");
	}
}
