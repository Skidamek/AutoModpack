package pl.skidam.automodpack.modpack;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Hosting;

import pl.skidam.automodpack_core.config.ServerConfigStore;

import pl.skidam.automodpack_core.Environment;

import pl.skidam.automodpack_core.config.ConnectionJsons;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
/*? if >= 1.21.11 {*/
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
/*?}*/
import pl.skidam.automodpack.client.ui.versioned.VersionedCommandSource;
import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.auth.DnsPinResolver;
import pl.skidam.automodpack_core.auth.ProvisioningSecretStore;
import pl.skidam.automodpack_core.auth.ServerAddressPin;
import pl.skidam.automodpack_core.config.BootstrapConfig;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.modpack.GroupInspector;
import pl.skidam.automodpack_core.modpack.HttpExporter;
import pl.skidam.automodpack_core.modpack.ModpackExecutor;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.Throwables;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.ChatFormatting;
import net.minecraft.util.Util;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import pl.skidam.automodpack_core.config.ConfigUtils;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

public class Commands {
	private static final Logger LOGGER = LogManager.getLogger(Commands.class);


	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		var generateIfContentNode = literal("if-content")
				.then(argument("content-token", StringArgumentType.word()).executes(Commands::guardedGenerateModpack)
						.then(literal("notes")
								.then(argument("notes", StringArgumentType.greedyString()).executes(Commands::guardedGenerateModpack))));
		var generateRevertNode = literal("revert")
				.then(argument("seq", StringArgumentType.word()).executes(Commands::previewRevertGeneration)
						.then(literal("confirm")
								.executes(Commands::revertGeneration)
								.then(literal("notes")
										.then(argument("notes", StringArgumentType.greedyString()).executes(Commands::revertGeneration)))));
		var generateStorageNode = literal("storage")
				.executes(Commands::generationStorage)
				.then(literal("collect")
						.then(literal("confirm").executes(Commands::generationStorageCollect)));
		var generateNode = literal("generate")
				.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
				.executes(Commands::generateModpack)
				.then(literal("notes")
						.then(argument("notes", StringArgumentType.greedyString()).executes(Commands::generateModpack)))
				.then(literal("preview")
						.executes(Commands::previewModpack)
						.then(literal("notes")
								.then(argument("notes", StringArgumentType.greedyString()).executes(Commands::previewModpack))))
			.then(generateIfContentNode)
			.then(generateRevertNode)
			.then(literal("history").executes(Commands::generationHistory))
			.then(literal("replace-notes")
					.executes(Commands::replaceNotes)
					.then(argument("notes", StringArgumentType.greedyString()).executes(Commands::replaceNotes)))
			.then(generateStorageNode)
			.then(literal("export-http")
					.then(argument("directory", StringArgumentType.greedyString()).executes(Commands::exportHttpTree))
					.then(literal("--all")
							.then(argument("directory", StringArgumentType.greedyString()).executes(Commands::exportHttpTreeAll))));
		var automodpackNode = dispatcher.register(
				literal("automodpack")
						.executes(Commands::about)
						.then(generateNode)
						.then(literal("invite")
								.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
								.executes(Commands::inviteUsage)
								.then(argument("minecraft-address", StringArgumentType.greedyString())
										.executes(Commands::inviteAddress)
								)
						)
						.then(literal("host")
								.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
								.executes(Commands::modpackHostAbout)
								.then(literal("start")
										.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
										.executes(Commands::startModpackHost)
								)
								.then(literal("stop")
										.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
										.executes(Commands::stopModpackHost)
								)
								.then(literal("restart")
										.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
										.executes(Commands::restartModpackHost)
								)
								.then(literal("activity")
										.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
										.executes(Commands::activity)
								)
								.then(literal("fingerprint")
										.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
										.executes(Commands::fingerprint)
										.then(literal("dns")
												.executes(Commands::fingerprintDnsUsage)
												.then(argument("minecraft-hostname", StringArgumentType.word())
														.executes(Commands::fingerprintDnsRecord)
												)
										)
								)
								.then(literal("bootstrap")
										.then(literal("pin")
												.then(argument("origin", StringArgumentType.string())
														.executes(Commands::bootstrapPin)
														.then(literal("name")
																.then(argument("server-name", StringArgumentType.greedyString())
																		.executes(Commands::bootstrapPinNamed)
																)
														)
												)
										)
										.then(literal("install")
												.then(argument("origin", StringArgumentType.string())
														.executes(Commands::bootstrapInstallConfiguredEndpoint)
														.then(literal("name")
																.then(argument("server-name", StringArgumentType.greedyString())
																		.executes(Commands::bootstrapInstallConfiguredEndpointNamed)
																)
														)
														.then(literal("endpoint")
																.then(argument("endpoint", StringArgumentType.string())
																		.then(argument("connection-mode", StringArgumentType.word())
																				.executes(Commands::bootstrapInstallExplicitEndpoint)
																				.then(literal("name")
																						.then(argument("server-name", StringArgumentType.greedyString())
																								.executes(Commands::bootstrapInstallExplicitEndpointNamed)
																						)
																				)
																		)
																)
														)
												)
										)
								)
						)
					.then(literal("config")
							.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
							.then(literal("reload")
									.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
									.executes(Commands::reload)
							)
					)
					.then(literal("groups")
							.requires((source) -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3))))
							.executes(Commands::modpackGroups)
							.then(literal("import")
									.executes(Commands::modpackGroupsImportAll)
									.then(argument("folder", StringArgumentType.word())
											.executes(Commands::modpackGroupsImportOne)
									)
							)
							.then(argument("group-id", StringArgumentType.word())
									.executes(Commands::modpackGroupDetail)
							)
					)
		);

		dispatcher.register(
				literal("amp")
						.executes(Commands::about)
						.redirect(automodpackNode)
		);
	}

	private static int fingerprint(CommandContext<CommandSourceStack> context) {
		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint != null) {
			send(context, "Certificate fingerprint", ChatFormatting.WHITE, copyable(fingerprint), ChatFormatting.YELLOW, false);
		} else {
			send(context, "Certificate fingerprint is not available. Make sure the server is running with TLS enabled.", ChatFormatting.RED, false);
		}

		return Command.SINGLE_SUCCESS;
	}

	private static int fingerprintDnsUsage(CommandContext<CommandSourceStack> context) {
		send(context, "Usage: /automodpack host fingerprint dns <minecraft-hostname>", ChatFormatting.RED, false);
		return Command.SINGLE_SUCCESS;
	}

	private static int fingerprintDnsRecord(CommandContext<CommandSourceStack> context) {
		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint == null) {
			send(context, "Certificate fingerprint is not available. Make sure the server is running with TLS enabled.", ChatFormatting.RED, false);
			return Command.SINGLE_SUCCESS;
		}

		final String record;
		try {
			record = DnsPinResolver.formatRecord(
					StringArgumentType.getString(context, "minecraft-hostname"), fingerprint);
		} catch (IllegalArgumentException e) {
			send(context, e.getMessage(), ChatFormatting.RED, false);
			return Command.SINGLE_SUCCESS;
		}

		send(context, "Publish this record in the DNSSEC-signed zone for the Minecraft hostname players use.", ChatFormatting.WHITE, copyable(record),
				ChatFormatting.YELLOW, false);

		return Command.SINGLE_SUCCESS;
	}

	private static int inviteUsage(CommandContext<CommandSourceStack> context) {
		send(context, "Usage: /automodpack invite <minecraft-address>", ChatFormatting.RED, false);
		return Command.SINGLE_SUCCESS;
	}

	private static int inviteAddress(CommandContext<CommandSourceStack> context) {
		final InetSocketAddress origin;
		try {
			origin = AddressHelpers.parseOrigin(StringArgumentType.getString(context, "minecraft-address"));
		} catch (IllegalArgumentException e) {
			send(context, e.getMessage(), ChatFormatting.RED, false);
			return 0;
		}

		String address = AddressHelpers.formatAddress(origin);
		if (ServerConfigStore.current().disableInternalTLS) {
			send(context, "Join address", ChatFormatting.WHITE, copyable(address), ChatFormatting.YELLOW, false);
			send(context, "disable-internal-tls is enabled, so the built-in host has no AutoModpack certificate fingerprint to pin. When a reverse proxy or tunnel terminates TLS, clients verify against that front-end's certificate.", ChatFormatting.GRAY, false);
			return Command.SINGLE_SUCCESS;
		}

		if (Hosting.server().endpointOwner() == NettyServer.EndpointOwner.EXTERNAL) {
			send(context, "Join address", ChatFormatting.WHITE, copyable(address), ChatFormatting.YELLOW, false);
			send(context, "The advertised endpoint is served externally, so clients verify against that front-end's TLS certificate instead of this host's.", ChatFormatting.GRAY, false);
			return Command.SINGLE_SUCCESS;
		}

		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint == null) {
			send(context, "The certificate fingerprint is unavailable. Start the host with /automodpack host start first.", ChatFormatting.RED, false);
			return Command.SINGLE_SUCCESS;
		}

		send(context, "Pinned AutoModpack join address", ChatFormatting.WHITE, copyable(ServerAddressPin.format(address, fingerprint)), ChatFormatting.GREEN, false);
		send(context, "Plain Minecraft address (vanilla and older clients)", ChatFormatting.WHITE, copyable(address), ChatFormatting.YELLOW, false);
		send(context, "One-file setup for AutoModpack clients: /automodpack host bootstrap install " + commandArgument(address), ChatFormatting.GRAY, false);
		return Command.SINGLE_SUCCESS;
	}

	private static String commandArgument(String value) {
		for (int i = 0; i < value.length(); i++)
			if (!StringReader.isAllowedInUnquotedString(value.charAt(i))) return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
		return value;
	}

	private static int bootstrapPin(CommandContext<CommandSourceStack> context) {
		return exportBootstrapPin(context, null);
	}

	private static int bootstrapPinNamed(CommandContext<CommandSourceStack> context) {
		return exportBootstrapPin(context, StringArgumentType.getString(context, "server-name"));
	}

	private static int exportBootstrapPin(CommandContext<CommandSourceStack> context, String serverName) {
		try {
			InetSocketAddress origin = AddressHelpers.parseOrigin(StringArgumentType.getString(context, "origin"));
			return writeBootstrap(context, BootstrapConfig.pin(origin, requireBootstrapFingerprint(), serverName), false);
		} catch (IllegalArgumentException e) {
			send(context, e.getMessage(), ChatFormatting.RED, false);
			return 0;
		}
	}

	private static int bootstrapInstallConfiguredEndpoint(CommandContext<CommandSourceStack> context) {
		return exportBootstrapInstall(context, null, null, null);
	}

	private static int bootstrapInstallConfiguredEndpointNamed(CommandContext<CommandSourceStack> context) {
		return exportBootstrapInstall(context, null, null, StringArgumentType.getString(context, "server-name"));
	}

	private static int bootstrapInstallExplicitEndpoint(CommandContext<CommandSourceStack> context) {
		return exportBootstrapInstall(context, StringArgumentType.getString(context, "endpoint"), StringArgumentType.getString(context, "connection-mode"), null);
	}

	private static int bootstrapInstallExplicitEndpointNamed(CommandContext<CommandSourceStack> context) {
		return exportBootstrapInstall(context, StringArgumentType.getString(context, "endpoint"), StringArgumentType.getString(context, "connection-mode"),
				StringArgumentType.getString(context, "server-name"));
	}

	private static int exportBootstrapInstall(CommandContext<CommandSourceStack> context, String endpoint, String connectionMode, String serverName) {
		try {
			InetSocketAddress origin = AddressHelpers.parseOrigin(StringArgumentType.getString(context, "origin"));
			ModpackConnectionMode mode = connectionMode == null ? ServerConfigStore.current().connectionMode : parseConnectionMode(connectionMode);
			InetSocketAddress resolvedEndpoint = BootstrapConfig.resolveEndpoint(origin, ServerConfigStore.current(), endpoint, mode);
			return writeBootstrap(context, BootstrapConfig.install(origin, requireBootstrapFingerprint(), requirePublishedModpackId(), resolvedEndpoint, mode, requireProvisioningSecret(), serverName), true);
		} catch (IllegalArgumentException e) {
			send(context, e.getMessage(), ChatFormatting.RED, false);
			return 0;
		}
	}

	private static String requireBootstrapFingerprint() {
		if (ServerConfigStore.current().disableInternalTLS) throw new IllegalArgumentException("Bootstrap export requires AutoModpack TLS to be enabled");
		String fingerprint = Hosting.server().getCertificateFingerprint();
		if (fingerprint == null) {
			// An externally served endpoint terminates TLS in front of this process, so the certificate clients
			// actually see belongs to that proxy - pinning this host's own pair would be a receipt for the wrong document.
			if (Hosting.server().endpointOwner() == NettyServer.EndpointOwner.EXTERNAL)
				throw new IllegalArgumentException("The advertised endpoint is served externally, so its certificate belongs to whatever terminates TLS in front of it; export that proxy's fingerprint instead of this host's");
			throw new IllegalArgumentException("Certificate fingerprint is unavailable; start the AutoModpack host with TLS enabled first");
		}
		return fingerprint;
	}

	private static String requireProvisioningSecret() {
		return ProvisioningSecretStore.ensure();
	}

	private static String requirePublishedModpackId() {
		try {
			PackDocument current = Hosting.role().currentDocument().orElseThrow(() -> new IllegalArgumentException("No published modpack is available; generate the modpack first"));
			return ModpackId.requireValid(current.manifest().modpackId());
		} catch (IOException e) {
			throw new IllegalArgumentException("The published modpack is invalid; check the server logs", e);
		}
	}

	private static int writeBootstrap(CommandContext<CommandSourceStack> context, ConnectionJsons.KnownHostsBootstrapFields fields, boolean install) {
		Path bootstrapPath = GameDirectory.current().resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE).normalize();
		try {
			ConfigTools.writeAtomic(bootstrapPath, fields);
		} catch (IOException e) {
			LOGGER.error("Failed to export bootstrap file", e);
			send(context, "Failed to write bootstrap file: " + e.getMessage(), ChatFormatting.RED, false);
			return 0;
		}

		String absolutePath = bootstrapPath.toAbsolutePath().normalize().toString();
		send(context, "Bootstrap file exported", ChatFormatting.GREEN, copyable(absolutePath), ChatFormatting.YELLOW, false);
		send(context, "Copy it to clients as", ChatFormatting.WHITE, copyable("automodpack/automodpack-bootstrap.json"), ChatFormatting.YELLOW, false);
		if (fields.serverName != null && !fields.serverName.isBlank())
			send(context, "Clients will also get '" + fields.serverName + "' added to their server list", ChatFormatting.GRAY, false);
		send(context, "The exported file is not imported on this instance. Clients must already have AutoModpack installed.", ChatFormatting.GRAY, false);
		if (install) send(context, "The file includes a provisioning secret. Treat it as a credential.", ChatFormatting.YELLOW, false);
		return Command.SINGLE_SUCCESS;
	}

	private static MutableComponent copyable(String value) {
		return copyable(value, value);
	}

	/** Shows {@code display}, click-copies {@code value}. */
	private static MutableComponent copyable(String display, String value) {
		return VersionedText.literal(display).withStyle(style -> style
				/*? if >=1.21.5 {*/
				.withHoverEvent(new HoverEvent.ShowText(VersionedText.translatable("chat.copy.click")))
				.withClickEvent(new ClickEvent.CopyToClipboard(value)));
				/*?} else {*/
				/*.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, VersionedText.translatable("chat.copy.click")))
				.withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, value)));
		*//*?}*/
	}

	private static ModpackConnectionMode parseConnectionMode(String value) {
		try {
			return ModpackConnectionMode.valueOf(value.toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			StringBuilder modes = new StringBuilder();
			for (ModpackConnectionMode mode : ModpackConnectionMode.values()) {
				if (modes.length() > 0) modes.append(", ");
				modes.append(mode.name());
			}
			throw new IllegalArgumentException("Unknown connection mode '" + value + "'; valid values: " + modes);
		}
	}

	// Instants carry no clock fields, so the formatters need the zone to resolve them through; server-local matches the console's own clock.
	private static final DateTimeFormatter ACTIVITY_CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());
	private static final DateTimeFormatter ACTIVITY_PRECISE_CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault());
	private static final int ACTIVITY_SHOWN_ENTRIES = 5;

	private static int activity(CommandContext<CommandSourceStack> context) {
		runAsync(context, "Activity collection", () -> {
			try {
				send(context, activityMessage(Hosting.server().activitySnapshot()), false);
			} catch (Exception e) {
				LOGGER.error("Failed to collect modpack activity", e);
				send(context, "Failed to collect modpack activity: " + e.getMessage(), ChatFormatting.RED, false);
			}
		});
		return Command.SINGLE_SUCCESS;
	}

	private static MutableComponent activityMessage(ActivityTracker.Snapshot snapshot) {
		String summary = "Activity since " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.startedMillis())) + ": " + snapshot.totalRequests() + " requests · " + ByteFormat.formatSize(snapshot.totalBytes()) + " from " + snapshot.players().size() + " players";
		if (snapshot.writeThroughput() > 0) summary += " · " + ByteFormat.formatSpeed(snapshot.writeThroughput()) + " out";
		summary += " · 401s: " + snapshot.unauthorized() + (snapshot.lastUnauthorizedMillis() == 0 ? "" : " (last " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.lastUnauthorizedMillis())) + ")");
		summary += " · unchanged checks: " + snapshot.unchangedChecks();
		MutableComponent message = VersionedText.literal(summary).withStyle(ChatFormatting.YELLOW);
		List<String> playerLines = new ArrayList<>();
		for (ActivityTracker.PlayerStats player : snapshot.players())
			playerLines.add(player.name() + ": " + player.requests() + " requests · " + ByteFormat.formatSize(player.bytes()) + " · last " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(player.lastMillis())));
		if (!playerLines.isEmpty()) hover(message, String.join("\n", playerLines));
		if (!snapshot.recent().isEmpty()) {
			message.append(VersionedText.literal("\nLast: ").withStyle(ChatFormatting.YELLOW));
			for (int i = 0; i < Math.min(ACTIVITY_SHOWN_ENTRIES, snapshot.recent().size()); i++) {
				if (i > 0) message.append(VersionedText.literal(" · ").withStyle(ChatFormatting.WHITE));
				message.append(activityEntry(snapshot.recent().get(i), false));
			}
		}
		if (!snapshot.inFlight().isEmpty()) {
			message.append(VersionedText.literal("\nIn flight (" + snapshot.inFlight().size() + "): ").withStyle(ChatFormatting.YELLOW));
			for (int i = 0; i < Math.min(ACTIVITY_SHOWN_ENTRIES, snapshot.inFlight().size()); i++) {
				if (i > 0) message.append(VersionedText.literal(" · ").withStyle(ChatFormatting.WHITE));
				message.append(activityEntry(snapshot.inFlight().get(i), true));
			}
		}
		return message;
	}

	private static MutableComponent activityEntry(ActivityTracker.Entry entry, boolean inFlight) {
		long endMillis = inFlight ? System.currentTimeMillis() : entry.endMillis();
		long seconds = (endMillis - entry.startMillis()) / 1000;
		List<String> hover = new ArrayList<>();
		hover.add("started " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(entry.startMillis())));
		hover.add(entry.displayName());
		if (entry.routeKey() != null && entry.routeKey().length() == 40) hover.add("sha1 " + entry.routeKey());
		hover.add("address " + entry.address());
		String size = ByteFormat.formatSize(entry.bytes());
		String visible = ACTIVITY_CLOCK.format(Instant.ofEpochMilli(entry.startMillis())) + " " + (entry.actor() != null ? entry.actor() : entry.address()) + " " + ByteFormat.formatETA(seconds) + " " + size + " " + condensedName(entry);
		if (inFlight) {
			hover.add("in flight");
		} else {
			hover.add("finished " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(entry.endMillis())));
			visible += entry.status() == ActivityTracker.STATUS_DROPPED ? " (cut)" : " (" + entry.status() + ")";
		}
		return hover(VersionedText.literal(visible), String.join("\n", hover));
	}

	/** Shows {@code component}, hover-shows the multi-line {@code text}. */
	private static MutableComponent hover(MutableComponent component, String text) {
		return component.withStyle(style -> style
				/*? if >=1.21.5 {*/
				.withHoverEvent(new HoverEvent.ShowText(VersionedText.literal(text))));
				/*?} else {*/
				/*.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, VersionedText.literal(text))));
				*//*?}*/
	}

	private static String condensedName(ActivityTracker.Entry entry) {
		String name = entry.displayName();
		int slash = name.lastIndexOf('/');
		return slash < 0 ? name : name.substring(slash + 1);
	}

	private static int reload(CommandContext<CommandSourceStack> context) {
		runAsync(context, "Config reload", () -> {
			var reloaded = ConfigUtils.reloadServerConfig();
			if (reloaded.isEmpty()) {
				send(context, "Error while reloading config file!", ChatFormatting.RED, true);
				return;
			}
			send(context, "AutoModpack server config reloaded!", ChatFormatting.GREEN, true);
			if (reloaded.get().connectionSettingsChanged())
				send(context, "Connection settings changed. Run /automodpack host restart to apply them.", ChatFormatting.YELLOW, false);
		});

		return Command.SINGLE_SUCCESS;
	}

	private static int startModpackHost(CommandContext<CommandSourceStack> context) {
		if (refusedHostStart(context)) return 0;
		runAsync(context, "Host start", () -> {
			// Re-reading the host role opens files, so it runs here rather than on the server thread.
			Common.syncClientHostRole();
			if (refusedHostStart(context)) return;
			if (Hosting.server().isRunning()) {
				send(context, "Modpack hosting is already running!", ChatFormatting.RED, false);
				return;
			}

			send(context, "Starting modpack hosting...", ChatFormatting.YELLOW, true);
			Hosting.server().start();
			reportHostStart(context, "started");
		});

		return Command.SINGLE_SUCCESS;
	}

	private static int stopModpackHost(CommandContext<CommandSourceStack> context) {
		runAsync(context, "Host stop", () -> {
			boolean wasRunning = Hosting.server().isRunning();
			if (wasRunning) send(context, "Stopping modpack hosting...", ChatFormatting.RED, true);
			if (!Hosting.server().stop()) {
				send(context, "Couldn't stop server!", ChatFormatting.RED, true);
			} else if (wasRunning) {
				send(context, "Modpack hosting stopped!", ChatFormatting.RED, true);
			} else {
				send(context, "Modpack hosting is not running!", ChatFormatting.RED, false);
			}
		});

		return Command.SINGLE_SUCCESS;
	}

	private static int restartModpackHost(CommandContext<CommandSourceStack> context) {
		if (refusedHostStart(context)) return 0;
		runAsync(context, "Host restart", () -> {
			Common.syncClientHostRole();
			if (refusedHostStart(context)) return;
			send(context, "Restarting modpack hosting...", ChatFormatting.YELLOW, true);
			if (!Hosting.server().stop()) {
				send(context, "Couldn't restart server!", ChatFormatting.RED, true);
				return;
			}

			Hosting.server().start();
			reportHostStart(context, "restarted");
		});

		return Command.SINGLE_SUCCESS;
	}

	/** A host start with nothing bound would serve an empty map, so the role's absence answers instead. */
	private static boolean refusedHostStart(CommandContext<CommandSourceStack> context) {
		var role = Hosting.roleOrNull();
		var absence = role == null ? null : role.absence();
		if (role != null && absence == null) return false;
		send(context, "FAILED: " + (absence == null ? "The modpack host is not running" : absence.detail()), ChatFormatting.RED, false);
		return true;
	}

	private static void reportHostStart(CommandContext<CommandSourceStack> context, String action) {
		if (Hosting.server().isRunning()) {
			if (ServerConfigStore.current().connectionMode == ModpackConnectionMode.HTTP)
				send(context, "Modpack hosting " + action + "!", ChatFormatting.GREEN, "HTTP contract over HTTPS on port " + ServerConfigStore.current().bindPort, ChatFormatting.WHITE, true);
			else send(context, "Modpack hosting " + action + "!", ChatFormatting.GREEN, true);
		} else if (!ServerConfigStore.current().modpackHost) {
			send(context, "Built-in modpack hosting is disabled by modpackHost.", ChatFormatting.YELLOW, false);
		} else if (ServerConfigStore.current().connectionMode == ModpackConnectionMode.HTTP && ServerConfigStore.current().bindPort == -1) {
			send(context, "HTTP with bindPort -1 is only advertised; the URL contract must be served externally over HTTPS.", ChatFormatting.YELLOW, false);
		} else {
			send(context, "Couldn't start server!", ChatFormatting.RED, true);
		}
	}

	private static int modpackHostAbout(CommandContext<CommandSourceStack> context) {
		ChatFormatting statusColor = Hosting.server().isRunning() ? ChatFormatting.GREEN : ChatFormatting.RED;
		String status = Hosting.server().isRunning() ? "running" : "not running";
		send(context, "Modpack hosting status", ChatFormatting.GREEN, status, statusColor, false);
		return Command.SINGLE_SUCCESS;
	}

	private static int about(CommandContext<CommandSourceStack> context) {
		send(context, "AutoModpack", ChatFormatting.GREEN, Environment.current().modVersion(), ChatFormatting.WHITE, false);
		send(context, "/automodpack generate [notes <text...>]", ChatFormatting.YELLOW, false);
		send(context, "/automodpack generate preview [notes <text...>]", ChatFormatting.YELLOW, false);
		send(context, "/automodpack generate if-content <content-token> [notes <text...>]", ChatFormatting.YELLOW, false);
		send(context, "/automodpack generate revert <seq> confirm [notes <text...>]", ChatFormatting.YELLOW, false);
		send(context, "/automodpack generate replace-notes [text...]", ChatFormatting.YELLOW, false);
		send(context, "/automodpack generate history/storage [collect confirm]/export-http [--all] <dir>", ChatFormatting.YELLOW, false);
		send(context, "/automodpack host start/stop/restart/activity/fingerprint/bootstrap", ChatFormatting.YELLOW, false);
		send(context, "/automodpack invite <minecraft-address>", ChatFormatting.YELLOW, false);
		send(context, "/automodpack config reload", ChatFormatting.YELLOW, false);
		send(context, "/automodpack groups [group-id]", ChatFormatting.YELLOW, false);
		return Command.SINGLE_SUCCESS;
	}

	private static int generateModpack(CommandContext<CommandSourceStack> context) {
		return runGeneration(context, false, false);
	}

	private static int previewModpack(CommandContext<CommandSourceStack> context) {
		return runGeneration(context, true, false);
	}

	private static int guardedGenerateModpack(CommandContext<CommandSourceStack> context) {
		return runGeneration(context, false, true);
	}

	private static int runGeneration(CommandContext<CommandSourceStack> context, boolean preview, boolean guarded) {
		if (refusedGeneration(context)) return 0;
		String notes = optionalArgument(context, "notes");
		String expectedToken = guarded ? StringArgumentType.getString(context, "content-token") : null;
		runAsync(context, preview ? "Modpack preview" : "Modpack generation", () -> {
			send(context, preview ? "Preparing modpack preview..." : "Generating modpack...", ChatFormatting.YELLOW, !preview);
			long start = System.currentTimeMillis();
			if (preview) reportPreview(context, start, Hosting.executor().preview(notes));
			else reportPublication(context, start, guarded ? Hosting.executor().publishIfContent(expectedToken, notes) : Hosting.executor().publish(notes));
		});
		return Command.SINGLE_SUCCESS;
	}

	/** Generation commands act on this world's own generation, which a session hosting something else must not touch. */
	private static boolean refusedGeneration(CommandContext<CommandSourceStack> context) {
		Optional<String> refusal = Hosting.roleOrNull() == null ? Optional.of("The modpack host is not running") : Hosting.role().generationRefusal();
		refusal.ifPresent(reason -> send(context, "FAILED: " + reason, ChatFormatting.RED, false));
		return refusal.isPresent();
	}

	/** A preview answers what the scan found, so an unpublishable candidate previews truthfully and says next to itself that publishing it is refused. */
	private static void reportPreview(CommandContext<CommandSourceStack> context, long start, ModpackExecutor.PreviewResult result) {
		if (result instanceof ModpackExecutor.PreviewReady ready) {
			headline(context, "PREVIEW READY", start, ready.state().contentToken(), ChatFormatting.GREEN, false);
			reportGenerationDetails(context, ready.state(), true, false);
			ready.absence().ifPresent(absence -> send(context, "PUBLISHING THIS WOULD BE REFUSED: " + absence.detail(), ChatFormatting.YELLOW, false));
			if (ready.state().parent().isEmpty()) send(context, "Guarded publication is unavailable until an unguarded root publication exists", ChatFormatting.YELLOW, false);
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			send(context, "PREVIEW FAILED: " + rejected.detail(), ChatFormatting.RED, false);
		}
	}

	private static void reportPublication(CommandContext<CommandSourceStack> context, long start, ModpackExecutor.PublishResult result) {
		if (result instanceof ModpackExecutor.Published published) {
			headline(context, "PUBLISHED", start, published.state().contentToken(), ChatFormatting.GREEN, true);
			reportGenerationDetails(context, published.state(), false, true);
			published.warnings().forEach(warning -> send(context, "WARNING: " + warning, ChatFormatting.YELLOW, true));
			reportHostingFailure(context, published.hostingFailure());
		} else if (result instanceof ModpackExecutor.NoChanges noChanges) {
			headline(context, "NO_CHANGES", start, noChanges.state().contentToken(), ChatFormatting.YELLOW, true);
			reportGenerationDetails(context, noChanges.state(), false, true);
			noChanges.warnings().forEach(warning -> send(context, "WARNING: " + warning, ChatFormatting.YELLOW, true));
			reportHostingFailure(context, noChanges.hostingFailure());
		} else if (result instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) {
			send(context, "FAILED: " + nothing.absence().detail(), ChatFormatting.RED, true);
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			send(context, "FAILED: " + rejected.detail(), ChatFormatting.RED, true);
		}
	}

	/** The generation is committed, but the live host may still serve the previous view; only an explicit restart rebinds it. */
	private static void reportHostingFailure(CommandContext<CommandSourceStack> context, Optional<Throwable> failure) {
		failure.ifPresent(cause -> send(context, "HOSTING SWAP FAILED: " + Throwables.detail(cause)
				+ ". The generation is committed; run /automodpack host restart to rebind hosting.",
				ChatFormatting.RED, true));
	}

	/** The one-line outcome of a generation: status, elapsed time and the short content token that click-copies the full one. */
	private static void headline(CommandContext<CommandSourceStack> context, String status, long start, String contentToken, ChatFormatting statusColor, boolean broadcast) {
		send(context, status + elapsed(start), statusColor, VersionedText.literal("content token ").append(copyable(shortToken(contentToken), contentToken)),
				ChatFormatting.WHITE, broadcast);
	}

	private static int previewRevertGeneration(CommandContext<CommandSourceStack> context) {
		if (refusedGeneration(context)) return 0;
		long targetSeq = parseSeq(context);
		if (targetSeq < 1) return 0;
		if (!resolveAndReportRevertTarget(context, targetSeq)) return 0;
		send(context, "Confirmation required: /automodpack generate revert " + targetSeq + " confirm", ChatFormatting.YELLOW, false);
		return Command.SINGLE_SUCCESS;
	}

	private static int revertGeneration(CommandContext<CommandSourceStack> context) {
		if (refusedGeneration(context)) return 0;
		long targetSeq = parseSeq(context);
		if (targetSeq < 1) return 0;
		String notes = optionalArgument(context, "notes");
		if (!resolveAndReportRevertTarget(context, targetSeq)) return 0;
		runAsync(context, "Modpack revert", () -> {
			long start = System.currentTimeMillis();
			send(context, "Reverting the modpack to #" + targetSeq + "...", ChatFormatting.YELLOW, true);
			ModpackExecutor.RevertResult result = Hosting.executor().revert(targetSeq, notes);
			if (result instanceof ModpackExecutor.Reverted reverted) {
				send(context, "REVERTED to #" + reverted.targetSeq() + elapsed(start), ChatFormatting.GREEN,
						VersionedText.literal("content token ").append(copyable(shortToken(reverted.current().contentToken()), reverted.current().contentToken())),
						ChatFormatting.WHITE, true);
				reverted.warnings().forEach(warning -> send(context, "WARNING: " + warning, ChatFormatting.YELLOW, true));
				reportHostingFailure(context, reverted.hostingFailure());
			} else if (result instanceof ModpackExecutor.Rejected rejected) {
				send(context, "FAILED: " + rejected.detail(), ChatFormatting.RED, true);
			}
		});
		return Command.SINGLE_SUCCESS;
	}

	/** The journal sequence argument; feedback for a malformed value is sent here and 0 is returned. */
	private static long parseSeq(CommandContext<CommandSourceStack> context) {
		String argument = StringArgumentType.getString(context, "seq");
		try {
			return Long.parseLong(argument);
		} catch (NumberFormatException e) {
			send(context, "Invalid journal sequence: " + argument, ChatFormatting.RED, true);
			return -1;
		}
	}

	/** The shared resolve-and-report prologue of the revert handlers; feedback is sent and false returned when the target is missing or the journal unreadable. */
	private static boolean resolveAndReportRevertTarget(CommandContext<CommandSourceStack> context, long targetSeq) {
		try {
			reportRevertTarget(context, Hosting.executor().revertPreview(targetSeq));
			return true;
		} catch (IOException e) {
			send(context, "FAILED: could not read the modpack journal: " + e.getMessage(), ChatFormatting.RED, true);
			return false;
		} catch (IllegalArgumentException e) {
			send(context, "FAILED: " + e.getMessage(), ChatFormatting.RED, true);
			return false;
		}
	}

	/** The preview the operator confirms: the target entry and the exact diff the confirmed revert publishes. */
	private static void reportRevertTarget(CommandContext<CommandSourceStack> context, GenerationStore.RevertPreview preview) {
		JournalEntry target = preview.target();
		send(context, "Revert target", ChatFormatting.YELLOW, "#" + target.seq() + " " + target.createdAt(), ChatFormatting.WHITE, true);
		send(context, "Target content", ChatFormatting.WHITE, copyable(target.contentToken()), ChatFormatting.YELLOW, false);
		if (!target.notes().isBlank()) send(context, "Target patch notes: " + firstLine(target.notes()), ChatFormatting.GRAY, false);
		JournalEntry.Summary changes = preview.summary();
		send(context, "Changes from current: +" + changes.added() + " added, " + changes.changed() + " changed, " + changes.removed() + " removed", ChatFormatting.YELLOW, false);
	}

	private static int exportHttpTree(CommandContext<CommandSourceStack> context) {
		return exportHttpTree(context, false);
	}

	private static int exportHttpTreeAll(CommandContext<CommandSourceStack> context) {
		return exportHttpTree(context, true);
	}

	private static int exportHttpTree(CommandContext<CommandSourceStack> context, boolean includeAll) {
		if (refusedGeneration(context)) return 0;
		String directory = StringArgumentType.getString(context, "directory");
		runAsync(context, "HTTP export", () -> {
			send(context, "Exporting the HTTP contract tree...", ChatFormatting.YELLOW, true);
			try {
				HttpExporter.Result result = Hosting.executor().exportHttp(Path.of(directory), includeAll);
				if (result instanceof HttpExporter.Result.Exported exported) {
					send(context, exported.receipt(directory), ChatFormatting.GREEN, true);
				} else if (result instanceof HttpExporter.Result.Refused refused) {
					send(context, "FAILED: " + refused.refusal().detail(), ChatFormatting.RED, true);
				}
			} catch (IOException e) {
				send(context, "FAILED: could not export the HTTP contract tree: " + e.getMessage(), ChatFormatting.RED, true);
			}
		});
		return Command.SINGLE_SUCCESS;
	}

	private static int replaceNotes(CommandContext<CommandSourceStack> context) {
		if (refusedGeneration(context)) return 0;
		String notes = optionalArgument(context, "notes");
		runAsync(context, "Patch notes replacement", () -> {
			send(context, "Replacing patch notes...", ChatFormatting.YELLOW, true);
			long start = System.currentTimeMillis();
			ModpackExecutor.ReplaceNotesResult result = Hosting.executor().replaceNotes(notes);
			if (result instanceof ModpackExecutor.NotesReplaced replaced) {
				send(context, "NOTES REPLACED on #" + replaced.entry().seq() + elapsed(start), ChatFormatting.GREEN, true);
				send(context, "Patch notes: " + firstLine(replaced.entry().notes()), ChatFormatting.GRAY, false);
				replaced.warnings().forEach(warning -> send(context, "WARNING: " + warning, ChatFormatting.YELLOW, true));
				reportHostingFailure(context, replaced.hostingFailure());
			} else if (result instanceof ModpackExecutor.Rejected rejected) {
				send(context, "FAILED: " + rejected.detail(), ChatFormatting.RED, true);
			}
		});
		return Command.SINGLE_SUCCESS;
	}

	private static int generationHistory(CommandContext<CommandSourceStack> context) {
		try {
			List<JournalEntry> history = Hosting.executor().technicalHistory(HISTORY_TAIL_LIMIT);
			if (history.isEmpty()) {
				send(context, "No published modpack content.", ChatFormatting.YELLOW, false);
				return Command.SINGLE_SUCCESS;
			}
			for (JournalEntry entry : history) {
				send(context, "ENTRY " + entry.seq() + " " + entry.createdAt(), ChatFormatting.WHITE, false);
				send(context, "Content token", ChatFormatting.WHITE, copyable(shortToken(entry.contentToken())), ChatFormatting.YELLOW, false);
				JournalEntry.Summary summary = entry.summary();
				send(context, "Changes", ChatFormatting.WHITE, "+" + summary.added() + " ~" + summary.changed() + " -" + summary.removed(), ChatFormatting.YELLOW, false);
				if (entry.restoreOf() >= 0) send(context, "Restores", ChatFormatting.WHITE, "#" + entry.restoreOf(), ChatFormatting.YELLOW, false);
				if (!entry.notes().isBlank()) send(context, "Patch notes: " + firstLine(entry.notes()), ChatFormatting.GRAY, false);
			}
			return Command.SINGLE_SUCCESS;
		} catch (IOException e) {
			send(context, "Failed to read the modpack journal: " + e.getMessage(), ChatFormatting.RED, false);
			return 0;
		}
	}

	private static int modpackGroups(CommandContext<CommandSourceStack> context) {
		runAsync(context, "Group overview", () -> {
			try {
				Optional<PackDocument> published = Hosting.role().currentDocument();
				for (String line : GroupInspector.overview(ServerConfigStore.current().modpack, published.map(PackDocument::manifest).orElse(null),
						GameDirectory.current().resolve(StoragePaths.HOST_MODPACK_DIR)))
					send(context, line, ChatFormatting.WHITE, false);
			} catch (IOException e) {
				send(context, "Failed to read the published modpack: " + e.getMessage(), ChatFormatting.RED, true);
			}
		});
		return Command.SINGLE_SUCCESS;
	}

	private static int modpackGroupDetail(CommandContext<CommandSourceStack> context) {
		String groupId = StringArgumentType.getString(context, "group-id");
		runAsync(context, "Group detail", () -> {
			try {
				Optional<PackDocument> published = Hosting.role().currentDocument();
				Optional<List<String>> lines = GroupInspector.detail(ServerConfigStore.current().modpack, groupId, published.map(PackDocument::manifest).orElse(null),
						GameDirectory.current().resolve(StoragePaths.HOST_MODPACK_DIR));
				if (lines.isEmpty()) {
					send(context, "Unknown group id: " + groupId + ". Run /automodpack groups for the list.", ChatFormatting.RED, false);
					return;
				}
				for (String line : lines.get()) send(context, line, ChatFormatting.WHITE, false);
			} catch (IOException e) {
				send(context, "Failed to read the published modpack: " + e.getMessage(), ChatFormatting.RED, true);
			}
		});
		return Command.SINGLE_SUCCESS;
	}

	private static int modpackGroupsImportAll(CommandContext<CommandSourceStack> context) {
		return importGroups(context, null);
	}

	private static int modpackGroupsImportOne(CommandContext<CommandSourceStack> context) {
		return importGroups(context, StringArgumentType.getString(context, "folder"));
	}

	private static int importGroups(CommandContext<CommandSourceStack> context, String folder) {
		runAsync(context, "Import groups", () -> {
			try {
				GroupInspector.ImportResult result = GroupInspector.importFolders(StoragePaths.SERVER_CONFIG_FILE,
						GameDirectory.current().resolve(StoragePaths.HOST_MODPACK_DIR), ServerConfigStore.current().modpack, folder);
				if (!result.imported().isEmpty()) {
					ConfigUtils.reloadServerConfig();
					send(context, "Imported group(s) into server.toml: " + String.join(", ", result.imported()), ChatFormatting.GREEN, false);
					send(context, "Run /automodpack generate to publish the updated group list.", ChatFormatting.GRAY, false);
				}
				if (!result.skipped().isEmpty()) send(context, "Skipped: " + String.join(", ", result.skipped()), ChatFormatting.YELLOW, false);
				for (String warning : result.warnings()) send(context, warning, ChatFormatting.RED, false);
				if (result.imported().isEmpty() && result.skipped().isEmpty() && result.warnings().isEmpty())
					send(context, "No undeclared non-empty group folders found under host-modpack/.", ChatFormatting.YELLOW, false);
			} catch (Exception e) {
				send(context, "Failed to import group folders: " + e.getMessage(), ChatFormatting.RED, true);
			}
		});
		return Command.SINGLE_SUCCESS;
	}

	private static int generationStorage(CommandContext<CommandSourceStack> context) {
			try {
				GenerationStore.StorageReport report = Hosting.executor().storageReport();
				send(context, "Modpack storage", ChatFormatting.GREEN, false);
				send(context, "Journal", ChatFormatting.WHITE, report.journalEntries() + " entries, " + report.journalBytes() + " bytes", ChatFormatting.YELLOW, false);
				send(context, "Objects", ChatFormatting.WHITE, report.objectCount() + " files, " + report.objectBytes() + " bytes", ChatFormatting.YELLOW, false);
				return Command.SINGLE_SUCCESS;
			} catch (IOException e) {
				send(context, "Failed to measure modpack storage: " + e.getMessage(), ChatFormatting.RED, false);
				return 0;
			}
		}

		private static int generationStorageCollect(CommandContext<CommandSourceStack> context) {
			try {
				GenerationStore.CollectionSummary result = Hosting.executor().collectUnreachableObjects();
				send(context, "Modpack objects collected", ChatFormatting.GREEN, false);
				send(context, "Objects", ChatFormatting.WHITE, result.objectsBefore() + " -> " + (result.objectsBefore() - result.deletedObjects()), ChatFormatting.YELLOW, false);
				send(context, "Bytes", ChatFormatting.WHITE, result.bytesBefore() + " -> " + (result.bytesBefore() - result.deletedBytes()), ChatFormatting.YELLOW, false);
				send(context, "Deleted", ChatFormatting.WHITE, result.deletedObjects() + " objects, " + result.deletedBytes() + " bytes", ChatFormatting.YELLOW, false);
			} catch (IOException e) {
				send(context, "Failed to collect modpack objects: " + e.getMessage(), ChatFormatting.RED, false);
			}
			return Command.SINGLE_SUCCESS;
		}

		private static String optionalArgument(CommandContext<CommandSourceStack> context, String name) {
		try {
			return StringArgumentType.getString(context, name);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	private static String elapsed(long start) {
		long ms = System.currentTimeMillis() - start;
		return ms >= 1000 ? String.format(Locale.ROOT, " took %.1fs", ms / 1000.0) : " took " + ms + "ms";
	}

	/** Newest journal entries the operator-facing history command prints; the journal file itself is the authority beyond this window. */
	private static final int HISTORY_TAIL_LIMIT = 100;

	private static String shortToken(String contentToken) {
		return contentToken.substring(0, Math.min(contentToken.length(), 7));
	}

	private static String firstLine(String notes) {
		return notes.split("\\R", -1)[0];
	}

	/** The diff line always; the per-file and exclusion detail only on explicit inspection (preview), which stays sender-only. */
	private static void reportGenerationDetails(CommandContext<CommandSourceStack> context, ModpackExecutor.CandidateState state, boolean detail, boolean broadcast) {
		var diff = state.diff().summary();
		StringBuilder diffLine = new StringBuilder(String.format(Locale.ROOT, "Diff: +%d ~%d -%d", diff.addedFiles(), diff.modifiedFiles(), diff.removedFiles()));
		int exclusions = state.summary().exclusions();
		if (exclusions > 0) diffLine.append(String.format(Locale.ROOT, " (%d excluded)", exclusions));
		if (diff.metadataChanges() > 0) diffLine.append(String.format(Locale.ROOT, " (%d metadata)", diff.metadataChanges()));
		send(context, diffLine.toString(), ChatFormatting.WHITE, broadcast);
		if (!detail) return;
		for (String change : state.diff().humanReadableChanges()) send(context, "Change: " + change, ChatFormatting.GRAY, false);
		for (var exclusion : state.summary().excluded())
			send(context, String.format(Locale.ROOT, "Excluded: %s/%s - %s (%s)", exclusion.source().groupId(), exclusion.source().logicalPath(),
					exclusion.reason().name().toLowerCase(Locale.ROOT), exclusion.message()), ChatFormatting.GRAY, false);
		state.patchNotesSource().ifPresent(source -> send(context, "Patch notes: " + source.name().toLowerCase(Locale.ROOT), ChatFormatting.WHITE, false));
	}

	/** Runs command work off the server thread; an escaping exception would be relayed by Minecraft as a delayed server crash. */
	private static void runAsync(CommandContext<CommandSourceStack> context, String action, Runnable task) {
		Util.backgroundExecutor().execute(() -> {
			try {
				task.run();
			} catch (Exception e) {
				LOGGER.error("AutoModpack {} failed", action, e);
				send(context, action + " failed: " + Throwables.detail(e), ChatFormatting.RED, true);
			}
		});
	}

	private static void send(CommandContext<CommandSourceStack> context, MutableComponent message, boolean broadcast) {
		sendOnServerThread(context, () -> VersionedCommandSource.sendFeedback(context, message, broadcast));
	}

	private static void send(CommandContext<CommandSourceStack> context, String msg, ChatFormatting msgColor, boolean broadcast) {
		sendOnServerThread(context, () -> VersionedCommandSource.sendFeedback(context,
				VersionedText.literal(msg)
						.withStyle(msgColor),
				broadcast));
	}

	private static void send(CommandContext<CommandSourceStack> context, String msg, ChatFormatting msgColor, String appendMsg, ChatFormatting appendMsgColor, boolean broadcast) {
		sendOnServerThread(context, () -> VersionedCommandSource.sendFeedback(context,
				VersionedText.literal(msg)
						.withStyle(msgColor)
						.append(VersionedText.literal(" - ")
								.withStyle(ChatFormatting.WHITE))
						.append(VersionedText.literal(appendMsg)
								.withStyle(appendMsgColor)),
				broadcast));
	}

	private static void send(CommandContext<CommandSourceStack> context, String msg, ChatFormatting msgColor, MutableComponent appendMsg, ChatFormatting appendMsgColor, boolean broadcast) {
		sendOnServerThread(context, () -> VersionedCommandSource.sendFeedback(context,
				VersionedText.literal(msg)
						.withStyle(msgColor)
						.append(VersionedText.literal(" - ")
								.withStyle(ChatFormatting.WHITE))
						.append(appendMsg
								.withStyle(appendMsgColor)),
				broadcast));
	}

	/** Command feedback belongs on the server thread; broadcasting from a worker races the player list. */
	private static void sendOnServerThread(CommandContext<CommandSourceStack> context, Runnable feedback) {
		Runnable safeFeedback = () -> {
			try {
				feedback.run();
			} catch (Exception e) {
				LOGGER.error("Failed to send AutoModpack command feedback", e);
			}
		};
		var server = context.getSource().getServer();
		if (server.isSameThread()) {
			safeFeedback.run();
			return;
		}
		try {
			server.execute(safeFeedback);
		} catch (Exception e) {
			LOGGER.error("Failed to schedule AutoModpack command feedback", e);
		}
	}
}
