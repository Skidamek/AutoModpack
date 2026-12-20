package pl.skidam.automodpack_core.config.merge;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Durable per-pack, per-path receipt of what AutoModpack merged into a player's config file.
 * Uses mutable no-arg fields for Gson 2.8.9 compatibility.
 */
public class MergeReceipt {
	/** True when the target file did not exist before AutoModpack created it. */
	public boolean createdFile = false;
	/** Scalar keys managed by AutoModpack, keyed by format-specific key or escaped JSON pointer. */
	public Map<String, ScalarEntry> scalars = new LinkedHashMap<>();
	/** List keys managed by AutoModpack, keyed by format-specific key or escaped JSON pointer. */
	public Map<String, ListEntry> lists = new LinkedHashMap<>();

	public MergeReceipt() {}

	public boolean isEmpty() {
		return !createdFile && (scalars == null || scalars.isEmpty()) && (lists == null || lists.isEmpty());
	}

	public MergeReceipt copy() {
		MergeReceipt copy = new MergeReceipt();
		copy.createdFile = this.createdFile;
		if (this.scalars != null) {
			for (var entry : this.scalars.entrySet()) {
				copy.scalars.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().copy());
			}
		}
		if (this.lists != null) {
			for (var entry : this.lists.entrySet()) {
				copy.lists.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().copy());
			}
		}
		return copy;
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj) return true;
		if (!(obj instanceof MergeReceipt that)) return false;
		return createdFile == that.createdFile && Objects.equals(scalars, that.scalars)
				&& Objects.equals(lists, that.lists);
	}

	@Override
	public int hashCode() {
		return Objects.hash(createdFile, scalars, lists);
	}

	public static class ScalarEntry {
		public boolean hadPrevious = false;
		public String previous = null;
		public String applied = null;
		public boolean userOverridden = false;

		public ScalarEntry() {}

		public ScalarEntry(boolean hadPrevious, String previous, String applied, boolean userOverridden) {
			this.hadPrevious = hadPrevious;
			this.previous = previous;
			this.applied = applied;
			this.userOverridden = userOverridden;
		}

		public ScalarEntry copy() {
			return new ScalarEntry(hadPrevious, previous, applied, userOverridden);
		}

		@Override
		public boolean equals(Object obj) {
			if (this == obj) return true;
			if (!(obj instanceof ScalarEntry that)) return false;
			return hadPrevious == that.hadPrevious && userOverridden == that.userOverridden
					&& Objects.equals(previous, that.previous) && Objects.equals(applied, that.applied);
		}

		@Override
		public int hashCode() {
			return Objects.hash(hadPrevious, previous, applied, userOverridden);
		}
	}

	public static class ListEntry {
		public boolean hadPrevious = false;
		public Set<String> applied = new LinkedHashSet<>();
		public Set<String> userRemoved = new LinkedHashSet<>();

		public ListEntry() {}

		public ListEntry(boolean hadPrevious, Set<String> applied, Set<String> userRemoved) {
			this.hadPrevious = hadPrevious;
			if (applied != null) this.applied.addAll(applied);
			if (userRemoved != null) this.userRemoved.addAll(userRemoved);
		}

		public ListEntry copy() {
			return new ListEntry(hadPrevious, applied, userRemoved);
		}

		@Override
		public boolean equals(Object obj) {
			if (this == obj) return true;
			if (!(obj instanceof ListEntry that)) return false;
			return hadPrevious == that.hadPrevious && Objects.equals(applied, that.applied)
					&& Objects.equals(userRemoved, that.userRemoved);
		}

		@Override
		public int hashCode() {
			return Objects.hash(hadPrevious, applied, userRemoved);
		}
	}
}
