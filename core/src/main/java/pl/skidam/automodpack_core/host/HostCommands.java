package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.client.BootstrapConfig;
import pl.skidam.automodpack_core.config.ConfigUtils;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.BootstrapPin;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * All host command business logic, async dispatch, role checks, and operator wording. Only the Brigadier tree and the
 * Minecraft feedback rendering live outside core; this class delivers semantic replies through a {@link ReplySink} and
 * never does file IO on the command caller's thread. Reply layout belongs to {@link HostPresenter}.
 */
public final class HostCommands {
	private static final Logger LOGGER = LogManager.getLogger(HostCommands.class);

	private static final int SUCCESS = 1;
	private static final int FAILURE = 0;

	/** Newest journal entries the operator-facing history command prints; the journal file itself is the authority beyond this window. */
	private static final int HISTORY_TAIL_LIMIT = 100;

	private final Path gameDirectory;
	private final HostPresenter presenter;
	private final Runnable roleSync;
	private final HostPinServices pins;
	private final Executor async;
	private final OnlineNotifier online;

	/** Who hears about a publish: nobody, the online clients, or the online clients told to update now. */
	public enum Notice {
		QUIET, ONLINE, FORCE
	}

	/** Tells the online clients that {@code contentToken} is published; {@code force} asks the ones behind to update now. */
	@FunctionalInterface
	public interface OnlineNotifier {
		void published(String contentToken, boolean force);
	}

	public HostCommands(Path gameDirectory, ReplySink sink, Runnable roleSync, Function<String, String> quoting,
			HostPinServices pins, Executor async, OnlineNotifier online) {
		this.gameDirectory = gameDirectory;
		this.presenter = new HostPresenter(sink, quoting);
		this.roleSync = roleSync;
		this.pins = pins;
		this.async = async;
		this.online = online;
	}

	public HostCommands(ReplySink sink, Runnable roleSync, Function<String, String> quoting, HostPinServices pins,
			Executor async, OnlineNotifier online) {
		this(GameDirectory.current(), sink, roleSync, quoting, pins, async, online);
	}

	public record Generated(String modpackId, String name, String contentToken) {}

	public record Overview(
			HostSource nextSource,
			Optional<Generated> generated,
			List<JournalEntry> history,
			String signingFingerprint) {
		/** The suffix a player appends to the world address to pin this host's Server fingerprint; null before one exists. */
		public String pinSuffix() {
			return signingFingerprint == null ? null : "#amp2=" + signingFingerprint;
		}
	}

	public enum OutcomeKind {
		PUBLISHED, NO_CHANGES, PREVIEW, NOTHING, REFUSED
	}

	public record Outcome(OutcomeKind kind, String contentToken, int files, String detail) {
		static Outcome refused(String detail) {
			return new Outcome(OutcomeKind.REFUSED, null, 0, detail);
		}
	}

	/** What the menu reads; it opens the same files the command layer does, so it runs on the caller's background thread. */
	public static Overview readOverview(Path gameDirectory) throws IOException {
		return HostPresenter.readOverview(gameDirectory, Hosting.serverOrNull());
	}

	/** Generates or previews like the world start would, under the same host role, so the menu can never do what a world may not. */
	public static Outcome generateForScreen(boolean preview) {
		HostRole role = Hosting.roleOrNull();
		return HostPresenter.generateOutcome(preview, role, role == null ? null : Hosting.executor());
	}

	public int about() {
		presenter.about(Environment.current().modVersion());
		return SUCCESS;
	}

	public int fingerprint() {
		async("Fingerprint", () -> {
			String signing = Hosting.server().signingFingerprint();
			String legacy = null;
			String legacyError = null;
			try {
				legacy = legacyCertificateFingerprint();
			} catch (IllegalArgumentException e) {
				legacyError = e.getMessage();
			}
			presenter.fingerprint(signing, legacy);
			if (legacyError != null) presenter.error(legacyError);
		});
		return SUCCESS;
	}

	public int fingerprintDnsUsage() {
		presenter.fingerprintDnsUsage();
		return SUCCESS;
	}

