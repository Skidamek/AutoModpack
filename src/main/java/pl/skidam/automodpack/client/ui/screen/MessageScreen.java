package pl.skidam.automodpack.client.ui.screen;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.Changelogs;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.client.UpdateType;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.utils.ActionAreaLayout;
import pl.skidam.automodpack_core.utils.UriOpener;

/**
 * One data-driven prompt: a title, optional header lines, wrapped paragraphs and the shared action rail.
 * The header suppliers run per frame because a copied confirmation shifts every line below it.
 */
public class MessageScreen extends VersionedScreen {
	private static final int BODY = 420;

	private record Button(Component label, Runnable onPress, ActionAreaLayout.Role role) {}

	private record Row(ActionAreaLayout.RowKind kind, List<Button> buttons) {}

	private record BodyContent(int contentWidth, boolean center, List<MutableComponent> lines) {}

	@FunctionalInterface
	private interface Body {
		BodyContent build(MessageScreen screen);
	}

	private final Component heading;
	private final int headingColor;
	private final List<Function<MessageScreen, Component>> headers;
	private final Body body;
	private final Supplier<List<Row>> rows;
	private final Runnable onCloseAction;
	private boolean copied;
	private int titleTop;

	private MessageScreen(Component heading, int headingColor, List<Function<MessageScreen, Component>> headers, Body body, Supplier<List<Row>> rows, Runnable onCloseAction) {
		super(heading);
		this.heading = heading;
		this.headingColor = headingColor;
		this.headers = List.copyOf(headers);
		this.body = body;
		this.rows = rows;
		this.onCloseAction = onCloseAction;
	}

	@Override
	protected void init() {
		super.init();
		int headerLines = 1;
		for (Function<MessageScreen, Component> header : headers) if (header.apply(this) != null) headerLines++;
		BodyContent content = body.build(this);
		List<Row> builtRows = rows.get();
		ActionRow[] actionRows = new ActionRow[builtRows.size()];
		for (int index = 0; index < builtRows.size(); index++) actionRows[index] = actionRow(builtRows.get(index).kind(), definitions(builtRows.get(index)));
		DialogLayout layout = layoutDialogWithActions(28, headerLines * LINE_HEIGHT, content.lines().size() * LINE_HEIGHT, 0, actionRows);
		this.titleTop = layout.titleTop();
		addActionArea(ActionAreaLayout.FOOTER_RAIL, this.height - 28, actionRows);
		addScrollBody(content.contentWidth(), layout.column().bodyTop(), layout.column().bodyBottom(), content.lines(), content.center());
	}

	private ActionDefinition[] definitions(Row row) {
		List<ActionDefinition> definitions = new ArrayList<>(row.buttons().size());
		for (Button button : row.buttons()) {
			Runnable action = button.onPress();
			definitions.add(switch (button.role()) {
				case SECONDARY -> secondaryAction(button.label(), press -> action.run());
				case OPTIONAL -> optionalAction(button.label(), press -> action.run());
				case PRIMARY -> primaryAction(button.label(), press -> action.run());
			});
		}
		return definitions.toArray(ActionDefinition[]::new);
	}

	/** One shared one-shot guard for every action of a prompt. */
	private static final class Once {
		private final AtomicBoolean done = new AtomicBoolean();

		Runnable wrap(Runnable action) {
			return () -> {
				if (done.compareAndSet(false, true)) action.run();
			};
		}
	}

	private List<MutableComponent> paragraph(String text, int width, ChatFormatting... styles) {
		return wrapParagraph(this.font, text, width, styles);
	}

	private static BodyContent column(MessageScreen screen, List<MutableComponent> lines) {
		return new BodyContent(screen.panelWidth(BODY), true, lines);
	}

	/** The one footer/auxiliary row shape and the one per-key button shape; every prompt factory below composes these. */
	private static Row footer(Button... buttons) {
		return new Row(ActionAreaLayout.RowKind.FOOTER, List.of(buttons));
	}

