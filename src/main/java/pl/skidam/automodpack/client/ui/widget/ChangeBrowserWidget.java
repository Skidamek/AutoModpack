package pl.skidam.automodpack.client.ui.widget;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.NotNull;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.utils.JarUtils;

/*? if >= 1.21.9 {*/
import net.minecraft.client.input.MouseButtonEvent;
/*?}*/

/** A native selection list for the shared grouped change projection. */
public final class ChangeBrowserWidget extends UniformList<ChangeBrowserWidget.Entry> implements RowViewport {
	private static final int ROW_HEIGHT = 30;
	private static final int BADGE_SPACING = 4;
	private static final int BADGE_MARGIN = 6;
	private static final int BADGE_MODRINTH_COLOR = 0xFF00AF5C;
	private static final int BADGE_CURSEFORGE_COLOR = 0xFFF16436;
	private static final int BADGE_CUSTOM_COLOR = 0xFFAAAAAA;
	private final boolean referencesResolved;
	private final Consumer<ChangeBrowserProjection.FileRow> selectionChanged;
	private final Consumer<String> folderToggle;
	private final Map<String, String> fileLabels;
	private final Set<String> broughtBack;
	private final Set<String> collapsedFolders;

	public ChangeBrowserWidget(ChangeBrowserProjection.Projection projection, Map<String, String> groupNames, Map<String, String> fileLabels, Set<String> broughtBack,
			Set<String> collapsedFolders, boolean referencesResolved, Consumer<String> folderToggle, Consumer<ChangeBrowserProjection.FileRow> selectionChanged, Minecraft client, int width,
			int height, int top, int bottom) {
		super(client, width, height, 0, top, bottom, Math.min(600, Math.max(1, width - 24)), ROW_HEIGHT);
		this.referencesResolved = referencesResolved;
		this.selectionChanged = selectionChanged;
		this.folderToggle = folderToggle;
		this.fileLabels = Map.copyOf(fileLabels == null ? Map.of() : fileLabels);
		this.broughtBack = Set.copyOf(broughtBack == null ? Set.of() : broughtBack);
		this.collapsedFolders = Set.copyOf(collapsedFolders == null ? Set.of() : collapsedFolders);
		Map<String, String> names = Map.copyOf(groupNames == null ? Map.of() : groupNames);
		for (ChangeBrowserProjection.Row row : projection.rows()) this.addEntry(new Entry(row, names));
	}

	@Override
	protected boolean cardRows() {
		return false;
	}

	public ChangeBrowserProjection.FileRow selectedFile() {
		Entry selected = this.getSelected();
		return selected == null || !(selected.row instanceof ChangeBrowserProjection.FileRow file) ? null : file;
	}

	/** The list's current scroll, so an in-place rebuild can put it back; the vanilla accessor is renamed across versions. */
	public double preservedScrollAmount() {
		/*? if >=1.21.4 {*/
		return this.scrollAmount();
		/*?} else {*/
		/*return this.getScrollAmount();
		*//*?}*/
	}

	public void restoreScrollAmount(double amount) {
		this.setScrollAmount(amount);
	}

	/** The selected row's fact line, or null when nothing is selected. */
	public String facts() {
		Entry selected = this.getSelected();
		return selected == null ? null : selected.facts();
	}

	public void selectPath(String path) {
		if (path == null || path.isBlank()) {
			this.setSelected(null);
			return;
		}
		for (Entry entry : this.children()) {
			if (entry.row instanceof ChangeBrowserProjection.FileRow file && file.path().equals(path)) {
				this.setSelected(entry);
				/*? if >=1.21.9 {*/
				this.scrollToEntry(entry);
				/*?} else {*/
				/*this.ensureVisible(entry);
				*//*?}*/
				return;
			}
		}
	}

	@Override
	public RowView rowView(int index) {
		Entry entry = this.children().get(index);
		boolean selectable = entry.row instanceof ChangeBrowserProjection.FileRow || entry.row instanceof ChangeBrowserProjection.FolderRow;
		return new RowView(entry.browserText(), selectable, null, false);
	}

	private void activate(Entry entry) {
		if (entry.row instanceof ChangeBrowserProjection.SectionRow) return;
		this.setSelected(entry);
		if (entry.row instanceof ChangeBrowserProjection.FolderRow folder) {
			if (folderToggle != null) folderToggle.accept(folder.path());
			return;
		}
		if (selectionChanged != null) selectionChanged.accept(entry.row instanceof ChangeBrowserProjection.FileRow file ? file : null);
	}

	public final class Entry extends Row<Entry> {
		private final ChangeBrowserProjection.Row row;
		private final Map<String, String> groupNames;
		private final List<Badge> badges;
		private final boolean collapsed;

