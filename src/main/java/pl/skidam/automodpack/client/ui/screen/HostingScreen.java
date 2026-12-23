package pl.skidam.automodpack.client.ui.screen;

import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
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
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.GameDirectory;

/** What players who join this instance's worlds get, the switch for it, and the invite that carries its fingerprint. */
public final class HostingScreen extends VersionedScreen {
	/** Matches the Verify screen, so a host can read both ends aloud to a player comparing them. */
	private static final int SHORT_FINGERPRINT = 16;
	private static final int ADDRESS_MAX_LENGTH = 512;
	/** From the TEST-NET-1 documentation block: connecting a UDP socket only looks up the route and sends nothing. */
	private static final InetSocketAddress ROUTE_PROBE = new InetSocketAddress("192.0.2.1", 9);

	private final Screen parent;
	private final InstalledModpackController controller = new InstalledModpackController();
	private HostingState state;
	private String outcomeLine;
	private boolean outcomeFailed;
	private boolean busy = true;
	private boolean loading;
	private EditBox addressField;
	private String address = "";
	private int titleTop;
	private int addressLabelY;
	private int statusY;

	private record HostingState(HostCommands.Overview overview, PackWorkspace.SharingState sharing, String lanAddress) {
		boolean generates() {
			return overview.source() instanceof HostSource.Generated;
		}

		boolean invites() {
			return !(overview.source() instanceof HostSource.None) && overview.signingFingerprint() != null;
		}
	}

	private record GeneratedState(HostCommands.Outcome outcome, HostingState hosting) {}

