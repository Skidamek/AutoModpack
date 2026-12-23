package pl.skidam.automodpack.client.ui.screen;

import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack.networking.client.ServerScreenClient;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Download;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Sharing;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Source;
import pl.skidam.automodpack_core.host.ServerScreenJsons.State;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * What the server the player is on gives to joining players, and the controls for it: a dedicated server for its
 * operators, or the player's own singleplayer or LAN world. Everything here comes from the server, never from this
 * instance's files.
 */
public final class ServerScreen extends WorkspaceScreen {
	/** Matches the Verify screen, so a host can read both ends aloud to a player comparing them. */
	private static final int SHORT_FINGERPRINT = 16;
	private static final int ADDRESS_MAX_LENGTH = 512;
	/** From the TEST-NET-1 documentation block: connecting a UDP socket only looks up the route and sends nothing. */
	private static final InetSocketAddress ROUTE_PROBE = new InetSocketAddress("192.0.2.1", 9);
	/** Often enough to watch a download move, and one small request at a time. */
	private static final long REFRESH_MILLIS = 1000;
	private static final int ROW_HEIGHT = 28;
	/** The third of a three-button row, so the invite button lines up with the buttons at the bottom. */
	private static final int INVITE_WIDTH = ActionAreaLayout.buttonWidth(3, ActionAreaLayout.RAIL);

	private State state;
	private boolean denied;
	private boolean asking;
	private long answeredAt;
	private String shown = "";
	private MutableComponent outcome;
	private String address = "";
	private EditBox addressField;
	private RowListWidget downloads;
	private int outcomeY;
	private int listTop;
	private int listBottom;

	/** From the Open to LAN screen. */
	public ServerScreen(Screen parent) {
		super(parent, null, VersionedText.text("automodpack.server.sharing"));
	}

	/** From the command, with the state that came with the server's permission. */
	public ServerScreen(Reply opened) {
		this((Screen) null);
		answered(opened);
	}

	// ------------------------------------------------------------------ talking to the server

	/** Runs one action and shows its outcome here, also when the player looks at another screen meanwhile. */
	void act(Request request, String doneKey) {
		if (isBusy()) return;
		beginBusy();
		outcome = null;
		ServerScreenClient.request(request, reply -> {
			endBusy();
			outcome = describe(reply, doneKey);
			answered(reply);
			refresh(true);
		});
		if (ScreenImpl.currentScreen() == this) refresh(true);
	}

	/** Asks for something another screen shows; a refusal for lost rights comes back to this screen instead. */
	void ask(Request request, Consumer<Reply> then) {
		ServerScreenClient.request(request, reply -> {
			if (reply.result != Result.DENIED) {
				then.accept(reply);
				return;
			}
			answered(reply);
			ScreenImpl.setScreen(this);
		});
	}

	static Request request(Action action) {
		Request request = new Request();
		request.action = action;
		return request;
	}

	static MutableComponent describe(Reply reply, String doneKey) {
		return switch (reply.result) {
			case OK -> doneKey == null ? null : VersionedText.text(doneKey).withStyle(ChatFormatting.GREEN);
			case NO_CHANGES -> VersionedText.text("automodpack.server.noChanges").withStyle(ChatFormatting.YELLOW);
			case CHANGED -> VersionedText.text("automodpack.server.changed").withStyle(ChatFormatting.YELLOW);
			case BUSY -> VersionedText.text("automodpack.error.packUpdating").withStyle(ChatFormatting.YELLOW);
			case DENIED -> null;
			case FAILED -> VersionedText.text("automodpack.server.failed", reply.detail == null ? "" : reply.detail)
					.withStyle(ChatFormatting.RED);
		};
	}