	public int fingerprintDns(String hostname) {
		async("DNS record", () -> {
			try {
				String legacy = legacyCertificateFingerprint();
				presenter.dnsRecords(
						pins.dnsRecord(hostname, Hosting.server().signingFingerprint()),
						legacy == null ? null : pins.legacyDnsRecord(hostname, legacy));
			} catch (IllegalArgumentException e) {
				presenter.error(e.getMessage());
			}
		});
		return SUCCESS;
	}

	public int inviteUsage() {
		presenter.inviteUsage();
		return SUCCESS;
	}

	public int invite(String addressArgument) {
		final InetSocketAddress origin;
		try {
			origin = AddressHelpers.parseOrigin(addressArgument);
		} catch (IllegalArgumentException e) {
			presenter.error(e.getMessage());
			return FAILURE;
		}
		String address = AddressHelpers.formatAddress(origin);
		async("Invite", () -> {
			try {
				String legacy = legacyCertificateFingerprint();
				presenter.invite(
						pins.pinnedAddress(address, Hosting.server().signingFingerprint()),
						legacy == null ? null : pins.legacyPinnedAddress(address, legacy), address);
			} catch (IllegalArgumentException e) {
				presenter.error(e.getMessage());
			}
		});
		return SUCCESS;
	}

	/**
	 * The certificate fingerprint AutoModpack rc.8 and older pin, which read neither the Server fingerprint nor its
	 * {@code #amp2=} and {@code v=amp2} forms. Only this host's own self-signed certificate needs one; null for a CA
	 * chain, a certificate terminated in front of this host, or an external endpoint.
	 */
	private static String legacyCertificateFingerprint() {
		NettyServer server = Hosting.server();
		if (!terminatesTls(server)) return null;
		X509Certificate[] chain = server.certificateChain();
		if (chain == null) {
			throw new IllegalArgumentException("The host certificate is unavailable; start the AutoModpack host first");
		}
		return NetUtils.isSelfSigned(chain) ? server.getCertificateFingerprint() : null;
	}

	/** Whether players meet this host's own certificate, which its signed head then names. */
	private static boolean terminatesTls(NettyServer server) {
		return server.endpointOwner() == NettyServer.EndpointOwner.BUILT_IN
				&& !ServerConfigStore.current().disableInternalTLS;
	}

	public int bootstrapPin(String originArgument, String serverName) {
		final InetSocketAddress origin;
		try {
			origin = AddressHelpers.parseOrigin(originArgument);
		} catch (IllegalArgumentException e) {
			presenter.error(e.getMessage());
			return FAILURE;
		}
		async("Bootstrap export", () -> {
			try {
				ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
				InetSocketAddress endpoint = BootstrapConfig
						.resolveEndpoint(origin, config, null, config.connectionMode);
				BootstrapPin.Decision pin = bootstrapPin(origin, endpoint, config.connectionMode);
				String signingFingerprint = Hosting.server().signingFingerprint();
				writeBootstrap(
						BootstrapConfig.pin(origin, pin.fingerprint(), signingFingerprint, serverName), pin,
						packName(serverName, Hosting.role().currentDocument().orElse(null), origin), false);
			} catch (IllegalArgumentException e) {
				presenter.error(e.getMessage());
			} catch (IOException e) {
				presenter.error("The published modpack is invalid; check the server logs");
			}
		});
		return SUCCESS;
	}

	public int bootstrapInstall(String originArgument, String serverName) {
		return bootstrapInstall(originArgument, null, null, serverName);
	}

