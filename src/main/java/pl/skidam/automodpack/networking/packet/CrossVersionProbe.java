package pl.skidam.automodpack.networking.packet;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.SharedConstants;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.networking.ModPackets;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.client.ConnectionStore;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.client.OriginApproval;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.launchers.PrismMetaDirectory;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.StatusPinger;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.screen.VersionSwitchNotice;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.Throwables;

public final class CrossVersionProbe {
	private static final Logger LOGGER = LogManager.getLogger(CrossVersionProbe.class);

	private CrossVersionProbe() {}

	public static void onDisconnectScreen(Screen disconnectScreen) {
		if (ModPackets.loginQueryArrived()) return;
		if (!(disconnectScreen instanceof DisconnectedScreen)) return;
		ModPackets.ConnectionAttempt attempt = ModPackets.getConnectionAttempt();
		if (attempt == null || attempt.origin() == null) return;

		if (AdvertiseFetcher.isEssentialRelayHost(attempt.origin())) {
			LOGGER.warn("Cannot probe or sync through Essential's closed relay ({})", attempt.origin().getHostString());
			failure(
					new IOException("Essential world hosting relay does not expose a reachable AutoModpack endpoint"),
					"automodpack.error.essentialRelay", FailureCategory.CONNECTION);
			return;
		}

		String originKey = AddressHelpers.formatAddress(attempt.origin());
		String screenText = disconnectScreen.getNarrationMessage().getString().toLowerCase(Locale.ROOT);
		ModpackUpdater.executor().execute(() -> checkAndProbe(attempt, originKey, screenText, disconnectScreen));
	}

	private static void checkAndProbe(
			ModPackets.ConnectionAttempt attempt,
			String originKey,
			String screenText,
			Screen originalDisconnectScreen) {
		int clientProtocol = SharedConstants.getProtocolVersion();
		OptionalInt serverProtocol = StatusPinger.fetchProtocolVersion(attempt.origin(), clientProtocol);

		boolean protocolMismatch = serverProtocol.isPresent() && serverProtocol.getAsInt() != clientProtocol;
		boolean decodeFailure = serverProtocol.isEmpty() && looksLikeDecodeFailure(screenText);
		boolean swallowedAutoModpackKick = serverProtocol.isPresent() && serverProtocol.getAsInt() == clientProtocol
				&& screenText.contains("automodpack");

		if (!protocolMismatch && !decodeFailure && !swallowedAutoModpackKick) {
			return;
		}

		LOGGER.info(
				"Join to {} failed (protocolMismatch={}, decodeFailure={}, swallowedKick={}); probing for AutoModpack advertisement",
				originKey, protocolMismatch, decodeFailure, swallowedAutoModpackKick);

		ScreenManager.clientThread(() -> {
			if (ScreenImpl.currentScreen() != originalDisconnectScreen) return;
			ScreenManager.waiting();
			ModpackUpdater.executor().execute(() -> runProbe(attempt, originKey, originalDisconnectScreen));
		});
	}

	private static boolean looksLikeDecodeFailure(String lowerText) {
		return lowerText.contains("decoderexception") || lowerText.contains("failed to decode")
				|| lowerText.contains("jsonsyntaxexception") || lowerText.contains("cannot decode")
				|| lowerText.contains("malformed");
	}

	private static void runProbe(
			ModPackets.ConnectionAttempt attempt,
			String originKey,
			Screen originalDisconnectScreen) {
		whenAdvertised(
				AdvertiseFetcher.fetchAsync(
						attempt.origin(), attempt.expectedFingerprint(), attempt.expectedSigningFingerprint(),
						storedMarker(attempt)),
				ad -> presentOffer(attempt, ad, originalDisconnectScreen), cause -> {
					LOGGER.debug(
							"Advertisement probe for {} returned no AutoModpack host: {}", originKey,
							cause.getMessage());
					ScreenManager.clientThread(() -> ScreenImpl.setScreen(originalDisconnectScreen));
				});
	}

	/** Settles a fetch under the trust ladder: a cancelled trust prompt returns to the server list, a changed pin fails as a security error, and any other failure goes to {@code unreachable}. */
	private static void whenAdvertised(
			CompletableFuture<WireJsons.AdvertiseFields> fetch,
			Consumer<WireJsons.AdvertiseFields> advertised,
			Consumer<Throwable> unreachable) {
		fetch.whenComplete((ad, error) -> {
			if (error == null && ad != null) {
				advertised.accept(ad);
				return;
			}
			Throwable cause = error == null ? new IOException("Server sent an empty advertisement")
					: Throwables.unwrap(error);
			if (CertificateTrustCancelledException.is(cause)) {
				ScreenManager.clientThread(ScreenImpl::multiplayer);
			} else if (cause instanceof CertificatePinMismatchException) {
				failure(cause, "automodpack.pin.mismatch", FailureCategory.SECURITY);
			} else {
				unreachable.accept(cause);
			}
		});
	}

