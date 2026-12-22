package pl.skidam.automodpack_core.modpack.group;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;

public final class GroupSelectionResolver {
	private GroupSelectionResolver() {}

	public record SelectionUpdate(
			SelectionIntent intent,
			ResolvedSelection resolution,
			NavigableSet<String> turnedOff,
			String error,
			boolean turnedOffByConflict) {
		public SelectionUpdate {
			intent = Objects.requireNonNull(intent, "intent");
			turnedOff = turnedOff == null ? Collections.emptyNavigableSet()
					: Collections.unmodifiableNavigableSet(new TreeSet<>(turnedOff));
			error = error == null ? "" : error;
		}

		public SelectionUpdate(SelectionIntent intent, ResolvedSelection resolution, NavigableSet<String> turnedOff,
				String error) {
			this(intent, resolution, turnedOff, error, false);
		}

		public boolean ok() {
			return error.isEmpty() && resolution != null;
		}
	}

	public static ResolvedSelection resolveDefault(GroupManifest manifest, ClientPlatform platform) {
		return resolve(manifest, SelectionIntent.DEFAULTS, platform);
	}

	public static ResolvedSelection resolve(GroupManifest manifest, SelectionIntent intent, ClientPlatform platform) {
		Resolution resolution = new Resolution(manifest, intent, platform);
		resolution.markAvailability();
		resolution.selectRequired();
		resolution.selectChoosable();
		resolution.resolveExclusiveCategories();
		resolution.expandDependencies();
		resolution.rejectConflicts();
		ResolvedSelection resolved = resolution.build();
		if (!resolution.errors.isEmpty()) {
			throw new SelectionResolutionException(resolution.errors.stream().distinct().toList(), resolved);
		}
		return resolved;
	}

	private record Conflicts(Map<String, List<String>> categories, Set<String> pairwise) {}

	private static final class Resolution {
		private final GroupManifest manifest;
		private final SelectionIntent intent;
		private final ClientPlatform platform;
		private final NavigableSet<String> staleGroups = new TreeSet<>();
		private final Map<String, Set<GroupSelection.Reason>> reasons = new LinkedHashMap<>();
		private final Map<String, Set<String>> related = new LinkedHashMap<>();
		private final NavigableSet<String> selected = new TreeSet<>();
		private final NavigableSet<String> coreRoots = new TreeSet<>();
		private final NavigableSet<String> unavailable = new TreeSet<>();
		private final NavigableSet<String> requestedUnavailable = new TreeSet<>();
		private final Map<String, Set<String>> blockedBy = new LinkedHashMap<>();
		private final List<String> errors = new ArrayList<>();
		private final NavigableSet<String> requiredGroups = new TreeSet<>();
		private final NavigableSet<String> dependencyGroups = new TreeSet<>();
		private Map<String, List<String>> exclusiveMembers;
		private Conflicts conflicts;

		Resolution(GroupManifest manifest, SelectionIntent intent, ClientPlatform platform) {
			Objects.requireNonNull(manifest, "manifest");
			Objects.requireNonNull(intent, "selection intent");
			this.manifest = manifest;
			this.intent = intent;
			this.platform = platform;

			Map<String, GroupManifest.Group> groups = manifest.groups();
			for (String id : intent.enabled()) {
				if (!groups.containsKey(id)) staleGroups.add(id);
			}

			for (String id : groups.keySet()) {
				reasons.put(id, new LinkedHashSet<>());
				related.put(id, new LinkedHashSet<>());
			}
		}

		void markAvailability() {
			Map<String, GroupManifest.Group> groups = manifest.groups();
			for (var entry : groups.entrySet()) {
				String id = entry.getKey();
				if (!entry.getValue().supports(platform)) {
					unavailable.add(id);
					reasons.get(id).add(GroupSelection.Reason.PLATFORM_INCOMPATIBLE);
				} else {
					Set<String> badDeps = incompatibleTransitiveDeps(manifest, id, platform);
					if (!badDeps.isEmpty()) blockedBy.put(id, badDeps);
				}
			}
		}

		void selectRequired() {
			Map<String, GroupManifest.Group> groups = manifest.groups();
			for (var entry : groups.entrySet()) {
				String id = entry.getKey();
				GroupManifest.Group group = entry.getValue();
				if (group.selection() != GroupSelectionMode.REQUIRED) continue;
				if (!group.supports(platform)) continue;
				coreRoots.add(id);
				if (blockedBy.containsKey(id)) {
					errors.add(
							"Required group '" + id + "' requires incompatible groups on " + platformLabel(platform)
									+ ": " + String.join(", ", blockedBy.get(id)));
				} else {
					selected.add(id);
					reasons.get(id).add(GroupSelection.Reason.REQUIRED);
				}
			}
		}

