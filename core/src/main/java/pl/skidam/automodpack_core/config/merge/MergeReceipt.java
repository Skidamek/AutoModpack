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

	/** Refuses stored receipts of any pack that are missing, which only a damaged file has. */
	public static Map<String, Map<String, MergeReceipt>> requireComplete(
			Map<String, Map<String, MergeReceipt>> receipts) {
		for (var pack : receipts.entrySet()) {
			if (pack.getValue() == null || pack.getValue().containsValue(null)) {
				throw new IllegalArgumentException("Merges of " + pack.getKey() + " are incomplete");
			}
		}
		return receipts;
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

	/** The part that describes the file, without what the player turned down. */
	public MergeReceipt inFile() {
		MergeReceipt file = new MergeReceipt();
		file.format = format;
		file.createdFile = createdFile;
		file.settings.putAll(settings);
		file.lists.putAll(lists);
		file.objects.addAll(objects);
		return file;
	}

	/**
	 * The receipt for a file that went back to what {@code file} describes while the player still turns down what
	 * {@code now} says, except what is in the file again. Either may be null.
	 */
	public static MergeReceipt returned(MergeReceipt file, MergeReceipt now) {
		MergeReceipt back = file == null ? new MergeReceipt() : file.inFile();
		if (now == null || back.format != null && back.format != now.format) return back;
		back.format = now.format;
		for (var setting : now.declinedSettings.entrySet()) {
			if (!back.settings.containsKey(setting.getKey())) {
				back.declinedSettings.put(setting.getKey(), setting.getValue());
			}
		}
		for (var list : now.declinedItems.entrySet()) {
			Set<String> items = new LinkedHashSet<>(list.getValue());
			if (back.lists.containsKey(list.getKey())) items.removeAll(back.lists.get(list.getKey()).items.keySet());
			if (!items.isEmpty()) back.declinedItems.put(list.getKey(), items);
		}
		return back;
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
