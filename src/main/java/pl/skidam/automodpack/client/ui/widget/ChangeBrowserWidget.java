package pl.skidam.automodpack.client.ui.widget;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection.EffectRow;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection.FileRow;
import pl.skidam.automodpack_core.change.ChangeBrowserProjection.FolderRow;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.ChangeSet.Kind;

/**
 * The files of a change projection, one plain line each, under a header line per folder that folds away. Sizes line up
 * at the right edge. Only the change marker carries the diff color, so a first install is not a wall of green;
 * the tooltip and the screen's details pane hold the rest of a file's facts.
 */
public final class ChangeBrowserWidget extends UniformList<ChangeBrowserWidget.Entry> {
	private static final int ROW_HEIGHT = 14;
	private static final int TEXT_TOP = 3;
	private static final int EDGE = 5;
	/** The column of a folder's arrow or a file's change marker, and where the name starts after it. */
	private static final int MARKER_WIDTH = 6;
	private static final int NAME_OFFSET = 10;
	private static final int COLUMN_GAP = 10;
	/** Kinds the marker alone tells, no marker meaning unchanged; every other kind is named in the row's notes. */
	private static final Set<Kind> MARKED_KINDS = Set.of(Kind.ADDED, Kind.REMOVED, Kind.MODIFIED, Kind.PRESERVED);
	private final Consumer<FileRow> selectionChanged;
	private final Consumer<String> folderToggle;
	private final Map<String, String> groupNames;
	private final Map<String, String> fileLabels;
	private final Set<String> broughtBack;
	private final Set<String> merged;
	private final Set<String> collapsedFolders;
	private boolean sharedBackdrop;
	private int sizeWidth;

	public ChangeBrowserWidget(ChangeBrowserProjection.Projection projection, Map<String, String> groupNames,
			Map<String, String> fileLabels, Set<String> broughtBack, Set<String> merged, Set<String> collapsedFolders,
			Consumer<String> folderToggle, Consumer<FileRow> selectionChanged, Minecraft client, int left, int width,
			int height, int contentWidth, int top, int bottom) {
		super(client, width, height, left, top, bottom, contentWidth, ROW_HEIGHT);
		this.selectionChanged = selectionChanged;
		this.folderToggle = folderToggle;
		this.groupNames = groupNames;
		this.fileLabels = fileLabels;
		this.broughtBack = broughtBack;
		this.merged = merged;
		this.collapsedFolders = Set.copyOf(collapsedFolders);
		for (ChangeBrowserProjection.Row row : projection.rows()) {
			Entry entry = new Entry(row);
			this.addEntry(entry);
			this.sizeWidth = Math.max(sizeWidth, client.font.width(entry.size()));
		}
	}

	/** For a page that draws one band behind the list and the details beside it. */
	public void shareBackdrop() {
		sharedBackdrop = true;
	}

	@Override
	protected boolean transparentBackdrop() {
		return sharedBackdrop;
	}

	/** The rows are one plain list, so they draw their own highlight instead of a card each. */
	@Override
	protected boolean rowChrome() {
		return false;
	}

	public FileRow selectedFile() {
		Entry selected = this.getSelected();
		return selected == null ? null : selected.file;
	}

	/** What the list calls the selected file. */
	public String selectedLabel() {
		Entry selected = this.getSelected();
		return selected == null ? null : selected.label;
	}

	/** The selected row's fact line, or null when nothing is selected. */
	public String facts() {
		Entry selected = this.getSelected();
		return selected == null ? null : selected.detail();
	}

	public void selectPath(String path) {
		if (path == null || path.isBlank()) {
			this.setSelected(null);
			return;
		}
		for (Entry entry : this.children()) {
			if (entry.file == null || !entry.file.path().equals(path)) continue;
			this.setSelected(entry);
			this.revealRow(this.children().indexOf(entry));
			return;
		}
	}

	public final class Entry extends Row<Entry> {
		private final String path;
		/** What the row shows: a file, a folder's counts, or neither for a change of the pack itself. */
		private final FileRow file;
		private final ChangeBrowserProjection.Aggregate folder;
		/** Null for a folder. */
		private final Kind kind;
		private final String label;

		private Entry(ChangeBrowserProjection.Row row) {
			this.path = row.path();
			this.file = row instanceof FileRow shown ? shown : null;
			this.folder = row instanceof FolderRow shown ? shown.aggregate() : null;
			if (row instanceof EffectRow shown) {
				this.kind = effectKind(shown.effect().category());
				this.label = effectName(shown.effect());
			} else {
				this.kind = file == null ? null : file.kind();
				String known = file == null ? path : fileLabels.get(path);
				this.label = known == null || known.isBlank() ? UiFormat.leafName(path) : known;
			}
		}

		@Override
		public Component getNarration() {
			return VersionedText.literal(label + ", " + detail());
		}

