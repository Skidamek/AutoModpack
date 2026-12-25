package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.config.ConfigUtils;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.generation.GenerationPatchNotes;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The server's side of the Server screen. A client is never trusted: every request is bounded, and the player's right
 * to manage this server is asked again for every request and once more before its answer leaves.
 */
public final class ServerScreenHost {
	private static final Logger LOGGER = LogManager.getLogger(ServerScreenHost.class);

	/** The screen polls one request at a time next to one action; the rest is room for a player clicking fast. */
	private static final int MAX_IN_FLIGHT = 4;
	/** Tripwire for the download list: far more rows than a page shows, and only a few KB. */
	private static final int MAX_DOWNLOADS = 50;
	/** The history list shows three lines of each version's notes, so these keep far more than it can draw. */
	private static final int MAX_LISTED_NOTES = 1000;
	/** Tripwire for one version's notes: more pages than anyone reads in a game, and still a small part of a reply. */
	private static final int MAX_NOTES = 20000;
	/** The actions whose outcome the main page shows. */
	private static final Set<Action> SHOWS_STATE = EnumSet.of(
			Action.STATE, Action.PUBLISH, Action.REVERT, Action.NOTES, Action.CLEANUP, Action.START, Action.STOP,
			Action.RESTART, Action.SHARE);
	/** An absolute path of at least two parts; a command such as "/automodpack generate" has only one. */
	private static final Pattern ABSOLUTE_PATH = Pattern.compile(
			"(?<![\\w./:\\\\-])(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/)(?:[^\\s\\\\/:*?\"<>|']+[\\\\/])+([^\\s\\\\/:*?\"<>|']*)");

	/**
	 * One player with the screen. The questions are asked on the server thread, and once more on the worker right before
	 * it acts: a wait for the server thread there could deadlock with a tick that waits for the same workers.
	 */
	public interface Player {
		UUID id();

		/** Whether the player may run this server's host commands right now. */
		boolean mayManage();

		/** Whether this is the player's own singleplayer or LAN world. */
		boolean ownsWorld();

		/** The player's own command layer, so other operators and the log see what the screen did. */
		HostCommands commands();

		void onServerThread(Runnable task);

		void send(byte[] reply);
	}

	private final Path gameDirectory;
	private final Executor worker;
	private final SharingControl sharing;
	private final Map<UUID, Integer> inFlight = new ConcurrentHashMap<>();

	public ServerScreenHost(Path gameDirectory, Executor worker, SharingControl sharing) {
		this.gameDirectory = gameDirectory.toAbsolutePath().normalize();
		this.worker = worker;
		this.sharing = sharing;
	}

	/** Opens the screen for a player who may see it; false leaves the caller to answer in chat. Runs on the server thread. */
	public boolean open(Player player) {
		if (!player.mayManage()) return false;
		Request request = new Request();
		request.id = ServerScreenJsons.OPEN;
		request.action = Action.STATE;
		accept(player, request);
		return true;
	}

	/** One request as it arrived. Runs on the server thread and hands the work to the worker. */
	public void receive(Player player, byte[] payload) {
		Request request;
		try {
			if (payload.length > ServerScreenJsons.MAX_REQUEST_BYTES) throw new IllegalArgumentException("too large");
			request = ConfigTools.parse(new String(payload, StandardCharsets.UTF_8), Request.class);
			if (request == null || request.action == null || request.id == ServerScreenJsons.OPEN || request.seq < 0
					|| request.notes != null && request.notes.length() > ServerScreenJsons.MAX_NOTES) {
				throw new IllegalArgumentException("out of bounds");
			}
		} catch (RuntimeException e) {
			LOGGER.debug("Ignoring an unreadable Server screen request from {}", player.id(), e);
			return;
		}
		accept(player, request);
	}