	private static void presentOffer(
			ModPackets.ConnectionAttempt attempt,
			WireJsons.AdvertiseFields ad,
			Screen originalDisconnectScreen) {
		if (ad.contract != WireJsons.WIRE_CONTRACT_VERSION) {
			String targetVersion = ad.version == null || ad.version.isBlank()
					? VersionedText.str("automodpack.crossVersion.serverVersion")
					: ad.version;
			List<String> paragraphs = List
					.of(VersionedText.str("automodpack.crossVersion.contractMismatch", ad.contract, targetVersion));
			ScreenManager
					.show(Prompts.crossVersion("automodpack.crossVersion.contractMismatchTitle", paragraphs, false))
					.thenAccept(answer -> ScreenImpl.setScreen(originalDisconnectScreen));
			return;
		}

		String serverMc = ad.mcVersion;
		String serverLoader = ad.loader;
		String serverLoaderVersion = ad.loaderVersion;
		String currentMc = Environment.current().mcVersion();
		String currentLoader = Environment.current().loader();

		ClientConfigJsons.ClientConfigFieldsV3 clientConfig = ClientStorage.current().clientConfig().current();
		boolean syncVersions = clientConfig == null || clientConfig.syncVersions;
		PrismMetaDirectory launcherVersions = new PrismMetaDirectory();
		LauncherVersionSwapper.SwitchPlan plan;
		try {
			plan = LauncherVersionSwapper.planSwitch(
					serverLoader, serverLoaderVersion, serverMc, syncVersions, currentLoader, currentMc,
					LauncherVersionSwapper.detect(GameDirectory.current()), launcherVersions,
					ImplStore::runningJarCovers);
		} finally {
			launcherVersions.cancel();
		}

		// Same-version host whose login queries were swallowed by a proxy: sync directly via advertised route if reachable.
		if (!plan.required() && !plan.refused() && ad.route != null && ad.pack != null) {
			trySameVersionInstall(attempt, ad);
			return;
		}

		List<String> paragraphs = new ArrayList<>();
		if (ad.pack != null && ad.pack.modpackName != null && !ad.pack.modpackName.isBlank()) {
			paragraphs.add(
					VersionedText.str(
							"automodpack.crossVersion.pack", ad.pack.modpackName, ad.pack.files,
							ByteFormat.formatSize(ad.pack.size)));
		} else {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.noPack"));
		}

		String targetDesc = formatTarget(serverMc, serverLoader, serverLoaderVersion);
		String currentDesc = formatTarget(currentMc, currentLoader, Environment.current().loaderVersion());
		paragraphs.add(VersionedText.str("automodpack.crossVersion.versions", targetDesc, currentDesc));

		if (ad.route == null) {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.unreachableRoute"));
		}

		String activeId = ClientStorage.current().activeModpackId();
		if (!activeId.isBlank() && (ad.pack == null || !activeId.equals(ad.pack.modpackId))) {
			paragraphs.add(VersionedText.str("automodpack.crossVersion.instanceWarning"));
		}

		Runnable onSwitch = null;
		Runnable onInstall = null;
		if (plan.refused()) {
			paragraphs.add(plan.refusedReason());
		} else if (plan.manual()) {
			Secrets.Secret storedSecret = installableAdvertisedPack(ad) ? storedSecret(ad.pack.modpackId, attempt)
					: null;
			if (installableAdvertisedPack(ad) && (!ad.secretRequired || storedSecret != null)) {
				paragraphs.add(VersionedText.str("automodpack.crossVersion.manualInstall", targetDesc));
				onInstall = () -> installAdvertised(attempt, ad, storedSecret);
			} else {
				paragraphs.add(VersionedText.str("automodpack.crossVersion.manual", targetDesc));
			}
		} else if (plan.required()) {
			LauncherVersionSwapper.Versions versions = new LauncherVersionSwapper.Versions(
					serverLoader, serverLoaderVersion, serverMc);
			LauncherVersionSwapper.Switch launcherSwitch = new LauncherVersionSwapper.Switch(plan.axes(), versions);
			onSwitch = () -> applySwitch(attempt, ad, launcherSwitch);
		}

		Runnable switchAction = onSwitch;
		Runnable installAction = onInstall;
		ScreenManager
				.show(
						Prompts.crossVersion(
								"automodpack.crossVersion.title", paragraphs, switchAction != null,
								installAction != null))
				.thenAccept(answer -> {
					if (Prompts.SWITCH.equals(answer) && switchAction != null) {
						switchAction.run();
					} else if (Prompts.INSTALL_ANYWAY.equals(answer) && installAction != null) {
						installAction.run();
					} else {
						ScreenImpl.setScreen(originalDisconnectScreen);
					}
				});
	}