	private static Row auxiliary(Button... buttons) {
		return new Row(ActionAreaLayout.RowKind.AUXILIARY, List.of(buttons));
	}

	private static Button button(String key, Runnable action, ActionAreaLayout.Role role) {
		return new Button(VersionedText.text(key), action, role);
	}

	private static Component heading(String key) {
		return VersionedText.text(key).withStyle(ChatFormatting.BOLD);
	}

	/** Paragraphs separated by one blank line, each wrapped to the dialog body width. */
	private static Body paragraphs(String... paragraphs) {
		return screen -> {
			int width = Math.max(1, screen.panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>();
			for (String paragraph : paragraphs) {
				if (!lines.isEmpty()) lines.add(blankLine());
				lines.addAll(screen.paragraph(paragraph, width));
			}
			return column(screen, lines);
		};
	}

	private static BodyContent fullWidth(MessageScreen screen, List<MutableComponent> lines) {
		int width = Math.max(1, screen.width - 30);
		return new BodyContent(width, true, lines);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(matrices, this.font, heading, this.width / 2, titleTop, headingColor);
		int y = titleTop;
		for (Function<MessageScreen, Component> header : headers) {
			Component line = header.apply(this);
			if (line == null) continue;
			y += LINE_HEIGHT;
			drawCenteredTextWithShadow(matrices, this.font, line, this.width / 2, y, TextColors.WHITE);
		}
	}

	@Override
	public void onClose() {
		onCloseAction.run();
	}

	public static MessageScreen offer(Screen parent, Runnable syncModpack, Runnable joinWithout, Runnable cancel) {
		Once once = new Once();
		return new Login(heading("automodpack.offer.title"), TextColors.WHITE, List.of(),
				paragraphs(VersionedText.str("automodpack.offer.serverModpack"), VersionedText.str("automodpack.offer.syncAnytime")),
				() -> List.of(footer(button("automodpack.back", once.wrap(cancel), ActionAreaLayout.Role.SECONDARY), button("automodpack.offer.joinWithout", once.wrap(() -> {
					ScreenImpl.setScreen(parent);
					joinWithout.run();
				}), ActionAreaLayout.Role.OPTIONAL), button("automodpack.offer.syncModpack", once.wrap(syncModpack), ActionAreaLayout.Role.PRIMARY))), once.wrap(cancel));
	}

	public static MessageScreen originChange(String name, String approvedOrigins, String newOrigin, Runnable allowed, Runnable refused) {
		Once once = new Once();
		Runnable allow = once.wrap(allowed);
		Runnable refuse = once.wrap(refused);
		return new Login(heading("automodpack.originChange.title"), TextColors.WHITE, List.of(),
				paragraphs(VersionedText.str("automodpack.originChange.installed", name, approvedOrigins), VersionedText.str("automodpack.originChange.nowServed", newOrigin),
						VersionedText.str("automodpack.originChange.explain"), VersionedText.str("automodpack.originChange.remember")),
				() -> List.of(footer(button("automodpack.originChange.refuse", refuse, ActionAreaLayout.Role.SECONDARY), button("automodpack.originChange.allow", allow, ActionAreaLayout.Role.PRIMARY))),
				refuse);
	}

	public static MessageScreen detachedJoin(Screen parent, String modpackName, boolean headMatchesActive, Runnable continueJoin, Runnable syncNow) {
		String name = modpackName == null ? "" : modpackName;
		Once once = new Once();
		Runnable continuePlaying = once.wrap(() -> {
			ScreenImpl.setScreen(parent);
			continueJoin.run();
		});
		List<Function<MessageScreen, Component>> headers = name.isBlank()
				? List.of()
				: List.of(screen -> VersionedText.literal(name).withStyle(ChatFormatting.GRAY));
		return new Login(heading("automodpack.detached.title"), TextColors.WHITE, headers, screen -> {
			int width = Math.max(1, screen.panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>(screen.paragraph(VersionedText.str("automodpack.detached.localState", name), width));
			lines.add(blankLine());
			lines.addAll(headMatchesActive
					? screen.paragraph(VersionedText.str("automodpack.detached.sameGeneration"), width)
					: screen.paragraph(VersionedText.str("automodpack.detached.risk"), width, ChatFormatting.RED));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.detached.syncAnytime"), width));
			return column(screen, lines);
		}, () -> List.of(footer(button("automodpack.detached.continueJoin", continuePlaying, ActionAreaLayout.Role.SECONDARY),
				button("automodpack.detached.syncNow", once.wrap(syncNow), ActionAreaLayout.Role.PRIMARY))), continuePlaying);
	}

	public static MessageScreen crossVersion(Screen parent, List<String> paragraphs, Runnable onSwitch) {
		return crossVersion(parent, "automodpack.crossVersion.title", paragraphs, onSwitch);
	}

	public static MessageScreen crossVersion(Screen parent, String titleKey, List<String> paragraphs, Runnable onSwitch) {
		List<String> copiedParagraphs = List.copyOf(paragraphs);
		Once once = new Once();
		Runnable back = once.wrap(() -> ScreenImpl.setScreen(parent));
		Row footer = onSwitch == null
				? footer(button("automodpack.back", back, ActionAreaLayout.Role.PRIMARY))
				: footer(button("automodpack.back", back, ActionAreaLayout.Role.SECONDARY), button("automodpack.crossVersion.switch", once.wrap(onSwitch), ActionAreaLayout.Role.PRIMARY));
		return new MessageScreen(heading(titleKey), TextColors.WHITE, List.of(), paragraphs(copiedParagraphs.toArray(String[]::new)), () -> List.of(footer), back);
	}

	public static MessageScreen restart(UpdateType updateType, Changelogs changelogs) {
		AtomicReference<Restart> self = new AtomicReference<>();
		Restart restart = new Restart(VersionedText.text("automodpack.restart." + updateType).withStyle(ChatFormatting.BOLD), changelogs, screen -> self.get().body(),
				() -> self.get().rows());
		self.set(restart);
		return restart;
	}

	/** The restart prompt: the changelog door, the stale-pack cleanup and the instance timeline sit above the restart pair. */
	private static final class Restart extends MessageScreen {
		private final Changelogs changelogs;
		private final InstalledModpackController controller = new InstalledModpackController();
		private List<InstalledPacks.Stale> stalePacks = List.of();
		private boolean stalePacksLoaded;
		private Future<?> staleLoad;

		private Restart(Component heading, Changelogs changelogs, Body body, Supplier<List<Row>> rows) {
			super(heading, TextColors.WHITE, List.of(), body, rows, ScreenImpl::multiplayer);
			this.changelogs = changelogs;
		}

		@Override
		protected void init() {
			super.init();
			loadStalePacks();
		}

		/** The stale-pack scan reads storage, so it runs off the render thread; the row appears when the scan lands. */
		private void loadStalePacks() {
			if (stalePacksLoaded || staleLoad != null) return;
			staleLoad = ScreenManager.background(() -> {
				List<InstalledPacks.Stale> loaded = controller.stalePacks();
				this.minecraft.execute(() -> {
					stalePacksLoaded = true;
					staleLoad = null;
					stalePacks = loaded;
					rebuild();
				});
			});
		}

		private List<Row> rows() {
			ChangeSet.Summary summary = summary();
			boolean hasChangelogs = changelogs != null
					&& (summary.addedFiles() > 0 || summary.modifiedFiles() > 0 || summary.removedFiles() > 0 || !changelogs.latestPatchNotes().isBlank());
			List<Row> rows = new ArrayList<>();
			if (hasChangelogs) rows.add(auxiliary(button("automodpack.changelog.view", () -> ScreenManager.changelog(changelogs), ActionAreaLayout.Role.OPTIONAL)));
			if (hasChangelogs && summary.preservedFiles() > 0)
				rows.add(auxiliary(new Button(VersionedText.text("automodpack.management.preservedFilesCount", summary.preservedFiles()), this::openStateHistory, ActionAreaLayout.Role.OPTIONAL)));
			if (!stalePacks.isEmpty()) rows.add(auxiliary(button("automodpack.restart.removeStale", () -> controller.offerStalePackRemoval(() -> ScreenImpl.setScreen(this)), ActionAreaLayout.Role.OPTIONAL)));
			rows.add(footer(button("automodpack.restart.cancel", ScreenImpl::multiplayer, ActionAreaLayout.Role.SECONDARY),
					new Button(VersionedText.text("automodpack.restart.confirm").withStyle(ChatFormatting.BOLD), () -> Minecraft.getInstance().stop(), ActionAreaLayout.Role.PRIMARY)));
			return rows;
		}

		private BodyContent body() {
			int wrapWidth = Math.max(1, panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>();
			lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.restart.description"), wrapWidth));
			lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.restart.secDescription"), wrapWidth));
			if (changelogs != null) {
				ChangeSet.Summary summary = summary();
				boolean hasDiff = summary.addedFiles() > 0 || summary.modifiedFiles() > 0 || summary.removedFiles() > 0 || summary.preservedFiles() > 0 || summary.unsafeFiles() > 0;
				if (hasDiff) {
					lines.add(blankLine());
					lines.addAll(ChangeSummary.diffLines(summary.addedFiles(), summary.modifiedFiles(), summary.removedFiles(), summary.preservedFiles(), summary.unsafeFiles()));
				}
				List<String> reasons = changelogs.restartReasons();
				if (!reasons.isEmpty()) {
					lines.add(blankLine());
					lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.restart.reasonsTitle"), wrapWidth, ChatFormatting.YELLOW));
					for (String reason : reasons) {
						List<String> args = changelogs.restartReasonArgs(reason);
						lines.addAll(wrapParagraph(this.font, args.isEmpty() ? VersionedText.str("automodpack.restart.reason." + reason) : VersionedText.str("automodpack.restart.reason." + reason, args.toArray()),
								wrapWidth, ChatFormatting.GRAY));
					}
				}
				if (summary.preservedFiles() > 0) {
					lines.add(blankLine());
					lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.restart.preservedFiles", summary.preservedFiles()), wrapWidth, ChatFormatting.GRAY));
				}
				String notes = changelogs.latestPatchNotes();
				if (!notes.isBlank()) {
					lines.add(blankLine());
					lines.addAll(wrapParagraph(this.font, VersionedText.str("automodpack.patchNotes.latest"), wrapWidth, ChatFormatting.YELLOW));
					lines.addAll(wrapParagraph(this.font, notes, wrapWidth));
				}
			}
			return column(this, lines);
		}

		private ChangeSet.Summary summary() {
			return changelogs == null ? ChangeSet.empty().summary() : changelogs.changeSet().summary();
		}

		/** Kept files from this update live on the instance timeline. */
		private void openStateHistory() {
			controller.openStateHistory(this, this::rebuild);
		}
	}

	public static MessageScreen error(Screen parent, FailureRequest request) {
		Runnable back = () -> ScreenImpl.setScreen(parent);
		Runnable retry = request.retryAction() == null ? null : () -> {
			ScreenImpl.setScreen(parent);
			request.retryAction().run();
		};
		Button copyDetails = button("automodpack.error.copyDetails", () -> copy(request.diagnosticText()), ActionAreaLayout.Role.OPTIONAL);
		List<Row> rows = retry == null
				? List.of(auxiliary(button("automodpack.error.openLogs", MessageScreen::openLogs, ActionAreaLayout.Role.OPTIONAL), copyDetails),
						footer(button("automodpack.back", back, ActionAreaLayout.Role.SECONDARY)))
				: List.of(auxiliary(button("automodpack.error.retry", retry, ActionAreaLayout.Role.PRIMARY), button("automodpack.error.openLogs", MessageScreen::openLogs, ActionAreaLayout.Role.OPTIONAL)),
						footer(button("automodpack.back", back, ActionAreaLayout.Role.SECONDARY), copyDetails));
		List<Function<MessageScreen, Component>> headers = List.of(
				screen -> screen.copied ? VersionedText.text("automodpack.error.copied").withStyle(ChatFormatting.GREEN) : null,
				screen -> VersionedText.text("automodpack.error.category", VersionedText.text(request.category().translationKey())).withStyle(ChatFormatting.GRAY));
		return new MessageScreen(VersionedText.text("automodpack.error.titleLine", VersionedText.str("automodpack.error")).withStyle(ChatFormatting.RED), TextColors.WHITE, headers,
				screen -> fullWidth(screen, errorBody(screen, Math.max(1, screen.width - 30), request)), () -> rows, back);
	}

	private static List<MutableComponent> errorBody(MessageScreen screen, int width, FailureRequest request) {
		List<MutableComponent> lines = new ArrayList<>(screen.paragraph(VersionedText.str(request.messageKey(), request.translationArguments()), width, ChatFormatting.GRAY));
		lines.add(blankLine());
		lines.addAll(screen.paragraph(VersionedText.str("automodpack.error.details"), width, ChatFormatting.GRAY));
		return lines;
	}

	public static MessageScreen pinMismatch(Screen parent, String origin, String expectedFingerprint, String presentedFingerprint) {
		Runnable back = () -> ScreenImpl.setScreen(parent);
		List<Function<MessageScreen, Component>> headers = List.of(
				screen -> VersionedText.literal(origin).withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD),
				screen -> screen.copied ? VersionedText.text("automodpack.error.copied").withStyle(ChatFormatting.GREEN) : null);
		List<Row> rows = List.of(
				auxiliary(button("automodpack.error.copyDetails", () -> copy("Origin: " + origin + "\nExpected fingerprint: " + expectedFingerprint + "\nPresented fingerprint: " + presentedFingerprint),
						ActionAreaLayout.Role.OPTIONAL), button("automodpack.learnmore", () -> UriOpener.openUri(SECURITY_DOCS_URL + "#certificate-mismatch"), ActionAreaLayout.Role.OPTIONAL)),
				footer(button("automodpack.back", back, ActionAreaLayout.Role.SECONDARY)));
		return new MessageScreen(heading("automodpack.pinMismatch.title"), TextColors.LIGHT_RED, headers, screen -> {
			int width = Math.max(1, screen.panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>(screen.paragraph(VersionedText.str("automodpack.pinMismatch.happened", origin), width));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.pinMismatch.pinned"), width, ChatFormatting.GRAY));
			for (String line : wrapToWidth(screen.font, expectedFingerprint, width)) lines.add(VersionedText.literal(line).withStyle(ChatFormatting.GRAY));
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.pinMismatch.presented"), width, ChatFormatting.GRAY));
			for (String line : wrapToWidth(screen.font, presentedFingerprint, width)) lines.add(VersionedText.literal(line).withStyle(ChatFormatting.GRAY));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.pinMismatch.meaning"), width));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.pinMismatch.do"), width));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.pinMismatch.dont"), width, ChatFormatting.RED));
			return column(screen, lines);
		}, () -> rows, back);
	}

	private static MessageScreen currentMessageScreen() {
		return currentScreen() instanceof MessageScreen screen ? screen : null;
	}

	private static void copy(String text) {
		MessageScreen screen = currentMessageScreen();
		if (screen == null) return;
		Minecraft.getInstance().keyboardHandler.setClipboard(text);
		screen.copied = true;
		screen.rebuild();
	}

	private static void openLogs() {
		Path gameDirectory = GameDirectory.current();
		Path logsDirectory = gameDirectory.resolve("logs");
		UriOpener.openUri((Files.isDirectory(logsDirectory) ? logsDirectory : gameDirectory).toUri());
	}

	/** The prompts that sit on a live login query; ScreenImpl.isReturnTarget must never restore them. */
	public static final class Login extends MessageScreen implements LoginGate {
		private Login(Component heading, int headingColor, List<Function<MessageScreen, Component>> headers, Body body, Supplier<List<Row>> rows, Runnable onCloseAction) {
			super(heading, headingColor, headers, body, rows, onCloseAction);
		}
	}
}