		private Entry(ChangeBrowserProjection.Row row, Map<String, String> groupNames) {
			this.row = Objects.requireNonNull(row, "browser row");
			this.groupNames = groupNames;
			this.badges = badges(row);
			this.collapsed = collapsedFolders.contains(row.path());
		}

		@Override
		public @NotNull Component getNarration() {
			if (row instanceof ChangeBrowserProjection.SectionRow section) return VersionedText.literal(kindName(section.kind()) + ", " + sectionCount(section.count()));
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return VersionedText.literal(effectName(effect.effect()) + ", " + detail());
			return VersionedText.literal(label() + ", " + detail());
		}

		@Override
		protected void versionedRender(VersionedMatrices matrices, int x, int y, int width, int mouseX, int mouseY, boolean hovered, float tickDelta) {
			if (row instanceof ChangeBrowserProjection.SectionRow section) {
				VersionedScreen.drawTextWithShadow(matrices, minecraft.font, VersionedText.literal(kindName(section.kind())).withStyle(kindColor(section.kind()), ChatFormatting.BOLD), x + 6, y + 4,
						TextColors.WHITE);
				VersionedScreen.drawTextWithShadow(matrices, minecraft.font, VersionedText.literal(sectionCount(section.count())).withStyle(ChatFormatting.GRAY), x + 6, y + 17,
						TextColors.WHITE);
				return;
			}
			int indent = Math.min(72, row.depth() * 12);
			int badgeWidth = 0;
			for (Badge badge : badges) badgeWidth += minecraft.font.width(badge.text()) + BADGE_SPACING;
			badgeWidth = Math.max(0, badgeWidth - BADGE_SPACING);
			String marker = marker();
			String label = label();
			ChatFormatting color = row instanceof ChangeBrowserProjection.FileRow file ? kindColor(file.kind())
					: row instanceof ChangeBrowserProjection.EffectRow effect ? kindColor(effectKind(effect.effect())) : ChatFormatting.WHITE;
			VersionedScreen.drawTextWithShadow(matrices, minecraft.font,
					VersionedText.literal(VersionedScreen.truncateToWidth(minecraft.font, marker + label, Math.max(1, width - indent - 12 - badgeWidth))).withStyle(color), x + indent + 6, y + 4,
					TextColors.WHITE);
			int badgeRight = x + width - BADGE_MARGIN;
			for (int index = badges.size() - 1; index >= 0; index--) {
				Badge badge = badges.get(index);
				badgeRight -= minecraft.font.width(badge.text());
				VersionedScreen.drawTextWithShadow(matrices, minecraft.font, VersionedText.literal(badge.text()), badgeRight, y + 4, badge.color());
				badgeRight -= BADGE_SPACING;
			}
			VersionedScreen.drawTextWithShadow(matrices, minecraft.font,
					VersionedText.literal(VersionedScreen.truncateToWidth(minecraft.font, detail(), Math.max(1, width - indent - 22))).withStyle(ChatFormatting.GRAY), x + indent + 16, y + 17,
					TextColors.WHITE);
			if (hovered) tooltip(matrices, mouseX, mouseY);
		}

		private record Badge(String text, int color) {}

		/** Right-aligned first-line tags: the storefronts publishing this file's written state, or the custom mark for plain jars. */
		private List<Badge> badges(ChangeBrowserProjection.Row row) {
			if (!(row instanceof ChangeBrowserProjection.FileRow file)) return List.of();
			List<Badge> badges = new ArrayList<>();
			boolean modrinth = false;
			boolean curseforge = false;
			for (ChangeSet.Occurrence occurrence : file.occurrences()) {
				for (String reference : occurrence.references()) {
					String platform = platform(reference);
					if (platform.equals("modrinth")) modrinth = true;
					else if (platform.equals("curseforge")) curseforge = true;
				}
			}
			if (modrinth) badges.add(new Badge("MR", BADGE_MODRINTH_COLOR));
			if (curseforge) badges.add(new Badge("CF", BADGE_CURSEFORGE_COLOR));
			if (referencesResolved && badges.isEmpty() && JarUtils.hasJarExtension(file.path())) badges.add(new Badge(VersionedText.str("automodpack.browser.custom"), BADGE_CUSTOM_COLOR));
			return badges;
		}

		private void tooltip(VersionedMatrices matrices, int mouseX, int mouseY) {
			if (!(row instanceof ChangeBrowserProjection.FileRow file)) return;
			List<String> lines = new ArrayList<>();
			lines.add(file.path());
			String identity = projectIdentity(file);
			if (!identity.isEmpty()) lines.add(identity);
			String groups = String.join(", ", visibleGroups(file));
			if (!groups.isEmpty()) lines.add(VersionedText.str("automodpack.browser.groups", groups));
			VersionedScreen.showComponentTooltip(VersionedText.literal(String.join("\n", lines)), mouseX, mouseY);
		}

