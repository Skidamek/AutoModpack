package pl.skidam.automodpack.client.ui.screen;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.FailureRequest;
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
	private final List<Row> rows;
	private final Runnable onCloseAction;
	private boolean copied;
	private int titleTop;

	private MessageScreen(Component heading, int headingColor, List<Function<MessageScreen, Component>> headers, Body body, List<Row> rows, Runnable onCloseAction) {
		super(heading);
		this.heading = heading;
		this.headingColor = headingColor;
		this.headers = List.copyOf(headers);
		this.body = body;
		this.rows = List.copyOf(rows);
		this.onCloseAction = onCloseAction;
	}

	@Override
	protected void init() {
		super.init();
		int headerLines = 1;
		for (Function<MessageScreen, Component> header : headers) if (header.apply(this) != null) headerLines++;
		BodyContent content = body.build(this);
		ActionRow[] actionRows = new ActionRow[rows.size()];
		for (int index = 0; index < rows.size(); index++) actionRows[index] = actionRow(rows.get(index).kind(), definitions(rows.get(index)));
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
		List<Button> footer = List.of(
				new Button(VersionedText.text("automodpack.back"), once.wrap(cancel), ActionAreaLayout.Role.SECONDARY),
				new Button(VersionedText.text("automodpack.offer.joinWithout"), once.wrap(() -> {
					ScreenImpl.setScreen(parent);
					joinWithout.run();
				}), ActionAreaLayout.Role.OPTIONAL),
				new Button(VersionedText.text("automodpack.offer.syncModpack"), once.wrap(syncModpack), ActionAreaLayout.Role.PRIMARY));
		return new Login(VersionedText.text("automodpack.offer.title").withStyle(ChatFormatting.BOLD), TextColors.WHITE, List.of(), screen -> {
			int width = Math.max(1, screen.panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>(screen.paragraph(VersionedText.str("automodpack.offer.serverModpack"), width));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.offer.syncAnytime"), width));
			return column(screen, lines);
		}, List.of(new Row(ActionAreaLayout.RowKind.FOOTER, footer)), once.wrap(cancel));
	}

	public static MessageScreen originChange(String name, String approvedOrigins, String newOrigin, Runnable allowed, Runnable refused) {
		List<Button> footer = List.of(
				new Button(VersionedText.text("automodpack.originChange.refuse"), refused, ActionAreaLayout.Role.SECONDARY),
				new Button(VersionedText.text("automodpack.originChange.allow"), allowed, ActionAreaLayout.Role.PRIMARY));
		return new Login(VersionedText.text("automodpack.originChange.title").withStyle(ChatFormatting.BOLD), TextColors.WHITE, List.of(), screen -> {
			int width = Math.max(1, screen.panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>(screen.paragraph(VersionedText.str("automodpack.originChange.installed", name, approvedOrigins), width));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.originChange.nowServed", newOrigin), width));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.originChange.explain"), width));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.originChange.remember"), width));
			return column(screen, lines);
		}, List.of(new Row(ActionAreaLayout.RowKind.FOOTER, footer)), refused);
	}

	public static MessageScreen detachedJoin(Screen parent, String modpackName, boolean headMatchesActive, Runnable continueJoin, Runnable syncNow) {
		String name = modpackName == null ? "" : modpackName;
		Once once = new Once();
		Runnable continuePlaying = once.wrap(() -> {
			ScreenImpl.setScreen(parent);
			continueJoin.run();
		});
		List<Button> footer = List.of(
				new Button(VersionedText.text("automodpack.detached.continueJoin"), continuePlaying, ActionAreaLayout.Role.SECONDARY),
				new Button(VersionedText.text("automodpack.detached.syncNow"), once.wrap(syncNow), ActionAreaLayout.Role.PRIMARY));
		List<Function<MessageScreen, Component>> headers = name.isBlank()
				? List.of()
				: List.of(screen -> VersionedText.literal(name).withStyle(ChatFormatting.GRAY));
		return new Login(VersionedText.text("automodpack.detached.title").withStyle(ChatFormatting.BOLD), TextColors.WHITE, headers, screen -> {
			int width = Math.max(1, screen.panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>(screen.paragraph(VersionedText.str("automodpack.detached.localState", name), width));
			lines.add(blankLine());
			lines.addAll(headMatchesActive
					? screen.paragraph(VersionedText.str("automodpack.detached.sameGeneration"), width)
					: screen.paragraph(VersionedText.str("automodpack.detached.risk"), width, ChatFormatting.RED));
			lines.add(blankLine());
			lines.addAll(screen.paragraph(VersionedText.str("automodpack.detached.syncAnytime"), width));
			return column(screen, lines);
		}, List.of(new Row(ActionAreaLayout.RowKind.FOOTER, footer)), continuePlaying);
	}

	public static MessageScreen crossVersion(Screen parent, List<String> paragraphs, Runnable onSwitch) {
		return crossVersion(parent, "automodpack.crossVersion.title", paragraphs, onSwitch);
	}

	public static MessageScreen crossVersion(Screen parent, String titleKey, List<String> paragraphs, Runnable onSwitch) {
		List<String> copiedParagraphs = List.copyOf(paragraphs);
		Once once = new Once();
		Runnable back = once.wrap(() -> ScreenImpl.setScreen(parent));
		List<Button> footer = onSwitch == null
				? List.of(new Button(VersionedText.text("automodpack.back"), back, ActionAreaLayout.Role.PRIMARY))
				: List.of(new Button(VersionedText.text("automodpack.back"), back, ActionAreaLayout.Role.SECONDARY),
						new Button(VersionedText.text("automodpack.crossVersion.switch"), once.wrap(onSwitch), ActionAreaLayout.Role.PRIMARY));
		return new MessageScreen(VersionedText.text(titleKey).withStyle(ChatFormatting.BOLD), TextColors.WHITE, List.of(), screen -> {
			int width = Math.max(1, screen.panelWidth(BODY) - 8);
			List<MutableComponent> lines = new ArrayList<>();
			for (int index = 0; index < copiedParagraphs.size(); index++) {
				if (index > 0) lines.add(blankLine());
				lines.addAll(screen.paragraph(copiedParagraphs.get(index), width));
			}
			return column(screen, lines);
		}, List.of(new Row(ActionAreaLayout.RowKind.FOOTER, footer)), back);
	}

	public static MessageScreen error(Screen parent, FailureRequest request) {
		Runnable back = () -> ScreenImpl.setScreen(parent);
		Runnable retry = request.retryAction() == null ? null : () -> {
			ScreenImpl.setScreen(parent);
			request.retryAction().run();
		};
		List<Row> rows = retry == null
				? List.of(
						new Row(ActionAreaLayout.RowKind.AUXILIARY, List.of(
								new Button(VersionedText.text("automodpack.error.openLogs"), MessageScreen::openLogs, ActionAreaLayout.Role.OPTIONAL),
								new Button(VersionedText.text("automodpack.error.copyDetails"), () -> copy(request.diagnosticText()), ActionAreaLayout.Role.OPTIONAL))),
						new Row(ActionAreaLayout.RowKind.FOOTER, List.of(new Button(VersionedText.text("automodpack.back"), back, ActionAreaLayout.Role.SECONDARY))))
				: List.of(
						new Row(ActionAreaLayout.RowKind.AUXILIARY, List.of(
								new Button(VersionedText.text("automodpack.error.retry"), retry, ActionAreaLayout.Role.PRIMARY),
								new Button(VersionedText.text("automodpack.error.openLogs"), MessageScreen::openLogs, ActionAreaLayout.Role.OPTIONAL))),
						new Row(ActionAreaLayout.RowKind.FOOTER, List.of(
								new Button(VersionedText.text("automodpack.back"), back, ActionAreaLayout.Role.SECONDARY),
								new Button(VersionedText.text("automodpack.error.copyDetails"), () -> copy(request.diagnosticText()), ActionAreaLayout.Role.OPTIONAL))));
		List<Function<MessageScreen, Component>> headers = List.of(
				screen -> screen.copied ? VersionedText.text("automodpack.error.copied").withStyle(ChatFormatting.GREEN) : null,
				screen -> VersionedText.text("automodpack.error.category", VersionedText.text(request.category().translationKey())).withStyle(ChatFormatting.GRAY));
		return new MessageScreen(VersionedText.text("automodpack.error.titleLine", VersionedText.str("automodpack.error")).withStyle(ChatFormatting.RED), TextColors.WHITE, headers,
				screen -> fullWidth(screen, errorBody(screen, Math.max(1, screen.width - 30), request)), rows, back);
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
				new Row(ActionAreaLayout.RowKind.AUXILIARY, List.of(
						new Button(VersionedText.text("automodpack.error.copyDetails"),
								() -> copy("Origin: " + origin + "\nExpected fingerprint: " + expectedFingerprint + "\nPresented fingerprint: " + presentedFingerprint), ActionAreaLayout.Role.OPTIONAL),
						new Button(VersionedText.text("automodpack.learnmore"), () -> UriOpener.openUri(SECURITY_DOCS_URL + "#certificate-mismatch"), ActionAreaLayout.Role.OPTIONAL))),
				new Row(ActionAreaLayout.RowKind.FOOTER, List.of(new Button(VersionedText.text("automodpack.back"), back, ActionAreaLayout.Role.SECONDARY))));
		return new MessageScreen(VersionedText.text("automodpack.pinMismatch.title").withStyle(ChatFormatting.BOLD), TextColors.LIGHT_RED, headers, screen -> {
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
		}, rows, back);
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
		private Login(Component heading, int headingColor, List<Function<MessageScreen, Component>> headers, Body body, List<Row> rows, Runnable onCloseAction) {
			super(heading, headingColor, headers, body, rows, onCloseAction);
		}
	}
}