	private void accept(Player player, Request request) {
		if (!player.mayManage() || request.action == Action.SHARE && !player.ownsWorld()) {
			send(player, answer(request, Result.DENIED, null));
			return;
		}
		if (inFlight.merge(player.id(), 1, Integer::sum) > MAX_IN_FLIGHT) {
			release(player);
			send(player, answer(request, Result.BUSY, null));
			return;
		}
		boolean owner = player.ownsWorld();
		HostCommands commands = player.commands();
		try {
			worker.execute(() -> {
				byte[] reply;
				try {
					// The rights may have gone while the request waited for this worker.
					reply = encode(
							player.mayManage() ? perform(request, commands, owner)
									: answer(request, Result.DENIED, null));
				} catch (Exception e) {
					LOGGER.error("AutoModpack Server screen {} failed", request.action, e);
					reply = encode(answer(request, Result.FAILED, Throwables.detail(e)));
				} finally {
					release(player);
				}
				byte[] encoded = reply;
				player.onServerThread(() -> {
					if (player.mayManage()) player.send(encoded);
					else send(player, answer(request, Result.DENIED, null));
				});
			});
		} catch (RuntimeException e) {
			release(player);
			throw e;
		}
	}

	private void release(Player player) {
		inFlight.computeIfPresent(player.id(), (id, count) -> count == 1 ? null : count - 1);
	}

	private void send(Player player, Reply reply) {
		player.send(encode(reply));
	}

	private Reply answer(Request request, Result result, String detail) {
		Reply reply = new Reply();
		reply.id = request.id;
		reply.result = result;
		reply.detail = detail == null ? null : withoutPaths(detail);
		return reply;
	}

	private Reply perform(Request request, HostCommands commands, boolean owner) throws IOException {
		HostCommands.Notice notice = request.notice == null ? HostCommands.Notice.ONLINE : request.notice;
		String notes = request.notes == null || request.notes.isBlank() ? null : request.notes;
		Reply reply = switch (request.action) {
			case STATE -> answer(request, Result.OK, null);
			case START -> hosted(request, commands.startHost());
			case STOP -> hosted(request, commands.stopHost());
			case RESTART -> hosted(request, commands.restartHost());
			case SHARE -> share(request);
			case RELOAD -> reload(request, commands);
			case GROUPS -> groups(request);
			case GROUP -> group(request);
			case PREVIEW, PUBLISH, REVERT, HISTORY, VERSION, NOTES, STORAGE, CLEANUP, IMPORT -> {
				Optional<String> refusal = HostCommands.generationRefusal();
				if (refusal.isPresent()) yield answer(request, Result.FAILED, refusal.get());
				yield switch (request.action) {
					case PREVIEW -> request.seq == 0 ? preview(request) : previewRevert(request);
					case PUBLISH -> publish(request, commands, notes, notice);
					case REVERT -> revert(request, commands, notes, notice);
					case HISTORY -> history(request);
					case NOTES -> notes(request, commands, notes);
					case STORAGE -> storage(request);
					case CLEANUP -> cleanup(request);
					case IMPORT -> importGroups(request, commands);
					default -> version(request);
				};
			}
		};
		if (SHOWS_STATE.contains(request.action)) reply.state = state(owner, request.range);
		return reply;
	}

	private Reply hosted(Request request, Optional<String> refusal) {
		return answer(request, refusal.isEmpty() ? Result.OK : Result.FAILED, refusal.orElse(null));
	}

	private Reply refused(Request request, String detail) {
		if (OperationLocks.BUSY.equals(detail)) return answer(request, Result.BUSY, null);
		if (ModpackExecutor.GUARD_MISMATCH.equals(detail)) return answer(request, Result.CHANGED, null);
		return answer(request, Result.FAILED, detail);
	}

	// ------------------------------------------------------------------ state