		private String label() {
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return effectName(effect.effect());
			if (row instanceof ChangeBrowserProjection.FolderRow folder) return leafName(folder.path());
			ChangeBrowserProjection.FileRow file = (ChangeBrowserProjection.FileRow) row;
			String label = fileLabels.get(file.path());
			if (label != null && !label.isBlank()) return label;
			return JarUtils.hasJarExtension(file.path()) ? leafName(file.path()) : file.path();
		}

		private String marker() {
			if (row instanceof ChangeBrowserProjection.FolderRow) return collapsed ? "+ " : "- ";
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return marker(effectKind(effect.effect()));
			return marker(((ChangeBrowserProjection.FileRow) row).kind());
		}

		private String marker(ChangeSet.Kind kind) {
			return switch (kind) {
				case ADDED -> "+ ";
				case REMOVED -> "- ";
				case MODIFIED, METADATA_ONLY -> "~ ";
				case UNSAFE -> "! ";
				case PRESERVED_CHANGED -> "~ ";
				default -> "  ";
			};
		}

		private String detail() {
			if (row instanceof ChangeBrowserProjection.FolderRow folder) return folderDetail(folder.aggregate());
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return kindName(effectKind(effect.effect()));
			ChangeBrowserProjection.FileRow file = (ChangeBrowserProjection.FileRow) row;
			List<String> parts = new ArrayList<>();
			parts.add(file.kind() == ChangeSet.Kind.REMOVED ? VersionedText.str("automodpack.browser.kind.deleted") : kindName(file.kind()));
			parts.add(UiFormat.formatSize(file.size()));
			Long beforeSize = file.kind() != ChangeSet.Kind.MODIFIED && file.kind() != ChangeSet.Kind.METADATA_ONLY ? null : file.beforeSize();
			if (beforeSize != null && beforeSize.longValue() != file.size()) parts.add(VersionedText.str("automodpack.browser.wasSize", UiFormat.formatSize(beforeSize)));
			if (broughtBack.contains(file.path())) parts.add(VersionedText.str("automodpack.browser.broughtBack"));
			if (!file.contentKinds().isEmpty()) parts.add(String.join(", ", file.contentKinds().stream().map(ChangeBrowserWidget::contentName).toList()));
			List<String> visibleGroups = visibleGroups(file);
			if (!visibleGroups.isEmpty()) parts.add(String.join(", ", visibleGroups));
			return String.join(" | ", parts);
		}

		/** The file's group display names, alphabetically; unnamed groups arrive as their id, and an id absent from the map is a broken reference. */
		private List<String> visibleGroups(ChangeBrowserProjection.FileRow file) {
			return file.features().stream().map(groupNames::get).map(name -> name == null || name.isBlank() ? VersionedText.str("automodpack.browser.unknownGroup") : name)
					.distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
		}

		/** The row's fact line, shared with the browser screen's details pane. */
		public String facts() {
			return detail();
		}

		/** The text tooling sees: path first for file rows, so a scenario can select a row by path. */
		private String browserText() {
			if (row instanceof ChangeBrowserProjection.SectionRow section) return kindName(section.kind()) + " " + sectionCount(section.count());
			if (row instanceof ChangeBrowserProjection.FileRow) return row.path() + " | " + label() + " | " + detail();
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return effectName(effect.effect()) + " | " + detail();
			return row.path() + " | " + detail();
		}

		private String folderDetail(ChangeBrowserProjection.Aggregate aggregate) {
			List<String> parts = new ArrayList<>();
			parts.add(UiFormat.plural(aggregate.fileCount(), "automodpack.browser.folderSummary", UiFormat.formatSize(aggregate.byteCount())).getString());
			long added = aggregate.forKind(ChangeSet.Kind.ADDED).fileCount();
			long modified = aggregate.forKind(ChangeSet.Kind.MODIFIED).fileCount() + aggregate.forKind(ChangeSet.Kind.METADATA_ONLY).fileCount();
			long removed = aggregate.forKind(ChangeSet.Kind.REMOVED).fileCount();
			long unsafe = aggregate.forKind(ChangeSet.Kind.UNSAFE).fileCount();
			if (added > 0) parts.add("+" + added);
			if (modified > 0) parts.add("~" + modified);
			if (removed > 0) parts.add("-" + removed);
			if (unsafe > 0) parts.add("!" + unsafe);
			return String.join(" | ", parts);
		}