	private void answered(Reply reply) {
		answeredAt = System.currentTimeMillis();
		denied = reply.result == Result.DENIED;
		if (denied) {
			state = null;
		} else if (reply.state != null) {
			state = reply.state;
		}
	}

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
		if (asking || denied || System.currentTimeMillis() - answeredAt < REFRESH_MILLIS) return;
		asking = true;
		ServerScreenClient.request(request(Action.STATE), reply -> {
			asking = false;
			answered(reply);
			refresh(false);
		});
	}

	/** Rebuilds the page when something other than the download list changed, so typing an address is not disturbed. */
	private void refresh(boolean always) {
		if (ScreenImpl.currentScreen() != this) return;
		if (always || !shape().equals(shown)) rebuild();
		else if (downloads != null) {
			this.removeWidget(downloads);
			showDownloads();
		}
	}

	private String shape() {
		if (state == null) return denied ? "denied" : "";
		List<Download> list = state.downloads;
		state.downloads = List.of();
		String shape = ConfigTools.COMPACT.toJson(state) + worldAddress();
		state.downloads = list;
		return shape;
	}

	// ------------------------------------------------------------------ layout

	@Override
	protected void init() {
		super.init();
		shown = shape();
		ActionRow[] rail = rail();
		int y = PAGE_TOP;
		List<MutableComponent> lines = lines();
		int linesBottom = y + lines.size() * LINE_HEIGHT;
		addCenteredBody(y, linesBottom, lines);
		// One line stays free for the outcome, so the page never jumps when it appears.
		outcomeY = linesBottom + ActionAreaLayout.SEAM;
		y = outcomeY + LINE_HEIGHT + ActionAreaLayout.SEAM;
		addressField = null;
		if (invites()) {
			addInviteRow(y);
			y += ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.GAP;
		}
		downloads = null;
		listTop = y;
		listBottom = Math.max(y + ROW_HEIGHT, railTop(rail) - 6);
		if (state != null && state.source != Source.NONE) showDownloads();
		rail(rail);
	}

	private void addInviteRow(int y) {
		if (address.isBlank()) address = worldAddress();
		int rail = Math.min(ActionAreaLayout.RAIL, pageWidth());
		int left = (this.width - rail) / 2;
		int fieldWidth = rail - INVITE_WIDTH - ActionAreaLayout.SEAM;
		addressField = fieldWidget(
				left, y, fieldWidth, VersionedText.text("automodpack.server.address"), null, ADDRESS_MAX_LENGTH);
		String hint = truncateToWidth(this.font, VersionedText.str("automodpack.server.address"), fieldWidth - 8);
		addressField.setValue(address);
		addressField.setSuggestion(address.isEmpty() ? hint : "");
		addressField.setResponder(value -> {
			address = value;
			addressField.setSuggestion(value.isEmpty() ? hint : "");
		});
		setTooltip(addressField, VersionedText.text("automodpack.server.addressTooltip"));
		this.addRenderableWidget(
				buttonWidget(
						left + fieldWidth + ActionAreaLayout.SEAM, y, INVITE_WIDTH, ActionAreaLayout.BUTTON_HEIGHT,
						VersionedText.text("automodpack.server.copyInvite"), press -> copyInvite()));
	}

	private ActionRow[] rail() {
		List<ActionDefinition> pack = new ArrayList<>();
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(backAction());
		if (state != null) {
			boolean generates = state.source == Source.GENERATED;
			if (state.sharing != null) pack.add(shareAction(state.sharing));
			if (generates) {
				pack.add(
						enabled(
								"automodpack.server.publish",
								() -> ScreenImpl.setScreen(new ServerPublishScreen(this, this, 0, null))));
				pack.add(
						enabled(
								"automodpack.management.history",
								() -> ScreenImpl.setScreen(new ServerHistoryScreen(this))));
			}
			if (state.source != Source.NONE && !state.external && state.packName != null) {
				if (!state.running) {
					footer.add(
							enabled(
									"automodpack.server.start",
									() -> act(request(Action.START), "automodpack.server.started")));
				} else if (!state.integrated) {
					footer.add(
							enabled(
									"automodpack.server.restart",
									() -> act(request(Action.RESTART), "automodpack.server.restarted")));
					footer.add(
							enabled(
									"automodpack.server.stop",
									() -> act(request(Action.STOP), "automodpack.server.stopped")));
				}
			}
		}
		return new ActionRow[]{actionRow(ActionAreaLayout.RowKind.AUXILIARY, pack.toArray(ActionDefinition[]::new)),
				actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new))};
	}

	private ActionDefinition enabled(String key, Runnable press) {
		return isBusy() ? disabledAction(VersionedText.text(key))
				: optionalAction(VersionedText.text(key), button -> press.run());
	}

	private ActionDefinition shareAction(Sharing sharing) {
		return enabled(sharing.shared ? "automodpack.management.shareOn" : "automodpack.management.shareOff", () -> {
			Request request = request(Action.SHARE);
			request.packId = sharing.packId;
			request.share = !sharing.shared;
			act(request, null);
		});
	}

	// ------------------------------------------------------------------ content

	private List<MutableComponent> lines() {
		if (denied) {
			return wrapParagraph(
					this.font, VersionedText.str("automodpack.server.denied"), pageWidth(), ChatFormatting.RED);
		}
		if (state == null) {
			return List.of(VersionedText.text("automodpack.server.loading").withStyle(ChatFormatting.GRAY));
		}
		boolean served = state.source != Source.NONE && state.packName != null;
		boolean up = served && (state.running || state.external);
		List<MutableComponent> lines = new ArrayList<>(
				wrapParagraph(
						this.font, status(served), pageWidth(), up ? ChatFormatting.WHITE : ChatFormatting.YELLOW));
		if (served) {
			lines.add(
					fitted(
							UiFormat.plural(
									state.files, "automodpack.browser.summary", UiFormat.formatSize(state.bytes))
									.append(" · ")
									.append(
											VersionedText.text(
													"automodpack.history.updated",
													UiFormat.formatInstant(Instant.parse(state.createdAt)))),
							ChatFormatting.GRAY));
		}
		if (!state.leftOut.isEmpty()) {
			lines.add(
					fitted(
							VersionedText.text("automodpack.server.leftOut", String.join(", ", state.leftOut)),
							ChatFormatting.YELLOW));
		}
		if (invites()) {
			lines.add(
					fitted(
							VersionedText.text(
									"automodpack.server.fingerprint",
									NetUtils.shortenFingerprint(state.fingerprint, SHORT_FINGERPRINT)),
							ChatFormatting.GRAY));
			if (ownWorldClosed()) {
				lines.add(fitted(VersionedText.text("automodpack.server.openToLan"), ChatFormatting.YELLOW));
			}
		}
		return lines;
	}

	private MutableComponent fitted(MutableComponent line, ChatFormatting color) {
		return VersionedText.literal(truncateToWidth(this.font, line.getString(), pageWidth())).withStyle(color);
	}

	private String status(boolean served) {
		if (served) {
			if (state.external) return VersionedText.str("automodpack.server.external", state.packName);
			if (state.running && state.unnamed) return VersionedText.str("automodpack.server.joinersGetUnnamed");
			return VersionedText
					.str(state.running ? "automodpack.server.joinersGet" : "automodpack.server.down", state.packName);
		}
		if (PackAbsence.Kind.GENERATED_NOT_SHARED.name().equals(state.absence)) {
			return VersionedText.str("automodpack.server.generatedOff");
		}
		if (PackAbsence.Kind.NOT_SHARED.name().equals(state.absence) && state.sharing != null) {
			return VersionedText.str("automodpack.server.installedOff", state.sharing.packName);
		}
		return VersionedText
				.str("automodpack.server.joinersGetNothing", state.absenceDetail == null ? "" : state.absenceDetail);
	}

	private void showDownloads() {
		int width = RowListWidget.plainTextWidth(pageWidth());
		List<RowListWidget.Row> rows = new ArrayList<>();
		for (Download download : state.downloads) {
			String name = download.player == null ? VersionedText.str("automodpack.server.unknownPlayer")
					: download.player;
			rows.add(
					new RowListWidget.Row(
							List.of(
									VersionedText.literal(truncateToWidth(this.font, name, width))
											.withStyle(ChatFormatting.WHITE),
									progress(download))));
		}
		downloads = buildList(ROW_HEIGHT, listTop, listBottom, rows, index -> {}, -1);
	}

	private static MutableComponent progress(Download download) {
		String size = UiFormat.formatSize(download.bytes);
		if (download.file != null) {
			return VersionedText.text("automodpack.server.downloading", size, download.file)
					.withStyle(ChatFormatting.GREEN);
		}
		String time = UiFormat.formatTime(Instant.ofEpochMilli(download.lastMillis));
		MutableComponent done = download.bytes == 0 ? VersionedText.text("automodpack.server.checked", time)
				: VersionedText.text("automodpack.server.downloaded", size, time);
		return done.withStyle(ChatFormatting.GRAY);
	}

	// ------------------------------------------------------------------ invite

	private boolean invites() {
		return state != null && state.source != Source.NONE && state.fingerprint != null;
	}

	/** Whether this is the player's own world, not open to LAN yet, so nobody can join it. */
	private static boolean ownWorldClosed() {
		var world = Minecraft.getInstance().getSingleplayerServer();
		return world != null && !world.isPublished();
	}

	/** What players join with, as far as this game knows: the open world's LAN address, or how this player joined. */
	private static String worldAddress() {
		var world = Minecraft.getInstance().getSingleplayerServer();
		if (world == null) {
			var server = Minecraft.getInstance().getCurrentServer();
			return server == null ? "" : ServerAddressPin.lenientAddress(server.ip);
		}
		if (!world.isPublished()) return "";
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

	/** The box takes what e4mc, World Host or the player's router setup hands out; the fingerprint is ours to add. */
	private void copyInvite() {
		try {
			String plain = ServerAddressPin.lenientAddress(address.strip());
			AddressHelpers.parseOrigin(plain);
			Minecraft.getInstance().keyboardHandler
					.setClipboard(ServerAddressPin.formatSigning(plain, state.fingerprint));
			outcome = VersionedText.text("automodpack.server.inviteCopied").withStyle(ChatFormatting.GREEN);
		} catch (IllegalArgumentException e) {
			outcome = VersionedText.text("automodpack.server.addressInvalid").withStyle(ChatFormatting.RED);
		}
	}

	// ------------------------------------------------------------------ frame

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		boolean own = state == null ? Minecraft.getInstance().hasSingleplayerServer() : state.integrated;
		drawPageHeader(
				matrices, VersionedText.text(own ? "automodpack.server.sharing" : "automodpack.server.title"),
				VersionedText.text(own ? "automodpack.server.sharingDescription" : "automodpack.server.description"), 0,
				mouseX, mouseY);
		if (isBusyVisible()) {
			drawBusyStatus(matrices, outcomeY);
		} else if (outcome != null) {
			String full = outcome.getString();
			String line = truncateToWidth(this.font, full, pageWidth());
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.literal(line).withStyle(outcome.getStyle()), this.width / 2,
					outcomeY, TextColors.WHITE);
			if (!line.equals(full) && mouseY >= outcomeY && mouseY < outcomeY + LINE_HEIGHT) {
				showComponentTooltip(
						VersionedText.literal(String.join("\n", wrapToWidth(this.font, full, 240))), mouseX, mouseY);
			}
		} else if (state != null && state.busy) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.error.packUpdating").withStyle(ChatFormatting.YELLOW),
					this.width / 2, outcomeY, TextColors.WHITE);
		}
		if (downloads != null && state != null && state.downloads.isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.server.noDownloads").withStyle(ChatFormatting.GRAY), this.width / 2,
					(listTop + listBottom - LINE_HEIGHT) / 2, TextColors.WHITE);
		}
	}
}