		void selectChoosable() {
			Map<String, GroupManifest.Group> groups = manifest.groups();
			for (var entry : groups.entrySet()) {
				String id = entry.getKey();
				GroupManifest.Group group = entry.getValue();
				if (!group.selection().choosable()) continue;
				GroupManifest.Category cat = manifest.categoryOf(id);
				if (cat != null && cat.pick().isExclusive()) continue;

				if (intent.enabled().contains(id)) {
					if (!group.supports(platform)) {
						requestedUnavailable.add(id);
						reasons.get(id).add(GroupSelection.Reason.EXPLICIT_ENABLE_UNAVAILABLE);
					} else if (blockedBy.containsKey(id)) {
						requestedUnavailable.add(id);
						reasons.get(id).add(GroupSelection.Reason.EXPLICIT_ENABLE_UNAVAILABLE);
					} else {
						selected.add(id);
						reasons.get(id).add(GroupSelection.Reason.EXPLICIT_ENABLE);
					}
				} else if (group.selection() == GroupSelectionMode.RECOMMENDED) {
					if (intent.disabled().contains(id)) {
						reasons.get(id).add(GroupSelection.Reason.EXPLICIT_DISABLE);
					} else if (group.supports(platform) && !blockedBy.containsKey(id)) {
						selected.add(id);
						reasons.get(id).add(GroupSelection.Reason.RECOMMENDED);
					}
				}
			}
		}

		void resolveExclusiveCategories() {
			Map<String, GroupManifest.Group> groups = manifest.groups();
			Map<String, GroupManifest.Category> categories = manifest.categories();
			exclusiveMembers = exclusiveCategoryMembers(manifest);
			for (var catEntry : exclusiveMembers.entrySet()) {
				String catId = catEntry.getKey();
				GroupManifest.Category cat = categories.get(catId);
				List<String> compatible = new ArrayList<>();
				for (String id : catEntry.getValue()) {
					GroupManifest.Group group = groups.get(id);
					if (!group.supports(platform) || blockedBy.containsKey(id)) {
						if (intent.enabled().contains(id)) {
							requestedUnavailable.add(id);
							reasons.get(id).add(GroupSelection.Reason.EXPLICIT_ENABLE_UNAVAILABLE);
						}
					} else {
						compatible.add(id);
					}
				}

				List<String> explicit = compatible.stream().filter(intent.enabled()::contains).toList();
				if (explicit.size() > 1) {
					for (String id : explicit) {
						reasons.get(id).add(GroupSelection.Reason.EXCLUSIVE_CONFLICT);
						for (String other : explicit) {
							if (!other.equals(id)) related.get(id).add(other);
						}
					}
					errors.add(
							"Multiple groups selected in exclusive category '" + catId + "': "
									+ String.join(", ", explicit));
				} else if (explicit.size() == 1) {
					String winner = explicit.get(0);
					selected.add(winner);
					reasons.get(winner).add(GroupSelection.Reason.EXPLICIT_ENABLE);
					for (String id : compatible) {
						if (!id.equals(winner) && groups.get(id).selection() == GroupSelectionMode.RECOMMENDED
								&& intent.disabled().contains(id)) {
							reasons.get(id).add(GroupSelection.Reason.EXPLICIT_DISABLE);
						}
					}
				} else {
					List<String> recommended = new ArrayList<>();
					for (String id : compatible) {
						GroupManifest.Group group = groups.get(id);
						if (group.selection() != GroupSelectionMode.RECOMMENDED) continue;
						if (intent.disabled().contains(id)) reasons.get(id).add(GroupSelection.Reason.EXPLICIT_DISABLE);
						else recommended.add(id);
					}
					if (recommended.size() > 1) {
						for (String id : recommended) {
							reasons.get(id).add(GroupSelection.Reason.EXCLUSIVE_CONFLICT);
							for (String other : recommended) {
								if (!other.equals(id)) related.get(id).add(other);
							}
						}
						errors.add(
								"Exclusive category '" + catId + "' has multiple RECOMMENDED defaults: "
										+ String.join(", ", recommended));
					} else if (recommended.size() == 1) {
						String winner = recommended.get(0);
						selected.add(winner);
						reasons.get(winner).add(GroupSelection.Reason.RECOMMENDED);
					} else if (cat.pick() == CategoryPickMode.EXACTLY_ONE && !compatible.isEmpty()) {
						String fallback = null;
						for (String id : compatible) {
							if (!intent.disabled().contains(id)) {
								fallback = id;
								break;
							}
						}
						if (fallback != null) {
							selected.add(fallback);
							reasons.get(fallback).add(GroupSelection.Reason.CATEGORY_DEFAULT);
						} else {
							errors.add("Category '" + catId + "' requires selecting one option");
						}
					}
				}
			}
		}