	private ServerScreenJsons.State state(boolean owner, ActivityTracker.Range range) throws IOException {
		ServerScreenJsons.State state = new ServerScreenJsons.State();
		HostRole role = Hosting.roleOrNull();
		NettyServer server = Hosting.serverOrNull();
		PackAbsence absence = role == null
				? new PackAbsence(PackAbsence.Kind.HOST_UNAVAILABLE, HostCommands.NOT_RUNNING)
				: role.absence();
		if (absence != null) {
			state.absence = absence.kind().name();
			state.absenceDetail = withoutPaths(absence.detail());
		}
		if (server != null) {
			state.running = server.isRunning();
			state.external = server.endpointOwner() == NettyServer.EndpointOwner.EXTERNAL;
			if (absence == null) state.fingerprint = server.signingKeys().existingFingerprint();
		}
		if (role != null) {
			Optional<PackDocument> document = role.currentDocument();
			if (document.isPresent()) {
				describe(state, document.get());
				// An installed pack was published elsewhere, by another clock.
				if (role.source() instanceof HostSource.Generated) {
					state.publishedMillis = document.get().createdAt().toEpochMilli();
				}
			}
			state.leftOut = role.leftOutGroups();
			state.busy = role.source() instanceof HostSource.Generated && Hosting.executor().isGenerating();
		}
		if (server != null) {
			describe(state, server.activitySnapshot(), range == null ? ActivityTracker.Range.HALF_HOUR : range);
		}
		if (owner) state.sharing = sharing.current().orElse(null);
		state.allowed = allowed(role, absence == null && !state.external, state.running);
		if (state.sharing != null) state.allowed.add(Action.SHARE);
		return state;
	}

	private static Set<Action> allowed(HostRole role, boolean hosts, boolean running) {
		Set<Action> allowed = EnumSet.noneOf(Action.class);
		if (role == null) return allowed;
		allowed.add(Action.RELOAD);
		if (role.generationRefusal().isEmpty()) {
			allowed.addAll(
					EnumSet.of(
							Action.PUBLISH, Action.HISTORY, Action.NOTES, Action.STORAGE, Action.IMPORT,
							Action.GROUPS));
		}
		if (role.absence() == null) allowed.add(Action.GROUPS);
		if (hosts) allowed.add(running ? Action.RESTART : Action.START);
		// A world's owner turns sharing off instead, which also lasts past this session.
		if (hosts && running && !role.integrated()) allowed.add(Action.STOP);
		return allowed;
	}

	private static void describe(ServerScreenJsons.State state, PackDocument document) {
		GroupManifest manifest = document.manifest();
		String name = manifest.modpackName();
		state.unnamed = name == null || name.isBlank();
		state.packName = state.unnamed ? manifest.modpackId() : name;
		state.createdAt = document.createdAt().toString();
		for (GroupManifest.Group group : manifest.groups().values()) {
			for (GroupManifest.GroupFile file : group.files().values()) {
				state.files++;
				state.bytes += file.size();
			}
		}
	}

	private static void describe(
			ServerScreenJsons.State state,
			ActivityTracker.Snapshot activity,
			ActivityTracker.Range range) {
		state.requests = activity.totalRequests();
		state.sentBytes = activity.totalBytes();
		state.refusedRequests = activity.unauthorized();
		state.now = activity.nowMillis();
		state.rangeMillis = range.millis();
		state.speeds = activity.speeds().get(range);
		state.speed = activity.speed();
		state.downloads = activity.players()
				.stream()
				.map(player -> download(player, state))
				.filter(download -> download.bytes > 0 || download.file != null || download.behind)
				.sorted(
						Comparator.comparing((ServerScreenJsons.Download download) -> download.file == null)
								.thenComparing(download -> !download.behind)
								.thenComparing(download -> -download.lastMillis))
				.limit(MAX_DOWNLOADS)
				.toList();
	}

	/** One player's downloads. An address says where a player lives, so it never leaves here. */
	private static ServerScreenJsons.Download download(
			ActivityTracker.PlayerStats player,
			ServerScreenJsons.State state) {
		ServerScreenJsons.Download download = new ServerScreenJsons.Download();
		download.player = player.name();
		download.bytes = player.bytes();
		download.lastMillis = player.lastMillis();
		String path = player.file();
		download.file = path == null ? null : path.substring(path.lastIndexOf('/') + 1);
		// A publish changes the head's signed hash, so a player who asked before it cannot skip asking for the new one.
		download.behind = player.checkedMillis() > 0 && player.checkedMillis() < state.publishedMillis;
		for (ActivityTracker.Transfer transfer : player.transfers()) {
			if (transfer.endMillis() < state.now - state.rangeMillis) continue;
			ServerScreenJsons.Transfer shown = new ServerScreenJsons.Transfer();
			shown.start = transfer.startMillis();
			shown.end = transfer.endMillis();
			shown.bytes = transfer.bytes();
			download.transfers.add(shown);
		}
		return download;
	}

