package pl.skidam.automodpack.client.ui.widget;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import org.jetbrains.annotations.NotNull;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.JarUtils;

/**
 * The files of a change projection, one plain line each, under a header line per folder that folds away. Rows line up in
 * shared size and source columns. Only the change marker carries the diff color, so a first install is not a wall of green;
 * the tooltip and the screen's details pane hold the rest of a file's facts.
 */
public final class ChangeBrowserWidget extends UniformList<ChangeBrowserWidget.Entry> {
	private static final int ROW_HEIGHT = 16;
	private static final int TEXT_TOP = 4;
	private static final int EDGE = 5;
	/** The column of a folder's arrow or a file's change marker, and where the name starts after it. */
	private static final int MARKER_WIDTH = 6;
	private static final int NAME_OFFSET = 10;
	private static final int COLUMN_GAP = 10;
	/** Kinds the marker alone tells, no marker meaning unchanged; every other kind is named in the row's notes. */
	private static final Set<ChangeSet.Kind> MARKED_KINDS = Set
			.of(ChangeSet.Kind.ADDED, ChangeSet.Kind.REMOVED, ChangeSet.Kind.MODIFIED, ChangeSet.Kind.PRESERVED);
	private final boolean referencesResolved;
	private final Consumer<ChangeBrowserProjection.FileRow> selectionChanged;
	private final Consumer<String> folderToggle;
	private final Map<String, String> fileLabels;
	private final Set<String> broughtBack;
	private final Set<String> merged;
	private final Set<String> collapsedFolders;
	private final int tagColumns;
	private final int linksWidth;
	private int sizeWidth;

	public ChangeBrowserWidget(ChangeBrowserProjection.Projection projection, Map<String, String> groupNames,
			Map<String, String> fileLabels, Set<String> broughtBack, Set<String> merged, Set<String> collapsedFolders,
			boolean referencesResolved, Consumer<String> folderToggle,
			Consumer<ChangeBrowserProjection.FileRow> selectionChanged, Minecraft client, int width, int height,
			int contentWidth, int top, int bottom) {
		super(client, width, height, 0, top, bottom, contentWidth, ROW_HEIGHT);
		this.referencesResolved = referencesResolved;
		this.selectionChanged = selectionChanged;
		this.folderToggle = folderToggle;
		this.fileLabels = Map.copyOf(fileLabels == null ? Map.of() : fileLabels);
		this.broughtBack = Set.copyOf(broughtBack == null ? Set.of() : broughtBack);
		this.merged = Set.copyOf(merged == null ? Set.of() : merged);
		this.collapsedFolders = Set.copyOf(collapsedFolders == null ? Set.of() : collapsedFolders);
		Map<String, String> names = Map.copyOf(groupNames == null ? Map.of() : groupNames);
		for (ChangeBrowserProjection.Row row : projection.rows()) {
			Entry entry = new Entry(row, names);
			this.addEntry(entry);
			this.sizeWidth = Math.max(sizeWidth, client.font.width(entry.size()));
		}
		List<PlatformLinks> links = this.children().stream().map(entry -> entry.links).toList();
		this.tagColumns = PlatformLinks.columns(links);
		this.linksWidth = links.isEmpty() ? 0 : links.get(0).reserve(tagColumns);
	}

	/** The rows are one plain list, so they draw their own highlight instead of a card each. */
	@Override
	protected boolean rowChrome() {
		return false;
	}