	/**
	 * A required pack this client's loader cannot run on the same Minecraft version: switch the launcher's loader and
	 * relaunch where the launcher allows it, or install the pack now with the secret this login already issued and let
	 * the player switch the loader by hand. Minecraft never proves the server's identity, so the login only triggers
	 * the offer: its versions come from the advertisement fetched under the origin's trust ladder.
	 */
	static void presentLoaderMismatchOffer(
			ModPackets.ConnectionAttempt attempt,
			Secrets.Secret loginSecret,
			ConnectionJsons.ConnectionInfo connectionInfo) {
		CompletableFuture<WireJsons.AdvertiseFields> fetch = connectionInfo != null && connectionInfo.isComplete()
				? AdvertiseFetcher.fetchAsync(connectionInfo)
				: AdvertiseFetcher.fetchAsync(
						attempt.origin(), attempt.expectedFingerprint(), attempt.expectedSigningFingerprint(),
						storedMarker(attempt));
		whenAdvertised(
				fetch, ad -> presentVerifiedLoaderMismatchOffer(ad, loginSecret, connectionInfo),
				cause -> failure(cause, "automodpack.error.connection", FailureCategory.CONNECTION));
	}

	private static void presentVerifiedLoaderMismatchOffer(
			WireJsons.AdvertiseFields ad,
			Secrets.Secret loginSecret,
			ConnectionJsons.ConnectionInfo connectionInfo) {
		String serverMc = ad.mcVersion;
		String serverLoader = ad.loader;
		String serverLoaderVersion = ad.loaderVersion;
		String currentMc = Environment.current().mcVersion();
		String currentLoader = Environment.current().loader();

		ClientConfigJsons.ClientConfigFieldsV3 clientConfig = ClientStorage.current().clientConfig().current();
		boolean syncVersions = clientConfig == null || clientConfig.syncVersions;
		PrismMetaDirectory launcherVersions = new PrismMetaDirectory();
		LauncherVersionSwapper.SwitchPlan plan;
		try {
			plan = LauncherVersionSwapper.planSwitch(
					serverLoader, serverLoaderVersion, serverMc, syncVersions, currentLoader, currentMc,
					LauncherVersionSwapper.detect(GameDirectory.current()), launcherVersions,
					ImplStore::runningJarCovers);
		} finally {
			launcherVersions.cancel();
		}

		List<String> paragraphs = new ArrayList<>();
		paragraphs.add(VersionedText.str("automodpack.crossVersion.loaderMismatch"));
		String targetDesc = formatTarget(serverMc, serverLoader, serverLoaderVersion);
		String currentDesc = formatTarget(currentMc, currentLoader, Environment.current().loaderVersion());
		paragraphs.add(VersionedText.str("automodpack.crossVersion.versions", targetDesc, currentDesc));

		Runnable onSwitch = null;
		Runnable onInstall = null;
		if (plan.refused()) {
			paragraphs.add(plan.refusedReason());
		} else if (plan.manual()) {
			if (connectionInfo != null && connectionInfo.isComplete()) {
				paragraphs.add(VersionedText.str("automodpack.crossVersion.manualInstall", targetDesc));
				onInstall = () -> install(connectionInfo, loginSecret, ad.required);
			} else {
				paragraphs.add(VersionedText.str("automodpack.crossVersion.manual", targetDesc));
			}
		} else if (plan.required()) {
			if (!ClientStorage.current().activeModpackId().isBlank()) {
				paragraphs.add(VersionedText.str("automodpack.crossVersion.instanceWarning"));
			}
			LauncherVersionSwapper.Switch launcherSwitch = new LauncherVersionSwapper.Switch(
					plan.axes(), new LauncherVersionSwapper.Versions(serverLoader, serverLoaderVersion, serverMc));
			onSwitch = () -> applyLoaderSwitch(launcherSwitch);
		}

		Runnable switchAction = onSwitch;
		Runnable installAction = onInstall;
		ScreenManager
				.show(
						Prompts.crossVersion(
								"automodpack.crossVersion.loaderTitle", paragraphs, switchAction != null,
								installAction != null))
				.thenAccept(answer -> {
					if (Prompts.SWITCH.equals(answer) && switchAction != null) {
						switchAction.run();
					} else if (Prompts.INSTALL_ANYWAY.equals(answer) && installAction != null) {
						installAction.run();
					} else {
						ScreenImpl.multiplayer();
					}
				});
	}

