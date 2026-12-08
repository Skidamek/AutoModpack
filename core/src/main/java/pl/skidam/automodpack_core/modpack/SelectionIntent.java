package pl.skidam.automodpack_core.modpack;

import java.util.Collection;
import java.util.Collections;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import pl.skidam.automodpack_core.fs.OsPaths;

/** Sparse player choice over choosable groups. Empty sets ({@link #DEFAULTS}) follow server defaults, so new RECOMMENDED groups arrive selected. */
public record SelectionIntent(NavigableSet<String> enabled, NavigableSet<String> disabled, ClientPlatform platform) {
	public static final SelectionIntent DEFAULTS = new SelectionIntent(Set.of(), Set.of(), null);

	public static SelectionIntent ofEnabled(Collection<String> enabled) {
		return new SelectionIntent(enabled, Set.of(), null);
	}

	public SelectionIntent(Collection<String> enabled, Collection<String> disabled) {
		this(enabled, disabled, null);
	}

	public SelectionIntent(Collection<String> enabled, Collection<String> disabled, ClientPlatform platform) {
		this(toGroupIdSet(enabled), toGroupIdSet(disabled), platform);
	}

	public SelectionIntent {
		enabled = toGroupIdSet(enabled);
		disabled = toGroupIdSet(disabled);
		if (!Collections.disjoint(enabled, disabled)) {
			Set<String> overlap = new TreeSet<>(enabled);
			overlap.retainAll(disabled);
			throw new IllegalArgumentException("SelectionIntent cannot both enable and disable: " + overlap);
		}
	}

	public boolean isDefaults() {
		return enabled.isEmpty() && disabled.isEmpty();
	}

	/** Returns the same choice carrying a per-pack platform override; null keeps following the detected platform. */
	public SelectionIntent withPlatform(ClientPlatform platform) {
		return new SelectionIntent(enabled, disabled, platform);
	}

	// Equality ignores the platform: recovery flows rebuild intents without it, and ModpackUpdater compares the override separately.
	@Override
	public boolean equals(Object other) {
		if (this == other) return true;
		if (!(other instanceof SelectionIntent intent)) return false;
		return enabled.equals(intent.enabled) && disabled.equals(intent.disabled);
	}

	@Override
	public int hashCode() {
		return Objects.hash(enabled, disabled);
	}

	private static final Pattern IDENTIFIER = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

	public static String requireIdentifier(String id) {
		if (!isValidIdentifier(id)) throw new IllegalArgumentException("Invalid identifier: " + id);
		return id;
	}

	public static boolean isValidIdentifier(String id) {
		return id != null && IDENTIFIER.matcher(id).matches() && !OsPaths.isReservedWindowsDeviceName(id);
	}

	private static NavigableSet<String> toGroupIdSet(Collection<String> values) {
		TreeSet<String> sorted = new TreeSet<>();
		if (values != null) {
			for (String value : values) sorted.add(requireIdentifier(value));
		}
		return Collections.unmodifiableNavigableSet(sorted);
	}
}
