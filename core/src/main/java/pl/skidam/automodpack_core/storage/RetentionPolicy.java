package pl.skidam.automodpack_core.storage;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The one rule for how much history stays restorable, shared by hosted versions, the player's pack versions and the
 * timeline: the newest entries always stay, and so does anything that was still in use within the age window. Age
 * counts from when the next entry replaced an entry, never from when it was made, so a version players ran for months
 * stays restorable after a burst of quick fixes.
 */
public final class RetentionPolicy {
	/** Product choice: the pack versions a rollback can always reach, not a measured limit. */
	public static final int PACK_VERSIONS = 5;

	private final int newest;
	private final Instant replacedAfter;

	private RetentionPolicy(int newest, Instant replacedAfter) {
		if (newest < 1) throw new IllegalArgumentException("Retention must keep at least one entry");
		this.newest = newest;
		this.replacedAfter = replacedAfter;
	}

	/** Keeps the newest entries only, whatever their age. */
	public static RetentionPolicy newest(int newest) {
		return new RetentionPolicy(newest, null);
	}

	/** Keeps the newest entries and every entry replaced less than {@code maxAge} before {@code now}. */
	public static RetentionPolicy newestOrRecent(int newest, Duration maxAge, Instant now) {
		Objects.requireNonNull(maxAge, "maxAge");
		return new RetentionPolicy(newest, Objects.requireNonNull(now, "now").minus(maxAge));
	}

	/**
	 * The index of the oldest entry this policy keeps; everything from there on stays. Entries with the same
	 * {@code state} count once, so going back and forth between two of them never pushes a third out.
	 */
	public <T> int firstKept(List<T> oldestToNewest, Function<T, ?> state, Function<T, Instant> createdAt) {
		Set<Object> states = new HashSet<>();
		int first = oldestToNewest.size();
		while (first > 0) {
			states.add(state.apply(oldestToNewest.get(first - 1)));
			boolean recent = replacedAfter != null && (first == oldestToNewest.size()
					|| createdAt.apply(oldestToNewest.get(first)).isAfter(replacedAfter));
			if (states.size() > newest && !recent) break;
			first--;
		}
		return first;
	}
}
