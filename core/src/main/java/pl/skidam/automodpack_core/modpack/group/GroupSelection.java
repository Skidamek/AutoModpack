package pl.skidam.automodpack_core.modpack.group;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;

import pl.skidam.automodpack_core.modpack.SelectionIntent;

/**
 * The read-only outcome of resolving one {@link SelectionIntent} against a catalogue: which groups install, which
 * arrive through a dependency, and why a group stayed out. Resolution and composition stay package-private; callers
 * outside this package see this view and the targets {@link SelectedModpackTarget} prepares from it.
 */
public interface GroupSelection {
	SelectionIntent intent();

	NavigableSet<String> selectedGroups();

	NavigableSet<String> staleGroups();

	NavigableSet<String> requiredGroups();

	NavigableSet<String> dependencyGroups();

	NavigableSet<String> unavailableGroups();

	NavigableSet<String> requestedUnavailableGroups();

	/** Why one group is or is not selected, or null when the catalogue does not name it. */
	Explanation explanation(String groupId);

	/** A partial selection for previewing a removal, where only the installed and stale groups matter. */
	static GroupSelection removal(
			SelectionIntent intent,
			Collection<String> selectedGroups,
			Collection<String> staleGroups) {
		return new ResolvedSelection(intent, selectedGroups, staleGroups);
	}

	enum Status {
		SELECTED, AVAILABLE, UNAVAILABLE, BLOCKED, EXCLUDED, CONFLICT
	}

	enum Reason {
		REQUIRED,
		EXPLICIT_ENABLE,
		RECOMMENDED,
		CATEGORY_DEFAULT,
		DEPENDENCY,
		EXPLICIT_DISABLE,
		PLATFORM_INCOMPATIBLE,
		EXPLICIT_ENABLE_UNAVAILABLE,
		BLOCKED_BY_DEPENDENCY,
		EXCLUSIVE_CONFLICT,
		PAIRWISE_CONFLICT,
		AUTOMATIC_UNUSED
	}

	record Explanation(Status status, Set<Reason> reasons, Set<String> relatedGroups) {
		public Explanation {
			status = Objects.requireNonNull(status);
			reasons = immutable(reasons);
			relatedGroups = immutable(relatedGroups);
		}

		private static <T> Set<T> immutable(Collection<T> values) {
			if (values == null || values.isEmpty()) return Set.of();
			return Collections.unmodifiableSet(new LinkedHashSet<>(values));
		}
	}
}
