package pl.skidam.automodpack_core.modpack.group;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.modpack.SelectionIntent;

public record ResolvedSelection(
		SelectionIntent intent,
		NavigableSet<String> selectedGroups,
		NavigableSet<String> staleGroups,
		NavigableSet<String> requiredGroups,
		NavigableSet<String> dependencyGroups,
		NavigableSet<String> unavailableGroups,
		NavigableSet<String> requestedUnavailableGroups,
		NavigableMap<String, Explanation> explanations) implements GroupSelection {
	public ResolvedSelection(SelectionIntent intent, Collection<String> selectedGroups,
			Collection<String> staleGroups) {
		this(intent, immutableSet(selectedGroups), immutableSet(staleGroups), immutableSet(Set.of()),
				immutableSet(Set.of()), immutableSet(Set.of()), immutableSet(Set.of()), immutableMap(Map.of()));
	}

	public ResolvedSelection {
		intent = Objects.requireNonNull(intent);
		selectedGroups = immutableSet(selectedGroups);
		staleGroups = immutableSet(staleGroups);
		requiredGroups = immutableSet(requiredGroups);
		dependencyGroups = immutableSet(dependencyGroups);
		unavailableGroups = immutableSet(unavailableGroups);
		requestedUnavailableGroups = immutableSet(requestedUnavailableGroups);
		explanations = immutableMap(explanations);
	}

	@Override
	public Explanation explanation(String groupId) {
		return explanations.get(groupId);
	}

	private static NavigableSet<String> immutableSet(Collection<String> values) {
		TreeSet<String> sorted = new TreeSet<>();
		if (values != null) sorted.addAll(values);
		return Collections.unmodifiableNavigableSet(sorted);
	}

	private static NavigableMap<String, Explanation> immutableMap(Map<String, Explanation> values) {
		TreeMap<String, Explanation> sorted = new TreeMap<>();
		if (values != null) sorted.putAll(values);
		return Collections.unmodifiableNavigableMap(sorted);
	}
}