	public ChangeBrowserProjection.FileRow selectedFile() {
		Entry selected = this.getSelected();
		return selected == null || !(selected.row instanceof ChangeBrowserProjection.FileRow file) ? null : file;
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
				this.revealRow(this.children().indexOf(entry));
				return;
			}
		}
	}

	@Override
	public RowView rowView(int index) {
		Entry entry = this.children().get(index);
		boolean selectable = entry.row instanceof ChangeBrowserProjection.FileRow
				|| entry.row instanceof ChangeBrowserProjection.FolderRow;
		return new RowView(entry.browserText(), selectable, null);
	}

	private void activate(Entry entry) {
		this.setSelected(entry);
		if (entry.row instanceof ChangeBrowserProjection.FolderRow folder) {
			if (folderToggle != null) folderToggle.accept(folder.path());
			return;
		}
		if (selectionChanged != null) {
			selectionChanged.accept(entry.row instanceof ChangeBrowserProjection.FileRow file ? file : null);
		}
	}

	public final class Entry extends Row<Entry> {
		private final ChangeBrowserProjection.Row row;
		private final Map<String, String> groupNames;
		private final PlatformLinks links;
		private final boolean collapsed;

		private Entry(ChangeBrowserProjection.Row row, Map<String, String> groupNames) {
			this.row = Objects.requireNonNull(row, "browser row");
			this.groupNames = groupNames;
			this.links = links(row);
			this.collapsed = collapsedFolders.contains(row.path());
		}

		@Override
		public List<? extends GuiEventListener> children() {
			return links.children();
		}

		@Override
		public @NotNull Component getNarration() {
			if (row instanceof ChangeBrowserProjection.EffectRow effect) {
				return VersionedText.literal(effectName(effect.effect()) + ", " + detail());
			}
			return VersionedText.literal(label() + ", " + detail());
		}

		@Override
		protected void versionedRender(
				VersionedMatrices matrices,
				int x,
				int y,
				int width,
				int mouseX,
				int mouseY,
				boolean hovered,
				float tickDelta) {
			Font font = minecraft.font;
			if (isSelected()) {
				ListChrome.drawMenuSelection(matrices, x, y, width, ROW_HEIGHT);
			} else if (hovered) {
				ListChrome.drawMenuHighlight(matrices, x, y, width, ROW_HEIGHT);
			}
			int textY = y + TEXT_TOP;
			boolean folder = row instanceof ChangeBrowserProjection.FolderRow;
			boolean inFolder = row instanceof ChangeBrowserProjection.FileRow file && !file.folder().isEmpty();
			int markerLeft = x + EDGE + (inFolder ? NAME_OFFSET : 0);
			int nameLeft = markerLeft + NAME_OFFSET;
			int sizeRight = x + width - EDGE - linksWidth;
			if (folder) {
				ListChrome.drawArrow(
						matrices, collapsed ? ListChrome.Arrow.RIGHT : ListChrome.Arrow.DOWN, markerLeft, textY + 1,
						TextColors.LIGHT_GRAY);
			} else {
				String marker = marker();
				drawText(
						matrices, VersionedText.literal(marker).withStyle(markerColor()),
						markerLeft + (MARKER_WIDTH - font.width(marker)) / 2, textY);
			}
			drawText(
					matrices, VersionedText.literal(size()).withStyle(ChatFormatting.GRAY),
					sizeRight - font.width(size()), textY);

			String name = label();
			int notesRight = folder ? sizeRight : sizeRight - sizeWidth - COLUMN_GAP;
			MutableComponent notes = notes();
			int notesWidth = font.width(notes);
			// The name comes first: notes only show in the room it leaves, or while it keeps half of the row.
			boolean showNotes = notesWidth > 0 && notesRight - notesWidth - COLUMN_GAP - nameLeft >= Math
					.min(font.width(name), (notesRight - nameLeft) / 2);
			if (showNotes) drawText(matrices, notes, notesRight - notesWidth, textY);
			int nameRight = showNotes ? notesRight - notesWidth - COLUMN_GAP : notesRight;
			boolean gone = row instanceof ChangeBrowserProjection.FileRow removed
					&& removed.kind() == ChangeSet.Kind.REMOVED;
			drawText(
					matrices,
					VersionedText
							.literal(VersionedScreen.truncateToWidth(font, name, Math.max(1, nameRight - nameLeft)))
							.withStyle(gone ? ChatFormatting.GRAY : ChatFormatting.WHITE),
					nameLeft, textY);

			links.render(matrices, tagColumns, x + width, y, mouseX, mouseY, tickDelta);
			if (hovered) {
				Component linksTooltip = links.hoveredTooltip(mouseX, mouseY);
				VersionedScreen.showComponentTooltip(linksTooltip == null ? tooltip() : linksTooltip, mouseX, mouseY);
			}
		}

		private void drawText(VersionedMatrices matrices, MutableComponent text, int x, int y) {
			VersionedScreen.drawTextWithShadow(matrices, minecraft.font, text, x, y, TextColors.WHITE);
		}

		/** The row's size column; only files fill it. */
		private String size() {
			return row instanceof ChangeBrowserProjection.FileRow file ? UiFormat.formatSize(file.size()) : "";
		}

		/** What the marker cannot say: a folder's change counts (its file count when nothing changed), or what sets this file apart from its neighbors. */
		private MutableComponent notes() {
			if (row instanceof ChangeBrowserProjection.FolderRow folder) {
				List<MutableComponent> counts = changeCounts(folder.aggregate());
				if (counts.isEmpty()) {
					return UiFormat.plural(folder.aggregate().fileCount(), "automodpack.confirm.fileCount")
							.withStyle(ChatFormatting.GRAY);
				}
				MutableComponent joined = VersionedText.literal("");
				for (MutableComponent count : counts) {
					if (!joined.getString().isEmpty()) joined.append("  ");
					joined.append(count);
				}
				return joined;
			}
			if (row instanceof ChangeBrowserProjection.EffectRow) {
				return VersionedText.literal(detail()).withStyle(ChatFormatting.GRAY);
			}
			ChangeBrowserProjection.FileRow file = (ChangeBrowserProjection.FileRow) row;
			List<String> notes = new ArrayList<>();
			if (!MARKED_KINDS.contains(file.kind())) notes.add(kindName(file.kind()));
			notes.addAll(changeNotes(file));
			return VersionedText.literal(String.join(" · ", notes))
					.withStyle(file.kind() == ChangeSet.Kind.UNSAFE ? ChatFormatting.RED : ChatFormatting.GRAY);
		}

		/** The row's storefront links from the file's first Modrinth and first CurseForge reference; a mod jar with neither gets the not-found badge once references are resolved. */
		private PlatformLinks links(ChangeBrowserProjection.Row row) {
			String modrinth = null;
			String curseforge = null;
			if (row instanceof ChangeBrowserProjection.FileRow file) {
				for (ChangeSet.Occurrence occurrence : file.occurrences()) {
					for (String reference : occurrence.references()) {
						String platform = platform(reference);
						if (platform.equals("modrinth") && modrinth == null) modrinth = reference;
						if (platform.equals("curseforge") && curseforge == null) curseforge = reference;
					}
				}
			}
			boolean mod = row instanceof ChangeBrowserProjection.FileRow && JarUtils.hasJarExtension(row.path());
			return new PlatformLinks(minecraft.font, ROW_HEIGHT, modrinth, curseforge, referencesResolved && mod);
		}

		private Component tooltip() {
			List<String> lines = new ArrayList<>();
			if (!(row instanceof ChangeBrowserProjection.EffectRow)) lines.add(row.path());
			lines.add(detail());
			if (row instanceof ChangeBrowserProjection.FileRow file) {
				String identity = projectIdentity(file);
				if (!identity.isEmpty()) lines.add(identity);
			}
			return VersionedText.literal(String.join("\n", lines));
		}

		private String label() {
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return effectName(effect.effect());
			if (row instanceof ChangeBrowserProjection.FolderRow folder) return folder.path();
			ChangeBrowserProjection.FileRow file = (ChangeBrowserProjection.FileRow) row;
			String label = fileLabels.get(file.path());
			if (label != null && !label.isBlank()) return label;
			return UiFormat.leafName(file.path());
		}

		private String marker() {
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return marker(effectKind(effect.effect()));
			return marker(((ChangeBrowserProjection.FileRow) row).kind());
		}

		private ChatFormatting markerColor() {
			if (row instanceof ChangeBrowserProjection.FileRow file) return kindColor(file.kind());
			return kindColor(effectKind(((ChangeBrowserProjection.EffectRow) row).effect()));
		}

		private String marker(ChangeSet.Kind kind) {
			return switch (kind) {
				case ADDED -> "+";
				case REMOVED -> "-";
				case MODIFIED, METADATA_ONLY -> "~";
				case UNSAFE -> "!";
				case PRESERVED_CHANGED -> "~";
				default -> "";
			};
		}

		private String detail() {
			if (row instanceof ChangeBrowserProjection.FolderRow folder) return folderDetail(folder.aggregate());
			if (row instanceof ChangeBrowserProjection.EffectRow effect) return kindName(effectKind(effect.effect()));
			ChangeBrowserProjection.FileRow file = (ChangeBrowserProjection.FileRow) row;
			List<String> parts = new ArrayList<>();
			parts.add(
					file.kind() == ChangeSet.Kind.REMOVED ? VersionedText.str("automodpack.browser.kind.deleted")
							: kindName(file.kind()));
			parts.add(UiFormat.formatSize(file.size()));
			parts.addAll(changeNotes(file));
			if (!file.contentKinds().isEmpty()) {
				parts.add(
						String.join(", ", file.contentKinds().stream().map(ChangeBrowserWidget::contentName).toList()));
			}
			List<String> visibleGroups = visibleGroups(file);
			if (!visibleGroups.isEmpty()) parts.add(String.join(", ", visibleGroups));
			return String.join(" · ", parts);
		}

		private List<String> changeNotes(ChangeBrowserProjection.FileRow file) {
			List<String> notes = new ArrayList<>();
			Long beforeSize = file.kind() != ChangeSet.Kind.MODIFIED && file.kind() != ChangeSet.Kind.METADATA_ONLY
					? null
					: file.beforeSize();
			if (beforeSize != null && beforeSize.longValue() != file.size()) {
				notes.add(VersionedText.str("automodpack.browser.wasSize", UiFormat.formatSize(beforeSize)));
			}
			if (broughtBack.contains(file.path())) notes.add(VersionedText.str("automodpack.browser.broughtBack"));
			if (merged.contains(file.path())) notes.add(VersionedText.str("automodpack.browser.merged"));
			return notes;
		}

		/** The file's group display names, alphabetically; unnamed groups arrive as their id, and an id absent from the map is a broken reference. */
		private List<String> visibleGroups(ChangeBrowserProjection.FileRow file) {
			return file.features()
					.stream()
					.map(groupNames::get)
					.map(
							name -> name == null || name.isBlank()
									? VersionedText.str("automodpack.browser.unknownGroup")
									: name)
					.distinct()
					.sorted(String.CASE_INSENSITIVE_ORDER)
					.toList();
		}

		/** The row's fact line, shared with the browser screen's details pane. */
		public String facts() {
			return detail();
		}

		/** The text tooling sees: path first for file rows, so a scenario can select a row by path. */
		private String browserText() {
			if (row instanceof ChangeBrowserProjection.FileRow) return row.path() + " | " + label() + " | " + detail();
			if (row instanceof ChangeBrowserProjection.EffectRow effect) {
				return effectName(effect.effect()) + " | " + detail();
			}
			return row.path() + " | " + detail();
		}

		private String folderDetail(ChangeBrowserProjection.Aggregate aggregate) {
			List<String> parts = new ArrayList<>();
			parts.add(
					UiFormat.plural(
							aggregate.fileCount(), "automodpack.browser.folderSummary",
							UiFormat.formatSize(aggregate.byteCount())).getString());
			for (MutableComponent count : changeCounts(aggregate)) parts.add(count.getString());
			return String.join(" · ", parts);
		}

		private static List<MutableComponent> changeCounts(ChangeBrowserProjection.Aggregate aggregate) {
			return ChangeSummary.counts(
					aggregate.forKind(ChangeSet.Kind.ADDED).fileCount(),
					aggregate.forKind(ChangeSet.Kind.MODIFIED).fileCount()
							+ aggregate.forKind(ChangeSet.Kind.METADATA_ONLY).fileCount(),
					aggregate.forKind(ChangeSet.Kind.REMOVED).fileCount(),
					aggregate.forKind(ChangeSet.Kind.UNSAFE).fileCount(), false);
		}

		private String effectName(ChangeSet.Effect effect) {
			if (effect.category().startsWith("group.")) {
				String name = groupNames.get(effect.value());
				return name == null || name.isBlank() ? VersionedText.str("automodpack.browser.unknownGroup") : name;
			}
			// Pack metadata effects carry the modpack id as their value, so the row names the pack it reshaped.
			return VersionedText.str("automodpack.browser.packEffect", effect.value());
		}

		@Override
		protected boolean onRowClicked(boolean primaryButton) {
			if (!primaryButton) return false;
			activate(this);
			return true;
		}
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

	/** Storefront a reference URL belongs to, or "" for every other host; links only cover the vetted platforms. */
	public static String platform(String url) {
		try {
			String host = new URI(url).getHost();
			if (host == null || host.isBlank()) return "";
			String lower = host.toLowerCase(Locale.ROOT);
			if (lower.equals("modrinth.com") || lower.endsWith(".modrinth.com")) return "modrinth";
			if (lower.equals("curseforge.com") || lower.endsWith(".curseforge.com") || lower.equals("curseforge.net")
					|| lower.endsWith(".curseforge.net")) {
				return "curseforge";
			}
			return "";
		} catch (URISyntaxException | IllegalArgumentException ignored) {
			return "";
		}
	}

	/** "slug (Modrinth), slug (CurseForge)" from the file's storefront references, once as "slug (Modrinth, CurseForge)" when both agree, else "" when no slug is known. */
	private static String projectIdentity(ChangeBrowserProjection.FileRow file) {
		String modrinth = null;
		String curseforge = null;
		for (ChangeSet.Occurrence occurrence : file.occurrences()) {
			for (String reference : occurrence.references()) {
				String platform = platform(reference);
				if (platform.equals("modrinth") && modrinth == null) modrinth = slug(reference);
				if (platform.equals("curseforge") && curseforge == null) curseforge = slug(reference);
			}
		}
		if (modrinth == null && curseforge == null) return "";
		if (modrinth != null && modrinth.equals(curseforge)) {
			return modrinth + " (" + platformName("modrinth") + ", " + platformName("curseforge") + ")";
		}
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
			if (path != null) {
				for (String segment : path.split("/")) {
					if (!segment.isBlank()) slug = segment;
				}
			}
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

}