		void expandDependencies() {
			Map<String, GroupManifest.Group> groups = manifest.groups();
			requiredGroups.addAll(coreRoots);

			ArrayDeque<String> queue = new ArrayDeque<>(selected);
			Set<String> expanded = new HashSet<>();
			while (!queue.isEmpty()) {
				String parent = queue.removeFirst();
				if (!expanded.add(parent)) continue;
				for (String dep : groups.get(parent).requires()) {
					GroupManifest.Group depGroup = groups.get(dep);
					if (depGroup == null) {
						errors.add("Group '" + parent + "' requires missing group '" + dep + "'");
						continue;
					}
					if (!depGroup.supports(platform)) {
						blockedBy.computeIfAbsent(parent, ignored -> new LinkedHashSet<>()).add(dep);
						errors.add(
								"Group '" + parent + "' requires '" + dep + "', which is not available on "
										+ platformLabel(platform));
						continue;
					}
					selected.add(dep);
					dependencyGroups.add(dep);
					reasons.get(dep).add(GroupSelection.Reason.DEPENDENCY);
					related.get(dep).add(parent);
					queue.addLast(dep);
				}
			}
			lockCoreDependencies();
		}

		/** Locks every selected group reachable from the core roots, even those a non-core group reached first. */
		private void lockCoreDependencies() {
			Map<String, GroupManifest.Group> groups = manifest.groups();
			ArrayDeque<String> queue = new ArrayDeque<>(coreRoots);
			Set<String> visited = new HashSet<>();
			while (!queue.isEmpty()) {
				String coreId = queue.removeFirst();
				if (!visited.add(coreId)) continue;
				GroupManifest.Group coreGroup = groups.get(coreId);
				if (coreGroup == null) continue;
				for (String dep : coreGroup.requires()) {
					if (selected.contains(dep) && requiredGroups.add(dep)) queue.addLast(dep);
				}
			}
		}

		void rejectConflicts() {
			Map<String, List<String>> categoryConflicts = new LinkedHashMap<>();
			for (var catEntry : exclusiveMembers.entrySet()) {
				String catId = catEntry.getKey();
				List<String> chosenInCat = new ArrayList<>();
				for (String id : catEntry.getValue()) {
					if (selected.contains(id)) chosenInCat.add(id);
				}
				if (chosenInCat.size() > 1) {
					categoryConflicts.put(catId, chosenInCat);
					errors.add(
							"Exclusive category '" + catId + "' cannot install multiple groups together: "
									+ String.join(", ", chosenInCat));
				}
			}

			Set<String> pairwiseConflicts = new TreeSet<>();
			for (String first : selected) {
				for (String second : manifest.conflictsOf(first)) {
					if (first.compareTo(second) >= 0 || !selected.contains(second)) continue;
					pairwiseConflicts.add(first);
					pairwiseConflicts.add(second);
					reasons.get(first).add(GroupSelection.Reason.PAIRWISE_CONFLICT);
					reasons.get(second).add(GroupSelection.Reason.PAIRWISE_CONFLICT);
					related.get(first).add(second);
					related.get(second).add(first);
					errors.add("Groups '" + first + "' and '" + second + "' conflict with each other");
				}
			}
			conflicts = new Conflicts(categoryConflicts, pairwiseConflicts);
		}

		ResolvedSelection build() {
			Map<String, GroupManifest.Group> groups = manifest.groups();
			NavigableMap<String, GroupResolution> groupResolutions = new TreeMap<>();
			for (var entry : groups.entrySet()) {
				String id = entry.getKey();
				GroupManifest.Group group = entry.getValue();
				String catId = group.category();
				List<String> catConflicts = catId.isEmpty() ? List.of()
						: conflicts.categories().getOrDefault(catId, List.of());

				GroupSelection.Status status;
				if (conflicts.pairwise().contains(id)) {
					status = GroupSelection.Status.CONFLICT;
				} else if (catConflicts.size() > 1 && catConflicts.contains(id)) {
					status = GroupSelection.Status.CONFLICT;
					reasons.get(id).add(GroupSelection.Reason.EXCLUSIVE_CONFLICT);
					for (String other : catConflicts) {
						if (!other.equals(id)) related.get(id).add(other);
					}
				} else if (unavailable.contains(id)) {
					status = GroupSelection.Status.UNAVAILABLE;
				} else if (blockedBy.containsKey(id)) {
					status = GroupSelection.Status.BLOCKED;
					reasons.get(id).add(GroupSelection.Reason.BLOCKED_BY_DEPENDENCY);
					related.get(id).addAll(blockedBy.get(id));
				} else if (selected.contains(id)) {
					status = GroupSelection.Status.SELECTED;
				} else if (reasons.get(id).contains(GroupSelection.Reason.EXPLICIT_DISABLE)) {
					status = GroupSelection.Status.EXCLUDED;
				} else if (reasons.get(id).contains(GroupSelection.Reason.EXCLUSIVE_CONFLICT)) {
					status = GroupSelection.Status.CONFLICT;
				} else {
					status = GroupSelection.Status.AVAILABLE;
					if (group.selection() == GroupSelectionMode.AUTOMATIC) {
						reasons.get(id).add(GroupSelection.Reason.AUTOMATIC_UNUSED);
					}
				}
				groupResolutions.put(id, new GroupResolution(id, status, reasons.get(id), related.get(id)));
			}
			return new ResolvedSelection(
					intent, selected, staleGroups, requiredGroups, dependencyGroups, unavailable, requestedUnavailable,
					groupResolutions);
		}
	}