	public int bootstrapInstall(String originArgument, String endpoint, String connectionMode, String serverName) {
		final InetSocketAddress origin;
		final ModpackConnectionMode mode;
		try {
			origin = AddressHelpers.parseOrigin(originArgument);
			mode = connectionMode == null ? null : HostPresenter.parseConnectionMode(connectionMode);
		} catch (IllegalArgumentException e) {
			presenter.error(e.getMessage());
			return FAILURE;
		}
		async("Bootstrap export", () -> {
			try {
				ModpackConnectionMode resolvedMode = mode == null ? ServerConfigStore.current().connectionMode : mode;
				InetSocketAddress resolvedEndpoint = BootstrapConfig
						.resolveEndpoint(origin, ServerConfigStore.current(), endpoint, resolvedMode);
				PackDocument current = Hosting.role()
						.currentDocument()
						.orElseThrow(
								() -> new IllegalArgumentException(
										"No published modpack is available; generate the modpack first"));
				String modpackId = ModpackId.requireValid(current.manifest().modpackId());
				BootstrapPin.Decision pin = bootstrapPin(origin, resolvedEndpoint, resolvedMode);
				writeBootstrap(
						BootstrapConfig.install(
								origin, pin.fingerprint(), Hosting.server().signingFingerprint(), modpackId,
								resolvedEndpoint, resolvedMode, pins.provisioningSecret(gameDirectory), serverName),
						pin, packName(serverName, current, origin), true);
			} catch (IllegalArgumentException e) {
				presenter.error(e.getMessage());
			} catch (IOException e) {
				presenter.error("The published modpack is invalid; check the server logs");
			}
		});
		return SUCCESS;
	}

