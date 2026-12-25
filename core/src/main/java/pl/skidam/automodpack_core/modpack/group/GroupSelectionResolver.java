package pl.skidam.automodpack_core.modpack.group;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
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
import java.util.function.BiFunction;

import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;

public final class GroupSelectionResolver {
	private GroupSelectionResolver() {}

	/** One edit: its new intent, how that intent resolves, and the groups the edit turned off. */
	public record SelectionUpdate(
			SelectionIntent intent,
			ResolvedSelection resolution,
			NavigableSet<String> turnedOff,
			String error,
			boolean turnedOffByConflict) {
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

	private static final class Resolution {
		private final GroupManifest manifest;
		private final Map<String, GroupManifest.Group> groups;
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
		private final Map<String, List<String>> exclusiveMembers = new LinkedHashMap<>();
		private final Map<String, List<String>> categoryConflicts = new LinkedHashMap<>();
		private final Set<String> pairwiseConflicts = new TreeSet<>();

		Resolution(GroupManifest manifest, SelectionIntent intent, ClientPlatform platform) {
			Objects.requireNonNull(manifest, "manifest");
			Objects.requireNonNull(intent, "selection intent");
			this.manifest = manifest;
			this.groups = manifest.groups();
			this.intent = intent;
			this.platform = platform;
			manifest.categories().forEach((id, category) -> {
				if (category.pick().isExclusive()) exclusiveMembers.put(id, manifest.groupsOf(id));
			});
			for (String id : intent.enabled()) {
				if (!groups.containsKey(id)) staleGroups.add(id);
			}

			for (String id : groups.keySet()) {
				reasons.put(id, new LinkedHashSet<>());
				related.put(id, new LinkedHashSet<>());
			}
		}

		private boolean installable(String id) {
			return groups.get(id).supports(platform) && !blockedBy.containsKey(id);
		}

		private void select(String id, GroupSelection.Reason reason) {
			selected.add(id);
			reasons.get(id).add(reason);
		}

		private void markUnavailableAsk(String id) {
			requestedUnavailable.add(id);
			reasons.get(id).add(GroupSelection.Reason.EXPLICIT_ENABLE_UNAVAILABLE);
		}

		private void markExclusiveConflict(String id, List<String> rivals) {
			reasons.get(id).add(GroupSelection.Reason.EXCLUSIVE_CONFLICT);
			for (String rival : rivals) {
				if (!rival.equals(id)) related.get(id).add(rival);
			}
		}

		void markAvailability() {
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
					select(id, GroupSelection.Reason.REQUIRED);
				}
			}
		}

		void selectChoosable() {
			for (var entry : groups.entrySet()) {
				String id = entry.getKey();
				GroupManifest.Group group = entry.getValue();
				if (!group.selection().choosable()) continue;
				GroupManifest.Category cat = manifest.categoryOf(id);
				if (cat != null && cat.pick().isExclusive()) continue;

				if (intent.enabled().contains(id)) {
					if (installable(id)) select(id, GroupSelection.Reason.EXPLICIT_ENABLE);
					else markUnavailableAsk(id);
				} else if (group.selection() == GroupSelectionMode.RECOMMENDED) {
					if (intent.disabled().contains(id)) {
						reasons.get(id).add(GroupSelection.Reason.EXPLICIT_DISABLE);
					} else if (installable(id)) {
						select(id, GroupSelection.Reason.RECOMMENDED);
					}
				}
			}
		}