	public static SelectionUpdate activateGroup(
			GroupManifest manifest,
			SelectionIntent current,
			String groupId,
			ClientPlatform platform) {
		Objects.requireNonNull(manifest, "manifest");
		Objects.requireNonNull(current, "current");
		GroupManifest.Group group = manifest.groups().get(groupId);
		if (group == null) return failure(current, null, "Unknown group: " + groupId);
		if (!group.selection().choosable()) return failure(current, null, "Group cannot be toggled directly");
		ResolvedSelection previous = safeResolve(manifest, current, platform);
		if (previous == null) return failure(current, null, "Current selection is invalid");
		return activateGroup(manifest, current, groupId, platform, previous);
	}

	private static SelectionUpdate activateGroup(
			GroupManifest manifest,
			SelectionIntent current,
			String groupId,
			ClientPlatform platform,
			ResolvedSelection previous) {
		GroupManifest.Group group = manifest.groups().get(groupId);
		GroupManifest.Category category = manifest.categoryOf(groupId);
		if (category != null && category.pick().isExclusive()) {
			return pickInCategory(manifest, current, group.category(), groupId, platform);
		}
		if (!group.supports(platform)) return failure(current, previous, "Not available on this platform");
		Set<String> blockers = incompatibleTransitiveDeps(manifest, groupId, platform);
		if (!blockers.isEmpty()) return failure(current, previous, blockedOn(groupId, blockers, platform));

		Set<String> enabled = new TreeSet<>(current.enabled());
		Set<String> disabled = new TreeSet<>(current.disabled());
		enableGroupTree(manifest, groupId, enabled, disabled, platform);
		Set<String> cleared = new LinkedHashSet<>();
		String conflictError = clearConflictingSelection(
				manifest, previous, manifest.activationClosure(groupId), enabled, disabled, cleared);
		if (!conflictError.isEmpty()) return failure(current, previous, conflictError);

		SelectionIntent nextIntent = new SelectionIntent(enabled, disabled, current.platform());
		return settleTransition(manifest, current, previous, nextIntent, Set.of(groupId), platform, !cleared.isEmpty());
	}

	public static SelectionUpdate toggleGroup(
			GroupManifest manifest,
			SelectionIntent current,
			String groupId,
			ClientPlatform platform) {
		Objects.requireNonNull(manifest, "manifest");
		Objects.requireNonNull(current, "current");
		GroupManifest.Group group = manifest.groups().get(groupId);
		if (group == null) return failure(current, null, "Unknown group: " + groupId);
		if (!group.selection().choosable()) return failure(current, null, "Group cannot be toggled directly");

		GroupManifest.Category category = manifest.categoryOf(groupId);
		ResolvedSelection previous = safeResolve(manifest, current, platform);
		if (previous == null) return failure(current, null, "Current selection is invalid");

		boolean currentlySelected = previous.selectedGroups().contains(groupId);
		if (!currentlySelected) {
			// An unselected group can only sit in the intent as an ask that took no effect here, so toggling forgets the ask; anything else asks for it.
			if (current.enabled().contains(groupId)) {
				Set<String> enabled = new TreeSet<>(current.enabled());
				enabled.remove(groupId);
				Set<String> disabled = new TreeSet<>(current.disabled());
				if (group.selection() == GroupSelectionMode.RECOMMENDED) disabled.add(groupId);
				return settleTransition(
						manifest, current, previous, new SelectionIntent(enabled, disabled, current.platform()),
						Set.of(groupId), platform, false);
			}
			return activateGroup(manifest, current, groupId, platform, previous);
		}

		if (previous.requiredGroups().contains(groupId)) return failure(current, previous, "Always included");
		if (category != null && category.pick().isExclusive()) {
			if (category.pick() == CategoryPickMode.EXACTLY_ONE) {
				return failure(current, previous, "This category requires keeping one option selected");
			}
			return pickInCategory(manifest, current, group.category(), null, platform);
		}

		Set<String> enabled = new TreeSet<>(current.enabled());
		Set<String> disabled = new TreeSet<>(current.disabled());
		Set<String> cascade = selectedDependentsClosure(manifest, previous.selectedGroups(), groupId);
		for (String off : cascade) {
			GroupManifest.Group offGroup = manifest.groups().get(off);
			if (offGroup == null || !offGroup.selection().choosable()) continue;
			if (previous.requiredGroups().contains(off)) {
				return failure(
						current, previous, "Cannot turn off because '" + manifest.displayName(off) + "' is required");
			}
			GroupManifest.Category offCat = manifest.categoryOf(off);
			if (offCat != null && offCat.pick() == CategoryPickMode.EXACTLY_ONE) {
				return failure(
						current, previous, "Cannot turn off mandatory option '" + manifest.displayName(off) + "'");
			}
			enabled.remove(off);
			if (offGroup.selection() == GroupSelectionMode.RECOMMENDED) disabled.add(off);
		}
		// RECOMMENDED groups are on by default, so their enables are redundant.
		pruneEnabledNonExclusive(manifest, enabled, disabled);

		SelectionIntent nextIntent = new SelectionIntent(enabled, disabled, current.platform());
		return settleTransition(manifest, current, previous, nextIntent, Set.of(groupId), platform, false);
	}