	private Reply share(Request request) throws IOException {
		return answer(request, sharing.set(request.packId, request.share) ? Result.OK : Result.CHANGED, null);
	}

	// ------------------------------------------------------------------ publish

	private Reply preview(Request request) {
		ModpackExecutor.PreviewResult result = Hosting.executor().preview();
		if (!(result instanceof ModpackExecutor.PreviewReady ready)) {
			return refused(request, ((ModpackExecutor.Rejected) result).detail());
		}
		ModpackExecutor.CandidateState candidate = ready.state();
		ServerScreenJsons.Preview preview = previewOf(candidate.diff().changeSet());
		preview.guard = candidate.reviewGuard();
		preview.groupNames = new HashMap<>();
		candidate.parent().ifPresent(parent -> putGroupNames(preview.groupNames, parent.manifest()));
		ServerConfigStore.current().modpack.groups.forEach((id, group) -> {
			if (group.name != null && !group.name.isBlank()) preview.groupNames.put(id, group.name);
			else preview.groupNames.put(id, id);
		});
		preview.notesFromFile = candidate.patchNotesSource()
				.filter(GenerationPatchNotes.Source.FILE::equals)
				.isPresent();
		for (BootReport.Problem problem : candidate.boot().problems()) {
			ServerScreenJsons.Problem shown = new ServerScreenJsons.Problem();
			shown.headline = withoutPaths(problem.headline());
			shown.lines = problem.lines().stream().map(this::withoutPaths).toList();
			shown.byDefault = problem.byDefault();
			preview.problems.add(shown);
		}
		preview.refusal = ready.absence().map(PackAbsence::detail).map(this::withoutPaths).orElse(null);
		Reply reply = answer(request, Result.OK, null);
		reply.preview = preview;
		return reply;
	}

	private static void putGroupNames(Map<String, String> names, GroupManifest manifest) {
		for (String id : manifest.groups().keySet()) names.put(id, manifest.displayName(id));
	}

	private static ServerScreenJsons.Preview previewOf(ChangeSet changes) {
		ServerScreenJsons.Preview preview = new ServerScreenJsons.Preview();
		ChangeSet.Summary summary = changes.summary();
		preview.added = summary.addedFiles();
		preview.modified = summary.modifiedFiles();
		preview.removed = summary.removedFiles();
		preview.changes = Hosting.executor().withKnownPages(changes);
		return preview;
	}

	private Reply publish(Request request, HostCommands commands, String notes, HostCommands.Notice notice) {
		if (request.guard == null) return answer(request, Result.CHANGED, null);
		ModpackExecutor.PublishResult result = commands
				.publish(() -> Hosting.executor().publishReviewed(request.guard, notes), notice);
		if (result instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) {
			return answer(request, Result.FAILED, nothing.absence().detail());
		}
		if (result instanceof ModpackExecutor.Rejected rejected) return refused(request, rejected.detail());
		return committed(
				request, (ModpackExecutor.CommittedOutcome) result,
				result instanceof ModpackExecutor.NoChanges ? Result.NO_CHANGES : Result.OK);
	}

	private Reply committed(Request request, ModpackExecutor.CommittedOutcome outcome, Result result) {
		Throwable failure = outcome.hostingSwapFailure();
		return failure == null ? answer(request, result, null)
				: answer(request, Result.FAILED, Throwables.detail(failure));
	}

	// ------------------------------------------------------------------ history

	private Reply previewRevert(Request request) throws IOException {
		try {
			GenerationStore.RevertPreview target = Hosting.executor().revertPreview(request.seq);
			ServerScreenJsons.Preview preview = previewOf(PackWorkspace.journalChangeSet(target.changes()));
			preview.guard = currentToken();
			Reply reply = answer(request, Result.OK, null);
			reply.preview = preview;
			return reply;
		} catch (GenerationStore.MissingVersionFilesException | IllegalArgumentException e) {
			return answer(request, Result.FAILED, e.getMessage());
		}
	}

	private Reply revert(Request request, HostCommands commands, String notes, HostCommands.Notice notice) {
		if (request.guard == null) return answer(request, Result.CHANGED, null);
		ModpackExecutor.RevertResult result = commands.revertTo(request.seq, request.guard, notes, notice);
		if (result instanceof ModpackExecutor.Rejected rejected) return refused(request, rejected.detail());
		return committed(request, (ModpackExecutor.CommittedOutcome) result, Result.OK);
	}

