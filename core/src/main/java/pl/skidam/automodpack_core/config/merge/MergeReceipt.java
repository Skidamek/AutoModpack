package pl.skidam.automodpack_core.config.merge;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * What one pack merged into one of the player's config files, so it can be kept in sync and taken back out. Built once
 * by {@link ConfigMerger} and never changed afterwards. Settings are keyed by JSON pointer, and values are kept as the
 * exact text they have in the file.
 */
public class MergeReceipt {
	/** The format the file was read in, or null when nothing in it was readable yet. */
	public MergeFormat format;
	/** True when AutoModpack created the file. */
	public boolean createdFile;
	public Map<String, Setting> settings = new LinkedHashMap<>();
	public Map<String, ItemList> lists = new LinkedHashMap<>();
	/** Objects and sections AutoModpack created to hold settings. */
	public Set<String> objects = new LinkedHashSet<>();

	public boolean isEmpty() {
		return !createdFile && settings.isEmpty() && lists.isEmpty();
	}

	/** One value the pack sets. */
	public static class Setting {
		/** The player's own value, or null when the setting was absent. */
		public String previous;
		/** The value the pack last set, or null when it needed an object here to hold its own settings. */
		public String applied;

		public Setting() {}

		Setting(String previous, String applied) {
			this.previous = previous;
			this.applied = applied;
		}
	}

	/** One list the pack adds items to. */
	public static class ItemList {
		/** The player's own list, or null when AutoModpack created it. */
		public String previous;
		/** Every item the pack asked for, and whether the one in the file was put there by AutoModpack. */
		public Map<String, Boolean> items = new LinkedHashMap<>();

		public ItemList() {}

		ItemList(String previous) {
			this.previous = previous;
		}
	}
}
