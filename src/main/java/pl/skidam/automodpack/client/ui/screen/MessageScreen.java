package pl.skidam.automodpack.client.ui.screen;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.MarkdownText;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.versioned.VersionedToasts;
import pl.skidam.automodpack.client.ui.widget.Countdown;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.Prompt.Header;
import pl.skidam.automodpack_core.screen.Prompt.Line;
import pl.skidam.automodpack_core.screen.Prompt.Literal;
import pl.skidam.automodpack_core.screen.Prompt.Paragraph;
import pl.skidam.automodpack_core.screen.Prompt.Role;
import pl.skidam.automodpack_core.screen.Prompt.RowKind;
import pl.skidam.automodpack_core.screen.Prompt.Segments;
import pl.skidam.automodpack_core.screen.Prompt.Text;
import pl.skidam.automodpack_core.screen.Prompt.Tone;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.text.L10n;

/**
 * One data-driven prompt: a title, optional header lines, wrapped paragraphs and the shared action rail.
 * The prompt itself is a core {@link Prompt}; this screen only maps its tones, roles and effects to Minecraft.
 */
public class MessageScreen extends VersionedScreen {
	private static final String ENGLISH_SKIP_PHRASE = "I accept the risk";
	private static final int FIELD_MAX_LENGTH = 128;
	// A colon-separated fingerprint is 95 characters; Ctrl+V of a whole chat line around it must not cut it off.
	private static final int FINGERPRINT_FIELD_MAX_LENGTH = 512;
	/** Vanilla's bordered EditBox draws its text 4px inside each edge. */
	private static final int FIELD_TEXT_INSET = 4;
	/** The prompts of a join, drawn as cards. */
	private static final Set<Prompt.Kind> CARDS = Set.of(Prompt.Kind.OFFER, Prompt.Kind.VALIDATION, Prompt.Kind.SKIP);

	private record Button(Component label, Runnable onPress, ActionAreaLayout.Role role) {}

	private record Row(ActionAreaLayout.RowKind kind, List<Button> buttons) {}

	/** A button locked by the read countdown, with the label it gets back once unlocked. */
	private record Gate(ActionDefinition definition, Component label) {}

	private final Prompt prompt;
	private final Consumer<String> onAnswer;
	private final Countdown countdown;
	private final List<Gate> gated = new ArrayList<>();
	private final AtomicBoolean answered = new AtomicBoolean();
	private boolean copied;
	private Component titleComponent;
	private List<Component> headerComponents = List.of();
	private int titleTop;
	private EditBox field;
	private String fieldValue = "";
	private Component fingerprintFeedback;
	private Runnable primaryPress;
	private ActionDefinition primaryDefinition;
	private List<MutableComponent> stackLines = List.of();
	private List<MutableComponent> hintLines = List.of();
	private int stackTop;
	private int fieldY;

	protected MessageScreen(Prompt prompt, Consumer<String> onAnswer) {
		super(VersionedText.literal(resolve(prompt.title())));
		this.prompt = prompt;
		this.onAnswer = onAnswer;
		this.countdown = prompt.enabledAfterSeconds() > 0 ? new Countdown(prompt.enabledAfterSeconds()) : null;
	}

	/** Builds the one generic prompt screen; login gates keep their marker so restore never lands on them. */
	public static MessageScreen forPrompt(Prompt prompt, Consumer<String> onAnswer) {
		return prompt.holdsLogin() ? new Login(prompt, onAnswer) : new MessageScreen(prompt, onAnswer);
	}

	public Prompt.Kind promptKind() {
		return prompt.kind();
	}

	@Override
	protected boolean card() {
		return CARDS.contains(prompt.kind());
	}