	private static String currentToken() throws IOException {
		return Hosting.executor().currentDocument().map(PackDocument::contentToken).orElse(null);
	}

	private Reply history(Request request) throws IOException {
		List<JournalEntry> journal = Hosting.executor().technicalHistory(HostCommands.HISTORY_TAIL_LIMIT);
		Set<Long> restorable = Hosting.executor().restorableVersions();
		ServerScreenJsons.History history = new ServerScreenJsons.History();
		history.guard = currentToken();
		history.notesFromFile = Hosting.executor().hasNotesFile();
		history.currentSeq = journal.isEmpty() ? 0 : journal.get(journal.size() - 1).seq();
		for (JournalEntry version : journal) {
			ServerScreenJsons.Entry entry = new ServerScreenJsons.Entry();
			JournalEntry.Summary summary = version.summary();
			entry.seq = version.seq();
			entry.createdAt = version.createdAt().toString();
			entry.notes = cut(version.notes(), MAX_LISTED_NOTES);
			entry.added = summary.added();
			entry.changed = summary.changed();
			entry.removed = summary.removed();
			entry.restorable = version.seq() != history.currentSeq && restorable.contains(version.seq());
			history.entries.add(entry);
		}
		Reply reply = answer(request, Result.OK, null);
		reply.history = history;
		return reply;
	}

	private Reply version(Request request) throws IOException {
		ModpackExecutor executor = Hosting.executor();
		for (JournalEntry entry : executor.technicalHistory(HostCommands.HISTORY_TAIL_LIMIT)) {
			if (entry.seq() != request.seq) continue;
			ServerScreenJsons.Version version = new ServerScreenJsons.Version();
			version.notes = cut(entry.notes(), MAX_NOTES);
			version.changes = executor.withKnownPages(PackWorkspace.journalChangeSet(entry.changes()));
			try {
				version.restore = executor
						.withKnownPages(PackWorkspace.journalChangeSet(executor.revertPreview(entry.seq()).changes()));
			} catch (GenerationStore.MissingVersionFilesException | IllegalArgumentException e) {
				LOGGER.debug("Version {} cannot be restored", entry.seq(), e);
			}
			Reply reply = answer(request, Result.OK, null);
			reply.version = version;
			return reply;
		}
		return answer(request, Result.FAILED, "This version is no longer in the pack's history");
	}

	private Reply notes(Request request, HostCommands commands, String notes) {
		if (request.guard == null) return answer(request, Result.CHANGED, null);
		ModpackExecutor.ReplaceNotesResult result = commands.replaceNotes(notes, request.guard);
		if (result instanceof ModpackExecutor.Rejected rejected) return refused(request, rejected.detail());
		return committed(request, (ModpackExecutor.CommittedOutcome) result, Result.OK);
	}

	private Reply storage(Request request) throws IOException {
		return collected(request, true);
	}

	private Reply cleanup(Request request) throws IOException {
		if (request.guard == null) return answer(request, Result.CHANGED, null);
		return collected(request, false);
	}

	private Reply collected(Request request, boolean preview) throws IOException {
		if (request.seq < 1 || request.seq > Integer.MAX_VALUE) {
			return answer(request, Result.FAILED, "Not a number of versions to keep: " + request.seq);
		}
		GenerationStore.CollectionSummary summary;
		try {
			summary = Hosting.executor().collectOldVersions((int) request.seq, preview, request.guard);
		} catch (IOException e) {
			return refused(request, Throwables.detail(e));
		}
		GenerationStore.StorageReport report = Hosting.executor().storageReport();
		ServerScreenJsons.Storage storage = new ServerScreenJsons.Storage();
		storage.files = report.objectCount();
		storage.bytes = report.objectBytes();
		storage.deletedFiles = summary.deletedObjects();
		storage.deletedBytes = summary.deletedBytes();
		storage.lostVersions = summary.lostVersions();
		Reply reply = answer(request, Result.OK, null);
		reply.storage = storage;
		return reply;
	}

