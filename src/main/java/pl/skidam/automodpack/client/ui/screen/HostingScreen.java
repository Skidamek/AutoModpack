package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.host.HostCommands;
import pl.skidam.automodpack_core.host.HostSource;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;

/** What this instance hosts to players joining its worlds; never an installed pack, so it lives on its own card. */
public final class HostingScreen extends VersionedScreen {
	private static final int SHORT_TOKEN = 12;
	/** Matches the Verify screen, so a host can read both ends aloud to a player comparing them. */
	private static final int SHORT_FINGERPRINT = 16;

	private final Screen parent;
	private final InstalledModpackController controller = new InstalledModpackController();
	private HostCommands.Overview overview;
	/** The active pack and whether this instance relays it, read with the overview; empty until it loads. */
	private String activeModpackId = "";
	private String activeModpackName = "";
	private boolean relayed;
	private String outcomeLine;
	private boolean outcomeFailed;
	private boolean busy = true;
	private boolean loading;
	private int titleTop;
	private int statusY;

	private record HostingState(HostCommands.Overview overview, PackWorkspace.RelayState relay) {}

	private record GeneratedState(HostCommands.Outcome outcome, HostingState hosting) {}

	public HostingScreen(Screen parent) {
		super(VersionedText.text("automodpack.hosting.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		super.init();
		if (overview == null && !loading) {
			busy = true;
			loading = true;
			load();
		}
		boolean generates = overview != null && overview.source() instanceof HostSource.Generated && !busy;
		MutableComponent generate = VersionedText.text("automodpack.hosting.generate");
		MutableComponent preview = VersionedText.text("automodpack.hosting.preview");
		List<ActionDefinition> rowDefs = new ArrayList<>();
		if (!activeModpackId.isEmpty()) {
			MutableComponent share = VersionedText
					.text(relayed ? "automodpack.management.shareOn" : "automodpack.management.shareOff");
			String modpackId = activeModpackId;
			boolean allow = !relayed;
			rowDefs.add(busy ? disabledAction(share) : optionalAction(share, press -> toggleRelay(modpackId, allow)));
		}
		rowDefs.add(generates ? primaryAction(generate, press -> run(false)) : disabledAction(generate));
		rowDefs.add(generates ? optionalAction(preview, press -> run(true)) : disabledAction(preview));
		rowDefs.add(
				overview != null && overview.pinSuffix() != null
						? optionalAction(
								VersionedText.text("automodpack.hosting.copyPin"),
								press -> Minecraft.getInstance().keyboardHandler.setClipboard(overview.pinSuffix()))
						: disabledAction(VersionedText.text("automodpack.hosting.copyPin")));
		ActionRow actions = actionRow(ActionAreaLayout.RowKind.AUXILIARY, rowDefs.toArray(ActionDefinition[]::new));
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.back"), press -> ScreenImpl.setScreen(parent)));
		// The stack slot holds one status line (busy or the last outcome), reserved so the buttons never jump.
		Dialog dialog = layoutDialog(2 * LINE_HEIGHT, lines().size() * LINE_HEIGHT, LINE_HEIGHT, actions, footer);
		titleTop = dialog.titleTop();
		statusY = dialog.stackTop();
		addDialogBody(dialog, lines());
		addActionAreaAt(dialog.actionsTop(), actions, footer);
	}

	private void toggleRelay(String modpackId, boolean allow) {
		if (busy) return;
		overview = null;
		busy = true;
		loading = true;
		rebuild();
		task(() -> {
			controller.workspace().setRelayed(modpackId, allow);
			Common.refreshClientHost();
			return read();
		}, this::loaded, this::fail);
	}

	private List<MutableComponent> lines() {
		List<MutableComponent> lines = new ArrayList<>();
		if (overview == null) {
			lines.add(VersionedText.text("automodpack.hosting.loading").withStyle(ChatFormatting.GRAY));
			return lines;
		}
		lines.addAll(
				wrapParagraph(
						this.font, joinersGet(overview.source()).getString(), dialogWidth(), ChatFormatting.YELLOW));
		lines.add(blankLine());
		if (overview.generated().isPresent()) {
			HostCommands.Generated generated = overview.generated().get();
			String name = generated.name().isBlank() ? generated.modpackId() : generated.name();
			lines.add(VersionedText.text("automodpack.hosting.generated", name).withStyle(ChatFormatting.WHITE));
			List<JournalEntry> history = overview.history();
			if (!history.isEmpty()) {
				String last = UiFormat.formatInstant(history.get(history.size() - 1).createdAt());
				lines.add(VersionedText.text("automodpack.hosting.lastGenerated", last).withStyle(ChatFormatting.GRAY));
			}
		} else {
			lines.add(VersionedText.text("automodpack.hosting.notGenerated").withStyle(ChatFormatting.GRAY));
		}
		lines.add(blankLine());
		if (overview.signingFingerprint() == null) {
			lines.add(VersionedText.text("automodpack.hosting.noFingerprint").withStyle(ChatFormatting.GRAY));
		} else {
			String fingerprint = NetUtils.shortenFingerprint(overview.signingFingerprint(), SHORT_FINGERPRINT);
			lines.add(
					VersionedText.text("automodpack.hosting.fingerprint", fingerprint).withStyle(ChatFormatting.WHITE));
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.hosting.pinHint"), dialogWidth(),
							ChatFormatting.GRAY));
		}
		return lines;
	}