		private String effectName(ChangeSet.Effect effect) {
			if (effect.category().startsWith("group.")) {
				String name = groupNames.get(effect.value());
				return name == null || name.isBlank() ? VersionedText.str("automodpack.browser.unknownGroup") : name;
			}
			// Pack metadata effects carry the modpack id as their value, so the row names the pack it reshaped.
			return VersionedText.str("automodpack.browser.packEffect", effect.value());
		}

		private String sectionCount(int count) {
			return UiFormat.plural(count, "automodpack.browser.sectionCount").getString();
		}

		/*? if >= 1.21.9 {*/
		@Override
		public boolean mouseClicked(MouseButtonEvent mouseButtonEvent, boolean bl) {
			if (mouseButtonEvent.button() != 0) return false;
			activate(this);
			return true;
		}
		/*?} else {*/
		/*@Override
		public boolean mouseClicked(double mouseX, double mouseY, int button) {
			if (button != 0) return false;
			activate(this);
			return true;
		}
		*//*?}*/

		/*? if < 1.21.9 {*/
		/*@Override
		public boolean mouseReleased(double mouseX, double mouseY, int button) {
			return false;
		}
		*//*?}*/
	}

	private static ChatFormatting kindColor(ChangeSet.Kind kind) {
		return switch (kind) {
			case ADDED -> ChatFormatting.GREEN;
			case REMOVED, UNSAFE -> ChatFormatting.RED;
			case MODIFIED, METADATA_ONLY, PRESERVED_CHANGED -> ChatFormatting.YELLOW;
			default -> ChatFormatting.WHITE;
		};
	}

	private static ChangeSet.Kind effectKind(ChangeSet.Effect effect) {
		if (effect.category().endsWith(".added")) return ChangeSet.Kind.ADDED;
		if (effect.category().endsWith(".removed")) return ChangeSet.Kind.REMOVED;
		return ChangeSet.Kind.METADATA_ONLY;
	}

	/** Storefront a reference URL belongs to, or "" for every other host; badges only cover the vetted platforms. */
	public static String platform(String url) {
		try {
			String host = new URI(url).getHost();
			if (host == null || host.isBlank()) return "";
			String lower = host.toLowerCase(Locale.ROOT);
			if (lower.equals("modrinth.com") || lower.endsWith(".modrinth.com")) return "modrinth";
			if (lower.equals("curseforge.com") || lower.endsWith(".curseforge.com") || lower.equals("curseforge.net") || lower.endsWith(".curseforge.net")) return "curseforge";
			return "";
		} catch (URISyntaxException | IllegalArgumentException ignored) {
			return "";
		}
	}

	/** "slug (Modrinth), slug (CurseForge)" from the file's storefront references, once as "slug (Modrinth, CurseForge)" when both agree, else "" when no slug is known. */
	private static String projectIdentity(ChangeBrowserProjection.FileRow file) {
		Map<String, String> slugs = new LinkedHashMap<>();
		for (ChangeSet.Occurrence occurrence : file.occurrences())
			for (String reference : occurrence.references()) {
				String platform = platform(reference);
				if (!platform.equals("modrinth") && !platform.equals("curseforge")) continue;
				String slug = slug(reference);
				if (slug != null) slugs.putIfAbsent(platform, slug);
			}
		String modrinth = slugs.get("modrinth");
		String curseforge = slugs.get("curseforge");
		if (modrinth == null && curseforge == null) return "";
		if (modrinth != null && modrinth.equals(curseforge)) return modrinth + " (" + platformName("modrinth") + ", " + platformName("curseforge") + ")";
		List<String> entries = new ArrayList<>();
		if (modrinth != null) entries.add(modrinth + " (" + platformName("modrinth") + ")");
		if (curseforge != null) entries.add(curseforge + " (" + platformName("curseforge") + ")");
		return String.join(", ", entries);
	}

	private static String platformName(String platform) {
		return VersionedText.str("automodpack.browser." + platform);
	}

	/** The project slug of a reference URL: the last non-empty segment of the URI path, ignoring trailing separators, else null. */
	private static String slug(String url) {
		try {
			String path = new URI(url).getPath();
			String slug = null;
			if (path != null) for (String segment : path.split("/")) if (!segment.isBlank()) slug = segment;
			return slug;
		} catch (URISyntaxException | IllegalArgumentException ignored) {
			return null;
		}
	}

	private static String kindName(ChangeSet.Kind kind) {
		return VersionedText.str("automodpack.browser.kind." + kind.name().toLowerCase(Locale.ROOT));
	}

	private static String contentName(String contentKind) {
		return VersionedText.str("automodpack.browser.content." + contentKind);
	}

	private static String leafName(String path) {
		int separator = path.lastIndexOf('/');
		return separator < 0 ? path : path.substring(separator + 1);
	}
}