	// ------------------------------------------------------------------ groups and config

	/** A pack this world only relays has groups, but this instance's server.toml says nothing about them. */
	private static ServerConfigJsons.ModpackFields declaredGroups() {
		return HostCommands.generationRefusal().isPresent() ? null : ServerConfigStore.current().modpack;
	}

	private static GroupManifest served() throws IOException {
		HostRole role = Hosting.roleOrNull();
		return role == null ? null : role.currentDocument().map(PackDocument::manifest).orElse(null);
	}

	private Path groupRoot(ServerConfigJsons.ModpackFields declared) {
		return declared == null ? null : gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR);
	}

	private Reply groups(Request request) throws IOException {
		ServerConfigJsons.ModpackFields declared = declaredGroups();
		Reply reply = answer(request, Result.OK, null);
		GroupManifest served = served();
		reply.categories = new LinkedHashMap<>();
		if (declared != null && declared.categories != null) reply.categories.putAll(declared.categories);
		if (served != null) served.toFields().categories.forEach(reply.categories::putIfAbsent);
		reply.newFolders = GroupInspector.newFolders(declared, groupRoot(declared));
		reply.groups = new ArrayList<>();
		GroupInspector.summaries(declared, served, groupRoot(declared)).forEach((id, summary) -> {
			ServerScreenJsons.Group group = new ServerScreenJsons.Group();
			group.id = id;
			group.name = summary.group().name();
			group.description = summary.group().description();
			String category = summary.group().category();
			// A category nobody declared has no section, and the group must still show somewhere.
			group.category = reply.categories.containsKey(category) ? category : "";
			group.selection = summary.group().selection();
			group.requires = summary.group().requires();
			group.conflicts = summary.group().conflicts();
			group.platforms = summary.group()
					.compatiblePlatforms()
					.stream()
					.map(ClientPlatform::id)
					.collect(Collectors.toSet());
			group.published = summary.published();
			group.files = summary.group().files().size();
			group.bytes = summary.group().files().values().stream().mapToLong(GroupManifest.GroupFile::size).sum();
			group.missingFolder = summary.missingFolder();
			reply.groups.add(group);
		});
		return reply;
	}

	private Reply group(Request request) throws IOException {
		GroupManifest served = served();
		ServerScreenJsons.GroupDetail detail = new ServerScreenJsons.GroupDetail();
		detail.groupNames = new HashMap<>();
		if (served != null) putGroupNames(detail.groupNames, served);
		if (request.group != null) {
			ServerConfigJsons.ModpackFields declared = declaredGroups();
			ServerConfigJsons.GroupDeclaration group = declared == null || declared.groups == null ? null
					: declared.groups.get(request.group);
			if (group == null && (served == null || !served.groups().containsKey(request.group))) {
				return answer(request, Result.CHANGED, null);
			}
			if (group == null) detail.undeclared = declared != null;
			else detail.rules = rules(declared, group);
		}
		Set<String> only = request.group == null ? null : Set.of(request.group);
		detail.files = served == null ? ChangeSet.empty()
				: Hosting.executor().withKnownPages(ChangeSet.catalogue(served, ChangeSet.Kind.PRESERVED, only));
		Reply reply = answer(request, Result.OK, null);
		reply.group = detail;
		return reply;
	}

	private ServerScreenJsons.GroupRules rules(
			ServerConfigJsons.ModpackFields declared,
			ServerConfigJsons.GroupDeclaration group) {
		ServerScreenJsons.GroupRules rules = new ServerScreenJsons.GroupRules();
		ServerSideModExclusion exclusion = group.autoExcludeServerSideMods == null ? declared.autoExcludeServerSideMods
				: group.autoExcludeServerSideMods;
		rules.leavesOutServerMods = exclusion != ServerSideModExclusion.DISABLED;
		rules.fromServer = withoutPaths(group.fromServer);
		rules.exclude = withoutPaths(declared.exclude, group.exclude);
		rules.editable = withoutPaths(declared.editable, group.editable);
		rules.merge = withoutPaths(declared.merge, group.merge);
		return rules;
	}

	@SafeVarargs
	private Set<String> withoutPaths(Set<String>... patterns) {
		return Stream.of(patterns)
				.filter(Objects::nonNull)
				.flatMap(Set::stream)
				.map(this::withoutPaths)
				.collect(Collectors.toSet());
	}

	private Reply importGroups(Request request, HostCommands commands) throws IOException {
		GroupInspector.ImportResult result = commands.importGroups(request.group);
		List<String> left = new ArrayList<>(result.skipped());
		left.addAll(result.warnings());
		Reply reply = answer(
				request, result.imported().isEmpty() ? Result.NO_CHANGES : Result.OK,
				left.isEmpty() ? null : String.join(", ", left));
		reply.imported = result.imported();
		return reply;
	}

	private Reply reload(Request request, HostCommands commands) {
		Optional<ConfigUtils.ReloadedServerConfig> reloaded = commands.reloadConfig();
		if (reloaded.isEmpty()) return answer(request, Result.FAILED, "server.toml has a mistake, see the server log");
		Reply reply = answer(request, Result.OK, null);
		reply.restartNeeded = reloaded.get().connectionSettingsChanged();
		return reply;
	}

	private static String cut(String text, int length) {
		return text.length() <= length ? text : text.substring(0, length);
	}

	// ------------------------------------------------------------------ bounds

	/** The reply as bytes that fit one payload: a list too long for it keeps its first entries, and says how many it lost. */
	static byte[] encode(Reply reply) {
		byte[] encoded = json(reply);
		while (encoded.length > ServerScreenJsons.MAX_REPLY_BYTES) {
			// Aims under the limit, because entries are not all equally long.
			if (!shrink(reply, 0.9 * ServerScreenJsons.MAX_REPLY_BYTES / encoded.length)) {
				Reply tooLarge = new Reply();
				tooLarge.id = reply.id;
				tooLarge.result = Result.FAILED;
				tooLarge.detail = "The answer is too large to show here. Use the /automodpack commands instead.";
				return json(tooLarge);
			}
			encoded = json(reply);
		}
		return encoded;
	}

	private static byte[] json(Reply reply) {
		return ConfigTools.COMPACT.toJson(reply).getBytes(StandardCharsets.UTF_8);
	}

	/** Cuts the reply's file lists to that share; false when there is nothing left to cut. */
	private static boolean shrink(Reply reply, double share) {
		if (reply.preview != null && !reply.preview.changes.changes().isEmpty()) {
			int before = reply.preview.changes.changes().size();
			reply.preview.changes = first(reply.preview.changes, share);
			reply.preview.hiddenChanges += before - reply.preview.changes.changes().size();
			return true;
		}
		if (reply.group != null && !reply.group.files.changes().isEmpty()) {
			int before = reply.group.files.changes().size();
			reply.group.files = first(reply.group.files, share);
			reply.group.hiddenFiles += before - reply.group.files.changes().size();
			return true;
		}
		if (reply.version == null) return false;
		int before = reply.version.changes.changes().size();
		reply.version.changes = first(reply.version.changes, share);
		int cut = before - reply.version.changes.changes().size();
		reply.version.hiddenChanges += cut;
		if (reply.version.restore != null) {
			before = reply.version.restore.changes().size();
			reply.version.restore = first(reply.version.restore, share);
			int cutRestore = before - reply.version.restore.changes().size();
			reply.version.hiddenRestore += cutRestore;
			cut += cutRestore;
		}
		return cut > 0;
	}

	private static ChangeSet first(ChangeSet changes, double share) {
		return new ChangeSet(changes.changes().subList(0, (int) (changes.changes().size() * share)), changes.effects());
	}

	/** The text without this computer's folders: paths under the game folder become relative, any other keeps its last part. */
	String withoutPaths(String text) {
		String shown = text;
		for (String root : Arrays.asList(
				gameDirectory.toString(),
				DataRootResolver.resolve(gameDirectory).layout().root().toAbsolutePath().normalize().toString(),
				System.getProperty("user.home"))) {
			if (root == null || root.length() < 2) continue;
			shown = shown.replace(root + "/", "").replace(root + "\\", "").replace(root, ".");
		}
		return ABSOLUTE_PATH.matcher(shown).replaceAll(match -> Matcher.quoteReplacement(match.group(1)));
	}
}
