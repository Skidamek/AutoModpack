package pl.skidam.automodpack_core.modpack.group;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeSet;

record GroupResolution(
		String groupId,
		GroupSelection.Status status,
		NavigableSet<GroupSelection.Reason> reasons,
		NavigableSet<String> relatedGroups) {
	public GroupResolution(String groupId, GroupSelection.Status status, Collection<GroupSelection.Reason> reasons,
			Collection<String> relatedGroups) {
		this(groupId, status, immutableReasons(reasons), immutableStrings(relatedGroups));
	}

	public GroupResolution {
		groupId = Objects.requireNonNull(groupId);
		status = Objects.requireNonNull(status);
		reasons = immutableReasons(reasons);
		relatedGroups = immutableStrings(relatedGroups);
	}

	private static NavigableSet<GroupSelection.Reason> immutableReasons(Collection<GroupSelection.Reason> values) {
		TreeSet<GroupSelection.Reason> sorted = new TreeSet<>(Comparator.comparing(Enum::name));
		if (values != null) sorted.addAll(values);
		return Collections.unmodifiableNavigableSet(sorted);
	}

	private static NavigableSet<String> immutableStrings(Collection<String> values) {
		TreeSet<String> sorted = new TreeSet<>();
		if (values != null) sorted.addAll(values);
		return Collections.unmodifiableNavigableSet(sorted);
	}
}