	@Override
	protected void init() {
		super.init();
		gated.clear();
		primaryPress = null;
		primaryDefinition = null;
		// Resolved once per init: the render loop must not rebuild text or header lists at frame rate.
		titleComponent = VersionedText.literal(resolve(prompt.title())).withStyle(ChatFormatting.BOLD);
		headerComponents = headers();
		int headerLines = 1 + prompt.headers().size() + (copied ? 1 : 0);
		int wrapWidth = prompt.fullWidth() ? Math.max(1, this.width - 30) : dialogWidth();
		// Server-written Markdown leaves the body for its own scroll box, so our lines always stay in view.
		List<Paragraph> ownBody = new ArrayList<>();
		List<MutableComponent> notesLines = new ArrayList<>();
		for (Paragraph paragraph : prompt.body()) {
			if (paragraph.line() instanceof Prompt.Markdown markdown) {
				notesLines.addAll(MarkdownText.lines(this.font, markdown.source(), wrapWidth, true));
			} else {
				ownBody.add(paragraph);
			}
		}
		List<MutableComponent> bodyLines = paragraphLines(ownBody, wrapWidth);
		stackLines = paragraphLines(prompt.stack(), wrapWidth);
		hintLines = paragraphLines(prompt.fieldHint(), wrapWidth);
		int stackHeight = 0;
		if (prompt.field() != null) {
			// The fingerprint feedback draws one line in the hint slot, so the slot never shrinks below it.
			int hintHeight = Math.max(hintLines.size(), fingerprintField() ? 1 : 0) * LINE_HEIGHT;
			stackHeight = stackLines.size() * LINE_HEIGHT + ActionAreaLayout.SEAM + ActionAreaLayout.BUTTON_HEIGHT
					+ ActionAreaLayout.SEAM + hintHeight;
		}
		List<Row> builtRows = rows();
		ActionRow[] actionRows = new ActionRow[builtRows.size()];
		for (int index = 0; index < builtRows.size(); index++) {
			actionRows[index] = actionRow(builtRows.get(index).kind(), definitions(builtRows.get(index)));
		}
		int bodyWidth = prompt.fullWidth() ? panelWidth(Math.max(1, this.width - 30)) : dialogWidth();
		Dialog dialog = addDialogWithNotes(
				card() ? cardHeaderHeight(!prompt.headers().isEmpty()) : headerLines * LINE_HEIGHT, bodyWidth,
				bodyLines, notesLines, stackHeight, actionRows);
		this.titleTop = dialog.titleTop();
		addActionAreaAt(dialog.actionsTop(), actionRows);
		if (countdown != null && countdown.running()) showCountdown();
		if (prompt.field() != null) {
			stackTop = dialog.stackTop();
			fieldY = stackTop + stackLines.size() * LINE_HEIGHT + ActionAreaLayout.SEAM;
			int fieldRail = inputRowWidth();
			String placeholder = truncateToWidth(
					this.font, resolve(prompt.field().placeholder()), fieldRail - 2 * FIELD_TEXT_INSET);
			field = fieldWidget(
					(this.width - fieldRail) / 2, fieldY, fieldRail,
					VersionedText.literal(resolve(prompt.field().label())), null,
					fingerprintField() ? FINGERPRINT_FIELD_MAX_LENGTH : FIELD_MAX_LENGTH);
			// The responder keeps fieldValue live typed text, so a resize (init runs again) restores it instead of "".
			field.setResponder(value -> {
				String fingerprint = fingerprintField() ? NetUtils.extractFingerprint(value) : null;
				if (fingerprint != null && !fingerprint.equals(value)) {
					// A pasted chat line or invite address keeps only its fingerprint; setValue re-enters with it.
					field.setValue(fingerprint);
					return;
				}
				fieldValue = value;
				field.setSuggestion(value.isEmpty() ? placeholder : null);
				fingerprintFeedback = fingerprintFeedback(value);
			});
			field.setSuggestion(fieldValue.isEmpty() ? placeholder : null);
			field.setValue(fieldValue);
			setInitialFocus(field);
		}
	}

	private ActionDefinition[] definitions(Row row) {
		List<ActionDefinition> definitions = new ArrayList<>(row.buttons().size());
		for (Button button : row.buttons()) {
			ActionDefinition definition = switch (button.role()) {
				case SECONDARY -> secondaryAction(button.label(), press -> button.onPress().run());
				case OPTIONAL -> optionalAction(button.label(), press -> button.onPress().run());
				case PRIMARY -> primaryAction(button.label(), press -> button.onPress().run());
			};
			if (button.role() == ActionAreaLayout.Role.PRIMARY) {
				primaryDefinition = definition;
				if (prompt.enabledAfterSeconds() > 0) gated.add(new Gate(definition, button.label()));
			}
			definitions.add(definition);
		}
		return definitions.toArray(ActionDefinition[]::new);
	}

	private List<Row> rows() {
		List<Row> rows = new ArrayList<>();
		boolean extrasAdded = false;
		for (Prompt.ActionRow row : prompt.rows()) {
			if (!extrasAdded && row.kind() == RowKind.FOOTER) {
				rows.addAll(extraAuxiliaryRows());
				extrasAdded = true;
			}
			List<Button> buttons = new ArrayList<>();
			for (Prompt.Action action : row.actions()) buttons.add(button(action));
			rows.add(
					new Row(
							row.kind() == RowKind.FOOTER ? ActionAreaLayout.RowKind.FOOTER
									: ActionAreaLayout.RowKind.AUXILIARY,
							buttons));
		}
		if (!extrasAdded) rows.addAll(extraAuxiliaryRows());
		return rows;
	}

