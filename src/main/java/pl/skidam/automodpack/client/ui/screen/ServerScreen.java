package pl.skidam.automodpack.client.ui.screen;

import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
/*? if >=26.3 {*/
import net.minecraft.client.gui.screens.WorldOptionsScreen;
/*?} elif >=26.2 {*/
/*import net.minecraft.client.gui.screens.MultiplayerOptionsScreen;
*//*?} else {*/
/*import net.minecraft.client.gui.screens.ShareToLanScreen;
*//*?}*/
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack.client.ui.widget.TextLink;
import pl.skidam.automodpack.networking.client.ServerScreenClient;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Download;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Sharing;
import pl.skidam.automodpack_core.host.ServerScreenJsons.State;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.DnsPinResolver;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * What the server the player is on gives to joining players, and the controls for it: a dedicated server for its
 * operators, or the player's own singleplayer or LAN world. Everything here comes from the server, never from this
 * instance's files.
 */
public final class ServerScreen extends WorkspaceScreen {

	/** Vanilla's label for its LAN button. */
	/*? if >=26.2 {*/
	private static final String OPEN_TO_LAN = "menu.multiplayerOptions.button";
	/*?} else {*/
	/*private static final String OPEN_TO_LAN = "menu.shareToLan";
	*//*?}*/
	/** Matches the Verify screen, so a host can read both ends aloud to a player comparing them. */
	private static final int SHORT_FINGERPRINT = 16;
	private static final int ADDRESS_MAX_LENGTH = 512;
	/** From the TEST-NET-1 documentation block: connecting a UDP socket only looks up the route and sends nothing. */
	private static final InetSocketAddress ROUTE_PROBE = new InetSocketAddress("192.0.2.1", 9);
	/** Often enough to watch a download move, and one small request at a time. */
	private static final long REFRESH_MILLIS = 1000;
	private static final int ROW_HEIGHT = 28;

	private State state;
	private boolean denied;
	private boolean asking;
	private long answeredAt;
	private List<Object> shown;
	private MutableComponent outcome;
	private String address = "";
	/** The LAN address of the port it was looked up for; a closed world has none. */
	private String lanAddress = "";
	private int lanPort = -1;
	private EditBox addressField;
	private RowListWidget downloads;
	private int outcomeY;
	private int activityY;
	private int listTop;
	private int listBottom;

	/** From the Open to LAN screen. */
	public ServerScreen(Screen parent) {
		super(parent, null, VersionedText.text("automodpack.server.title"));
	}

	/** From the command, with the state that came with the server's permission. */
	public ServerScreen(Reply opened) {
		this((Screen) null);
		answered(opened);
	}

	// ------------------------------------------------------------------ talking to the server

