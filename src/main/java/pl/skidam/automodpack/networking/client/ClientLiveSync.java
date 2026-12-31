package pl.skidam.automodpack.networking.client;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
/*? if >=1.20.2 {*/
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
/*?}*/

import pl.skidam.automodpack.client.ClientConnections;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.networking.ModPackets;
/*? if >=1.20.2 {*/
import pl.skidam.automodpack.networking.content.ReconfigureRequestPayload;
/*?}*/
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.client.LiveSyncSession;
import pl.skidam.automodpack_core.client.PackSession;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * The client's one path for a server's play-state notice: an up-to-date pack does nothing, an update the player cannot
 * notice applies in place with one chat line, and any other update either takes the update stage now, when the notice
 * is forced, or waits behind a chat line with an Update button. The line's hover lists the changes.
 */
public final class ClientLiveSync {
	private static final Logger LOGGER = LogManager.getLogger(ClientLiveSync.class);
	// Tripwire for the hover list: a big update still fits on screen, and the rest is one count line.
	private static final int HOVER_LINES = 15;

	/** The update the last chat line offered; the same notice again stays quiet. */
	private static final AtomicReference<String> OFFERED_TOKEN = new AtomicReference<>();

	private ClientLiveSync() {}

	public static void clear() {
		OFFERED_TOKEN.set(null);
	}

	public static void receive(Connection connection, FriendlyByteBuf payload) {
		if (connection == null || payload == null) return;
		String json;
		try {
			json = new FriendlyByteBuf(payload.slice()).readUtf(Short.MAX_VALUE);
		} catch (Exception e) {
			LOGGER.warn("Ignoring unreadable AutoModpack live sync payload", e);
			return;
		}
		ModPackets.ConnectionAttempt attempt = ModPackets.getConnectionAttempt();
		if (attempt == null || attempt.origin() == null) return;

		PackSession.executor().execute(() -> {
			try {
				WireJsons.LiveSyncFields live = WireJsons.LiveSyncFields.fromJson(json);
				if (live == null || live.connect == null || live.connect.route == null
						|| live.connect.route.mode == null) {
					return;
				}
				var remoteAddress = connection.getRemoteAddress();
				InetSocketAddress connectedAddress = remoteAddress instanceof InetSocketAddress inetAddress
						? inetAddress
						: attempt.origin();
				ConnectionJsons.ConnectionInfo connectionInfo = AdvertiseFetcher.resolveAdvertisedConnection(
						attempt.origin(), connectedAddress, attempt.expectedFingerprint(),
						attempt.expectedSigningFingerprint(), live.connect.route);

				ClientStorage storage = ClientStorage.open(GameDirectory.current());
				new LiveSyncSession(storage, LoaderServices.modpackLoader())
						.checkAndMaybeApply(connectionInfo, live.connect.secret, live.contentToken)
						.whenComplete((outcome, error) -> {
							if (error != null) {
								LOGGER.warn("AutoModpack live sync check failed", error);
							} else if (outcome != null) {
								Minecraft.getInstance().execute(() -> answer(connection, live, outcome));
							}
						});
			} catch (Exception e) {
				LOGGER.warn("Failed to process AutoModpack live sync notification", e);
			}
		});
	}

