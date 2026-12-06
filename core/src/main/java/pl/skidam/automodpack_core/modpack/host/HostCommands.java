package pl.skidam.automodpack_core.modpack.host;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.Hosting;
import pl.skidam.automodpack_core.config.BootstrapConfig;
import pl.skidam.automodpack_core.config.ConfigUtils;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.loader.LoaderManagerService.EnvironmentType;
import pl.skidam.automodpack_core.modpack.GroupInspector;
import pl.skidam.automodpack_core.modpack.HttpExporter;
import pl.skidam.automodpack_core.modpack.ModpackExecutor;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.Durable;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * All host command business logic, async dispatch, role checks, and operator wording. Only the Brigadier tree and the
 * Minecraft feedback rendering live outside core; this class delivers semantic replies through a {@link ReplySink} and
 * never does file IO on the command caller's thread.
 */
public final class HostCommands {
	private static final Logger LOGGER = LogManager.getLogger(HostCommands.class);

	private static final int SUCCESS = 1;
	private static final int FAILURE = 0;

	// Instants carry no clock fields, so the formatters need the zone to resolve them through; server-local matches the console's own clock.
	private static final DateTimeFormatter ACTIVITY_CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());
	private static final DateTimeFormatter ACTIVITY_PRECISE_CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault());
	private static final int ACTIVITY_SHOWN_ENTRIES = 5;
	/** Newest journal entries the operator-facing history command prints; the journal file itself is the authority beyond this window. */
	private static final int HISTORY_TAIL_LIMIT = 100;

	private final Path gameDirectory;
	private final ReplySink sink;
	private final Runnable roleSync;
	private final Function<String, String> quoting;
	private final HostPinServices pins;
	private final Executor async;

	public HostCommands(Path gameDirectory, ReplySink sink, Runnable roleSync, Function<String, String> quoting, HostPinServices pins, Executor async) {
		this.gameDirectory = gameDirectory;
		this.sink = sink;
		this.roleSync = roleSync;
		this.quoting = quoting;
		this.pins = pins;
		this.async = async;
	}

	public HostCommands(ReplySink sink, Runnable roleSync, Function<String, String> quoting, HostPinServices pins, Executor async) {
		this(GameDirectory.current(), sink, roleSync, quoting, pins, async);
	}

	// ------------------------------------------------------------------ hosting screen

	public record Generated(String modpackId, String name, String contentToken) {}

	public record Overview(HostSource nextSource, Optional<Generated> generated, List<JournalEntry> history, String fingerprint) {
		public String pinSuffix() {
			return fingerprint == null ? null : "#amp1=" + fingerprint;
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
		HostSource next = HostRole.open(EnvironmentType.CLIENT, gameDirectory, null).source();
		GenerationStore store = generationStore(gameDirectory);
		Optional<Generated> generated = store.loadCurrent()
				.map(current -> new Generated(current.manifest().modpackId(), current.manifest().modpackName(), current.contentToken()));
		return new Overview(next, generated, generated.isPresent() ? store.history(5) : List.of(), fingerprint(gameDirectory));
	}

	/** Generates or previews like the world start would, under the same host role, so the menu can never do what a world may not. */
	public static Outcome generateForScreen(boolean preview) {
		HostRole role = Hosting.roleOrNull();
		if (role == null) return Outcome.refused("The modpack host is not running");
		Optional<String> refusal = role.generationRefusal();
		if (refusal.isPresent()) return Outcome.refused(refusal.get());
		ModpackExecutor executor = Hosting.executor();
		if (preview) {
			ModpackExecutor.PreviewResult result = executor.preview();
			if (result instanceof ModpackExecutor.PreviewReady ready)
				return new Outcome(OutcomeKind.PREVIEW, ready.state().contentToken(), ready.state().summary().files(), ready.absence().map(PackAbsence::detail).orElse(""));
			return Outcome.refused(((ModpackExecutor.Rejected) result).detail());
		}
		ModpackExecutor.PublishResult result = executor.publish();
		if (result instanceof ModpackExecutor.Published published) return new Outcome(OutcomeKind.PUBLISHED, published.state().contentToken(), published.state().summary().files(), "");
		if (result instanceof ModpackExecutor.NoChanges noChanges) return new Outcome(OutcomeKind.NO_CHANGES, noChanges.state().contentToken(), noChanges.state().summary().files(), "");
		if (result instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) return new Outcome(OutcomeKind.NOTHING, null, 0, nothing.absence().detail());
		return Outcome.refused(((ModpackExecutor.Rejected) result).detail());
	}

	private static GenerationStore generationStore(Path gameDirectory) {
		DataRootResolver.Location location = DataRootResolver.resolve(gameDirectory, false);
		return new GenerationStore(gameDirectory.resolve(StoragePaths.SERVER_DIR), location.layout().objectsDirectory(), location, null);
	}

	private static String fingerprint(Path gameDirectory) {
		Path certificate = gameDirectory.resolve(StoragePaths.SERVER_CERT_FILE);
		if (!Files.isRegularFile(certificate)) return null;
		try {
			return NetUtils.getFingerprint(NetUtils.loadCertificate(certificate));
		} catch (Exception e) {
			return null;
		}
	}

	// ------------------------------------------------------------------ about, permissions, invite

	public int about() {
		detail("AutoModpack", ReplySink.Tone.GREEN, Environment.current().modVersion(), ReplySink.Tone.WHITE, false);
		line("/automodpack generate [notes <text...>]", ReplySink.Tone.YELLOW, false);
		line("/automodpack generate preview [notes <text...>]", ReplySink.Tone.YELLOW, false);
		line("/automodpack generate if-content <content-token> [notes <text...>]", ReplySink.Tone.YELLOW, false);
		line("/automodpack generate revert <seq> confirm [notes <text...>]", ReplySink.Tone.YELLOW, false);
		line("/automodpack generate replace-notes [text...]", ReplySink.Tone.YELLOW, false);
		line("/automodpack generate history/storage [collect confirm]/export-http [--all] <dir>", ReplySink.Tone.YELLOW, false);
		line("/automodpack host start/stop/restart/activity/fingerprint/bootstrap", ReplySink.Tone.YELLOW, false);
		line("/automodpack invite <minecraft-address>", ReplySink.Tone.YELLOW, false);
		line("/automodpack config reload", ReplySink.Tone.YELLOW, false);
		line("/automodpack groups [group-id]", ReplySink.Tone.YELLOW, false);
		return SUCCESS;
	}

	public int fingerprint() {
		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint != null) {
			copyable("Certificate fingerprint", ReplySink.Tone.WHITE, fingerprint, fingerprint, ReplySink.Tone.YELLOW, false);
		} else {
			line("Certificate fingerprint is not available. Make sure the server is running with TLS enabled.", ReplySink.Tone.RED, false);
		}
		return SUCCESS;
	}

	public int fingerprintDnsUsage() {
		line("Usage: /automodpack host fingerprint dns <minecraft-hostname>", ReplySink.Tone.RED, false);
		return SUCCESS;
	}

	public int fingerprintDns(String hostname) {
		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint == null) {
			line("Certificate fingerprint is not available. Make sure the server is running with TLS enabled.", ReplySink.Tone.RED, false);
			return SUCCESS;
		}

		final String record;
		try {
			record = pins.dnsRecord(hostname, fingerprint);
		} catch (IllegalArgumentException e) {
			line(e.getMessage(), ReplySink.Tone.RED, false);
			return SUCCESS;
		}

		copyable("Publish this record in the DNSSEC-signed zone for the Minecraft hostname players use.", ReplySink.Tone.WHITE, record, record, ReplySink.Tone.YELLOW,
				false);
		return SUCCESS;
	}

	public int inviteUsage() {
		line("Usage: /automodpack invite <minecraft-address>", ReplySink.Tone.RED, false);
		return SUCCESS;
	}

	public int invite(String addressArgument) {
		final InetSocketAddress origin;
		try {
			origin = AddressHelpers.parseOrigin(addressArgument);
		} catch (IllegalArgumentException e) {
			line(e.getMessage(), ReplySink.Tone.RED, false);
			return FAILURE;
		}

		String address = AddressHelpers.formatAddress(origin);
		if (ServerConfigStore.current().disableInternalTLS) {
			copyable("Join address", ReplySink.Tone.WHITE, address, address, ReplySink.Tone.YELLOW, false);
			line("disable-internal-tls is enabled, so the built-in host has no AutoModpack certificate fingerprint to pin. When a reverse proxy or tunnel terminates TLS, clients verify against that front-end's certificate.",
					ReplySink.Tone.GRAY, false);
			return SUCCESS;
		}

		if (Hosting.server().endpointOwner() == NettyServer.EndpointOwner.EXTERNAL) {
			copyable("Join address", ReplySink.Tone.WHITE, address, address, ReplySink.Tone.YELLOW, false);
			line("The advertised endpoint is served externally, so clients verify against that front-end's TLS certificate instead of this host's.", ReplySink.Tone.GRAY, false);
			return SUCCESS;
		}

		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint == null) {
			line("The certificate fingerprint is unavailable. Start the host with /automodpack host start first.", ReplySink.Tone.RED, false);
			return SUCCESS;
		}

		String pinned = pins.pinnedAddress(address, fingerprint);
		copyable("Pinned AutoModpack join address", ReplySink.Tone.WHITE, pinned, pinned, ReplySink.Tone.GREEN, false);
		copyable("Plain Minecraft address (vanilla and older clients)", ReplySink.Tone.WHITE, address, address, ReplySink.Tone.YELLOW, false);
		line("One-file setup for AutoModpack clients: /automodpack host bootstrap install " + quoting.apply(address), ReplySink.Tone.GRAY, false);
		return SUCCESS;
	}

	// ------------------------------------------------------------------ bootstrap

	public int bootstrapPin(String originArgument, String serverName) {
		final InetSocketAddress origin;
		try {
			origin = AddressHelpers.parseOrigin(originArgument);
		} catch (IllegalArgumentException e) {
			line(e.getMessage(), ReplySink.Tone.RED, false);
			return FAILURE;
		}

		async("Bootstrap export", () -> {
			try {
				writeBootstrap(BootstrapConfig.pin(origin, requireBootstrapFingerprint(), serverName), false);
			} catch (IllegalArgumentException e) {
				line(e.getMessage(), ReplySink.Tone.RED, false);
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
			mode = connectionMode == null ? null : parseConnectionMode(connectionMode);
		} catch (IllegalArgumentException e) {
			line(e.getMessage(), ReplySink.Tone.RED, false);
			return FAILURE;
		}

		async("Bootstrap export", () -> {
			try {
				ModpackConnectionMode resolvedMode = mode == null ? ServerConfigStore.current().connectionMode : mode;
				InetSocketAddress resolvedEndpoint = BootstrapConfig.resolveEndpoint(origin, ServerConfigStore.current(), endpoint, resolvedMode);
				writeBootstrap(BootstrapConfig.install(origin, requireBootstrapFingerprint(), requirePublishedModpackId(), resolvedEndpoint, resolvedMode,
						requireProvisioningSecret(), serverName), true);
			} catch (IllegalArgumentException e) {
				line(e.getMessage(), ReplySink.Tone.RED, false);
			}
		});
		return SUCCESS;
	}

	private void writeBootstrap(ConnectionJsons.KnownHostsBootstrapFields fields, boolean install) {
		Path bootstrapPath = gameDirectory.resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE).normalize();
		try {
			Durable.rebuildable(bootstrapPath, ConnectionJsons.KnownHostsBootstrapFields.class, "Bootstrap export").writeUnlocked(fields);
		} catch (IOException e) {
			LOGGER.error("Failed to export bootstrap file", e);
			line("Failed to write bootstrap file: " + e.getMessage(), ReplySink.Tone.RED, false);
			return;
		}

		String absolutePath = bootstrapPath.toAbsolutePath().normalize().toString();
		copyable("Bootstrap file exported", ReplySink.Tone.GREEN, absolutePath, absolutePath, ReplySink.Tone.YELLOW, false);
		copyable("Copy it to clients as", ReplySink.Tone.WHITE, "automodpack/automodpack-bootstrap.json", "automodpack/automodpack-bootstrap.json", ReplySink.Tone.YELLOW,
				false);
		if (fields.serverName != null && !fields.serverName.isBlank())
			line("Clients will also get '" + fields.serverName + "' added to their server list", ReplySink.Tone.GRAY, false);
		line("The exported file is not imported on this instance. Clients must already have AutoModpack installed.", ReplySink.Tone.GRAY, false);
		if (install) line("The file includes a provisioning secret. Treat it as a credential.", ReplySink.Tone.YELLOW, false);
	}

	private String requireBootstrapFingerprint() {
		if (ServerConfigStore.current().disableInternalTLS) throw new IllegalArgumentException("Bootstrap export requires AutoModpack TLS to be enabled");
		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint == null) {
			// An externally served endpoint terminates TLS in front of this process, so the certificate clients
			// actually see belongs to that proxy - pinning this host's own pair would be a receipt for the wrong document.
			if (Hosting.server().endpointOwner() == NettyServer.EndpointOwner.EXTERNAL)
				throw new IllegalArgumentException(
						"The advertised endpoint is served externally, so its certificate belongs to whatever terminates TLS in front of it; export that proxy's fingerprint instead of this host's");
			throw new IllegalArgumentException("Certificate fingerprint is unavailable; start the AutoModpack host with TLS enabled first");
		}
		return fingerprint;
	}

	private String requireProvisioningSecret() {
		return pins.provisioningSecret(gameDirectory);
	}

	private String requirePublishedModpackId() {
		try {
			PackDocument current = Hosting.role().currentDocument().orElseThrow(() -> new IllegalArgumentException("No published modpack is available; generate the modpack first"));
			return ModpackId.requireValid(current.manifest().modpackId());
		} catch (IOException e) {
			throw new IllegalArgumentException("The published modpack is invalid; check the server logs", e);
		}
	}

	private static ModpackConnectionMode parseConnectionMode(String value) {
		try {
			return ModpackConnectionMode.valueOf(value.toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			String modes = String.join(", ", Arrays.stream(ModpackConnectionMode.values()).map(Enum::name).toList());
			throw new IllegalArgumentException("Unknown connection mode '" + value + "'; valid values: " + modes);
		}
	}

	// ------------------------------------------------------------------ host control

	public int hostAbout() {
		ReplySink.Tone statusColor = Hosting.server().isRunning() ? ReplySink.Tone.GREEN : ReplySink.Tone.RED;
		String status = Hosting.server().isRunning() ? "running" : "not running";
		detail("Modpack hosting status", ReplySink.Tone.GREEN, status, statusColor, false);
		return SUCCESS;
	}

	public int hostStart() {
		async("Host start", () -> {
			// Re-reading the host role opens files, so it runs here rather than on the server thread.
			roleSync.run();
			if (refusedHostStart()) return;
			if (Hosting.server().isRunning()) {
				line("Modpack hosting is already running!", ReplySink.Tone.RED, false);
				return;
			}

			line("Starting modpack hosting...", ReplySink.Tone.YELLOW, true);
			Hosting.server().start();
			reportHostStart("started");
		});
		return SUCCESS;
	}

	public int hostStop() {
		async("Host stop", () -> {
			boolean wasRunning = Hosting.server().isRunning();
			if (wasRunning) line("Stopping modpack hosting...", ReplySink.Tone.RED, true);
			if (!Hosting.server().stop()) {
				line("Couldn't stop server!", ReplySink.Tone.RED, true);
			} else if (wasRunning) {
				line("Modpack hosting stopped!", ReplySink.Tone.RED, true);
			} else {
				line("Modpack hosting is not running!", ReplySink.Tone.RED, false);
			}
		});
		return SUCCESS;
	}

	public int hostRestart() {
		async("Host restart", () -> {
			roleSync.run();
			if (refusedHostStart()) return;
			line("Restarting modpack hosting...", ReplySink.Tone.YELLOW, true);
			if (!Hosting.server().stop()) {
				line("Couldn't restart server!", ReplySink.Tone.RED, true);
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
		line("FAILED: " + (absence == null ? "The modpack host is not running" : absence.detail()), ReplySink.Tone.RED, false);
		return true;
	}

	private void reportHostStart(String action) {
		if (Hosting.server().isRunning()) {
			if (ServerConfigStore.current().connectionMode == ModpackConnectionMode.HTTP)
				detail("Modpack hosting " + action + "!", ReplySink.Tone.GREEN, "HTTP contract over HTTPS on port " + ServerConfigStore.current().bindPort, ReplySink.Tone.WHITE,
						true);
			else
				line("Modpack hosting " + action + "!", ReplySink.Tone.GREEN, true);
		} else if (!ServerConfigStore.current().modpackHost) {
			line("Built-in modpack hosting is disabled by modpackHost.", ReplySink.Tone.YELLOW, false);
		} else if (ServerConfigStore.current().connectionMode == ModpackConnectionMode.HTTP && ServerConfigStore.current().bindPort == -1) {
			line("HTTP with bindPort -1 is only advertised; the URL contract must be served externally over HTTPS.", ReplySink.Tone.YELLOW, false);
		} else {
			line("Couldn't start server!", ReplySink.Tone.RED, true);
		}
	}

	public int activity() {
		async("Activity collection", () -> {
			try {
				sink.send(activitySegments(Hosting.server().activitySnapshot()), false);
			} catch (Exception e) {
				LOGGER.error("Failed to collect modpack activity", e);
				line("Failed to collect modpack activity: " + e.getMessage(), ReplySink.Tone.RED, false);
			}
		});
		return SUCCESS;
	}

	private static List<ReplySink.Segment> activitySegments(ActivityTracker.Snapshot snapshot) {
		String summary = "Activity since " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.startedMillis())) + ": " + snapshot.totalRequests() + " requests · "
				+ ByteFormat.formatSize(snapshot.totalBytes()) + " from " + snapshot.players().size() + " players";
		if (snapshot.writeThroughput() > 0) summary += " · " + ByteFormat.formatSpeed(snapshot.writeThroughput()) + " out";
		summary += " · 401s: " + snapshot.unauthorized()
				+ (snapshot.lastUnauthorizedMillis() == 0 ? "" : " (last " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.lastUnauthorizedMillis())) + ")");
		summary += " · unchanged checks: " + snapshot.unchangedChecks();
		List<String> playerLines = new ArrayList<>();
		for (ActivityTracker.PlayerStats player : snapshot.players())
			playerLines.add(player.name() + ": " + player.requests() + " requests · " + ByteFormat.formatSize(player.bytes()) + " · last "
					+ ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(player.lastMillis())));

		List<ReplySink.Segment> segments = new ArrayList<>();
		segments.add(ReplySink.Segment.hover(summary, ReplySink.Tone.YELLOW, playerLines.isEmpty() ? null : String.join("\n", playerLines)));
		if (!snapshot.recent().isEmpty()) {
			segments.add(ReplySink.Segment.text("\nLast: ", ReplySink.Tone.YELLOW));
			for (int i = 0; i < Math.min(ACTIVITY_SHOWN_ENTRIES, snapshot.recent().size()); i++) {
				if (i > 0) segments.add(ReplySink.Segment.text(" · ", ReplySink.Tone.WHITE));
				segments.add(activityEntry(snapshot.recent().get(i), false));
			}
		}
		if (!snapshot.inFlight().isEmpty()) {
			segments.add(ReplySink.Segment.text("\nIn flight (" + snapshot.inFlight().size() + "): ", ReplySink.Tone.YELLOW));
			for (int i = 0; i < Math.min(ACTIVITY_SHOWN_ENTRIES, snapshot.inFlight().size()); i++) {
				if (i > 0) segments.add(ReplySink.Segment.text(" · ", ReplySink.Tone.WHITE));
				segments.add(activityEntry(snapshot.inFlight().get(i), true));
			}
		}
		return segments;
	}

	private static ReplySink.Segment activityEntry(ActivityTracker.Entry entry, boolean inFlight) {
		long endMillis = inFlight ? System.currentTimeMillis() : entry.endMillis();
		long seconds = (endMillis - entry.startMillis()) / 1000;
		List<String> hover = new ArrayList<>();
		hover.add("started " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(entry.startMillis())));
		hover.add(entry.displayName());
		if (entry.routeKey() != null && entry.routeKey().length() == 40) hover.add("sha1 " + entry.routeKey());
		hover.add("address " + entry.address());
		String size = ByteFormat.formatSize(entry.bytes());
		String visible = ACTIVITY_CLOCK.format(Instant.ofEpochMilli(entry.startMillis())) + " " + (entry.actor() != null ? entry.actor() : entry.address()) + " " + ByteFormat.formatETA(seconds)
				+ " " + size + " " + condensedName(entry);
		if (inFlight) {
			hover.add("in flight");
		} else {
			hover.add("finished " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(entry.endMillis())));
			visible += entry.status() == ActivityTracker.STATUS_DROPPED ? " (cut)" : " (" + entry.status() + ")";
		}
		return ReplySink.Segment.hover(visible, ReplySink.Tone.PLAIN, String.join("\n", hover));
	}

	private static String condensedName(ActivityTracker.Entry entry) {
		String name = entry.displayName();
		int slash = name.lastIndexOf('/');
		return slash < 0 ? name : name.substring(slash + 1);
	}

	public int reload() {
		async("Config reload", () -> {
			var reloaded = ConfigUtils.reloadServerConfig(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE));
			if (reloaded.isEmpty()) {
				line("Error while reloading config file!", ReplySink.Tone.RED, true);
				return;
			}
			line("AutoModpack server config reloaded!", ReplySink.Tone.GREEN, true);
			if (reloaded.get().connectionSettingsChanged())
				line("Connection settings changed. Run /automodpack host restart to apply them.", ReplySink.Tone.YELLOW, false);
		});
		return SUCCESS;
	}

	// ------------------------------------------------------------------ generation

	public int generate(String notes) {
		return runGeneration(false, false, null, notes);
	}

	public int preview(String notes) {
		return runGeneration(true, false, null, notes);
	}

	public int generateIfContent(String contentToken, String notes) {
		return runGeneration(false, true, contentToken, notes);
	}

	private int runGeneration(boolean preview, boolean guarded, String expectedToken, String notes) {
		if (refusedGeneration()) return FAILURE;
		async(preview ? "Modpack preview" : "Modpack generation", () -> {
			line(preview ? "Preparing modpack preview..." : "Generating modpack...", ReplySink.Tone.YELLOW, !preview);
			long start = System.currentTimeMillis();
			if (preview) reportPreview(start, Hosting.executor().preview(notes));
			else reportPublication(start, guarded ? Hosting.executor().publishIfContent(expectedToken, notes) : Hosting.executor().publish(notes));
		});
		return SUCCESS;
	}

	/** Generation commands act on this world's own generation, which a session hosting something else must not touch. */
	private boolean refusedGeneration() {
		Optional<String> refusal = Hosting.roleOrNull() == null ? Optional.of("The modpack host is not running") : Hosting.role().generationRefusal();
		refusal.ifPresent(reason -> line("FAILED: " + reason, ReplySink.Tone.RED, false));
		return refusal.isPresent();
	}

	/** A preview answers what the scan found, so an unpublishable candidate previews truthfully and says next to itself that publishing it is refused. */
	private void reportPreview(long start, ModpackExecutor.PreviewResult result) {
		if (result instanceof ModpackExecutor.PreviewReady ready) {
			headline("PREVIEW READY", start, ready.state().contentToken(), ReplySink.Tone.GREEN, false);
			reportGenerationDetails(ready.state(), true, false);
			ready.absence()
					.ifPresent(absence -> line("PUBLISHING THIS WOULD BE REFUSED: " + absence.detail(), ReplySink.Tone.YELLOW, false));
			if (ready.state().parent().isEmpty()) line("Guarded publication is unavailable until an unguarded root publication exists", ReplySink.Tone.YELLOW, false);
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			line("PREVIEW FAILED: " + rejected.detail(), ReplySink.Tone.RED, false);
		}
	}

	private void reportPublication(long start, ModpackExecutor.PublishResult result) {
		if (result instanceof ModpackExecutor.Published published) {
			headline("PUBLISHED", start, published.state().contentToken(), ReplySink.Tone.GREEN, true);
			reportGenerationDetails(published.state(), false, true);
			published.warnings().forEach(warning -> line("WARNING: " + warning, ReplySink.Tone.YELLOW, true));
			reportHostingFailure(published.hostingFailure());
		} else if (result instanceof ModpackExecutor.NoChanges noChanges) {
			headline("NO_CHANGES", start, noChanges.state().contentToken(), ReplySink.Tone.YELLOW, true);
			reportGenerationDetails(noChanges.state(), false, true);
			noChanges.warnings().forEach(warning -> line("WARNING: " + warning, ReplySink.Tone.YELLOW, true));
			reportHostingFailure(noChanges.hostingFailure());
		} else if (result instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) {
			line("FAILED: " + nothing.absence().detail(), ReplySink.Tone.RED, true);
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			line("FAILED: " + rejected.detail(), ReplySink.Tone.RED, true);
		}
	}

	/** The generation is committed, but the live host may still serve the previous view; only an explicit restart rebinds it. */
	private void reportHostingFailure(Optional<Throwable> failure) {
		failure.ifPresent(cause -> line("HOSTING SWAP FAILED: " + Throwables.detail(cause) + ". The generation is committed; run /automodpack host restart to rebind hosting.",
				ReplySink.Tone.RED, true));
	}

	/** The one-line outcome of a generation: status, elapsed time and the short content token that click-copies the full one. */
	private void headline(String status, long start, String contentToken, ReplySink.Tone statusTone, boolean broadcast) {
		List<ReplySink.Segment> segments = new ArrayList<>();
		segments.add(ReplySink.Segment.text(status + elapsed(start), statusTone));
		segments.add(ReplySink.Segment.text(" - ", ReplySink.Tone.WHITE));
		segments.add(ReplySink.Segment.text("content token ", ReplySink.Tone.WHITE));
		segments.add(ReplySink.Segment.copyable(shortToken(contentToken), ReplySink.Tone.WHITE, contentToken));
		sink.send(segments, broadcast);
	}

	public int previewRevert(String seq) {
		if (refusedGeneration()) return FAILURE;
		long targetSeq = parseSeq(seq);
		if (targetSeq < 1) return FAILURE;
		async("Modpack revert preview", () -> {
			if (!resolveAndReportRevertTarget(targetSeq)) return;
			line("Confirmation required: /automodpack generate revert " + targetSeq + " confirm", ReplySink.Tone.YELLOW, false);
		});
		return SUCCESS;
	}

	public int revert(String seq, String notes) {
		if (refusedGeneration()) return FAILURE;
		long targetSeq = parseSeq(seq);
		if (targetSeq < 1) return FAILURE;
		async("Modpack revert", () -> {
			if (!resolveAndReportRevertTarget(targetSeq)) return;
			long start = System.currentTimeMillis();
			line("Reverting the modpack to #" + targetSeq + "...", ReplySink.Tone.YELLOW, true);
			ModpackExecutor.RevertResult result = Hosting.executor().revert(targetSeq, notes);
			if (result instanceof ModpackExecutor.Reverted reverted) {
				List<ReplySink.Segment> segments = new ArrayList<>();
				segments.add(ReplySink.Segment.text("REVERTED to #" + reverted.targetSeq() + elapsed(start), ReplySink.Tone.GREEN));
				segments.add(ReplySink.Segment.text(" - ", ReplySink.Tone.WHITE));
				segments.add(ReplySink.Segment.text("content token ", ReplySink.Tone.WHITE));
				segments.add(ReplySink.Segment.copyable(shortToken(reverted.current().contentToken()), ReplySink.Tone.WHITE, reverted.current().contentToken()));
				sink.send(segments, true);
				reverted.warnings().forEach(warning -> line("WARNING: " + warning, ReplySink.Tone.YELLOW, true));
				reportHostingFailure(reverted.hostingFailure());
			} else if (result instanceof ModpackExecutor.Rejected rejected) {
				line("FAILED: " + rejected.detail(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	/** The journal sequence argument; feedback for a malformed value is sent here and 0 is returned. */
	private long parseSeq(String argument) {
		try {
			return Long.parseLong(argument);
		} catch (NumberFormatException e) {
			line("Invalid journal sequence: " + argument, ReplySink.Tone.RED, true);
			return -1;
		}
	}

	/** The shared resolve-and-report prologue of the revert handlers; feedback is sent and false returned when the target is missing or the journal unreadable. */
	private boolean resolveAndReportRevertTarget(long targetSeq) {
		try {
			reportRevertTarget(Hosting.executor().revertPreview(targetSeq));
			return true;
		} catch (IOException e) {
			line("FAILED: could not read the modpack journal: " + e.getMessage(), ReplySink.Tone.RED, true);
			return false;
		} catch (IllegalArgumentException e) {
			line("FAILED: " + e.getMessage(), ReplySink.Tone.RED, true);
			return false;
		}
	}

	/** The preview the operator confirms: the target entry and the exact diff the confirmed revert publishes. */
	private void reportRevertTarget(GenerationStore.RevertPreview preview) {
		JournalEntry target = preview.target();
		detail("Revert target", ReplySink.Tone.YELLOW, "#" + target.seq() + " " + target.createdAt(), ReplySink.Tone.WHITE, true);
		copyable("Target content", ReplySink.Tone.WHITE, target.contentToken(), target.contentToken(), ReplySink.Tone.YELLOW, false);
		if (!target.notes().isBlank()) line("Target patch notes: " + firstLine(target.notes()), ReplySink.Tone.GRAY, false);
		JournalEntry.Summary changes = preview.summary();
		line("Changes from current: +" + changes.added() + " added, " + changes.changed() + " changed, " + changes.removed() + " removed", ReplySink.Tone.YELLOW, false);
	}

	public int exportHttp(String directory, boolean includeAll) {
		if (refusedGeneration()) return FAILURE;
		async("HTTP export", () -> {
			line("Exporting the HTTP contract tree...", ReplySink.Tone.YELLOW, true);
			try {
				HttpExporter.Result result = Hosting.executor().exportHttp(Path.of(directory), includeAll);
				if (result instanceof HttpExporter.Result.Exported exported) {
					line(exported.receipt(directory), ReplySink.Tone.GREEN, true);
				} else if (result instanceof HttpExporter.Result.Refused refused) {
					line("FAILED: " + refused.refusal().detail(), ReplySink.Tone.RED, true);
				}
			} catch (IOException e) {
				line("FAILED: could not export the HTTP contract tree: " + e.getMessage(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int replaceNotes(String notes) {
		if (refusedGeneration()) return FAILURE;
		async("Patch notes replacement", () -> {
			line("Replacing patch notes...", ReplySink.Tone.YELLOW, true);
			long start = System.currentTimeMillis();
			ModpackExecutor.ReplaceNotesResult result = Hosting.executor().replaceNotes(notes);
			if (result instanceof ModpackExecutor.NotesReplaced replaced) {
				line("NOTES REPLACED on #" + replaced.entry().seq() + elapsed(start), ReplySink.Tone.GREEN, true);
				line("Patch notes: " + firstLine(replaced.entry().notes()), ReplySink.Tone.GRAY, false);
				replaced.warnings().forEach(warning -> line("WARNING: " + warning, ReplySink.Tone.YELLOW, true));
				reportHostingFailure(replaced.hostingFailure());
			} else if (result instanceof ModpackExecutor.Rejected rejected) {
				line("FAILED: " + rejected.detail(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int history() {
		async("Generation history", () -> {
			try {
				List<JournalEntry> history = Hosting.executor().technicalHistory(HISTORY_TAIL_LIMIT);
				if (history.isEmpty()) {
					line("No published modpack content.", ReplySink.Tone.YELLOW, false);
					return;
				}
				for (JournalEntry entry : history) {
					line("ENTRY " + entry.seq() + " " + entry.createdAt(), ReplySink.Tone.WHITE, false);
					copyable("Content token", ReplySink.Tone.WHITE, shortToken(entry.contentToken()), shortToken(entry.contentToken()), ReplySink.Tone.YELLOW, false);
					JournalEntry.Summary summary = entry.summary();
					detail("Changes", ReplySink.Tone.WHITE, "+" + summary.added() + " ~" + summary.changed() + " -" + summary.removed(), ReplySink.Tone.YELLOW, false);
					if (entry.restoreOf() >= 0) detail("Restores", ReplySink.Tone.WHITE, "#" + entry.restoreOf(), ReplySink.Tone.YELLOW, false);
					if (!entry.notes().isBlank()) line("Patch notes: " + firstLine(entry.notes()), ReplySink.Tone.GRAY, false);
				}
			} catch (IOException e) {
				line("Failed to read the modpack journal: " + e.getMessage(), ReplySink.Tone.RED, false);
			}
		});
		return SUCCESS;
	}

	// ------------------------------------------------------------------ groups and storage

	public int groups() {
		async("Group overview", () -> {
			try {
				Optional<PackDocument> published = Hosting.role().currentDocument();
				for (String line : GroupInspector.overview(ServerConfigStore.current().modpack, published.map(PackDocument::manifest).orElse(null),
						gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR)))
					line(line, ReplySink.Tone.WHITE, false);
			} catch (IOException e) {
				line("Failed to read the published modpack: " + e.getMessage(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int groupDetail(String groupId) {
		async("Group detail", () -> {
			try {
				Optional<PackDocument> published = Hosting.role().currentDocument();
				Optional<List<String>> lines = GroupInspector.detail(ServerConfigStore.current().modpack, groupId, published.map(PackDocument::manifest).orElse(null),
						gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR));
				if (lines.isEmpty()) {
					line("Unknown group id: " + groupId + ". Run /automodpack groups for the list.", ReplySink.Tone.RED, false);
					return;
				}
				for (String line : lines.get()) line(line, ReplySink.Tone.WHITE, false);
			} catch (IOException e) {
				line("Failed to read the published modpack: " + e.getMessage(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int groupsImport(String folder) {
		async("Import groups", () -> {
			try {
				GroupInspector.ImportResult result = GroupInspector.importFolders(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE),
						gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR), ServerConfigStore.current().modpack, folder);
				if (!result.imported().isEmpty()) {
					ConfigUtils.reloadServerConfig(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE));
					line("Imported group(s) into server.toml: " + String.join(", ", result.imported()), ReplySink.Tone.GREEN, false);
					line("Run /automodpack generate to publish the updated group list.", ReplySink.Tone.GRAY, false);
				}
				if (!result.skipped().isEmpty()) line("Skipped: " + String.join(", ", result.skipped()), ReplySink.Tone.YELLOW, false);
				for (String warning : result.warnings()) line(warning, ReplySink.Tone.RED, false);
				if (result.imported().isEmpty() && result.skipped().isEmpty() && result.warnings().isEmpty())
					line("No undeclared non-empty group folders found under host-modpack/.", ReplySink.Tone.YELLOW, false);
			} catch (Exception e) {
				line("Failed to import group folders: " + e.getMessage(), ReplySink.Tone.RED, true);
			}
		});
		return SUCCESS;
	}

	public int storage() {
		async("Modpack storage", () -> {
			try {
				GenerationStore.StorageReport report = Hosting.executor().storageReport();
				line("Modpack storage", ReplySink.Tone.GREEN, false);
				detail("Journal", ReplySink.Tone.WHITE, report.journalEntries() + " entries, " + report.journalBytes() + " bytes", ReplySink.Tone.YELLOW, false);
				detail("Objects", ReplySink.Tone.WHITE, report.objectCount() + " files, " + report.objectBytes() + " bytes", ReplySink.Tone.YELLOW, false);
			} catch (IOException e) {
				line("Failed to measure modpack storage: " + e.getMessage(), ReplySink.Tone.RED, false);
			}
		});
		return SUCCESS;
	}

	public int storageCollect() {
		async("Modpack storage collection", () -> {
			try {
				GenerationStore.CollectionSummary result = Hosting.executor().collectUnreachableObjects();
				line("Modpack objects collected", ReplySink.Tone.GREEN, false);
				detail("Objects", ReplySink.Tone.WHITE, result.objectsBefore() + " -> " + (result.objectsBefore() - result.deletedObjects()), ReplySink.Tone.YELLOW, false);
				detail("Bytes", ReplySink.Tone.WHITE, result.bytesBefore() + " -> " + (result.bytesBefore() - result.deletedBytes()), ReplySink.Tone.YELLOW, false);
				detail("Deleted", ReplySink.Tone.WHITE, result.deletedObjects() + " objects, " + result.deletedBytes() + " bytes", ReplySink.Tone.YELLOW, false);
			} catch (IOException e) {
				line("Failed to collect modpack objects: " + e.getMessage(), ReplySink.Tone.RED, false);
			}
		});
		return SUCCESS;
	}

	// ------------------------------------------------------------------ shared wording

	private static String elapsed(long start) {
		long ms = System.currentTimeMillis() - start;
		return ms >= 1000 ? String.format(Locale.ROOT, " took %.1fs", ms / 1000.0) : " took " + ms + "ms";
	}

	private static String shortToken(String contentToken) {
		return contentToken.substring(0, Math.min(contentToken.length(), 7));
	}

	private static String firstLine(String notes) {
		return notes.split("\\R", -1)[0];
	}

	/** The diff line always; the per-file and exclusion detail only on explicit inspection (preview), which stays sender-only. */
	private void reportGenerationDetails(ModpackExecutor.CandidateState state, boolean detail, boolean broadcast) {
		var diff = state.diff().summary();
		StringBuilder diffLine = new StringBuilder(String.format(Locale.ROOT, "Diff: +%d ~%d -%d", diff.addedFiles(), diff.modifiedFiles(), diff.removedFiles()));
		int exclusions = state.summary().exclusions();
		if (exclusions > 0) diffLine.append(String.format(Locale.ROOT, " (%d excluded)", exclusions));
		if (diff.metadataChanges() > 0) diffLine.append(String.format(Locale.ROOT, " (%d metadata)", diff.metadataChanges()));
		line(diffLine.toString(), ReplySink.Tone.WHITE, broadcast);
		if (!detail) return;
		for (String change : state.diff().humanReadableChanges()) line("Change: " + change, ReplySink.Tone.GRAY, false);
		for (var exclusion : state.summary().excluded())
			line(String.format(Locale.ROOT, "Excluded: %s/%s - %s (%s)", exclusion.source().groupId(), exclusion.source().logicalPath(),
					exclusion.reason().name().toLowerCase(Locale.ROOT), exclusion.message()), ReplySink.Tone.GRAY, false);
		state.patchNotesSource().ifPresent(source -> line("Patch notes: " + source.name().toLowerCase(Locale.ROOT), ReplySink.Tone.WHITE, false));
	}

	/** Runs command work off the caller's thread; an escaping exception would otherwise surface as a delayed command crash. */
	private void async(String action, Runnable task) {
		async.execute(() -> {
			try {
				task.run();
			} catch (Exception e) {
				LOGGER.error("AutoModpack {} failed", action, e);
				line(action + " failed: " + Throwables.detail(e), ReplySink.Tone.RED, true);
			}
		});
	}

	private void line(String text, ReplySink.Tone tone, boolean broadcast) {
		sink.line(text, tone, broadcast);
	}

	private void detail(String label, ReplySink.Tone labelTone, String value, ReplySink.Tone valueTone, boolean broadcast) {
		sink.send(List.of(ReplySink.Segment.text(label, labelTone), ReplySink.Segment.text(" - ", ReplySink.Tone.WHITE), ReplySink.Segment.text(value, valueTone)), broadcast);
	}

	private void copyable(String label, ReplySink.Tone labelTone, String display, String copyValue, ReplySink.Tone valueTone, boolean broadcast) {
		sink.send(List.of(ReplySink.Segment.text(label, labelTone), ReplySink.Segment.text(" - ", ReplySink.Tone.WHITE), ReplySink.Segment.copyable(display, valueTone, copyValue)),
				broadcast);
	}
}