	private MutableComponent joinersGet(HostSource source) {
		if (source instanceof HostSource.Relay relay) {
			return VersionedText.text(
					"automodpack.hosting.joinersGetRelay",
					relay.modpackId().equals(activeModpackId) ? activeModpackName : relay.modpackId());
		}
		if (source instanceof HostSource.None none) {
			if (none.absence().kind() == PackAbsence.Kind.NOT_SHARED && !activeModpackId.isEmpty()) {
				return VersionedText.text("automodpack.hosting.joinersGetNotShared", activeModpackName);
			}
			return VersionedText.text("automodpack.hosting.joinersGetNothing", none.absence().detail());
		}
		return VersionedText.text("automodpack.hosting.joinersGetGenerated");
	}

	private void load() {
		task(this::read, this::loaded, this::fail);
	}

	private HostingState read() throws Exception {
		HostCommands.Overview loaded = HostCommands.readOverview(GameDirectory.current());
		return new HostingState(loaded, controller.workspace().relayState());
	}

	private void loaded(HostingState state) {
		loading = false;
		activeModpackId = state.relay().modpackId();
		activeModpackName = state.relay().name();
		relayed = state.relay().relayed();
		overview = state.overview();
		busy = false;
		endBusy();
		rebuild();
	}

	private void run(boolean preview) {
		if (busy) return;
		busy = true;
		beginBusy();
		outcomeLine = null;
		rebuild();
		task(() -> new GeneratedState(HostCommands.generateForScreen(preview), read()), state -> {
			outcomeLine = describe(state.outcome());
			outcomeFailed = state.outcome().kind() == HostCommands.OutcomeKind.NOTHING
					|| state.outcome().kind() == HostCommands.OutcomeKind.REFUSED;
			loaded(state.hosting());
		}, this::fail);
	}

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	private static String describe(HostCommands.Outcome outcome) {
		String token = outcome.contentToken() == null ? "" : shortToken(outcome.contentToken());
		String line = switch (outcome.kind()) {
			case PUBLISHED -> VersionedText.str("automodpack.hosting.published", outcome.files(), token);
			case NO_CHANGES -> VersionedText.str("automodpack.hosting.noChanges", token);
			case PREVIEW -> VersionedText.str("automodpack.hosting.previewReady", outcome.files(), token);
			case NOTHING, REFUSED -> VersionedText.str("automodpack.hosting.failed", outcome.detail());
		};
		return outcome.kind() == HostCommands.OutcomeKind.PREVIEW && !outcome.detail().isBlank()
				? line + " " + outcome.detail()
				: line;
	}

	private static String shortToken(String token) {
		return token.length() <= SHORT_TOKEN ? token : token.substring(0, SHORT_TOKEN);
	}

	private void fail(Throwable exception) {
		loading = false;
		busy = false;
		endBusy();
		ScreenManager.failure(
				FailureRequest.of(
						exception, "automodpack.error.storage", FailureCategory.STORAGE,
						FailureDestination.CURRENT_SCREEN, null));
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font, this.title.copy().withStyle(ChatFormatting.BOLD), this.width / 2, titleTop,
				TextColors.WHITE);
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.literal(
						truncateToWidth(this.font, VersionedText.str("automodpack.hosting.description"), dialogWidth()))
						.withStyle(ChatFormatting.GRAY),
				this.width / 2, titleTop + LINE_HEIGHT, TextColors.WHITE);
		if (isBusyVisible()) {
			drawBusyStatus(matrices, statusY);
		} else if (outcomeLine != null) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.literal(truncateToWidth(this.font, outcomeLine, dialogWidth()))
							.withStyle(outcomeFailed ? ChatFormatting.RED : ChatFormatting.GREEN),
					this.width / 2, statusY, TextColors.WHITE);
		}
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