	public static SelectionUpdate pickInCategory(
			GroupManifest manifest,
			SelectionIntent current,
			String categoryId,
			String chosenGroupId,
			ClientPlatform platform) {
		Objects.requireNonNull(manifest, "manifest");
		Objects.requireNonNull(current, "current");
		String chosenId = (chosenGroupId == null || chosenGroupId.isEmpty()) ? null : chosenGroupId;
		GroupManifest.Category category = manifest.categories().get(categoryId);
		if (category == null || !category.pick().isExclusive()) {
			return failure(current, null, "Not an exclusive category: " + categoryId);
		}
		if (chosenId == null && category.pick() == CategoryPickMode.EXACTLY_ONE) {
			return failure(current, safeResolve(manifest, current, platform), "Category requires one option");
		}
		if (chosenId != null) {
			GroupManifest.Group chosen = manifest.groups().get(chosenId);
			if (chosen == null || !categoryId.equals(chosen.category())) {
				return failure(current, null, "Group does not belong to category: " + categoryId);
			}
			if (!chosen.supports(platform)) {
				return failure(current, safeResolve(manifest, current, platform), "Not available on this platform");
			}
			Set<String> blockers = incompatibleTransitiveDeps(manifest, chosenId, platform);
			if (!blockers.isEmpty()) {
				return failure(
						current, safeResolve(manifest, current, platform), blockedOn(chosenId, blockers, platform));
			}
		}

		ResolvedSelection previous = safeResolve(manifest, current, platform);
		if (previous == null) return failure(current, null, "Current selection is invalid");

		Set<String> enabled = new TreeSet<>(current.enabled());
		Set<String> disabled = new TreeSet<>(current.disabled());
		List<String> members = manifest.groupsOf(categoryId);

		// Turn off selected dependents outside the category that relied on a displaced sibling.
		for (String sibling : members) {
			if (sibling.equals(chosenId) || !previous.selectedGroups().contains(sibling)) continue;
			for (String dep : selectedDependentsClosure(manifest, previous.selectedGroups(), sibling)) {
				GroupManifest.Group depGroup = manifest.groups().get(dep);
				if (depGroup != null && !categoryId.equals(depGroup.category()) && depGroup.selection().choosable()
						&& !previous.requiredGroups().contains(dep)) {
					enabled.remove(dep);
					if (depGroup.selection() == GroupSelectionMode.RECOMMENDED) disabled.add(dep);
				}
			}
		}

		for (String sibling : members) {
			enabled.remove(sibling);
			disabled.remove(sibling);
		}

		boolean clearedConflicts = false;
		if (chosenId == null) {
			for (String sibling : members) {
				GroupManifest.Group siblingGroup = manifest.groups().get(sibling);
				if (siblingGroup != null && siblingGroup.supports(platform)
						&& siblingGroup.selection() == GroupSelectionMode.RECOMMENDED) {
					disabled.add(sibling);
				}
			}
		} else {
			enableGroupTree(manifest, chosenId, enabled, disabled, platform);
			Set<String> cleared = new LinkedHashSet<>();
			String conflictError = clearConflictingSelection(
					manifest, previous, manifest.activationClosure(chosenId), enabled, disabled, cleared);
			if (!conflictError.isEmpty()) return failure(current, previous, conflictError);
			clearedConflicts = !cleared.isEmpty();
			// Drop the enable when the defaults already select it.
			Set<String> probeEnabled = new TreeSet<>(enabled);
			probeEnabled.remove(chosenId);
			try {
				ResolvedSelection probe = resolve(
						manifest, new SelectionIntent(probeEnabled, disabled, current.platform()), platform);
				if (probe.selectedGroups().contains(chosenId)) enabled.remove(chosenId);
			} catch (SelectionResolutionException ignored) {
				// A probe that cannot resolve leaves the chosen group enabled.
			}
		}

		SelectionIntent nextIntent = new SelectionIntent(enabled, disabled, current.platform());
		Set<String> suppressed = chosenId == null ? Set.copyOf(members) : Set.of(chosenId);
		return settleTransition(manifest, current, previous, nextIntent, suppressed, platform, clearedConflicts);
	}

