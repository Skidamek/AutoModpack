package pl.skidam.automodpack_core.modpack;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class ModpackJsons {

	/** The immutable policy document of one generation. */
	public static class CompleteModpackContentFields {
		public String modpackId = "";
		public String modpackName = "";
		public String automodpackVersion = "";
		public String loader = "";
		public String loaderVersion = "";
		public String mcVersion = "";
		public Map<String, CategoryFields> categories = Map.of();
		public Map<String, ModpackGroupFields> groups = Map.of();

		public static class CategoryFields {
			public String name = "";
			public String description = "";
			public CategoryPickMode pick = CategoryPickMode.ANY;
		}

		public static class ModpackGroupFields {
			public String name = "";
			public String description = "";
			public String category = "";
			public GroupSelectionMode selection;
			public Set<String> requires = Set.of();
			public Set<String> conflicts = Set.of();
			public Set<String> compatiblePlatforms = Set.of();
			public Map<String, GroupFileFields> files = Map.of();
			/**
			 * Files to merge into the player's own, or null when there are none. They stay out of {@link #files} because
			 * 5.0.0-rc.10 and older install everything in there whole. Those versions refuse a pack that has some, since the
			 * content token covers both maps.
			 */
			public Map<String, GroupFileFields> merges = null;
		}

		public static class GroupFileFields {
			public String size = "";
			public boolean editable;
			public String sha1 = "";
			public String murmur;

			public GroupFileFields() {}

			public GroupFileFields(String size, boolean editable, String sha1, String murmur) {
				this.size = size;
				this.editable = editable;
				this.sha1 = sha1;
				this.murmur = murmur;
			}
		}
	}

	public static class ModpackContentFields {
		public String modpackId = "";
		public String modpackName = "";
		public String automodpackVersion = "";
		public String loader = "";
		public String loaderVersion = "";
		public String mcVersion = "";
		public Set<ModpackContentItem> list;
		public Set<String> selectedGroups = Set.of();
		public GenerationJsons.OwnershipLedgerFields ownershipLedger = new GenerationJsons.OwnershipLedgerFields();
		public String contentToken = "";
		public String policySha1 = "";

		public ModpackContentFields(Set<ModpackContentItem> list) {
			this.list = list;
		}

		public ModpackContentFields() {
			this.list = Set.of();
		}

		public static class MergeSource {
			public String sha1 = "";
			public long size;
			public boolean editable;
			public String murmur;

			public MergeSource() {}

			public MergeSource(String sha1, long size, boolean editable, String murmur) {
				this.sha1 = sha1;
				this.size = size;
				this.editable = editable;
				this.murmur = murmur;
			}

			@Override
			public boolean equals(Object obj) {
				if (this == obj) return true;
				if (!(obj instanceof MergeSource that)) return false;
				return size == that.size && editable == that.editable && Objects.equals(sha1, that.sha1)
						&& Objects.equals(murmur, that.murmur);
			}

			@Override
			public int hashCode() {
				return Objects.hash(sha1, size, editable, murmur);
			}
		}

		public static class ModpackContentItem {
			public final String file;
			public final long size;
			public final boolean editable;
			public final boolean merge;
			public final String sha1;
			public final String murmur;
			/** Non-null when {@link #merge} is true: ordered patch layers across all contributing groups. */
			public final List<MergeSource> mergeSources;

			public ModpackContentItem(String file, long size, boolean editable, String sha1, String murmur) {
				this(file, size, editable, false, sha1, murmur, null);
			}

			public ModpackContentItem(String file, long size, boolean editable, boolean merge, String sha1,
					String murmur, List<MergeSource> mergeSources) {
				this.file = file;
				this.size = size;
				this.editable = editable;
				this.merge = merge;
				this.sha1 = sha1;
				this.murmur = murmur;
				this.mergeSources = mergeSources == null ? null : List.copyOf(mergeSources);
			}

			public List<MergeSource> effectiveMergeSources() {
				if (!merge) return List.of();
				if (mergeSources != null && !mergeSources.isEmpty()) return mergeSources;
				return List.of(new MergeSource(sha1, size, editable, murmur));
			}

			@Override
			public String toString() {
				return String.format(
						Locale.ROOT, "ModpackContentItems(file=%s, size=%s, editable=%s, merge=%s, sha1=%s, murmur=%s)",
						file, size, editable, merge, sha1, murmur);
			}

			@Override
			public boolean equals(Object obj) {
				if (this == obj) return true;
				if (obj == null || getClass() != obj.getClass()) return false;
				ModpackContentItem that = (ModpackContentItem) obj;
				return editable == that.editable && merge == that.merge && size == that.size
						&& Objects.equals(file, that.file) && Objects.equals(sha1, that.sha1)
						&& Objects.equals(murmur, that.murmur) && Objects.equals(mergeSources, that.mergeSources);
			}

			@Override
			public int hashCode() {
				return Objects.hash(file, size, editable, merge, sha1, murmur, mergeSources);
			}
		}

	}
}
