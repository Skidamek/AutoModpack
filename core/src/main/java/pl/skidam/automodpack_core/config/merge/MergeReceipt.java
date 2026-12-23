package pl.skidam.automodpack_core.config.merge;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * What one pack merged into one of the player's config files, so it can be kept in sync and taken back out, and what the
 * player turned down, which outlives the merge. It describes the file as it was left, so it travels with those bytes.
 * Built once by {@link ConfigMerger} and never changed afterwards. Settings are keyed by JSON pointer, and values are
 * kept as the exact text they have in the file.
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
	/** The pack's value of every setting the player had changed when the pack last left the file. */
	public Map<String, String> declinedSettings = new LinkedHashMap<>();
	/** The pack's items the player had removed from each list when the pack last left the file. */
	public Map<String, Set<String>> declinedItems = new LinkedHashMap<>();

	public boolean isEmpty() {
		return !isMerged() && declinedSettings.isEmpty() && declinedItems.isEmpty();
	}

	/** Whether the file has anything of the pack in it, and not only a memory of what the player turned down. */
	public boolean isMerged() {
		return createdFile || !settings.isEmpty() || !lists.isEmpty();
	}

	/** The files among one pack's receipts that have anything of it in them. */
	public static Set<String> mergedPaths(Map<String, MergeReceipt> receipts) {
		Set<String> paths = new TreeSet<>();
		receipts.forEach((path, receipt) -> { if (receipt.isMerged()) paths.add(path); });
		return paths;
	}

	/** What is left once nothing of the pack is in the file: only what the player turned down. */
	MergeReceipt declined() {
		MergeReceipt left = new MergeReceipt();
		if (declinedSettings.isEmpty() && declinedItems.isEmpty()) return left;
		left.format = format;
		left.declinedSettings.putAll(declinedSettings);
		left.declinedItems.putAll(declinedItems);
		return left;
	}

	@Override
	public boolean equals(Object other) {
		return other instanceof MergeReceipt that && format == that.format && createdFile == that.createdFile
				&& settings.equals(that.settings) && lists.equals(that.lists) && objects.equals(that.objects)
				&& declinedSettings.equals(that.declinedSettings) && declinedItems.equals(that.declinedItems);
	}

	@Override
	public int hashCode() {
		return Objects.hash(format, createdFile, settings, lists, objects, declinedSettings, declinedItems);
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

		@Override
		public boolean equals(Object other) {
			return other instanceof Setting that && Objects.equals(previous, that.previous)
					&& Objects.equals(applied, that.applied);
		}

		@Override
		public int hashCode() {
			return Objects.hash(previous, applied);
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

		@Override
		public boolean equals(Object other) {
			return other instanceof ItemList that && Objects.equals(previous, that.previous)
					&& items.equals(that.items);
		}

		@Override
		public int hashCode() {
			return Objects.hash(previous, items);
		}
	}
}