	/** The category members a select-all / clear-all acts on: choosable, not locked by the core pack, and not platform-excluded. Enabling filters installability on its own. */
	public static List<String> bulkToggleTargets(
			GroupManifest manifest,
			GroupSelection resolution,
			String categoryId,
			ClientPlatform platform) {
		List<String> targets = new ArrayList<>();
		for (String id : manifest.groupsOf(categoryId)) {
			GroupManifest.Group group = manifest.groups().get(id);
			if (group == null || !group.selection().choosable() || !group.supports(platform)) continue;
			if (resolution != null && resolution.requiredGroups().contains(id)) continue;
			targets.add(id);
		}
		return targets;
	}

	public static SelectionUpdate setCategoryAll(
			GroupManifest manifest,
			SelectionIntent current,
			String categoryId,
			boolean selectAll,
			ClientPlatform platform) {
		Objects.requireNonNull(manifest, "manifest");
		Objects.requireNonNull(current, "current");
		GroupManifest.Category category = manifest.categories().get(categoryId);
		if (category == null || category.pick().isExclusive()) {
			return failure(current, null, "Bulk toggle is only valid on ANY categories");
		}

		ResolvedSelection previous = safeResolve(manifest, current, platform);
		if (previous == null) return failure(current, null, "Current selection is invalid");

		Set<String> enabled = new TreeSet<>(current.enabled());
		Set<String> disabled = new TreeSet<>(current.disabled());
		List<String> members = bulkToggleTargets(manifest, previous, categoryId, platform);

		boolean clearedConflicts = false;
		if (selectAll) {
			Set<String> activating = new LinkedHashSet<>();
			for (String id : members) {
				// Enabling asks for content to install here, so a member whose dependency is unavailable stays out.
				if (!installable(manifest, id, platform)) continue;
				enableGroupTree(manifest, id, enabled, disabled, platform);
				activating.addAll(manifest.activationClosure(id));
			}
			Set<String> cleared = new LinkedHashSet<>();
			String conflictError = clearConflictingSelection(
					manifest, previous, activating, enabled, disabled, cleared);
			if (!conflictError.isEmpty()) return failure(current, previous, conflictError);
			clearedConflicts = !cleared.isEmpty();
		} else {
			Set<String> toClear = new LinkedHashSet<>();
			for (String id : members) {
				GroupManifest.Group g = manifest.groups().get(id);
				if (previous.selectedGroups().contains(id)) {
					toClear.addAll(selectedDependentsClosure(manifest, previous.selectedGroups(), id));
				} else {
					enabled.remove(id);
					if (g.selection() == GroupSelectionMode.RECOMMENDED) disabled.add(id);
				}
			}
			for (String off : toClear) {
				GroupManifest.Group offGroup = manifest.groups().get(off);
				if (offGroup == null || !offGroup.selection().choosable() || previous.requiredGroups().contains(off)) {
					continue;
				}
				GroupManifest.Category offCat = manifest.categoryOf(off);
				if (offCat != null && offCat.pick() == CategoryPickMode.EXACTLY_ONE) {
					return failure(
							current, previous, "Cannot clear because '" + manifest.displayName(off) + "' is mandatory");
				}
				enabled.remove(off);
				if (offGroup.selection() == GroupSelectionMode.RECOMMENDED) disabled.add(off);
			}
		}

		SelectionIntent nextIntent = new SelectionIntent(enabled, disabled, current.platform());
		Set<String> suppressed = new HashSet<>(manifest.groupsOf(categoryId));
		return settleTransition(manifest, current, previous, nextIntent, suppressed, platform, clearedConflicts);
	}

	/** Whether the player overrode any of this category's groups. */
	public static boolean categoryModified(GroupManifest manifest, SelectionIntent intent, String categoryId) {
		for (String id : manifest.groupsOf(categoryId)) {
			if (intent.enabled().contains(id) || intent.disabled().contains(id)) return true;
		}
		return false;
	}