	private static boolean installableAdvertisedPack(WireJsons.AdvertiseFields ad) {
		return ad.route != null && ad.pack != null && ModpackId.isValid(ad.pack.modpackId);
	}

	/** The marker a proxy assigned this origin's server on an earlier join; null probes under AutoModpack's own. */
	static String storedMarker(ModPackets.ConnectionAttempt attempt) {
		try {
			ConnectionStore.OriginConnection stored = ConnectionStore
					.connectionForOrigin(ClientStorage.open(GameDirectory.current()), attempt.origin());
			return stored == null ? null : stored.connection().marker;
		} catch (Exception e) {
			LOGGER.warn("Cannot read the stored connection for {}", attempt.origin(), e);
			return null;
		}
	}

	private static Secrets.Secret storedSecret(String modpackId, ModPackets.ConnectionAttempt attempt) {
		try {
			return ConnectionStore
					.getClientSecret(ClientStorage.open(GameDirectory.current()), modpackId, attempt.origin());
		} catch (Exception e) {
			LOGGER.warn("Cannot read the stored login secret for {}", modpackId, e);
			return null;
		}
	}

	private static void installAdvertised(
			ModPackets.ConnectionAttempt attempt,
			WireJsons.AdvertiseFields ad,
			Secrets.Secret storedSecret) {
		ScreenManager.waiting();
		ModpackUpdater.executor().execute(() -> {
			try {
				ConnectionJsons.ConnectionInfo connectionInfo = AdvertiseFetcher.resolveAdvertisedConnection(
						attempt.origin(), attempt.origin(), attempt.expectedFingerprint(),
						attempt.expectedSigningFingerprint(), ad.route);
				if (connectionInfo == null || !connectionInfo.isComplete()) {
					failure(
							new IOException("Server did not advertise a reachable endpoint"),
							"automodpack.error.connection", FailureCategory.CONNECTION);
					return;
				}
				install(connectionInfo, storedSecret, ad.required);
			} catch (Exception e) {
				failure(e, "automodpack.error.connection", FailureCategory.CONNECTION);
			}
		});
	}

	/** The ordinary join review for a pack this game cannot load yet; its restart screen names the manual switch. */
	private static void install(ConnectionJsons.ConnectionInfo connectionInfo, Secrets.Secret secret, boolean require) {
		ScreenManager.waiting();
		ModpackUpdater.executor().execute(() -> {
			try {
				ClientStorage storage = ClientStorage.open(GameDirectory.current());
				JoinAdapter.reconcile(null, connectionInfo, secret, storage, require, null)
						.whenComplete((response, error) -> {
							if (error != null) {
								failure(
										Throwables.unwrap(error), "automodpack.error.connection",
										FailureCategory.CONNECTION);
							} else if (response == JoinOutcome.CONTINUE) {
								// Already installed and current: nothing to apply, and this game still cannot join.
								ScreenManager.clientThread(ScreenImpl::multiplayer);
							}
						});
			} catch (Exception e) {
				failure(e, "automodpack.error.connection", FailureCategory.CONNECTION);
			}
		});
	}

