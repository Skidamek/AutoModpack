package pl.skidam.automodpack_core.modpack.generation;

import java.util.Collections;
import java.util.List;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeSet;

import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelection;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.ResolvedSelection;

/**
 * One generation prepared for a client: the wire document, the selection resolved for this platform, and the flat
 * projection the apply pipeline consumes. Preparation, interactive edits, and composition of a catalogue's default
 * selection all go through here; resolution and composition stay package-private behind this type.
 */
public record SelectedModpackTarget(
		PackDocument document,
		SelectionIntent expectedPriorIntent,
		GroupSelection selection,
		ClientPlatform platform,
		ModpackJsons.ModpackContentFields flatTarget) {
	public SelectedModpackTarget {
		document = Objects.requireNonNull(document);
		selection = Objects.requireNonNull(selection);
		flatTarget = Objects.requireNonNull(flatTarget);
		if (!PackTarget.from(document).equals(PackTarget.fromFlat(flatTarget))) {
			throw new IllegalArgumentException("Selected flat target identity does not match the pack document");
		}
	}

	public GroupManifest manifest() {
		return document.manifest();
	}

	public PackDocument document() {
		return document;
	}

	/** Returns the complete policy document flattened for preloading, without changing the selected projection. */
	public ModpackJsons.ModpackContentFields completeTarget() {
		return SelectedTreeComposer.composeAll(manifest(), PackTarget.from(document));
	}

	public PackTarget packTarget() {
		return PackTarget.from(document);
	}

	public static SelectedModpackTarget prepare(
			GenerationJsons.HeadDocumentFields fields,
			ClientSelectionStore store,
			ClientPlatform platform) {
		return prepare(PackDocument.fromFields(fields), store, platform);
	}

	public static SelectedModpackTarget prepare(
			PackDocument document,
			ClientSelectionStore store,
			ClientPlatform platform) {
		SelectionIntent existing = store.get(document.manifest().modpackId()).orElse(null);
		if (existing == null) {
			return prepareResolved(
					document, null, GroupSelectionResolver.resolveDefault(document.manifest(), platform), platform);
		}
		return prepare(document, existing, existing, platform);
	}

	public static SelectedModpackTarget prepareDefault(
			GenerationJsons.HeadDocumentFields fields,
			ClientPlatform platform) {
		return prepareDefault(PackDocument.fromFields(fields), platform);
	}

	public static SelectedModpackTarget prepareDefault(PackDocument document, ClientPlatform platform) {
		return prepareResolved(
				document, null, GroupSelectionResolver.resolveDefault(document.manifest(), platform), platform);
	}

	public static SelectedModpackTarget prepare(
			GenerationJsons.HeadDocumentFields fields,
			SelectionIntent expectedPriorIntent,
			SelectionIntent intent,
			ClientPlatform platform) {
		return prepare(PackDocument.fromFields(fields), expectedPriorIntent, intent, platform);
	}

	public static SelectedModpackTarget prepare(
			PackDocument document,
			SelectionIntent expectedPriorIntent,
			SelectionIntent intent,
			ClientPlatform platform) {
		GroupManifest manifest = document.manifest();
		ResolvedSelection resolved = GroupSelectionResolver.resolve(manifest, intent, platform);
		return prepareResolved(document, expectedPriorIntent, resolved, platform);
	}

	/** Resolves one wire document against the saved desire and applied pointer; no desire keeps the document's own default selection. */
	public static SelectedModpackTarget resolve(
			PackDocument document,
			SelectionIntent desired,
			SelectionIntent applied,
			ClientPlatform platform) {
		return desired == null ? prepareDefault(document, platform) : prepare(document, applied, desired, platform);
	}

	/** Resolves an intent against a catalogue without a wire document, for callers that only render or inspect one selection. */
	public static GroupSelection resolve(GroupManifest manifest, SelectionIntent intent, ClientPlatform platform) {
		return GroupSelectionResolver.resolve(manifest, intent, platform);
	}

	public static GroupSelection resolveDefault(GroupManifest manifest, ClientPlatform platform) {
		return GroupSelectionResolver.resolveDefault(manifest, platform);
	}

	/** The policy document flattened for one explicit selection, without a wire generation to carry its identity. */
	public static ModpackJsons.ModpackContentFields compose(
			GroupManifest manifest,
			SelectionIntent intent,
			ClientPlatform platform) {
		return SelectedTreeComposer.compose(manifest, GroupSelectionResolver.resolve(manifest, intent, platform));
	}

	/** The policy document flattened for the defaults of one platform, without a wire generation to carry its identity. */
	public static ModpackJsons.ModpackContentFields composeDefault(GroupManifest manifest, ClientPlatform platform) {
		return SelectedTreeComposer.compose(manifest, GroupSelectionResolver.resolveDefault(manifest, platform));
	}

	public static List<String> bulkToggleTargets(
			GroupManifest manifest,
			GroupSelection selection,
			String categoryId,
			ClientPlatform platform) {
		return GroupSelectionResolver.bulkToggleTargets(manifest, selection, categoryId, platform);
	}

	public static SelectionUpdate toggleGroup(
			GroupManifest manifest,
			SelectionIntent current,
			String groupId,
			ClientPlatform platform) {
		return view(GroupSelectionResolver.toggleGroup(manifest, current, groupId, platform));
	}

	public static SelectionUpdate pickInCategory(
			GroupManifest manifest,
			SelectionIntent current,
			String categoryId,
			String chosenGroupId,
			ClientPlatform platform) {
		return view(GroupSelectionResolver.pickInCategory(manifest, current, categoryId, chosenGroupId, platform));
	}

	public static SelectionUpdate setCategoryAll(
			GroupManifest manifest,
			SelectionIntent current,
			String categoryId,
			boolean selectAll,
			ClientPlatform platform) {
		return view(GroupSelectionResolver.setCategoryAll(manifest, current, categoryId, selectAll, platform));
	}

	public static SelectionUpdate resetCategory(
			GroupManifest manifest,
			SelectionIntent current,
			String categoryId,
			ClientPlatform platform) {
		return view(GroupSelectionResolver.resetCategory(manifest, current, categoryId, platform));
	}

	public static boolean categoryModified(GroupManifest manifest, SelectionIntent intent, String categoryId) {
		return GroupSelectionResolver.categoryModified(manifest, intent, categoryId);
	}

	public static SelectionUpdate withPlatform(
			GroupManifest manifest,
			SelectionIntent current,
			ClientPlatform override,
			ClientPlatform effectivePlatform) {
		return view(GroupSelectionResolver.withPlatform(manifest, current, override, effectivePlatform));
	}

	private static SelectionUpdate view(GroupSelectionResolver.SelectionUpdate update) {
		return new SelectionUpdate(
				update.intent(), update.resolution(), update.turnedOff(), update.error(), update.turnedOffByConflict());
	}

	/** One interactive edit: its new intent, the resolved view of that intent, and the groups the edit turned off. */
	public record SelectionUpdate(
			SelectionIntent intent,
			GroupSelection resolution,
			NavigableSet<String> turnedOff,
			String error,
			boolean turnedOffByConflict) {
		public SelectionUpdate {
			intent = Objects.requireNonNull(intent, "intent");
			turnedOff = turnedOff == null ? Collections.emptyNavigableSet()
					: Collections.unmodifiableNavigableSet(new TreeSet<>(turnedOff));
			error = error == null ? "" : error;
		}

		public SelectionUpdate(SelectionIntent intent, GroupSelection resolution, NavigableSet<String> turnedOff,
				String error) {
			this(intent, resolution, turnedOff, error, false);
		}

		public boolean ok() {
			return error.isEmpty() && resolution != null;
		}
	}

	private static SelectedModpackTarget prepareResolved(
			PackDocument document,
			SelectionIntent expectedPriorIntent,
			ResolvedSelection resolved,
			ClientPlatform platform) {
		GroupManifest manifest = document.manifest();
		ModpackJsons.ModpackContentFields flatTarget = SelectedTreeComposer
				.compose(manifest, resolved, PackTarget.from(document));
		flatTarget.ownershipLedger = document.ownershipLedger().toFields();
		return new SelectedModpackTarget(document, expectedPriorIntent, resolved, platform, flatTarget);
	}
}