	/** Runs one action and shows its outcome here, also when the player looks at another screen meanwhile. */
	void act(Request request, MutableComponent done) {
		if (isBusy()) return;
		beginBusy();
		outcome = null;
		ServerScreenClient.request(request, reply -> {
			endBusy();
			outcome = describe(reply, done);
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

	static MutableComponent describe(Reply reply, MutableComponent done) {
		return switch (reply.result) {
			case OK -> {
				if (reply.restartNeeded) {
					yield VersionedText.text("automodpack.server.reloadedRestart").withStyle(ChatFormatting.YELLOW);
				}
				yield done == null ? null : done.withStyle(ChatFormatting.GREEN);
			}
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

	/** Everything the page's layout depends on; the numbers that change with each download are drawn anew anyway. */
	private List<Object> shape() {
		if (state == null) return List.of(denied);
		Sharing sharing = state.sharing;
		return Arrays.asList(
				state.allowed, state.absence, state.absenceDetail, state.running, state.external, state.packName,
				state.createdAt, state.files, state.bytes, state.leftOut, state.fingerprint,
				sharing == null ? null : sharing.packName, sharing != null && sharing.shared, state.requests > 0,
				worldAddress(), ownWorldClosed());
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
		if (invites()) {
			addFingerprint(linesBottom);
			linesBottom += LINE_HEIGHT;
		}
		// One line stays free for the outcome, so the page never jumps when it appears.
		outcomeY = linesBottom + ActionAreaLayout.SEAM;
		y = outcomeY + LINE_HEIGHT + ActionAreaLayout.SEAM;
		addressField = null;
		if (invites()) {
			addInviteRow(y);
			y += ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.GAP;
		}
		downloads = null;
		activityY = y;
		if (state != null && state.requests > 0) y += LINE_HEIGHT + ActionAreaLayout.GAP;
		listTop = y;
		listBottom = Math.max(y + ROW_HEIGHT, railTop(rail) - 6);
		if (state != null && state.packName != null) showDownloads();
		rail(rail);
	}

	/** Clicking the short fingerprint copies the whole one. */
	private void addFingerprint(int y) {
		TextLink link = new TextLink(
				this.font,
				truncateToWidth(
						this.font,
						VersionedText.str(
								"automodpack.server.fingerprint",
								NetUtils.shortenFingerprint(state.fingerprint, SHORT_FINGERPRINT)),
						pageWidth()),
				TextColors.LIGHT_GRAY, false, press -> copy(state.fingerprint, "automodpack.server.fingerprintCopied"));
		setTooltip(link, VersionedText.text("automodpack.server.copyFingerprint"));
		positionWidget(link, (this.width - link.getWidth()) / 2, y - 1);
		this.addRenderableWidget(link);
	}

	private void copy(String text, String doneKey) {
		Minecraft.getInstance().keyboardHandler.setClipboard(text);
		outcome = VersionedText.text(doneKey).withStyle(ChatFormatting.GREEN);
	}

	private void addInviteRow(int y) {
		if (ownWorldClosed()) {
			this.addRenderableWidget(
					buttonWidget(
							(this.width - ActionAreaLayout.LONE_BUTTON) / 2, y, ActionAreaLayout.LONE_BUTTON,
							ActionAreaLayout.BUTTON_HEIGHT, VersionedText.translatable(OPEN_TO_LAN),
							press -> openToLan()));
			return;
		}
		if (address.isBlank()) address = worldAddress();
		int rail = Math.min(ActionAreaLayout.RAIL, pageWidth());
		int left = (this.width - rail) / 2;
		// A world's address is good for one session, so only a server has a use for a DNS record.
		boolean dns = Minecraft.getInstance().getSingleplayerServer() == null;
		int buttonWidth = ActionAreaLayout.buttonWidth(dns ? 4 : 3, ActionAreaLayout.RAIL);
		int buttons = (dns ? 2 : 1) * (buttonWidth + ActionAreaLayout.SEAM);
		int fieldWidth = rail - buttons;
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
						left + fieldWidth + ActionAreaLayout.SEAM, y, buttonWidth, ActionAreaLayout.BUTTON_HEIGHT,
						VersionedText.text("automodpack.server.copyInvite"), press -> copyInvite()));
		if (!dns) return;
		Button record = buttonWidget(
				left + rail - buttonWidth, y, buttonWidth, ActionAreaLayout.BUTTON_HEIGHT,
				VersionedText.text("automodpack.server.copyDns"), press -> copyDns());
		setTooltip(record, VersionedText.text("automodpack.server.copyDnsTooltip"));
		this.addRenderableWidget(record);
	}

	private ActionRow[] rail() {
		List<ActionDefinition> pack = new ArrayList<>();
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(backAction());
		if (allows(Action.PUBLISH)) {
			pack.add(
					enabled(
							"automodpack.server.publishConfirm",
							() -> ScreenImpl.setScreen(new ServerPublishScreen(this, this, 0, null))));
		}
		if (allows(Action.HISTORY)) {
			pack.add(enabled("automodpack.server.history", () -> ScreenImpl.setScreen(new ServerHistoryScreen(this))));
		}
		if (allows(Action.GROUPS)) {
			pack.add(enabled("automodpack.server.groups", () -> ScreenImpl.setScreen(new ServerGroupsScreen(this))));
		}
		if (allows(Action.RELOAD)) {
			pack.add(
					enabled(
							"automodpack.server.reload",
							() -> act(request(Action.RELOAD), VersionedText.text("automodpack.server.reloaded"))));
		}
		if (allows(Action.SHARE)) footer.add(shareAction(state.sharing));
		if (allows(Action.START)) {
			footer.add(
					enabled(
							"automodpack.server.start",
							() -> act(request(Action.START), VersionedText.text("automodpack.server.started"))));
		}
		if (allows(Action.RESTART)) {
			footer.add(
					enabled(
							"automodpack.server.restart",
							() -> act(request(Action.RESTART), VersionedText.text("automodpack.server.restarted"))));
		}
		if (allows(Action.STOP)) {
			footer.add(
					enabled(
							"automodpack.server.stop",
							() -> act(request(Action.STOP), VersionedText.text("automodpack.server.stopped"))));
		}
		return new ActionRow[]{actionRow(ActionAreaLayout.RowKind.AUXILIARY, pack.toArray(ActionDefinition[]::new)),
				actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new))};
	}

	/** Whether the server offers this right now. */
	boolean allows(Action action) {
		return state != null && state.allowed.contains(action);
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
		// A pack nobody would get anything from stays published, but the reason is what the host needs to see.
		boolean served = state.packName != null && state.absence == null;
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
		return state != null && state.fingerprint != null;
	}

	/** Vanilla's LAN screen, which older versions close into the game: once the world is open, the player comes back here for the invite. */
	private void openToLan() {
		Minecraft client = Minecraft.getInstance();
		ScreenImpl.setScreen(
				/*? if >=26.3 {*/
				new WorldOptionsScreen(this, client.level) {
				/*?} elif >=26.2 {*/
				/*new MultiplayerOptionsScreen(this) {
				*//*?} else {*/
				/*new ShareToLanScreen(this) {
				*//*?}*/
					@Override
					public void removed() {
						super.removed();
						// Vanilla leaves before it opens the world, so look again once its click is over; only a task
						// from another thread waits that long.
						CompletableFuture.runAsync(() -> client.execute(ServerScreen.this::reopenOnceOpened));
					}
				});
	}

	private void reopenOnceOpened() {
		if (ownWorldClosed() || Minecraft.getInstance().getSingleplayerServer() == null) return;
		if (ScreenImpl.currentScreen() != null) return;
		// Without the parent, which may be a LAN screen that would offer to open the world again.
		ServerScreen reopened = new ServerScreen((Screen) null);
		reopened.state = state;
		ScreenImpl.setScreen(reopened);
	}

	/** Whether this is the player's own world, not open to LAN yet, so nobody can join it. */
	private static boolean ownWorldClosed() {
		var world = Minecraft.getInstance().getSingleplayerServer();
		return world != null && !world.isPublished();
	}

	/** What players join with, as far as this game knows: the open world's LAN address, or how this player joined. */
	private String worldAddress() {
		var world = Minecraft.getInstance().getSingleplayerServer();
		if (world == null) {
			var server = Minecraft.getInstance().getCurrentServer();
			return server == null ? "" : ServerAddressPin.lenientAddress(server.ip);
		}
		if (!world.isPublished()) return "";
		if (lanPort != world.getPort()) {
			lanPort = world.getPort();
			lanAddress = lanAddress(lanPort);
		}
		return lanAddress;
	}

	private static String lanAddress(int port) {
		try (DatagramSocket route = new DatagramSocket()) {
			route.connect(ROUTE_PROBE);
			InetAddress local = route.getLocalAddress();
			if (local.isAnyLocalAddress() || local.isLoopbackAddress()) return "";
			return AddressHelpers.formatAddress(AddressHelpers.format(local.getHostAddress(), port));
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
			copy(ServerAddressPin.formatSigning(plain, state.fingerprint), "automodpack.server.inviteCopied");
		} catch (IllegalArgumentException e) {
			outcome = VersionedText.text("automodpack.server.addressInvalid").withStyle(ChatFormatting.RED);
		}
	}

	private void copyDns() {
		try {
			String host = AddressHelpers.parseOrigin(ServerAddressPin.lenientAddress(address.strip())).getHostString();
			copy(DnsPinResolver.formatSigningRecord(host, state.fingerprint), "automodpack.server.dnsCopied");
		} catch (IllegalArgumentException e) {
			outcome = VersionedText.text("automodpack.server.dnsInvalid").withStyle(ChatFormatting.RED);
		}
	}

	// ------------------------------------------------------------------ frame

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawPageHeader(matrices, this.title, VersionedText.text("automodpack.server.description"), 0, mouseX, mouseY);
		if (isBusyVisible()) {
			drawBusyStatus(matrices, outcomeY);
		} else if (outcome != null) {
			drawOutcome(matrices, outcome, outcomeY, mouseX, mouseY);
		} else if (state != null && state.busy) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.error.packUpdating").withStyle(ChatFormatting.YELLOW),
					this.width / 2, outcomeY, TextColors.WHITE);
		}
		if (downloads != null && state != null && state.requests > 0) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					fitted(
							VersionedText.text(
									"automodpack.server.activity", UiFormat.formatSize(state.sentBytes), state.requests,
									state.refusedRequests),
							ChatFormatting.GRAY),
					this.width / 2, activityY, TextColors.WHITE);
		}
		if (downloads != null && state != null && state.downloads.isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.server.noDownloads").withStyle(ChatFormatting.GRAY), this.width / 2,
					(listTop + listBottom - LINE_HEIGHT) / 2, TextColors.WHITE);
		}
	}
}