	private void writeBootstrap(
			ConnectionJsons.KnownHostsBootstrapFields fields,
			BootstrapPin.Decision pin,
			String packName,
			boolean install) {
		Path bootstrapPath = gameDirectory.resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE).normalize();
		try {
			Durable.rebuildable(bootstrapPath, ConnectionJsons.KnownHostsBootstrapFields.class, "Bootstrap export")
					.writeUnlocked(fields);
		} catch (IOException e) {
			LOGGER.error("Failed to export bootstrap file", e);
			presenter.error("Failed to write bootstrap file: " + e.getMessage());
			return;
		}
		LauncherPacks packs = null;
		// The packs ship this AutoModpack version, which binds the certificate through the signed head and needs no pin
		// of it. A front that serves this host's certificate is not named there, so only the pin lets the secret travel.
		if (terminatesTls(Hosting.server())) fields.fingerprint = null;
		try {
			packs = StarterPacks.write(
					gameDirectory, packName, install ? "install" : "pin", fields, Hosting.executor().platforms());
		} catch (IOException e) {
			LOGGER.error("Failed to write the launcher packs", e);
			presenter.error("Failed to write the launcher packs: " + Throwables.detail(e));
		}
		presenter.bootstrapExported(
				bootstrapPath.toAbsolutePath().normalize().toString(), packs, fields.serverName, pin,
				fields.signingFingerprint, install);
	}

	/** What a launcher calls the instance: the name the operator gave, then the pack's, then the address players type. */
	private static String packName(String serverName, PackDocument current, InetSocketAddress origin) {
		if (serverName != null && !serverName.isBlank()) return serverName.strip();
		String modpackName = current == null ? null : current.manifest().modpackName();
		return modpackName == null || modpackName.isBlank() ? origin.getHostString() : modpackName;
	}

	/**
	 * The pin a bootstrap file carries. This process judges the chain it serves itself; a certificate terminated in
	 * front of it (an external endpoint, or a proxy in front of a plaintext listener) is probed at the endpoint, where
	 * only this server's own certificate may be pinned.
	 */
	private BootstrapPin.Decision bootstrapPin(
			InetSocketAddress origin,
			InetSocketAddress endpoint,
			ModpackConnectionMode mode) {
		NettyServer server = Hosting.server();
		X509Certificate[] servedChain = null;
		String ownFingerprint = null;
		if (terminatesTls(server)) {
			servedChain = server.certificateChain();
			if (servedChain == null) {
				throw new IllegalArgumentException(
						"The host certificate is unavailable; start the AutoModpack host first");
			}
		} else {
			ownFingerprint = ownFingerprint();
		}
		try {
			return pins.bootstrapPin(servedChain, ownFingerprint, origin, endpoint, mode).join();
		} catch (CompletionException e) {
			Throwable cause = Throwables.unwrap(e);
			if (cause instanceof IllegalArgumentException invalid) throw invalid;
			throw new IllegalArgumentException(
					"Cannot check the certificate at " + AddressHelpers.formatAddress(endpoint) + ": "
							+ Throwables.detail(cause),
					cause);
		}
	}

	/** The certificate in this server's credentials, when one exists; a front may serve it with copied key files. */
	private String ownFingerprint() {
		Path certificate = gameDirectory.resolve(StoragePaths.SERVER_CERT_FILE);
		if (!Files.isRegularFile(certificate)) return null;
		try {
			X509Certificate[] chain = NetUtils.loadCertificateChain(certificate);
			return chain.length == 0 ? null : NetUtils.getFingerprint(chain[0]);
		} catch (Exception e) {
			throw new IllegalArgumentException("Cannot read " + certificate.toAbsolutePath().normalize(), e);
		}
	}

	public int hostAbout() {
		presenter.hostStatus(Hosting.server().isRunning());
		return SUCCESS;
	}

	public int hostStart() {
		async("Host start", () -> {
			// Re-reading the host role opens files, so it runs here rather than on the server thread.
			roleSync.run();
			if (refusedHostStart()) return;
			if (Hosting.server().isRunning()) { presenter.error("Modpack hosting is already running!"); return; }
			presenter.line("Starting modpack hosting...", ReplySink.Tone.YELLOW, true);
			Hosting.server().start();
			reportHostStart("started");
		});
		return SUCCESS;
	}

	public int hostStop() {
		async("Host stop", () -> {
			boolean wasRunning = Hosting.server().isRunning();
			if (wasRunning) presenter.line("Stopping modpack hosting...", ReplySink.Tone.RED, true);
			presenter.hostStopResult(wasRunning, Hosting.server().stop());
		});
		return SUCCESS;
	}

	public int hostRestart() {
		async("Host restart", () -> {
			roleSync.run();
			if (refusedHostStart()) return;
			presenter.line("Restarting modpack hosting...", ReplySink.Tone.YELLOW, true);
			if (!Hosting.server().stop()) {
				presenter.line("Couldn't restart server!", ReplySink.Tone.RED, true);
				return;
			}
			Hosting.server().start();
			reportHostStart("restarted");
		});
		return SUCCESS;
	}

	/** A host start with nothing bound would serve an empty map, so the role's absence answers instead. */
	private boolean refusedHostStart() {
		var role = Hosting.roleOrNull();
		var absence = role == null ? null : role.absence();
		if (role != null && absence == null) return false;
		presenter.failure(absence == null ? "The modpack host is not running" : absence.detail(), false);
		return true;
	}

	private void reportHostStart(String action) {
		var config = ServerConfigStore.current();
		presenter.hostStartOutcome(
				action, Hosting.server().isRunning(), config.modpackHost, config.connectionMode, config.bindPort);
	}

	public int activity() {
		async("Activity collection", () -> {
			try {
				presenter.activity(Hosting.server().activitySnapshot());
			} catch (Exception e) {
				LOGGER.error("Failed to collect modpack activity", e);
				presenter.error("Failed to collect modpack activity: " + e.getMessage());
			}
		});
		return SUCCESS;
	}

	/** Inline, unlike the other commands: a command issued right after it (generate) must see the new config. */
	public int reload() {
		var reloaded = ConfigUtils.reloadServerConfig(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE));
		if (reloaded.isEmpty()) {
			presenter.line("Error while reloading config file!", ReplySink.Tone.RED, true);
			return FAILURE;
		}
		presenter.line("AutoModpack server config reloaded!", ReplySink.Tone.GREEN, true);
		if (reloaded.get().connectionSettingsChanged()) {
			presenter.line(
					"Connection settings changed. Run /automodpack host restart to apply them.", ReplySink.Tone.YELLOW,
					false);
		}
		return SUCCESS;
	}

	public int generate(String notes, Notice notice) {
		return runGeneration(false, false, null, notes, notice);
	}

	public int preview(String notes) {
		return runGeneration(true, false, null, notes, Notice.QUIET);
	}

	public int generateIfContent(String guardToken, String notes, Notice notice) {
		return runGeneration(false, true, guardToken, notes, notice);
	}

	private int runGeneration(boolean preview, boolean guarded, String expectedToken, String notes, Notice notice) {
		if (refusedGeneration()) return FAILURE;
		async(preview ? "Modpack preview" : "Modpack generation", () -> {
			presenter.generationStarting(preview);
			long start = System.currentTimeMillis();
			if (preview) presenter.preview(start, Hosting.executor().preview(notes));
			else {
				ModpackExecutor.PublishResult result = guarded
						? Hosting.executor().publishIfContent(expectedToken, notes)
						: Hosting.executor().publish(notes);
				presenter.publication(start, result);
				// A forced publish that changed nothing still asks the clients that are behind to catch up.
				if (result instanceof ModpackExecutor.Published published && published.hostingSwapFailure() == null) {
					tellOnline(notice, published.current().contentToken());
				} else
					if (notice == Notice.FORCE && result instanceof ModpackExecutor.NoChanges unchanged
							&& unchanged.hostingSwapFailure() == null) {
								tellOnline(notice, unchanged.current().contentToken());
							}
			}
		});
		return SUCCESS;
	}

	/** Generation commands act on this world's own generation, which a session hosting something else must not touch. */
	private boolean refusedGeneration() {
		Optional<String> refusal = Hosting.roleOrNull() == null ? Optional.of("The modpack host is not running")
				: Hosting.role().generationRefusal();
		refusal.ifPresent(reason -> presenter.failure(reason, false));
		return refusal.isPresent();
	}

	public int previewRevert(String seq) {
		if (refusedGeneration()) return FAILURE;
		long targetSeq = parseSeq(seq);
		if (targetSeq < 1) return FAILURE;
		async("Modpack revert preview", () -> {
			if (!resolveAndReportRevertTarget(targetSeq)) return;
			presenter.line(
					"Confirmation required: /automodpack generate revert " + targetSeq + " confirm",
					ReplySink.Tone.YELLOW, false);
		});
		return SUCCESS;
	}

	private void tellOnline(Notice notice, String contentToken) {
		if (notice != Notice.QUIET) online.published(contentToken, notice == Notice.FORCE);
	}

	public int revert(String seq, String notes, Notice notice) {
		if (refusedGeneration()) return FAILURE;
		long targetSeq = parseSeq(seq);
		if (targetSeq < 1) return FAILURE;
		async("Modpack revert", () -> {
			if (!resolveAndReportRevertTarget(targetSeq)) return;
			long start = System.currentTimeMillis();
			presenter.revertStarting(targetSeq);
			ModpackExecutor.RevertResult result = Hosting.executor().revert(targetSeq, notes);
			if (result instanceof ModpackExecutor.Reverted reverted) {
				presenter.reverted(start, reverted);
				if (reverted.hostingSwapFailure() == null) tellOnline(notice, reverted.current().contentToken());
			} else if (result instanceof ModpackExecutor.Rejected rejected) {
				presenter.failure(rejected.detail(), true);
			}
		});
		return SUCCESS;
	}

	/** The journal sequence argument; feedback for a malformed value is sent here and 0 is returned. */
	private long parseSeq(String argument) {
		try {
			return Long.parseLong(argument);
		} catch (NumberFormatException e) {
			presenter.line("Invalid journal sequence: " + argument, ReplySink.Tone.RED, true);
			return -1;
		}
	}

	/** The shared resolve-and-report prologue of the revert handlers; feedback is sent and false returned when the target is missing or the journal unreadable. */
	private boolean resolveAndReportRevertTarget(long targetSeq) {
		try {
			presenter.revertTarget(Hosting.executor().revertPreview(targetSeq));
			return true;
		} catch (IOException e) {
			presenter.failure("could not read the modpack journal: " + e.getMessage(), true);
			return false;
		} catch (IllegalArgumentException e) {
			presenter.failure(e.getMessage(), true);
			return false;
		}
	}

	public int exportHttp(String directory, boolean includeAll) {
		if (refusedGeneration()) return FAILURE;
		async("HTTP export", () -> {
			presenter.line("Exporting the HTTP contract tree...", ReplySink.Tone.YELLOW, true);
			try {
				HttpExporter.Result result = Hosting.executor().exportHttp(Path.of(directory), includeAll);
				if (result instanceof HttpExporter.Result.Exported exported) {
					presenter.line(exported.receipt(directory), ReplySink.Tone.GREEN, true);
				} else if (result instanceof HttpExporter.Result.Refused refused) {
					presenter.failure(refused.refusal().detail(), true);
				}
			} catch (IOException e) {
				presenter.failure("could not export the HTTP contract tree: " + e.getMessage(), true);
			}
		});
		return SUCCESS;
	}

	public int exportPacks(boolean includeAll) {
		if (refusedGeneration()) return FAILURE;
		async("Modpack export", () -> {
			presenter.line("Exporting the modpack...", ReplySink.Tone.YELLOW, true);
			ModpackExecutor.PacksResult result = Hosting.executor().exportPacks(gameDirectory, includeAll);
			if (result instanceof ModpackExecutor.PacksExported exported) {
				presenter.packsExported(exported);
			} else if (result instanceof ModpackExecutor.Rejected rejected) {
				presenter.failure(rejected.detail(), true);
			}
		});
		return SUCCESS;
	}

	public int replaceNotes(String notes) {
		if (refusedGeneration()) return FAILURE;
		async("Patch notes replacement", () -> {
			presenter.line("Replacing patch notes...", ReplySink.Tone.YELLOW, true);
			long start = System.currentTimeMillis();
			ModpackExecutor.ReplaceNotesResult result = Hosting.executor().replaceNotes(notes);
			if (result instanceof ModpackExecutor.NotesReplaced replaced) {
				presenter.notesReplaced(start, replaced);
			} else if (result instanceof ModpackExecutor.Rejected rejected) {
				presenter.failure(rejected.detail(), true);
			}
		});
		return SUCCESS;
	}

	public int history() {
		async("Generation history", () -> {
			try {
				presenter.history(Hosting.executor().technicalHistory(HISTORY_TAIL_LIMIT));
			} catch (IOException e) {
				presenter.error("Failed to read the modpack journal: " + e.getMessage());
			}
		});
		return SUCCESS;
	}

	public int groups() {
		async("Group overview", () -> {
			try {
				Optional<PackDocument> published = Hosting.role().currentDocument();
				presenter.groupOverview(
						GroupInspector.overview(
								ServerConfigStore.current().modpack, published.map(PackDocument::manifest).orElse(null),
								gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR)));
			} catch (IOException e) {
				presenter.line("Failed to read the published modpack: " + e.getMessage(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int groupDetail(String groupId) {
		async("Group detail", () -> {
			try {
				Optional<PackDocument> published = Hosting.role().currentDocument();
				Optional<List<String>> lines = GroupInspector.detail(
						ServerConfigStore.current().modpack, groupId,
						published.map(PackDocument::manifest).orElse(null),
						gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR));
				if (lines.isEmpty()) presenter.groupUnknown(groupId);
				else presenter.groupOverview(lines.get());
			} catch (IOException e) {
				presenter.line("Failed to read the published modpack: " + e.getMessage(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int groupsImport(String folder) {
		async("Import groups", () -> {
			try {
				GroupInspector.ImportResult result = GroupInspector.importFolders(
						gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE),
						gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR), ServerConfigStore.current().modpack,
						folder);
				if (!result.imported().isEmpty()) {
					ConfigUtils.reloadServerConfig(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE));
				}
				presenter.groupImport(result);
			} catch (Exception e) {
				presenter.line("Failed to import group folders: " + e.getMessage(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int storage() {
		async("Modpack storage", () -> {
			try {
				presenter.storage(Hosting.executor().storageReport());
			} catch (IOException e) {
				presenter.error("Failed to measure modpack storage: " + e.getMessage());
			}
		});
		return SUCCESS;
	}

	public int storageCollect() {
		async("Modpack storage collection", () -> {
			try {
				presenter.storageCollected(Hosting.executor().collectUnreachableObjects());
			} catch (IOException e) {
				presenter.error("Failed to collect modpack objects: " + e.getMessage());
			}
		});
		return SUCCESS;
	}

	/** Runs command work off the caller's thread; an escaping exception would otherwise surface as a delayed command crash. */
	private void async(String action, Runnable task) {
		async.execute(() -> {
			try {
				task.run();
			} catch (Exception e) {
				LOGGER.error("AutoModpack {} failed", action, e);
				presenter.line(action + " failed: " + Throwables.detail(e), ReplySink.Tone.RED, true);
			}
		});
	}
}