		void resolveExclusiveCategories() {
			for (var entry : exclusiveMembers.entrySet()) {
				String category = entry.getKey();
				List<String> compatible = new ArrayList<>();
				for (String id : entry.getValue()) {
					if (installable(id)) {
						compatible.add(id);
					} else if (intent.enabled().contains(id)) {
						markUnavailableAsk(id);
					}
				}
				List<String> explicit = compatible.stream().filter(intent.enabled()::contains).toList();
				if (explicit.size() > 1) {
					for (String id : explicit) markExclusiveConflict(id, explicit);
					errors.add(
							"Multiple groups selected in exclusive category '" + category + "': "
									+ String.join(", ", explicit));
					continue;
				}
				List<String> recommended = new ArrayList<>();
				for (String id : compatible) {
					if (explicit.contains(id) || groups.get(id).selection() != GroupSelectionMode.RECOMMENDED) continue;
					if (intent.disabled().contains(id)) reasons.get(id).add(GroupSelection.Reason.EXPLICIT_DISABLE);
					else recommended.add(id);
				}
				if (explicit.size() == 1) {
					select(explicit.get(0), GroupSelection.Reason.EXPLICIT_ENABLE);
				} else if (recommended.size() > 1) {
					for (String id : recommended) markExclusiveConflict(id, recommended);
					errors.add(
							"Exclusive category '" + category + "' has multiple RECOMMENDED defaults: "
									+ String.join(", ", recommended));
				} else if (recommended.size() == 1) {
					select(recommended.get(0), GroupSelection.Reason.RECOMMENDED);
				} else
					if (manifest.categories().get(category).pick() == CategoryPickMode.EXACTLY_ONE
							&& !compatible.isEmpty()) {
								compatible.stream()
										.filter(id -> !intent.disabled().contains(id))
										.findFirst()
										.ifPresentOrElse(
												id -> select(id, GroupSelection.Reason.CATEGORY_DEFAULT),
												() -> errors.add(
														"Category '" + category + "' requires selecting one option"));
							}
			}
		}

		void expandDependencies() {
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
			for (var catEntry : exclusiveMembers.entrySet()) {
				String catId = catEntry.getKey();
				List<String> chosenInCat = catEntry.getValue().stream().filter(selected::contains).toList();
				if (chosenInCat.size() > 1) {
					categoryConflicts.put(catId, chosenInCat);
					errors.add(
							"Exclusive category '" + catId + "' cannot install multiple groups together: "
									+ String.join(", ", chosenInCat));
				}
			}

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
		}

		ResolvedSelection build() {
			NavigableMap<String, GroupSelection.Explanation> explanations = new TreeMap<>();
			for (var entry : groups.entrySet()) {
				String id = entry.getKey();
				GroupManifest.Group group = entry.getValue();
				List<String> rivals = categoryConflicts.getOrDefault(group.category(), List.of());

				GroupSelection.Status status;
				if (pairwiseConflicts.contains(id)) {
					status = GroupSelection.Status.CONFLICT;
				} else if (rivals.contains(id)) {
					status = GroupSelection.Status.CONFLICT;
					markExclusiveConflict(id, rivals);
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
				Set<GroupSelection.Reason> sorted = new TreeSet<>(Comparator.comparing(Enum::name));
				sorted.addAll(reasons.get(id));
				explanations.put(id, new GroupSelection.Explanation(status, sorted, new TreeSet<>(related.get(id))));
			}
			return new ResolvedSelection(
					intent, selected, staleGroups, requiredGroups, dependencyGroups, unavailable, requestedUnavailable,
					explanations);
		}
	}

	public static SelectionUpdate activateGroup(
			GroupManifest manifest,
			SelectionIntent current,
			String groupId,
			ClientPlatform platform) {
		return editGroup(manifest, current, groupId, platform, Edit::activate);
	}

	public static SelectionUpdate toggleGroup(
			GroupManifest manifest,
			SelectionIntent current,
			String groupId,
			ClientPlatform platform) {
		return editGroup(manifest, current, groupId, platform, Edit::toggle);
	}

	private static SelectionUpdate editGroup(
			GroupManifest manifest,
			SelectionIntent current,
			String groupId,
			ClientPlatform platform,
			BiFunction<Edit, String, SelectionUpdate> change) {
		Objects.requireNonNull(manifest, "manifest");
		GroupManifest.Group group = manifest.groups().get(groupId);
		if (group == null) return refused(current, "Unknown group: " + groupId);
		if (!group.selection().choosable()) return refused(current, "Group cannot be toggled directly");
		Edit edit = new Edit(manifest, current, platform);
		return edit.previous == null ? edit.refusedInvalid() : change.apply(edit, groupId);
	}

