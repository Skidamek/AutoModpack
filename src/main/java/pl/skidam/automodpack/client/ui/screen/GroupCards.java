package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList.Item;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** What the player's group picker and the host's group list have in common: the page, its sections and the words on a card. */
final class GroupCards {
	/** The summary and the status stack as two text lines beside the picker's 20px platform dropdown. */
	static final int SUMMARY_Y = VersionedScreen.PAGE_TOP;
	static final int LIST_TOP = VersionedScreen.PAGE_TOP + ActionAreaLayout.BUTTON_HEIGHT + 6;
	static final int LIST_FOOTER_GAP = 12;

	private GroupCards() {}

	/**
	 * Each category's choosable groups, then the ones outside a category, then the {@code included} ones nobody chooses.
	 * {@code choices} makes the cards of one category's groups, or of the groups outside every category for "".
	 */
	static List<Item> sections(
			GroupManifest manifest,
			Collection<String> included,
			Function<String, Item> header,
			BiFunction<String, List<String>, List<Item>> choices,
			Function<String, Item> includedCard) {
		List<Item> items = new ArrayList<>();
		for (String categoryId : manifest.categories().keySet()) {
			List<String> members = choosable(manifest, categoryId);
			if (members.isEmpty()) continue;
			items.add(header.apply(categoryId));
			items.addAll(choices.apply(categoryId, members));
		}
		List<String> uncategorized = choosable(manifest, "");
		if (!uncategorized.isEmpty()) {
			if (!manifest.categories().isEmpty()) items.add(section("automodpack.selection.otherCategory"));
			items.addAll(choices.apply("", uncategorized));
		}
		if (!included.isEmpty()) {
			items.add(section("automodpack.selection.includedAutomatically"));
			for (String groupId : included) items.add(includedCard.apply(groupId));
		}
		return List.copyOf(items);
	}

	private static List<String> choosable(GroupManifest manifest, String categoryId) {
		return manifest.groupsOf(categoryId)
				.stream()
				.filter(groupId -> manifest.groups().get(groupId).selection().choosable())
				.toList();
	}

	static Item section(String titleKey) {
		return Item.header("", heading(VersionedText.text(titleKey)), VersionedText.literal(""), null, false);
	}

	private static MutableComponent heading(MutableComponent title) {
		return title.withStyle(ChatFormatting.BOLD, ChatFormatting.WHITE);
	}

	/** A category's header; {@code bulk} and {@code resettable} give it its controls. */
	static Item header(GroupManifest manifest, String categoryId, CheckboxWidget.State bulk, boolean resettable) {
		return Item.header(
				categoryId, heading(VersionedText.literal(manifest.categoryDisplayName(categoryId))),
				headerSubtitle(manifest.categories().get(categoryId)), bulk, resettable);
	}

	private static Component headerSubtitle(GroupManifest.Category category) {
		String pickHint = "";
		if (category.pick() == CategoryPickMode.EXACTLY_ONE) {
			pickHint = VersionedText.str("automodpack.selection.pickOne");
		} else if (category.pick() == CategoryPickMode.AT_MOST_ONE) {
			pickHint = VersionedText.str("automodpack.selection.pickAtMostOne");
		}
		if (category.description().isBlank()) return VersionedText.literal(pickHint);
		if (pickHint.isBlank()) return VersionedText.literal(category.description());
		return VersionedText.literal(pickHint + " · " + category.description());
	}

	static MutableComponent metrics(int files, long bytes) {
		return UiFormat.plural(files, "automodpack.selection.metrics", UiFormat.formatSize(bytes))
				.withStyle(ChatFormatting.GRAY);
	}

	/** What the pack's author said about a group, as tooltip lines. */
	static List<String> facts(GroupManifest manifest, String groupId) {
		GroupManifest.Group group = manifest.groups().get(groupId);
		List<String> lines = new ArrayList<>();
		if (!group.description().isBlank()) lines.add(group.description());
		if (!group.requires().isEmpty()) {
			lines.add(VersionedText.str("automodpack.selection.requires", names(manifest, group.requires())));
		}
		Set<String> conflicts = manifest.conflictsOf(groupId);
		if (!conflicts.isEmpty()) {
			lines.add(VersionedText.str("automodpack.selection.conflictsWith", names(manifest, conflicts)));
		}
		if (!group.compatiblePlatforms().isEmpty()) {
			List<String> platforms = group.compatiblePlatforms().stream().map(GroupCards::platformName).toList();
			lines.add(VersionedText.str("automodpack.selection.onlyFor", String.join(", ", platforms)));
		}
		return lines;
	}

	/** The tooltip of one card, or null when it would only repeat the subtitle the card already shows in full. */
	static Component tooltip(List<String> lines, Component subtitle, Font font, int pageWidth) {
		if (lines.isEmpty()) return null;
		String shown = subtitle == null ? "" : subtitle.getString();
		if (lines.size() == 1 && shown.endsWith(lines.get(0))
				&& font.width(shown) <= GroupSelectionList.cardTextWidth(pageWidth)) {
			return null;
		}
		return VersionedText.literal(String.join("\n", lines)).withStyle(ChatFormatting.GRAY);
	}

	static String names(GroupManifest manifest, Collection<String> groupIds) {
		List<String> names = groupIds.stream()
				.map(
						id -> manifest.groups().containsKey(id) ? manifest.displayName(id)
								: VersionedText.str("automodpack.browser.unknownGroup"))
				.toList();
		return names.isEmpty() ? VersionedText.str("automodpack.ui.none") : String.join(", ", names);
	}

	static String platformName(ClientPlatform platform) {
		if (platform == null) return VersionedText.str("automodpack.selection.platformUndetected");
		if (platform.equals(ClientPlatform.WINDOWS)) return "Windows";
		if (platform.equals(ClientPlatform.LINUX)) return "Linux";
		if (platform.equals(ClientPlatform.MACOS)) return "macOS";
		return platform.id();
	}
}