		/** The text tooling sees: path first for file rows, so a scenario can select a row by path. */
		@Override
		protected RowView view() {
			String text = label + " | " + detail();
			return new RowView(file == null ? text : path + " | " + text, file != null || folder != null, null);
		}

		@Override
		protected void versionedRender(VersionedMatrices matrices, Slot at) {
			Font font = minecraft.font;
			if (isSelected()) {
				ListChrome.drawPlainSelection(matrices, at.x(), at.y(), at.width(), ROW_HEIGHT);
			} else if (at.hovered()) {
				ListChrome.drawMenuHighlight(matrices, at.x(), at.y(), at.width(), ROW_HEIGHT);
			}
			int textY = at.y() + TEXT_TOP;
			int markerLeft = at.x() + EDGE + (file != null && !file.folder().isEmpty() ? NAME_OFFSET : 0);
			int nameLeft = markerLeft + NAME_OFFSET;
			int sizeRight = at.x() + at.width() - EDGE;
			if (folder != null) {
				ListChrome.Arrow arrow = collapsedFolders.contains(path) ? ListChrome.Arrow.RIGHT
						: ListChrome.Arrow.DOWN;
				ListChrome.drawArrow(matrices, arrow, markerLeft, textY + 1, TextColors.LIGHT_GRAY);
			} else {
				MutableComponent marker = marker(kind);
				matrices.text(marker, markerLeft + (MARKER_WIDTH - font.width(marker)) / 2, textY);
			}
			matrices.text(
					VersionedText.literal(size()).withStyle(ChatFormatting.GRAY), sizeRight - font.width(size()),
					textY);

			int notesRight = folder != null ? sizeRight : sizeRight - sizeWidth - COLUMN_GAP;
			MutableComponent notes = notes();
			int notesWidth = font.width(notes);
			// The name comes first: notes only show in the room it leaves, or while it keeps half of the row.
			boolean showNotes = notesWidth > 0 && notesRight - notesWidth - COLUMN_GAP - nameLeft >= Math
					.min(font.width(label), (notesRight - nameLeft) / 2);
			if (showNotes) matrices.text(notes, notesRight - notesWidth, textY);
			int nameRight = showNotes ? notesRight - notesWidth - COLUMN_GAP : notesRight;
			String name = UiText.truncateToWidth(font, label, Math.max(1, nameRight - nameLeft));
			boolean gone = file != null && kind == Kind.REMOVED;
			matrices.text(
					VersionedText.literal(name).withStyle(gone ? ChatFormatting.GRAY : ChatFormatting.WHITE), nameLeft,
					textY);

			if (at.hovered()) VersionedScreen.showComponentTooltip(tooltip(), at.mouseX(), at.mouseY());
		}

		/** The row's size column; only files fill it. */
		private String size() {
			return file == null ? "" : UiFormat.formatSize(file.size());
		}

		/** What the marker cannot say: a folder's change counts (its file count when nothing changed), or what sets this file apart from its neighbors. */
		private MutableComponent notes() {
			if (folder != null) {
				List<MutableComponent> counts = changeCounts();
				if (counts.isEmpty()) {
					return UiFormat.plural(folder.fileCount(), "automodpack.confirm.fileCount")
							.withStyle(ChatFormatting.GRAY);
				}
				MutableComponent joined = VersionedText.literal("");
				for (MutableComponent count : counts) {
					if (!joined.getString().isEmpty()) joined.append("  ");
					joined.append(count);
				}
				return joined;
			}
			if (file == null) return VersionedText.literal(detail()).withStyle(ChatFormatting.GRAY);
			List<String> notes = packNotes();
			if (!MARKED_KINDS.contains(kind)) notes.add(0, kindName(kind));
			return VersionedText.literal(String.join(" · ", notes))
					.withStyle(kind == Kind.UNSAFE ? ChatFormatting.RED : ChatFormatting.GRAY);
		}

		private Component tooltip() {
			String lines = file == null && folder == null ? detail() : path + "\n" + detail();
			String identity = file == null ? "" : projectIdentity(file);
			return VersionedText.literal(identity.isEmpty() ? lines : lines + "\n" + identity);
		}

		/** The row's fact line, shared with the browser screen's details pane. */
		private String detail() {
			List<String> parts = new ArrayList<>();
			if (folder != null) {
				String size = UiFormat.formatSize(folder.byteCount());
				parts.add(UiFormat.plural(folder.fileCount(), "automodpack.browser.folderSummary", size).getString());
				for (MutableComponent count : changeCounts()) parts.add(count.getString());
				return String.join(" · ", parts);
			}
			if (file == null) return kindName(kind);
			parts.add(kind == Kind.REMOVED ? VersionedText.str("automodpack.browser.kind.deleted") : kindName(kind));
			parts.add(size());
			Long before = kind == Kind.MODIFIED || kind == Kind.METADATA_ONLY ? file.beforeSize() : null;
			if (before != null && before != file.size()) {
				parts.add(VersionedText.str("automodpack.browser.wasSize", UiFormat.formatSize(before)));
			}
			parts.addAll(packNotes());
			Stream<String> contents = file.contentKinds()
					.stream()
					.map(content -> VersionedText.str("automodpack.browser.content." + content));
			parts.add(String.join(", ", contents.toList()));
			// Unnamed groups arrive as their id, and an id absent from the map is a broken reference.
			Stream<String> groups = file.features()
					.stream()
					.map(id -> groupName(groupNames, id))
					.distinct()
					.sorted(String.CASE_INSENSITIVE_ORDER);
			parts.add(String.join(", ", groups.toList()));
			parts.removeIf(String::isEmpty);
			return String.join(" · ", parts);
		}