	/** Drops the player's overrides in one category, so its groups go back to server defaults. */
	public static SelectionUpdate resetCategory(
			GroupManifest manifest,
			SelectionIntent current,
			String categoryId,
			ClientPlatform platform) {
		Objects.requireNonNull(manifest, "manifest");
		Objects.requireNonNull(current, "current");
		ResolvedSelection previous = safeResolve(manifest, current, platform);
		if (previous == null) return failure(current, null, "Current selection is invalid");

		List<String> members = manifest.groupsOf(categoryId);
		Set<String> enabled = new TreeSet<>(current.enabled());
		Set<String> disabled = new TreeSet<>(current.disabled());
		members.forEach(enabled::remove);
		members.forEach(disabled::remove);
		SelectionIntent nextIntent = new SelectionIntent(enabled, disabled, current.platform());
		return settleTransition(manifest, current, previous, nextIntent, new HashSet<>(members), platform, false);
	}

	public static SelectionUpdate withPlatform(
			GroupManifest manifest,
			SelectionIntent current,
			ClientPlatform override,
			ClientPlatform effectivePlatform) {
		Objects.requireNonNull(manifest, "manifest");
		Objects.requireNonNull(current, "current");
		ResolvedSelection previous = safeResolve(manifest, current, effectivePlatform);
		SelectionIntent nextIntent = current.withPlatform(override);
		try {
			return new SelectionUpdate(
					nextIntent, resolve(manifest, nextIntent, effectivePlatform), Collections.emptyNavigableSet(), "");
		} catch (SelectionResolutionException e) {
			return new SelectionUpdate(
					current, previous, Collections.emptyNavigableSet(), String.join("; ", e.errors()));
		}
	}

	private static SelectionUpdate settleTransition(
			GroupManifest manifest,
			SelectionIntent previousIntent,
			ResolvedSelection previous,
			SelectionIntent candidateIntent,
			Set<String> suppressFromNotice,
			ClientPlatform platform,
			boolean turnedOffByConflict) {
		try {
			ResolvedSelection next = resolve(manifest, candidateIntent, platform);
			NavigableSet<String> turnedOff = new TreeSet<>();
			for (String id : previous.selectedGroups()) {
				if (next.selectedGroups().contains(id) || suppressFromNotice.contains(id)) continue;
				GroupManifest.Group g = manifest.groups().get(id);
				if (g != null && !g.selection().automatic()) turnedOff.add(id);
			}
			return new SelectionUpdate(
					candidateIntent, next, turnedOff, "", turnedOffByConflict && !turnedOff.isEmpty());
		} catch (SelectionResolutionException e) {
			String msg = e.errors().isEmpty() ? "Selection cannot be resolved" : e.errors().get(0);
			return new SelectionUpdate(previousIntent, previous, Collections.emptyNavigableSet(), msg);
		}
	}

	private static void enableGroupTree(
			GroupManifest manifest,
			String groupId,
			Set<String> enabled,
			Set<String> disabled,
			ClientPlatform platform) {
		GroupManifest.Group target = manifest.groups().get(groupId);
		if (target.selection() == GroupSelectionMode.OPTIONAL) enabled.add(groupId);
		disabled.remove(groupId);

		// Clear disabled on dependencies and make room in exclusive categories.
		ArrayDeque<String> queue = new ArrayDeque<>(target.requires());
		Set<String> visited = new HashSet<>();
		visited.add(groupId);
		while (!queue.isEmpty()) {
			String depId = queue.removeFirst();
			if (!visited.add(depId)) continue;
			GroupManifest.Group dep = manifest.groups().get(depId);
			if (dep == null || !dep.supports(platform)) continue;
			disabled.remove(depId);
			GroupManifest.Category depCat = manifest.categoryOf(depId);
			if (depCat != null && depCat.pick().isExclusive()) {
				for (String sibling : manifest.groupsOf(dep.category())) {
					if (!sibling.equals(depId)) enabled.remove(sibling);
				}
				if (dep.selection().choosable()) enabled.add(depId);
			}
			queue.addAll(dep.requires());
		}
	}

	private static void pruneEnabledNonExclusive(GroupManifest manifest, Set<String> enabled, Set<String> disabled) {
		Iterator<String> it = enabled.iterator();
		while (it.hasNext()) {
			String id = it.next();
			GroupManifest.Group g = manifest.groups().get(id);
			if (g == null) continue;
			GroupManifest.Category cat = manifest.categoryOf(id);
			if ((cat == null || !cat.pick().isExclusive()) && g.selection() == GroupSelectionMode.RECOMMENDED) {
				it.remove();
			}
		}
	}

