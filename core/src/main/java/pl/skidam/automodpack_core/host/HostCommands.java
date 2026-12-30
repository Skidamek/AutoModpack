package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.client.BootstrapConfig;
import pl.skidam.automodpack_core.config.ConfigUtils;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.EndpointPaths;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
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
	static final int HISTORY_TAIL_LIMIT = 100;

	private static final String UNREADABLE_PACK = "Failed to read the published modpack: ";

	static final String NOT_RUNNING = "The modpack host is not running";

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

	public int about() {
		presenter.about(Environment.current().modVersion());
		return SUCCESS;
	}

	public int fingerprint() {
		return async("Fingerprint", () -> presenter.fingerprint(Hosting.server().signingFingerprint()));
	}

	public int fingerprintDnsUsage() {
		presenter.fingerprintDnsUsage();
		return SUCCESS;
	}

	public int fingerprintDns(String hostname) {
		return withArgument(
				"DNS record",
				() -> presenter.dnsRecord(pins.dnsRecord(hostname, Hosting.server().signingFingerprint())));
	}

	public int inviteUsage() {
		presenter.inviteUsage();
		return SUCCESS;
	}

	public int invite(String addressArgument) {
		InetSocketAddress origin = parseOrigin(addressArgument);
		if (origin == null) return FAILURE;
		String address = AddressHelpers.formatAddress(origin);
		return withArgument(
				"Invite",
				() -> presenter.invite(pins.pinnedAddress(address, Hosting.server().signingFingerprint()), address));
	}

	/** The Minecraft address a command names, or null after telling the sender what is wrong with it. */
	private InetSocketAddress parseOrigin(String argument) {
		try {
			return AddressHelpers.parseOrigin(argument);
		} catch (IllegalArgumentException e) {
			presenter.error(e.getMessage());
			return null;
		}
	}

	/** Whether players meet this host's own certificate, which its signed head then names. */
	private static boolean terminatesTls(NettyServer server) {
		return server.endpointOwner() == NettyServer.EndpointOwner.BUILT_IN
				&& !ServerConfigStore.current().disableInternalTLS;
	}

	public int bootstrapPin(String originArgument, String serverName) {
		InetSocketAddress origin = parseOrigin(originArgument);
		if (origin == null) return FAILURE;
		return exportBootstrap(
				() -> writeBootstrap(
						BootstrapConfig.pin(origin, Hosting.server().signingFingerprint(), serverName), origin,
						packName(serverName, Hosting.role().currentDocument().orElse(null), origin), false));
	}

	private int exportBootstrap(Work export) {
		return withArgument("Bootstrap export", () -> {
			try {
				export.run();
			} catch (IOException e) {
				presenter.error("The published modpack is invalid; check the server logs");
			}
		});
	}

	public int bootstrapInstall(String originArgument, String serverName) {
		return bootstrapInstall(originArgument, null, null, serverName);
	}

	public int bootstrapInstall(String originArgument, String endpoint, String connectionMode, String serverName) {
		InetSocketAddress origin = parseOrigin(originArgument);
		if (origin == null) return FAILURE;
		final ModpackConnectionMode mode;
		try {
			mode = connectionMode == null ? null : HostPresenter.parseConnectionMode(connectionMode);
		} catch (IllegalArgumentException e) {
			presenter.error(e.getMessage());
			return FAILURE;
		}
		return exportBootstrap(() -> {
			var serverConfig = ServerConfigStore.current();
			ModpackConnectionMode resolvedMode = mode == null ? serverConfig.connectionMode : mode;
			InetSocketAddress resolvedEndpoint = BootstrapConfig
					.resolveEndpoint(origin, serverConfig, endpoint, resolvedMode);
			boolean explicitEndpoint = endpoint != null && !endpoint.isBlank();
			String configPath = EndpointPaths.normalizeOrNull(serverConfig.advertisedEndpointPath);
			String configDocumentsPath = EndpointPaths.normalizeOrNull(serverConfig.advertisedDocumentsPath);
			boolean inheritPaths = !explicitEndpoint && resolvedMode == ModpackConnectionMode.HTTP
					&& serverConfig.connectionMode == ModpackConnectionMode.HTTP;
			String path = inheritPaths ? configPath : null;
			String documentsPath = inheritPaths ? configDocumentsPath : null;
			PackDocument current = Hosting.role()
					.currentDocument()
					.orElseThrow(
							() -> new IllegalArgumentException(
									"No published modpack is available; generate the modpack first"));
			String modpackId = ModpackId.requireValid(current.manifest().modpackId());
			writeBootstrap(
					BootstrapConfig.install(
							origin, Hosting.server().signingFingerprint(), modpackId, resolvedEndpoint, resolvedMode,
							path, documentsPath, pins.provisioningSecret(gameDirectory), serverName),
					origin, packName(serverName, current, origin), true);
			if (explicitEndpoint && resolvedMode == ModpackConnectionMode.HTTP
					&& (configPath != null || configDocumentsPath != null)) {
				presenter.line(
						"Note: endpoint paths from server.toml are not copied when an explicit endpoint is given.",
						ReplySink.Tone.YELLOW);
			}
		});
	}

	private void writeBootstrap(
			ConnectionJsons.KnownHostsBootstrapFields fields,
			InetSocketAddress origin,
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
		try {
			packs = StarterPacks.write(
					gameDirectory, packName, install ? "install" : "pin", fields, Hosting.executor().platforms());
		} catch (IOException e) {
			LOGGER.error("Failed to write the launcher packs", e);
			presenter.error("Failed to write the launcher packs: " + Throwables.detail(e));
		}
		presenter.bootstrapExported(
				bootstrapPath.toAbsolutePath().normalize().toString(), packs, fields.serverName,
				fields.signingFingerprint, install);
		// The signed head names only a certificate this host serves, so a front's own must cover the typed address.
		if (install && ServerConfigStore.current().validateSecrets && !terminatesTls(Hosting.server())) {
			presenter.secretNeedsCoveredFront(origin.getHostString());
		}
	}

	/** What a launcher calls the instance: the name the operator gave, then the pack's, then the address players type. */
	private static String packName(String serverName, PackDocument current, InetSocketAddress origin) {
		if (serverName != null && !serverName.isBlank()) return serverName.strip();
		String modpackName = current == null ? null : current.manifest().modpackName();
		return modpackName == null || modpackName.isBlank() ? origin.getHostString() : modpackName;
	}

	public int hostAbout() {
		presenter.hostStatus(Hosting.server().isRunning());
		return SUCCESS;
	}

	public int hostStart() {
		return async("Host start", this::startHost);
	}

	public int hostStop() {
		return async("Host stop", this::stopHost);
	}

	public int hostRestart() {
		return async("Host restart", this::restartHost);
	}

	/** Starts the host on the calling worker; says why it did not, or empty when it runs. */
	Optional<String> startHost() {
		// Re-reading the host role opens files, so it runs here rather than on the server thread.
		roleSync.run();
		Optional<String> refusal = hostStartRefusal();
		if (refusal.isPresent()) return refusal;
		if (Hosting.server().isRunning()) {
			presenter.error("Modpack hosting is already running!");
			return Optional.empty();
		}
		refusal = rebind();
		if (refusal.isPresent()) return refusal;
		presenter.line("Starting modpack hosting...", ReplySink.Tone.YELLOW, true);
		Hosting.server().start();
		return reportHostStart("started");
	}

	/** Stops the host on the calling worker; says why it did not, or empty when it is down. */
	Optional<String> stopHost() {
		boolean wasRunning = Hosting.server().isRunning();
		if (wasRunning) presenter.line("Stopping modpack hosting...", ReplySink.Tone.RED, true);
		boolean stopped = Hosting.server().stop();
		presenter.hostStopResult(wasRunning, stopped);
		return stopped ? Optional.empty() : Optional.of("Couldn't stop server!");
	}

	/** Restarts the host on the calling worker; says why it did not, or empty when it runs. */
	Optional<String> restartHost() {
		roleSync.run();
		Optional<String> refusal = hostStartRefusal();
		if (refusal.isEmpty()) refusal = rebind();
		if (refusal.isPresent()) return refusal;
		presenter.line("Restarting modpack hosting...", ReplySink.Tone.YELLOW, true);
		if (!Hosting.server().stop()) {
			presenter.line("Couldn't restart server!", ReplySink.Tone.RED, true);
			return Optional.of("Couldn't restart server!");
		}
		Hosting.server().start();
		return reportHostStart("restarted");
	}

	/** A host start with nothing bound would serve an empty map, so the role's absence answers instead. */
	private Optional<String> hostStartRefusal() {
		var role = Hosting.roleOrNull();
		var absence = role == null ? null : role.absence();
		if (role != null && absence == null) return Optional.empty();
		String reason = absence == null ? NOT_RUNNING : absence.detail();
		presenter.failure(reason, false);
		return Optional.of(reason);
	}

	/** Applies the current config to the hosted generation; a refusal is reported and leaves the host as it was. */
	private Optional<String> rebind() {
		if (!(Hosting.role().source() instanceof HostSource.Generated)) return Optional.empty();
		try {
			int withheld = Hosting.executor().rebind();
			if (withheld > 0) {
				presenter.line(
						withheld + " files stay off this host until Modrinth and CurseForge can be reached to check them.",
						ReplySink.Tone.YELLOW);
			}
			return Optional.empty();
		} catch (IOException e) {
			LOGGER.error("Could not apply the server config to the hosted modpack", e);
			presenter.failure(Throwables.detail(e), false);
			return Optional.of(Throwables.detail(e));
		}
	}

	private Optional<String> reportHostStart(String action) {
		var config = ServerConfigStore.current();
		boolean running = Hosting.server().isRunning();
		presenter.hostStartOutcome(action, running, config.modpackHost, config.connectionMode, config.bindPort);
		return running ? Optional.empty() : Optional.of("Couldn't start server!");
	}

	public int activity() {
		return async("Activity collection", () -> presenter.activity(Hosting.server().activitySnapshot()));
	}

	/** Inline, unlike the other commands: a command issued right after it (generate) must see the new config. */
	public int reload() {
		return reloadConfig().isPresent() ? SUCCESS : FAILURE;
	}

	/** Reads server.toml again on the calling thread and tells the operators; empty when the file cannot be read. */
	Optional<ConfigUtils.ReloadedServerConfig> reloadConfig() {
		var reloaded = ConfigUtils.reloadServerConfig(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE));
		if (reloaded.isEmpty()) {
			presenter.line("Error while reloading config file!", ReplySink.Tone.RED, true);
			return reloaded;
		}
		presenter.line("AutoModpack server config reloaded!", ReplySink.Tone.GREEN, true);
		NettyServer.logAdvertisedEndpoint(ServerConfigStore.current());
		if (reloaded.get().connectionSettingsChanged()) {
			presenter.line(
					"Connection settings changed. Run /automodpack host restart to apply them.", ReplySink.Tone.YELLOW);
		}
		return reloaded;
	}

	public int generate(String notes, Notice notice) {
		return generation("Modpack generation", () -> publish(() -> Hosting.executor().publish(notes), notice));
	}

	public int preview(String notes) {
		return generation("Modpack preview", () -> {
			presenter.generationStarting(true);
			long start = System.currentTimeMillis();
			presenter.preview(start, Hosting.executor().preview(notes));
		});
	}

	public int generateIfContent(String guardToken, String notes, Notice notice) {
		return generation(
				"Modpack generation",
				() -> publish(() -> Hosting.executor().publishIfContent(guardToken, notes), notice));
	}

	/** Runs a publish on the calling worker and tells the operators and the online players; the caller already asked {@link #generationRefusal}. */
	PackOutcomes.PublishResult publish(Supplier<PackOutcomes.PublishResult> publication, Notice notice) {
		presenter.generationStarting(false);
		long start = System.currentTimeMillis();
		boolean hadNothingToServe = Hosting.role().absence() != null;
		PackOutcomes.PublishResult result = publication.get();
		presenter.publication(start, result);
		// A forced publish that changed nothing still asks the clients that are behind to catch up.
		if (result instanceof PackOutcomes.Published published && published.hostingSwapFailure() == null) {
			// A start with nothing to serve left the host down, and joining players need it now.
			if (hadNothingToServe && !Hosting.server().isRunning()) {
				Hosting.server().start();
				if (Hosting.server().endpointOwner() == NettyServer.EndpointOwner.BUILT_IN) reportHostStart("started");
			}
			tellOnline(notice, published.current().contentToken());
		} else
			if (notice == Notice.FORCE && result instanceof PackOutcomes.NoChanges unchanged
					&& unchanged.hostingSwapFailure() == null) {
						tellOnline(notice, unchanged.current().contentToken());
					}
		return result;
	}

	/** Why this session may not generate: a session hosting something else must not touch this world's own generation. */
	static Optional<String> generationRefusal() {
		HostRole role = Hosting.roleOrNull();
		return role == null ? Optional.of(NOT_RUNNING) : role.generationRefusal();
	}

	private boolean refusedGeneration() {
		Optional<String> refusal = generationRefusal();
		refusal.ifPresent(reason -> presenter.failure(reason, false));
		return refusal.isPresent();
	}

	public int previewRevert(String seq) {
		if (refusedGeneration()) return FAILURE;
		long targetSeq = parseSeq(seq);
		if (targetSeq < 1) return FAILURE;
		return async("Modpack revert preview", () -> {
			if (!resolveAndReportRevertTarget(targetSeq)) return;
			presenter.line(
					"Confirmation required: /automodpack generate revert " + targetSeq + " confirm",
					ReplySink.Tone.YELLOW);
		});
	}

	private void tellOnline(Notice notice, String contentToken) {
		if (notice != Notice.QUIET) online.published(contentToken, notice == Notice.FORCE);
	}

	public int revert(String seq, String notes, Notice notice) {
		if (refusedGeneration()) return FAILURE;
		long targetSeq = parseSeq(seq);
		if (targetSeq < 1) return FAILURE;
		return async("Modpack revert", () -> {
			if (resolveAndReportRevertTarget(targetSeq)) revertTo(targetSeq, null, notes, notice);
		});
	}

	/**
	 * Goes back to a version on the calling worker and tells the operators and the online players. With an
	 * {@code expectedToken} it does so only while that content is current.
	 */
	PackOutcomes.RevertResult revertTo(long targetSeq, String expectedToken, String notes, Notice notice) {
		long start = System.currentTimeMillis();
		presenter.revertStarting(targetSeq);
		PackOutcomes.RevertResult result = Hosting.executor().revert(targetSeq, notes, expectedToken);
		if (result instanceof PackOutcomes.Reverted reverted) {
			presenter.reverted(start, reverted);
			if (reverted.hostingSwapFailure() == null) tellOnline(notice, reverted.current().contentToken());
		} else if (result instanceof PackOutcomes.Rejected rejected) {
			presenter.failure(rejected.detail(), true);
		}
		return result;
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
		} catch (GenerationStore.MissingVersionFilesException | IllegalArgumentException e) {
			presenter.failure(e.getMessage(), true);
		} catch (IOException e) {
			presenter.failure("could not read the modpack journal: " + e.getMessage(), true);
		}
		return false;
	}

	public int exportHttp(String directory, boolean includeAll) {
		return exportHttp(directory, null, includeAll);
	}

	public int exportHttp(String directory, String documentsPath, boolean includeAll) {
		if (refusedGeneration()) return FAILURE;
		return async("HTTP export", "FAILED: could not export the HTTP contract tree: ", true, () -> {
			presenter.line("Exporting the HTTP contract tree...", ReplySink.Tone.YELLOW, true);
			HttpExporter.Result result = Hosting.executor().exportHttp(Path.of(directory), documentsPath, includeAll);
			if (result instanceof HttpExporter.Result.Exported exported) {
				presenter.line(exported.receipt(directory), ReplySink.Tone.GREEN, true);
			} else if (result instanceof HttpExporter.Result.Refused refused) {
				presenter.failure(refused.refusal().detail(), true);
			}
		});
	}

	public int exportPacks(boolean includeAll) {
		return generation("Modpack export", () -> {
			presenter.line("Exporting the modpack...", ReplySink.Tone.YELLOW, true);
			PackOutcomes.PacksResult result = Hosting.executor().exportPacks(gameDirectory, includeAll);
			if (result instanceof PackOutcomes.PacksExported exported) {
				presenter.packsExported(exported);
			} else if (result instanceof PackOutcomes.Rejected rejected) {
				presenter.failure(rejected.detail(), true);
			}
		});
	}

	public int replaceNotes(String notes) {
		return generation("Patch notes replacement", () -> replaceNotes(notes, null));
	}

	/** Replaces the current version's notes on the calling worker; with an {@code expectedToken} only while that content is current. */
	PackOutcomes.ReplaceNotesResult replaceNotes(String notes, String expectedToken) {
		presenter.line("Replacing patch notes...", ReplySink.Tone.YELLOW, true);
		long start = System.currentTimeMillis();
		PackOutcomes.ReplaceNotesResult result = Hosting.executor().replaceNotes(notes, expectedToken);
		if (result instanceof PackOutcomes.NotesReplaced replaced) {
			presenter.notesReplaced(start, replaced);
		} else if (result instanceof PackOutcomes.Rejected rejected) {
			presenter.failure(rejected.detail(), true);
		}
		return result;
	}

	public int history() {
		return async("Generation history", "Failed to read the modpack journal: ", false, () -> {
			ModpackExecutor executor = Hosting.executor();
			presenter.history(executor.technicalHistory(HISTORY_TAIL_LIMIT), executor.restorableVersions());
		});
	}

	public int groups() {
		return async(
				"Group overview", UNREADABLE_PACK, true,
				() -> presenter.groupOverview(
						GroupInspector
								.overview(ServerConfigStore.current().modpack, publishedManifest(), groupRoot())));
	}

	public int groupDetail(String groupId) {
		return async("Group detail", UNREADABLE_PACK, true, () -> {
			Optional<List<String>> lines = GroupInspector
					.detail(ServerConfigStore.current().modpack, groupId, publishedManifest(), groupRoot());
			if (lines.isEmpty()) presenter.groupUnknown(groupId);
			else presenter.groupOverview(lines.get());
		});
	}

	private static GroupManifest publishedManifest() throws IOException {
		return Hosting.role().currentDocument().map(PackDocument::manifest).orElse(null);
	}

	private Path groupRoot() {
		return gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR);
	}

	public int groupsImport(String folder) {
		return async("Import groups", "Failed to import group folders: ", true, () -> importGroups(folder));
	}

	/** Declares undeclared folders as groups on the calling worker; null takes every folder with files. */
	GroupInspector.ImportResult importGroups(String folder) throws IOException {
		Path configFile = gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE);
		GroupInspector.ImportResult result = GroupInspector
				.importFolders(configFile, groupRoot(), ServerConfigStore.current().modpack, folder);
		if (!result.imported().isEmpty()) ConfigUtils.reloadServerConfig(configFile);
		presenter.groupImport(result);
		return result;
	}

	public int storage() {
		return async(
				"Modpack storage", "Failed to measure modpack storage: ", false,
				() -> presenter.storage(Hosting.executor().storageReport()));
	}

	/** Deletes the files of every version older than the newest {@code keep}; without {@code confirm} it only shows what would go. */
	public int storageCollect(String keepArgument, boolean confirm) {
		int keep;
		try {
			keep = Integer.parseInt(keepArgument);
		} catch (NumberFormatException e) {
			keep = 0;
		}
		if (keep < 1) {
			presenter.line("Not a number of versions to keep: " + keepArgument, ReplySink.Tone.RED);
			return FAILURE;
		}
		int newest = keep;
		return async(
				"Modpack storage collection", "Failed to collect modpack objects: ", false, () -> presenter
						.storageCollected(Hosting.executor().collectOldVersions(newest, !confirm), newest, confirm));
	}

	@FunctionalInterface
	private interface Work {
		void run() throws Exception;
	}

	/** Runs work that touches this world's own generation, unless this session may not. */
	private int generation(String action, Work work) {
		return refusedGeneration() ? FAILURE : async(action, work);
	}

	private int async(String action, Work work) {
		return async(action, action + " failed: ", true, work);
	}

	/** Work that may find its argument wrong, which the sender hears in the refusal's own words. */
	private int withArgument(String action, Work work) {
		return async(action, () -> {
			try {
				work.run();
			} catch (IllegalArgumentException e) {
				presenter.error(e.getMessage());
			}
		});
	}

	/**
	 * Runs command work off the caller's thread; an escaping exception would otherwise surface as a delayed command
	 * crash. {@code ioFailure} opens the answer to a failed read or write.
	 */
	private int async(String action, String ioFailure, boolean broadcast, Work work) {
		async.execute(() -> {
			try {
				work.run();
			} catch (IOException e) {
				LOGGER.error("AutoModpack {} failed", action, e);
				presenter.line(ioFailure + Throwables.detail(e), ReplySink.Tone.RED, broadcast);
			} catch (Exception e) {
				LOGGER.error("AutoModpack {} failed", action, e);
				presenter.line(action + " failed: " + Throwables.detail(e), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}
}