	public HostingScreen(Screen parent) {
		super(VersionedText.text("automodpack.hosting.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		super.init();
		if (state == null && !loading) {
			busy = true;
			loading = true;
			task(this::read, this::loaded, this::fail);
		}
		boolean invites = state != null && state.invites();
		ActionRow actions = actionRow(ActionAreaLayout.RowKind.AUXILIARY, actions().toArray(ActionDefinition[]::new));
		ActionDefinition back = secondaryAction(
				VersionedText.text("automodpack.back"), press -> ScreenImpl.setScreen(parent));
		ActionRow footer = invites
				? actionRow(
						ActionAreaLayout.RowKind.FOOTER, back,
						optionalAction(VersionedText.text("automodpack.hosting.copyInvite"), press -> copyInvite()))
				: actionRow(ActionAreaLayout.RowKind.FOOTER, back);
		// The stack holds the address box and one status line, reserved so the buttons never jump.
		int addressHeight = LINE_HEIGHT + ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.GAP;
		List<MutableComponent> lines = lines();
		Dialog dialog = layoutDialog(
				2 * LINE_HEIGHT, lines.size() * LINE_HEIGHT, LINE_HEIGHT + (invites ? addressHeight : 0), actions,
				footer);
		titleTop = dialog.titleTop();
		addressLabelY = dialog.stackTop();
		statusY = dialog.stackTop() + (invites ? addressHeight : 0);
		addDialogBody(dialog, lines);
		addressField = null;
		if (invites) {
			if (address.isBlank()) address = state.lanAddress();
			int rail = Math.min(ActionAreaLayout.RAIL, dialogWidth());
			addressField = fieldWidget(
					(this.width - rail) / 2, addressLabelY + LINE_HEIGHT, rail,
					VersionedText.text("automodpack.hosting.address"), null, ADDRESS_MAX_LENGTH);
			addressField.setValue(address);
			addressField.setResponder(value -> address = value);
		}
		addActionAreaAt(dialog.actionsTop(), actions, footer);
	}

	private List<ActionDefinition> actions() {
		boolean shared = state != null && state.sharing().shared();
		MutableComponent share = VersionedText
				.text(shared ? "automodpack.management.shareOn" : "automodpack.management.shareOff");
		List<ActionDefinition> actions = new ArrayList<>();
		actions.add(busy ? disabledAction(share) : optionalAction(share, press -> toggleSharing()));
		if (state == null || !state.generates()) return actions;
		MutableComponent generate = VersionedText.text("automodpack.hosting.generate");
		MutableComponent preview = VersionedText.text("automodpack.hosting.preview");
		actions.add(busy ? disabledAction(preview) : optionalAction(preview, press -> run(true)));
		actions.add(busy ? disabledAction(generate) : primaryAction(generate, press -> run(false)));
		return actions;
	}

	private void toggleSharing() {
		if (busy) return;
		busy = true;
		beginBusy();
		outcomeLine = null;
		PackWorkspace.SharingState sharing = state.sharing();
		rebuild();
		task(() -> {
			controller.workspace().setShared(sharing.modpackId(), !sharing.shared());
			Common.refreshClientHost();
			return read();
		}, this::loaded, this::fail);
	}

	/** The box takes what e4mc, World Host or the player's router setup hands out; the fingerprint is ours to add. */
	private void copyInvite() {
		try {
			String plain = ServerAddressPin.lenientAddress(address.strip());
			AddressHelpers.parseOrigin(plain);
			Minecraft.getInstance().keyboardHandler
					.setClipboard(ServerAddressPin.formatSigning(plain, state.overview().signingFingerprint()));
			outcomeLine = VersionedText.str("automodpack.hosting.inviteCopied");
			outcomeFailed = false;
		} catch (IllegalArgumentException e) {
			outcomeLine = VersionedText.str("automodpack.hosting.addressInvalid");
			outcomeFailed = true;
		}
	}

	private List<MutableComponent> lines() {
		List<MutableComponent> lines = new ArrayList<>();
		if (state == null) {
			lines.add(VersionedText.text("automodpack.hosting.loading").withStyle(ChatFormatting.GRAY));
			return lines;
		}
		HostCommands.Overview overview = state.overview();
		lines.addAll(wrapParagraph(this.font, joinersGet().getString(), dialogWidth(), ChatFormatting.YELLOW));
		if (state.generates() && overview.generated().isPresent()) {
			lines.add(blankLine());
			String name = overview.generated().get().name();
			if (!name.isBlank()) {
				lines.add(VersionedText.text("automodpack.hosting.generated", name).withStyle(ChatFormatting.WHITE));
			}
			List<JournalEntry> history = overview.history();
			if (!history.isEmpty()) {
				String last = UiFormat.formatInstant(history.get(history.size() - 1).createdAt());
				lines.add(VersionedText.text("automodpack.hosting.lastGenerated", last).withStyle(ChatFormatting.GRAY));
			}
		}
		if (state.invites()) {
			lines.add(blankLine());
			String fingerprint = NetUtils.shortenFingerprint(overview.signingFingerprint(), SHORT_FINGERPRINT);
			lines.add(
					VersionedText.text("automodpack.hosting.fingerprint", fingerprint).withStyle(ChatFormatting.WHITE));
		}
		return lines;
	}

	private MutableComponent joinersGet() {
		HostSource source = state.overview().source();
		PackWorkspace.SharingState sharing = state.sharing();
		if (source instanceof HostSource.Relay relay) {
			boolean active = relay.modpackId().equals(sharing.modpackId());
			return VersionedText
					.text("automodpack.hosting.joinersGetRelay", active ? sharing.name() : relay.modpackId());
		}
		if (source instanceof HostSource.None none) {
			PackAbsence.Kind kind = none.absence().kind();
			if (kind == PackAbsence.Kind.GENERATED_NOT_SHARED) {
				return VersionedText.text("automodpack.hosting.joinersGetGeneratedOff");
			}
			if (kind == PackAbsence.Kind.NOT_SHARED && !sharing.modpackId().isEmpty()) {
				return VersionedText.text("automodpack.hosting.joinersGetNotShared", sharing.name());
			}
			return VersionedText.text("automodpack.hosting.joinersGetNothing", none.absence().detail());
		}
		if (state.overview().generated().isEmpty()) {
			return VersionedText.text(
					"automodpack.hosting.joinersGetNothing", VersionedText.str("automodpack.hosting.notGenerated"));
		}
		return VersionedText.text("automodpack.hosting.joinersGetGenerated");
	}

	private HostingState read() throws Exception {
		return new HostingState(
				HostCommands.readOverview(GameDirectory.current()), controller.workspace().sharingState(),
				lanAddress());
	}

	/** This computer's address on its default network and the world's port, or empty before the world opens to LAN. */
	private static String lanAddress() {
		var world = Minecraft.getInstance().getSingleplayerServer();
		if (world == null || !world.isPublished()) return "";
		try (DatagramSocket route = new DatagramSocket()) {
			route.connect(ROUTE_PROBE);
			InetAddress local = route.getLocalAddress();
			if (local.isAnyLocalAddress() || local.isLoopbackAddress()) return "";
			return AddressHelpers.formatAddress(AddressHelpers.format(local.getHostAddress(), world.getPort()));
		} catch (SocketException | UncheckedIOException e) {
			// Offline: no route to pick an address from, so the player types it.
			return "";
		}
	}

	private void loaded(HostingState loaded) {
		loading = false;
		state = loaded;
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
		task(() -> new GeneratedState(HostCommands.generateForScreen(preview), read()), generated -> {
			outcomeLine = describe(generated.outcome());
			outcomeFailed = generated.outcome().kind() == HostCommands.OutcomeKind.NOTHING
					|| generated.outcome().kind() == HostCommands.OutcomeKind.REFUSED;
			loaded(generated.hosting());
		}, this::fail);
	}

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	private static String describe(HostCommands.Outcome outcome) {
		String line = switch (outcome.kind()) {
			case PUBLISHED -> VersionedText.str("automodpack.hosting.published", outcome.files());
			case NO_CHANGES -> VersionedText.str("automodpack.hosting.noChanges", outcome.files());
			case PREVIEW -> VersionedText.str("automodpack.hosting.previewReady", outcome.files());
			case NOTHING, REFUSED -> VersionedText.str("automodpack.hosting.failed", outcome.detail());
		};
		return outcome.kind() == HostCommands.OutcomeKind.PREVIEW && !outcome.detail().isBlank()
				? line + " " + outcome.detail()
				: line;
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
		drawLine(
				matrices, VersionedText.str("automodpack.hosting.description"), ChatFormatting.GRAY,
				titleTop + LINE_HEIGHT);
		if (addressField != null) {
			drawLine(matrices, VersionedText.str("automodpack.hosting.address"), ChatFormatting.GRAY, addressLabelY);
		}
		if (isBusyVisible()) {
			drawBusyStatus(matrices, statusY);
		} else if (outcomeLine != null) {
			drawLine(matrices, outcomeLine, outcomeFailed ? ChatFormatting.RED : ChatFormatting.GREEN, statusY);
		}
	}

	private void drawLine(VersionedMatrices matrices, String text, ChatFormatting color, int y) {
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, text, dialogWidth())).withStyle(color), this.width / 2,
				y, TextColors.WHITE);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