	private static Set<String> selectedDependentsClosure(
			GroupManifest manifest,
			Set<String> selectedGroups,
			String targetId) {
		Set<String> closure = new LinkedHashSet<>();
		closure.add(targetId);
		boolean changed = true;
		while (changed) {
			changed = false;
			for (String candidate : selectedGroups) {
				if (closure.contains(candidate)) continue;
				GroupManifest.Group g = manifest.groups().get(candidate);
				if (g == null) continue;
				for (String dep : g.requires()) {
					if (closure.contains(dep)) {
						closure.add(candidate);
						changed = true;
						break;
					}
				}
			}
		}
		return closure;
	}

	/** Turns off selected groups that conflict with the ones being activated; refuses when a REQUIRED root locks one of them. */
	private static String clearConflictingSelection(
			GroupManifest manifest,
			ResolvedSelection previous,
			Set<String> activating,
			Set<String> enabled,
			Set<String> disabled,
			Set<String> cleared) {
		for (String activated : activating) {
			for (String conflicting : manifest.conflictsOf(activated)) {
				if (!previous.selectedGroups().contains(conflicting)) continue;
				GroupManifest.Group other = manifest.groups().get(conflicting);
				if (other == null) continue;
				if (previous.requiredGroups().contains(conflicting)) {
					return "Cannot select '" + manifest.displayName(activated) + "' because '"
							+ manifest.displayName(conflicting) + "' is required and conflicts with it";
				}
				for (String off : selectedDependentsClosure(manifest, previous.selectedGroups(), conflicting)) {
					GroupManifest.Group offGroup = manifest.groups().get(off);
					if (offGroup == null) continue;
					if (previous.requiredGroups().contains(off)) {
						return "Cannot select '" + manifest.displayName(activated) + "' because '"
								+ manifest.displayName(off) + "' is required and depends on '"
								+ manifest.displayName(conflicting) + "'";
					}
					if (!offGroup.selection().choosable()) continue;
					enabled.remove(off);
					GroupManifest.Category offCat = manifest.categoryOf(off);
					if (offGroup.selection() == GroupSelectionMode.RECOMMENDED
							|| (offCat != null && offCat.pick() == CategoryPickMode.EXACTLY_ONE)) {
						disabled.add(off);
					}
					cleared.add(off);
				}
			}
		}
		return "";
	}

	private static SelectionUpdate failure(SelectionIntent current, ResolvedSelection fallback, String message) {
		return new SelectionUpdate(current, fallback, Collections.emptyNavigableSet(), message);
	}

	private static ResolvedSelection safeResolve(
			GroupManifest manifest,
			SelectionIntent intent,
			ClientPlatform platform) {
		try {
			return resolve(manifest, intent, platform);
		} catch (SelectionResolutionException e) {
			return e.resolution();
		}
	}

	private static Set<String> incompatibleTransitiveDeps(
			GroupManifest manifest,
			String groupId,
			ClientPlatform platform) {
		Set<String> bad = new LinkedHashSet<>();
		ArrayDeque<String> queue = new ArrayDeque<>(manifest.groups().get(groupId).requires());
		Set<String> visited = new HashSet<>();
		while (!queue.isEmpty()) {
			String depId = queue.removeFirst();
			if (!visited.add(depId)) continue;
			GroupManifest.Group dep = manifest.groups().get(depId);
			if (dep == null) continue;
			if (!dep.supports(platform)) bad.add(depId);
			queue.addAll(dep.requires());
		}
		return bad;
	}

	/** Whether this platform can install the group at all: it supports the platform and every transitive dependency does too. */
	private static boolean installable(GroupManifest manifest, String groupId, ClientPlatform platform) {
		GroupManifest.Group group = manifest.groups().get(groupId);
		return group != null && group.supports(platform)
				&& incompatibleTransitiveDeps(manifest, groupId, platform).isEmpty();
	}

	private static String blockedOn(String groupId, Set<String> blockers, ClientPlatform platform) {
		return "Group '" + groupId + "' is blocked on " + platformLabel(platform) + " by: "
				+ String.join(", ", blockers);
	}

	private static Map<String, List<String>> exclusiveCategoryMembers(GroupManifest manifest) {
		Map<String, List<String>> members = new LinkedHashMap<>();
		for (var entry : manifest.categories().entrySet()) {
			if (entry.getValue().pick().isExclusive()) members.put(entry.getKey(), new ArrayList<>());
		}
		if (members.isEmpty()) return Map.of();
		for (var entry : manifest.groups().entrySet()) {
			String catId = entry.getValue().category();
			List<String> list = members.get(catId);
			if (list != null) list.add(entry.getKey());
		}
		return members;
	}

	private static String platformLabel(ClientPlatform platform) {
		return platform == null ? "undetected platform" : platform.id();
	}
}