	private static void answer(Connection connection, WireJsons.LiveSyncFields live, LiveSyncSession.Outcome outcome) {
		switch (outcome.result()) {
			case APPLIED -> {
				OFFERED_TOKEN.set(null);
				MutableComponent line = VersionedText.text("automodpack.liveSync.applied", outcome.modpackName());
				if (outcome.restartNeeded()) {
					line.append(" ").append(VersionedText.text("automodpack.liveSync.restart").withStyle(ChatFormatting.YELLOW));
				}
				chat(line, outcome.changes());
			}
			case UPDATE_AVAILABLE -> {
				if (live.force) {
					enterUpdateStage(connection, live.reconfigure);
					return;
				}
				if (Objects.equals(OFFERED_TOKEN.getAndSet(outcome.contentToken()), outcome.contentToken())) return;
				MutableComponent button = VersionedText.literal("[")
						.append(VersionedText.text("automodpack.liveSync.update"))
						.append("]")
						.withStyle(style -> style.withColor(ChatFormatting.GREEN)
								/*? if >=1.21.5 {*/
								.withClickEvent(new ClickEvent.RunCommand("/automodpack update")));
								/*?} else {*/
								/*.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/automodpack update")));
								*//*?}*/
				chat(VersionedText.text("automodpack.liveSync.ready", outcome.modpackName()).append(" ").append(button), outcome.changes());
			}
			case REQUIRES_NEWER_MOD -> {
				String key = "requires:" + outcome.contentToken();
				if (Objects.equals(OFFERED_TOKEN.getAndSet(key), key)) return;
				chat(VersionedText.text("automodpack.liveSync.requiresNewer"), ChangeSet.empty());
			}
			case BACKWARDS -> {
				String key = "backwards:" + outcome.contentToken();
				if (Objects.equals(OFFERED_TOKEN.getAndSet(key), key)) return;
				chat(VersionedText.text("automodpack.liveSync.backwards"), ChangeSet.empty());
			}
			case UP_TO_DATE, DETACHED -> OFFERED_TOKEN.set(null);
			case SKIPPED -> {}
		}
	}

	/** The configuration phase where the server offers it, else a rejoin: both run the join's own update flow. */
	private static void enterUpdateStage(Connection connection, boolean reconfigure) {
		/*? if >=1.20.2 {*/
		if (reconfigure) {
			connection.send(new ServerboundCustomPayloadPacket(ReconfigureRequestPayload.INSTANCE));
			return;
		}
		/*?}*/
		if (!ClientConnections.rejoin()) LOGGER.warn("Could not rejoin the server to update the modpack");
	}

	/** One gray-prefixed line whose hover lists the changes. */
	private static void chat(MutableComponent message, ChangeSet changes) {
		MutableComponent line = VersionedText.literal("AutoModpack: ").withStyle(ChatFormatting.GRAY)
				.append(message.withStyle(style -> style.withColor(ChatFormatting.WHITE)));
		Component hover = changeList(changes);
		if (hover != null) {
			line.withStyle(style -> style
					/*? if >=1.21.5 {*/
					.withHoverEvent(new HoverEvent.ShowText(hover)));
					/*?} else {*/
					/*.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover)));
					*//*?}*/
		}
		Minecraft minecraft = Minecraft.getInstance();
		/*? if >= 26.1 {*/
		if (minecraft.player != null) minecraft.player.sendSystemMessage(line);
		/*?} else {*/
		/*if (minecraft.gui != null) minecraft.gui.getChat().addMessage(line);
		*//*?}*/
	}

	/** The added, changed and removed files, one per line; null when the update changes no file. */
	private static Component changeList(ChangeSet changes) {
		List<ChangeSet.Change> shown = changes.changes()
				.stream()
				.filter(change -> change.kind() == ChangeSet.Kind.ADDED || change.kind() == ChangeSet.Kind.MODIFIED
						|| change.kind() == ChangeSet.Kind.REMOVED)
				.toList();
		if (shown.isEmpty()) return null;
		MutableComponent list = VersionedText.literal("");
		for (int index = 0; index < Math.min(shown.size(), HOVER_LINES); index++) {
			ChangeSet.Change change = shown.get(index);
			if (index > 0) list.append("\n");
			String path = change.logicalPath();
			String name = path.substring(path.lastIndexOf('/') + 1);
			list.append(switch (change.kind()) {
				case ADDED -> VersionedText.literal("+ " + name).withStyle(ChatFormatting.GREEN);
				case REMOVED -> VersionedText.literal("- " + name).withStyle(ChatFormatting.RED);
				default -> VersionedText.literal("~ " + name).withStyle(ChatFormatting.YELLOW);
			});
		}
		if (shown.size() > HOVER_LINES) {
			list.append("\n").append(VersionedText.text("automodpack.download.moreFiles", shown.size() - HOVER_LINES)
					.withStyle(ChatFormatting.GRAY));
		}
		return list;
	}
}