		/** What the pack did with this file besides writing it. */
		private List<String> packNotes() {
			List<String> notes = new ArrayList<>();
			if (broughtBack.contains(path)) notes.add(VersionedText.str("automodpack.browser.broughtBack"));
			if (merged.contains(path)) notes.add(VersionedText.str("automodpack.browser.merged"));
			return notes;
		}

		private List<MutableComponent> changeCounts() {
			return ChangeSummary.counts(
					folder.count(Kind.ADDED), folder.count(Kind.MODIFIED) + folder.count(Kind.METADATA_ONLY),
					folder.count(Kind.REMOVED), folder.count(Kind.UNSAFE), false);
		}

		@Override
		protected boolean onRowClicked(boolean primaryButton) {
			if (!primaryButton) return false;
			ChangeBrowserWidget.this.setSelected(this);
			if (folder != null) folderToggle.accept(path);
			else selectionChanged.accept(file);
			return true;
		}
	}

	/** What the player knows a group by. */
	public static String groupName(Map<String, String> groupNames, String groupId) {
		String name = groupNames.get(groupId);
		return name == null || name.isBlank() ? VersionedText.str("automodpack.browser.unknownGroup") : name;
	}

	/** Pack metadata effects carry the modpack id as their value, so the row names the pack it reshaped. */
	private String effectName(ChangeSet.Effect effect) {
		return effect.category().startsWith("group.") ? groupName(groupNames, effect.value())
				: VersionedText.str("automodpack.browser.packEffect", effect.value());
	}

	private static Kind effectKind(String category) {
		if (category.endsWith(".added")) return Kind.ADDED;
		return category.endsWith(".removed") ? Kind.REMOVED : Kind.METADATA_ONLY;
	}

	private static MutableComponent marker(Kind kind) {
		return switch (kind) {
			case ADDED -> VersionedText.literal("+").withStyle(ChatFormatting.GREEN);
			case REMOVED -> VersionedText.literal("-").withStyle(ChatFormatting.RED);
			case UNSAFE -> VersionedText.literal("!").withStyle(ChatFormatting.RED);
			case MODIFIED, METADATA_ONLY, PRESERVED_CHANGED ->
				VersionedText.literal("~").withStyle(ChatFormatting.YELLOW);
			default -> VersionedText.literal("");
		};
	}

	/** Storefront a reference URL belongs to, or "" for every other host; links only cover the vetted platforms. */
	private static String platform(String url) {
		URI uri = uri(url);
		if (uri == null || uri.getHost() == null) return "";
		String host = "." + uri.getHost().toLowerCase(Locale.ROOT);
		if (host.endsWith(".modrinth.com")) return "modrinth";
		return host.endsWith(".curseforge.com") || host.endsWith(".curseforge.net") ? "curseforge" : "";
	}

	private static URI uri(String url) {
		try {
			return new URI(url);
		} catch (URISyntaxException ignored) {
			return null;
		}
	}

	/** The file's page on {@code platform}, or null when none is known. */
	public static String projectPage(FileRow file, String platform) {
		return file.occurrences()
				.stream()
				.flatMap(occurrence -> occurrence.references().stream())
				.filter(reference -> platform(reference).equals(platform))
				.findFirst()
				.orElse(null);
	}

	/** "slug (Modrinth), slug (CurseForge)" from the file's storefront references, once as "slug (Modrinth, CurseForge)" when both agree, else "" when no slug is known. */
	private static String projectIdentity(FileRow file) {
		Map<String, String> platformsBySlug = new LinkedHashMap<>();
		for (String platform : List.of("modrinth", "curseforge")) {
			String page = projectPage(file, platform);
			String slug = page == null ? "" : UiFormat.leafName(uri(page).getPath().replaceAll("/+$", ""));
			String name = VersionedText.str("automodpack.browser." + platform);
			if (!slug.isBlank()) platformsBySlug.merge(slug, name, (first, second) -> first + ", " + second);
		}
		return String.join(
				", ",
				platformsBySlug.entrySet().stream().map(slug -> slug.getKey() + " (" + slug.getValue() + ")").toList());
	}

	private static String kindName(Kind kind) {
		return VersionedText.str("automodpack.browser.kind." + kind.name().toLowerCase(Locale.ROOT));
	}
}