	private static void applyLoaderSwitch(LauncherVersionSwapper.Switch launcherSwitch) {
		ScreenManager.waiting();
		ModpackUpdater.executor().execute(() -> {
			try {
				LauncherVersionSwapper.apply(launcherSwitch, GameDirectory.current());
				ScreenManager.restart(UpdateType.SELECT, null);
			} catch (Exception e) {
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	private static void trySameVersionInstall(ModPackets.ConnectionAttempt attempt, WireJsons.AdvertiseFields ad) {
		try {
			ConnectionJsons.ConnectionInfo connectionInfo = AdvertiseFetcher.resolveAdvertisedConnection(
					attempt.origin(), attempt.origin(), attempt.expectedFingerprint(),
					attempt.expectedSigningFingerprint(), ad.route);
			if (connectionInfo == null || !connectionInfo.isComplete()) {
				failure(
						new IOException("Server did not advertise a reachable endpoint"),
						"automodpack.error.connection", FailureCategory.CONNECTION);
				return;
			}
			ClientStorage storage = ClientStorage.open(GameDirectory.current());
			Secrets.Secret storedSecret = ModpackId.isValid(ad.pack.modpackId)
					? ConnectionStore.getClientSecret(storage, ad.pack.modpackId, attempt.origin())
					: null;
			JoinAdapter.reconcile(null, connectionInfo, storedSecret, storage, ad.required, null)
					.whenComplete((response, error) -> {
						if (error != null) {
							Throwable cause = Throwables.unwrap(error);
							HttpStatusException refused = Throwables.findCause(cause, HttpStatusException.class);
							if (refused != null && refused.verdict() == HttpStatusException.Verdict.UNAUTHORIZED) {
								failure(cause, "automodpack.error.proxySwallowedQueries", FailureCategory.CONNECTION);
							} else {
								failure(cause, "automodpack.error.connection", FailureCategory.CONNECTION);
							}
						} else if (response == JoinOutcome.CONTINUE) {
							ScreenManager.clientThread(
									() -> failure(
											new IOException(
													"The pack is current but the server's AutoModpack login query never arrived"),
											"automodpack.error.proxySwallowedQueries", FailureCategory.CONNECTION));
						}
					});
		} catch (Exception e) {
			failure(e, "automodpack.error.connection", FailureCategory.CONNECTION);
		}
	}

	/** Asks before the switch writes anything when the advertised pack is installed from another address; a refusal changes nothing. */
	private static void applySwitch(
			ModPackets.ConnectionAttempt attempt,
			WireJsons.AdvertiseFields ad,
			LauncherVersionSwapper.Switch launcherSwitch) {
		ScreenManager.waiting();
		ModpackUpdater.executor().execute(() -> {
			try {
				ConnectionJsons.ConnectionInfo resolved = installableAdvertisedPack(ad)
						? AdvertiseFetcher.resolveAdvertisedConnection(
								attempt.origin(), attempt.origin(), attempt.expectedFingerprint(),
								attempt.expectedSigningFingerprint(), ad.route)
						: null;
				if (resolved == null || !resolved.isComplete()) {
					switchAndStage(launcherSwitch, null, null);
					return;
				}
				String modpackId = ad.pack.modpackId;
				ConnectionJsons.ConnectionInfo stored = ConnectionStore
						.getConnection(ClientStorage.open(GameDirectory.current()), modpackId);
				if (!OriginApproval.needed(stored, resolved.origin)) {
					switchAndStage(launcherSwitch, modpackId, resolved);
					return;
				}
				String modpackName = ad.pack.modpackName == null || ad.pack.modpackName.isBlank() ? modpackId
						: ad.pack.modpackName;
				ScreenManager.originChange(
						modpackName, OriginApproval.approvedList(stored), AddressHelpers.formatAddress(resolved.origin),
						() -> {
							ScreenManager.waiting();
							ModpackUpdater.executor()
									.execute(() -> switchAndStage(launcherSwitch, modpackId, resolved));
						}, ScreenImpl::multiplayer);
			} catch (Exception e) {
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	/** Switches the launcher, stages the pack's install for the next launch when there is one, and restarts. */
	private static void switchAndStage(
			LauncherVersionSwapper.Switch launcherSwitch,
			String modpackId,
			ConnectionJsons.ConnectionInfo connection) {
		try {
			LauncherVersionSwapper.apply(launcherSwitch, GameDirectory.current());
			if (connection != null) {
				ClientStorage storage = ClientStorage.open(GameDirectory.current());
				ConnectionStore.saveConnection(storage, modpackId, connection);
				storage.writePendingInstall(modpackId);
			}
			ScreenManager.restart(UpdateType.SELECT, null);
		} catch (Exception e) {
			failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
		}
	}

	private static void failure(Throwable cause, String messageKey, FailureCategory category) {
		ScreenManager.failure(FailureRequest.of(cause, messageKey, category, FailureDestination.MULTIPLAYER, null));
	}

	private static String formatTarget(String mc, String loader, String loaderVersion) {
		String described = VersionSwitchNotice.describe(mc, loader, loaderVersion);
		return described.isEmpty() ? VersionedText.str("automodpack.crossVersion.unknownVersion") : described;
	}
}