	/** Subclasses may append the rows that need their own state; the restart screen adds stale packs here. */
	protected List<Row> extraAuxiliaryRows() {
		return List.of();
	}

	private Button button(Prompt.Action action) {
		Runnable press = switch (action.effect()) {
			case COPY -> () -> copy(resolve(prompt.copyText()));
			case OPEN_LOGS -> MessageScreen::openLogs;
			case OPEN_URI -> () -> UriOpener.openUri(action.value());
			case ANSWER -> () -> {
				if (action.role() == Role.PRIMARY && !acceptField()) return;
				answer(action.answer());
			};
		};
		if (action.role() == Role.PRIMARY) primaryPress = press;
		return new Button(styled(action.label(), action.bold()), press, role(action.role()));
	}

	private static ActionAreaLayout.Role role(Role role) {
		return switch (role) {
			case PRIMARY -> ActionAreaLayout.Role.PRIMARY;
			case SECONDARY -> ActionAreaLayout.Role.SECONDARY;
			case OPTIONAL -> ActionAreaLayout.Role.OPTIONAL;
		};
	}

	@Override
	public void tick() {
		super.tick();
		if (countdown == null || !countdown.running()) return;
		countdown.tick();
		if (countdown.running()) {
			showCountdown();
			return;
		}
		for (Gate gate : gated) {
			if (gate.definition().widget() == null) continue;
			gate.definition().widget().active = true;
			gate.definition().widget().setMessage(gate.label());
		}
		gated.clear();
	}

	private void showCountdown() {
		for (Gate gate : gated) {
			if (gate.definition().widget() == null) continue;
			gate.definition().widget().active = false;
			gate.definition()
					.widget()
					.setMessage(
							countdownLabel(
									this.font, gate.label(), countdown.secondsRemaining(),
									gate.definition().widget().getWidth()));
		}
	}