	public static SelectionUpdate pickInCategory(
			GroupManifest manifest,
			SelectionIntent current,
			String categoryId,
			String chosenGroupId,
			ClientPlatform platform) {
		Objects.requireNonNull(manifest, "manifest");
		GroupManifest.Category category = manifest.categories().get(categoryId);
		if (category == null || !category.pick().isExclusive()) {
			return refused(current, "Not an exclusive category: " + categoryId);
		}
		return new Edit(manifest, current, platform)
				.pick(categoryId, category, chosenGroupId == null || chosenGroupId.isEmpty() ? null : chosenGroupId);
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
		GroupManifest.Category category = manifest.categories().get(categoryId);
		if (category == null || category.pick().isExclusive()) {
			return refused(current, "Bulk toggle is only valid on ANY categories");
		}
		Edit edit = new Edit(manifest, current, platform);
		return edit.previous == null ? edit.refusedInvalid() : edit.setAll(categoryId, selectAll);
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
		Edit edit = new Edit(manifest, current, platform);
		if (edit.previous == null) return edit.refusedInvalid();
		List<String> members = manifest.groupsOf(categoryId);
		members.forEach(edit::forget);
		return edit.settle(members);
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

	private static SelectionUpdate refused(SelectionIntent current, String message) {
		return new SelectionUpdate(current, null, Collections.emptyNavigableSet(), message);
	}

	/** One player edit under way: the selection it starts from, and the choices it has changed so far. */
	private static final class Edit {
		private final GroupManifest manifest;
		private final SelectionIntent current;
		private final ClientPlatform platform;
		/** The selection as it stands, as far as it resolves. */
		private final ResolvedSelection previous;
		private final Set<String> enabled;
		private final Set<String> disabled;
		private boolean clearedConflicts;

		private Edit(GroupManifest manifest, SelectionIntent current, ClientPlatform platform) {
			this.manifest = manifest;
			this.current = Objects.requireNonNull(current, "current");
			this.platform = platform;
			this.previous = safeResolve(manifest, current, platform);
			this.enabled = new TreeSet<>(current.enabled());
			this.disabled = new TreeSet<>(current.disabled());
		}

		private SelectionUpdate activate(String groupId) {
			GroupManifest.Category category = manifest.categoryOf(groupId);
			if (category != null && category.pick().isExclusive()) {
				return pick(manifest.groups().get(groupId).category(), category, groupId);
			}
			String unavailable = unavailable(groupId);
			if (unavailable == null) unavailable = switchOn(Set.of(groupId));
			return unavailable == null ? settle(Set.of(groupId)) : failure(unavailable);
		}

		private SelectionUpdate toggle(String groupId) {
			GroupManifest.Group group = manifest.groups().get(groupId);
			if (!previous.selectedGroups().contains(groupId)) {
				// An unselected group can only sit in the intent as an ask that took no effect here, so toggling forgets the ask; anything else asks for it.
				if (!current.enabled().contains(groupId)) return activate(groupId);
				switchOff(groupId);
				return settle(Set.of(groupId));
			}
			if (previous.requiredGroups().contains(groupId)) return failure("Always included");
			GroupManifest.Category category = manifest.categoryOf(groupId);
			if (category != null && category.pick().isExclusive()) {
				if (category.pick() == CategoryPickMode.EXACTLY_ONE) {
					return failure("This category requires keeping one option selected");
				}
				return pick(group.category(), category, null);
			}
			for (String off : selectedDependents(groupId)) {
				if (!manifest.groups().get(off).selection().choosable()) continue;
				if (previous.requiredGroups().contains(off)) {
					return failure("Cannot turn off because '" + manifest.displayName(off) + "' is required");
				}
				if (isMandatoryOption(off)) {
					return failure("Cannot turn off mandatory option '" + manifest.displayName(off) + "'");
				}
				switchOff(off);
			}
			// RECOMMENDED groups are on by default, so their enables are redundant.
			enabled.removeIf(id -> {
				GroupManifest.Category owner = manifest.categoryOf(id);
				return isRecommended(id) && (owner == null || !owner.pick().isExclusive());
			});
			return settle(Set.of(groupId));
		}

		/** Leaves {@code chosen}, or nothing when it is null, selected in an exclusive category. */
		private SelectionUpdate pick(String categoryId, GroupManifest.Category category, String chosen) {
			if (chosen == null && category.pick() == CategoryPickMode.EXACTLY_ONE) {
				return failure("Category requires one option");
			}
			if (chosen != null) {
				GroupManifest.Group group = manifest.groups().get(chosen);
				if (group == null || !categoryId.equals(group.category())) {
					return refused(current, "Group does not belong to category: " + categoryId);
				}
				String unavailable = unavailable(chosen);
				if (unavailable != null) return failure(unavailable);
			}
			if (previous == null) return refusedInvalid();

			List<String> members = manifest.groupsOf(categoryId);
			// Turn off selected dependents outside the category that relied on a displaced sibling.
			for (String sibling : members) {
				if (sibling.equals(chosen) || !previous.selectedGroups().contains(sibling)) continue;
				for (String dependent : selectedDependents(sibling)) {
					GroupManifest.Group group = manifest.groups().get(dependent);
					if (!categoryId.equals(group.category()) && group.selection().choosable()
							&& !previous.requiredGroups().contains(dependent)) {
						switchOff(dependent);
					}
				}
			}
			members.forEach(this::forget);
			if (chosen == null) {
				for (String sibling : members) {
					if (manifest.groups().get(sibling).supports(platform) && isRecommended(sibling)) {
						disabled.add(sibling);
					}
				}
				return settle(members);
			}
			String conflict = switchOn(Set.of(chosen));
			if (conflict != null) return failure(conflict);
			// Drop the enable when the defaults already select it.
			if (enabled.remove(chosen) && !selectedByDefault(chosen)) enabled.add(chosen);
			return settle(Set.of(chosen));
		}

		private boolean selectedByDefault(String groupId) {
			try {
				return resolve(manifest, intent(), platform).selectedGroups().contains(groupId);
			} catch (SelectionResolutionException e) {
				return false;
			}
		}

		private SelectionUpdate setAll(String categoryId, boolean selectAll) {
			List<String> members = bulkToggleTargets(manifest, previous, categoryId, platform);
			if (selectAll) {
				// Enabling asks for content to install here, so a member whose dependency is unavailable stays out.
				String conflict = switchOn(
						members.stream()
								.filter(id -> incompatibleTransitiveDeps(manifest, id, platform).isEmpty())
								.toList());
				if (conflict != null) return failure(conflict);
			} else {
				Set<String> selected = new LinkedHashSet<>();
				for (String id : members) {
					if (previous.selectedGroups().contains(id)) selected.addAll(selectedDependents(id));
					else switchOff(id);
				}
				for (String off : selected) {
					if (!manifest.groups().get(off).selection().choosable()
							|| previous.requiredGroups().contains(off)) {
						continue;
					}
					if (isMandatoryOption(off)) {
						return failure("Cannot clear because '" + manifest.displayName(off) + "' is mandatory");
					}
					switchOff(off);
				}
			}
			return settle(manifest.groupsOf(categoryId));
		}

		private void forget(String groupId) {
			enabled.remove(groupId);
			disabled.remove(groupId);
		}

		private void switchOff(String groupId) {
			enabled.remove(groupId);
			if (isRecommended(groupId)) disabled.add(groupId);
		}

		/** Asks for the groups and everything they need, turning off what conflicts; says why that is refused, or null. */
		private String switchOn(Collection<String> groupIds) {
			Set<String> activating = new LinkedHashSet<>();
			for (String id : groupIds) {
				enableTree(id);
				activating.addAll(manifest.activationClosure(id));
			}
			return clearConflicting(activating);
		}

		private void enableTree(String groupId) {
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

		/** Turns off selected groups that conflict with the ones being activated; refuses when a REQUIRED root locks one of them. */
		private String clearConflicting(Set<String> activating) {
			for (String activated : activating) {
				for (String conflicting : manifest.conflictsOf(activated)) {
					if (!previous.selectedGroups().contains(conflicting)) continue;
					String refusal = "Cannot select '" + manifest.displayName(activated) + "' because '";
					if (previous.requiredGroups().contains(conflicting)) {
						return refusal + manifest.displayName(conflicting) + "' is required and conflicts with it";
					}
					for (String off : selectedDependents(conflicting)) {
						if (previous.requiredGroups().contains(off)) {
							return refusal + manifest.displayName(off) + "' is required and depends on '"
									+ manifest.displayName(conflicting) + "'";
						}
						if (!manifest.groups().get(off).selection().choosable()) continue;
						switchOff(off);
						if (isMandatoryOption(off)) disabled.add(off);
						clearedConflicts = true;
					}
				}
			}
			return null;
		}

		/** The group and every selected group that needs it. */
		private Set<String> selectedDependents(String groupId) {
			Set<String> closure = new LinkedHashSet<>(Set.of(groupId));
			boolean changed = true;
			while (changed) {
				changed = false;
				for (String candidate : previous.selectedGroups()) {
					if (!Collections.disjoint(manifest.groups().get(candidate).requires(), closure)) {
						changed |= closure.add(candidate);
					}
				}
			}
			return closure;
		}

		private boolean isRecommended(String groupId) {
			GroupManifest.Group group = manifest.groups().get(groupId);
			return group != null && group.selection() == GroupSelectionMode.RECOMMENDED;
		}

		private boolean isMandatoryOption(String groupId) {
			GroupManifest.Category category = manifest.categoryOf(groupId);
			return category != null && category.pick() == CategoryPickMode.EXACTLY_ONE;
		}

		/** Why this platform cannot install the group, or null when it can. */
		private String unavailable(String groupId) {
			if (!manifest.groups().get(groupId).supports(platform)) return "Not available on this platform";
			Set<String> blockers = incompatibleTransitiveDeps(manifest, groupId, platform);
			return blockers.isEmpty() ? null
					: "Group '" + groupId + "' is blocked on " + platformLabel(platform) + " by: "
							+ String.join(", ", blockers);
		}

		private SelectionIntent intent() {
			return new SelectionIntent(enabled, disabled, current.platform());
		}

		private SelectionUpdate failure(String message) {
			return new SelectionUpdate(current, previous, Collections.emptyNavigableSet(), message);
		}

		private SelectionUpdate refusedInvalid() {
			return refused(current, "Current selection is invalid");
		}

		/** Resolves the edited choices; the groups they turned off are told to the player, except the {@code edited} ones. */
		private SelectionUpdate settle(Collection<String> edited) {
			try {
				SelectionIntent intent = intent();
				ResolvedSelection next = resolve(manifest, intent, platform);
				NavigableSet<String> turnedOff = new TreeSet<>(previous.selectedGroups());
				turnedOff.removeAll(next.selectedGroups());
				edited.forEach(turnedOff::remove);
				turnedOff.removeIf(id -> manifest.groups().get(id).selection().automatic());
				return new SelectionUpdate(intent, next, turnedOff, "", clearedConflicts && !turnedOff.isEmpty());
			} catch (SelectionResolutionException e) {
				return failure(e.errors().isEmpty() ? "Selection cannot be resolved" : e.errors().get(0));
			}
		}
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
		Set<String> dependencies = manifest.activationClosure(groupId);
		dependencies.remove(groupId);
		dependencies.removeIf(id -> {
			GroupManifest.Group group = manifest.groups().get(id);
			return group == null || group.supports(platform);
		});
		return dependencies;
	}

	private static String platformLabel(ClientPlatform platform) {
		return platform == null ? "undetected platform" : platform.id();
	}
}