	@Override
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		if (card()) drawCard(matrices, !headerComponents.isEmpty());
	}

	private void renderCard(VersionedMatrices matrices) {
		drawCardHeader(
				matrices, resolve(prompt.title()),
				headerComponents.isEmpty() ? "" : headerComponents.get(0).getString(), "", 0);
		if (prompt.field() == null) return;
		drawLines(matrices, stackLines, stackTop);
		int hintY = fieldY + ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.SEAM;
		drawLines(matrices, fingerprintFeedback == null ? hintLines : List.of(fingerprintFeedback), hintY);
	}

	private void drawLines(VersionedMatrices matrices, List<? extends Component> lines, int top) {
		for (int line = 0; line < lines.size(); line++) {
			drawTextWithShadow(
					matrices, this.font, lines.get(line), dialogLeft(), top + line * LINE_HEIGHT, TextColors.WHITE);
		}
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		if (card()) {
			renderCard(matrices);
			return;
		}
		drawCenteredTextWithShadow(
				matrices, this.font, titleComponent, this.width / 2, titleTop, titleColor(prompt.titleTone()));
		int y = titleTop;
		for (Component header : headerComponents) {
			y += LINE_HEIGHT;
			drawCenteredTextWithShadow(matrices, this.font, header, this.width / 2, y, TextColors.WHITE);
		}
		if (prompt.field() == null) return;
		drawCenteredLines(matrices, stackLines, stackTop);
		int hintY = fieldY + ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.SEAM;
		if (fingerprintFeedback != null) {
			drawCenteredTextWithShadow(
					matrices, this.font, fingerprintFeedback, this.width / 2, hintY, TextColors.WHITE);
		} else {
			drawCenteredLines(matrices, hintLines, hintY);
		}
	}

	@Override
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		if (field != null && field.isFocused() && isEnterKey(keyCode) && primaryDefinition != null
				&& primaryDefinition.widget() != null && primaryDefinition.widget().active && primaryPress != null) {
			primaryPress.run();
			return true;
		}
		return super.onKeyPress(keyCode, scanCode, modifiers);
	}

	@Override
	public void onClose() {
		answer(prompt.closeAnswer());
	}

	/** The one place a prompt answer leaves the screen; subclasses may intercept answers that own richer behavior. */
	protected void answer(String value) {
		if (!claimAnswer()) return;
		onAnswer.accept(value);
	}

	/** Claims the screen's single terminal answer; a second click or key must never fire the same action again. */
	protected boolean claimAnswer() {
		return answered.compareAndSet(false, true);
	}

	/** Checks the typed gate before accepting the primary answer; a mismatch shows the prompt's failure toast and stays. */
	private boolean acceptField() {
		if (prompt.field() == null) return true;
		fieldValue = field == null ? "" : field.getValue().strip();
		String expected = resolve(prompt.field().expected());
		boolean matches = switch (prompt.field().match()) {
			case FINGERPRINT -> NetUtils.matchesFingerprint(fieldValue, expected);
			case PHRASE ->
				L10n.matchesPhrase(fieldValue, expected) || L10n.matchesPhrase(fieldValue, ENGLISH_SKIP_PHRASE);
		};
		if (matches) {
			fieldValue = "";
			if (field != null) field.setValue("");
			return true;
		}
		VersionedToasts.add(
				VersionedText.text(prompt.field().failure().key(), resolvedArgs(prompt.field().failure())),
				VersionedText.text("automodpack.retry"));
		return false;
	}

	/** As wide as the card, or else as a whole 64-character SHA-256 fingerprint. */
	private int inputRowWidth() {
		if (card()) return dialogWidth();
		int fingerprint = this.font.width("0".repeat(64)) + 2 * FIELD_TEXT_INSET;
		return Math.max(1, Math.min(this.width - 20, fingerprint));
	}

	private boolean fingerprintField() {
		return prompt.field() != null && prompt.field().match() == Prompt.Match.FINGERPRINT;
	}

	/**
	 * One quiet line once the field holds exactly one complete fingerprint: green when it is the server's, red when it is
	 * not. It never shows the expected value, and Verify still runs the same check before anything is trusted.
	 */
	private Component fingerprintFeedback(String value) {
		if (!fingerprintField() || NetUtils.extractFingerprint(value) == null) return null;
		boolean matches = NetUtils.matchesFingerprint(value, resolve(prompt.field().expected()));
		String text = VersionedText.str(
				matches ? "automodpack.validation.fingerprint.matches" : "automodpack.validation.fingerprint.mismatch");
		return VersionedText.literal(truncateToWidth(this.font, text, dialogWidth()))
				.withStyle(matches ? ChatFormatting.GREEN : ChatFormatting.RED);
	}

	private List<Component> headers() {
		List<Component> headers = new ArrayList<>();
		if (copied && prompt.kind() == Prompt.Kind.FAILURE) {
			headers.add(styled(Text.of("automodpack.error.copied"), Tone.SUCCESS, false));
		}
		for (Header header : prompt.headers()) headers.add(styled(header.line(), header.tone(), header.bold()));
		if (copied && prompt.kind() != Prompt.Kind.FAILURE) {
			headers.add(styled(Text.of("automodpack.error.copied"), Tone.SUCCESS, false));
		}
		return headers;
	}

	private List<MutableComponent> paragraphLines(List<Paragraph> paragraphs, int wrapWidth) {
		List<MutableComponent> lines = new ArrayList<>();
		for (Paragraph paragraph : paragraphs) {
			if (!lines.isEmpty() && paragraph.newBlock()) lines.add(blankLine());
			lines.addAll(wrapped(paragraph.line(), paragraph.tone(), wrapWidth));
		}
		return lines;
	}

	private List<MutableComponent> wrapped(Line line, Tone tone, int wrapWidth) {
		if (card() && tone == Tone.WARNING) return accentParagraph(this.font, resolve(line), wrapWidth);
		ChatFormatting formatting = formatting(tone);
		return formatting == null ? wrapParagraph(this.font, resolve(line), wrapWidth)
				: wrapParagraph(this.font, resolve(line), wrapWidth, formatting);
	}

	private static Component styled(Line line, boolean bold) {
		return styled(line, Tone.NORMAL, bold);
	}

	private static Component styled(Line line, Tone tone, boolean bold) {
		MutableComponent component = VersionedText.literal(resolve(line));
		ChatFormatting formatting = formatting(tone);
		if (formatting != null) component = component.withStyle(formatting);
		if (bold) component = component.withStyle(ChatFormatting.BOLD);
		return component;
	}

	private static ChatFormatting formatting(Tone tone) {
		return switch (tone) {
			case MUTED -> ChatFormatting.GRAY;
			case WARNING -> ChatFormatting.YELLOW;
			case DANGER, CRITICAL -> ChatFormatting.RED;
			case SUCCESS -> ChatFormatting.GREEN;
			case NORMAL -> null;
		};
	}

	private static int titleColor(Tone tone) {
		return switch (tone) {
			case CRITICAL -> TextColors.LIGHT_RED;
			default -> TextColors.WHITE;
		};
	}

	private static String resolve(Line line) {
		if (line instanceof Text text) return VersionedText.str(text.key(), resolvedArgs(text));
		if (line instanceof Literal literal) return literal.value();
		if (line instanceof Prompt.Markdown markdown) return markdown.source();
		if (line instanceof Segments segments) {
			StringBuilder value = new StringBuilder();
			for (Line part : segments.parts()) value.append(resolve(part));
			return value.toString();
		}
		return "";
	}

	private static Object[] resolvedArgs(Text text) {
		Object[] args = new Object[text.args().size()];
		for (int index = 0; index < args.length; index++) {
			Object arg = text.args().get(index);
			args[index] = arg instanceof Line line ? resolve(line) : arg;
		}
		return args;
	}

	private void copy(String text) {
		Minecraft.getInstance().keyboardHandler.setClipboard(text);
		copied = true;
		rebuild();
	}

	private static void openLogs() {
		Path gameDirectory = GameDirectory.current();
		Path logsDirectory = gameDirectory.resolve("logs");
		UriOpener.openUri((Files.isDirectory(logsDirectory) ? logsDirectory : gameDirectory).toUri());
	}

	/** The prompts that sit on a live login query; ScreenImpl.isReturnTarget must never restore them. */
	public static final class Login extends MessageScreen implements LoginGate {
		private Login(Prompt prompt, Consumer<String> onAnswer) {
			super(prompt, onAnswer);
		}
	}

	/** The restart prompt keeps its changelog and modpack doors, stale-pack cleanup and instance timeline above the restart pair. */
	public static final class Restart extends MessageScreen {
		private final Changelogs changelogs;
		private final Runnable onContinue;
		private final InstalledModpackController controller = new InstalledModpackController();
		private List<InstalledPacks.Stale> stalePacks = List.of();
		private boolean stalePacksLoaded;
		private boolean stalePacksRequested;

		public Restart(Prompt prompt, Changelogs changelogs) {
			this(prompt, changelogs, null);
		}

		public Restart(Prompt prompt, Changelogs changelogs, Runnable onContinue) {
			super(prompt, value -> {});
			this.changelogs = changelogs;
			this.onContinue = onContinue;
		}

		@Override
		protected void init() {
			super.init();
			loadStalePacks();
		}

		/** The stale-pack scan reads storage, so it runs off the render thread; the row appears when the scan lands. */
		private void loadStalePacks() {
			if (stalePacksLoaded || stalePacksRequested) return;
			stalePacksRequested = true;
			task(controller.workspace()::stalePacks, loaded -> {
				stalePacksLoaded = true;
				stalePacks = loaded;
				rebuild();
			});
		}

		@Override
		protected List<Row> extraAuxiliaryRows() {
			if (stalePacks.isEmpty()) return List.of();
			return List.of(
					new Row(
							ActionAreaLayout.RowKind.AUXILIARY,
							List.of(
									new Button(
											VersionedText.text("automodpack.restart.removeStale"),
											() -> controller.offerStalePackRemoval(this::reloadAfterStaleRemoval),
											ActionAreaLayout.Role.OPTIONAL))));
		}

		/** The removal flow forgets packs one by one; rescan on return so the row reflects what is actually left. */
		private void reloadAfterStaleRemoval() {
			stalePacksLoaded = false;
			stalePacksRequested = false;
			stalePacks = List.of();
			ScreenImpl.setScreen(this);
		}

		@Override
		protected void answer(String value) {
			switch (value) {
				case Prompts.CHANGELOG -> ScreenManager.changelog(changelogs);
				case Prompts.MODPACKS -> ScreenImpl.setScreen(new InstalledModpacksScreen(this));
				case Prompts.TIMELINE -> controller.openStateHistory(this, this::rebuild);
				// Navigation answers keep the screen reachable; only the answers that leave it claim the single activation.
				default -> {
					if (!claimAnswer()) return;
					if (Prompts.CONFIRM.equals(value)) {
						Minecraft.getInstance().stop();
					} else if (Prompts.CONTINUE.equals(value) && onContinue != null) {
						onContinue.run();
					} else {
						ScreenImpl.multiplayer();
					}
				}
			}
		}
	}
}
