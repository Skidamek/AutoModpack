package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.generation.GenerationPatchNotes;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.update.ClientStorage;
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
	/** An absolute path of at least two parts; a command such as "/automodpack generate" has only one. */
	private static final Pattern ABSOLUTE_PATH = Pattern.compile(
			"(?<![\\w./:\\\\-])(?:[A-Za-z]:[\\\\/]|\\\\\\\\|/)(?:[^\\s\\\\/:*?\"<>|']+[\\\\/])+([^\\s\\\\/:*?\"<>|']*)");

	/** One player with the screen; the two questions are asked on the server thread. */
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
	private final Runnable sharingChanged;
	private final Map<UUID, Integer> inFlight = new ConcurrentHashMap<>();

	/** {@code sharingChanged} makes the open world serve what its owner just chose. */
	public ServerScreenHost(Path gameDirectory, Executor worker, Runnable sharingChanged) {
		this.gameDirectory = gameDirectory.toAbsolutePath().normalize();
		this.worker = worker;
		this.sharingChanged = sharingChanged;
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
					reply = encode(perform(request, commands, owner));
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
			case PREVIEW, PUBLISH, REVERT, HISTORY, VERSION -> {
				Optional<String> refusal = HostCommands.generationRefusal();
				if (refusal.isPresent()) yield answer(request, Result.FAILED, refusal.get());
				yield switch (request.action) {
					case PREVIEW -> request.seq == 0 ? preview(request) : previewRevert(request);
					case PUBLISH -> publish(request, commands, notes, notice);
					case REVERT -> revert(request, commands, notes, notice);
					case HISTORY -> history(request);
					default -> version(request);
				};
			}
		};
		if (request.action != Action.PREVIEW && request.action != Action.HISTORY && request.action != Action.VERSION) {
			reply.state = state(owner);
		}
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

	private static ServerScreenJsons.Source source(HostRole role) {
		if (role == null || role.source() instanceof HostSource.None) return ServerScreenJsons.Source.NONE;
		return role.source() instanceof HostSource.Relay ? ServerScreenJsons.Source.INSTALLED
				: ServerScreenJsons.Source.GENERATED;
	}

	private ServerScreenJsons.State state(boolean owner) throws IOException {
		ServerScreenJsons.State state = new ServerScreenJsons.State();
		HostRole role = Hosting.roleOrNull();
		NettyServer server = Hosting.serverOrNull();
		PackAbsence absence = role == null
				? new PackAbsence(PackAbsence.Kind.HOST_UNAVAILABLE, HostCommands.NOT_RUNNING)
				: role.absence();
		state.source = source(role);
		if (absence != null) {
			state.absence = absence.kind().name();
			state.absenceDetail = withoutPaths(absence.detail());
		}
		state.integrated = role != null && role.integrated();
		if (server != null) {
			state.running = server.isRunning();
			state.external = server.endpointOwner() == NettyServer.EndpointOwner.EXTERNAL;
			state.fingerprint = server.signingKeys().existingFingerprint();
			state.downloads = downloads(server.activitySnapshot());
		}
		if (role != null) {
			Optional<PackDocument> document = role.currentDocument();
			if (document.isPresent()) describe(state, document.get());
			state.leftOut = role.leftOutGroups();
			state.busy = role.source() instanceof HostSource.Generated && Hosting.executor().isGenerating();
		}
		if (owner) state.sharing = sharing(workspace().sharingState());
		return state;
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

	/** Who is downloading now, then who downloaded last. An address says where a player lives, so it never leaves here. */
	private static List<ServerScreenJsons.Download> downloads(ActivityTracker.Snapshot activity) {
		Map<String, ServerScreenJsons.Download> known = new HashMap<>();
		for (ActivityTracker.PlayerStats player : activity.players()) {
			ServerScreenJsons.Download download = new ServerScreenJsons.Download();
			download.player = player.name();
			download.bytes = player.bytes();
			download.lastMillis = player.lastMillis();
			known.put(player.name(), download);
		}
		List<ServerScreenJsons.Download> downloads = new ArrayList<>();
		// A client opens several connections, so an unknown player is one address here, not one transfer.
		Map<String, ServerScreenJsons.Download> unknown = new HashMap<>();
		for (ActivityTracker.Entry entry : activity.inFlight()) {
			ServerScreenJsons.Download download = entry.actor() == null
					? unknown.computeIfAbsent(entry.address(), address -> new ServerScreenJsons.Download())
					: known.computeIfAbsent(entry.actor(), name -> {
						ServerScreenJsons.Download first = new ServerScreenJsons.Download();
						first.player = name;
						return first;
					});
			String path = entry.displayName();
			download.file = path.substring(path.lastIndexOf('/') + 1);
			download.bytes += entry.bytes();
			download.lastMillis = System.currentTimeMillis();
		}
		downloads.addAll(known.values());
		downloads.addAll(unknown.values());
		downloads.sort((first, second) -> {
			if ((first.file == null) != (second.file == null)) return first.file == null ? 1 : -1;
			return Long.compare(second.lastMillis, first.lastMillis);
		});
		return new ArrayList<>(downloads.subList(0, Math.min(MAX_DOWNLOADS, downloads.size())));
	}

	// ------------------------------------------------------------------ sharing, the world owner's own client settings

	private PackWorkspace workspace() {
		return new PackWorkspace(
				() -> ClientStorage.open(gameDirectory), address -> null, Runnable::run, failure -> {});
	}

	private static ServerScreenJsons.Sharing sharing(PackWorkspace.SharingState current) {
		ServerScreenJsons.Sharing sharing = new ServerScreenJsons.Sharing();
		sharing.packId = current.modpackId();
		sharing.packName = current.name();
		sharing.shared = current.shared();
		return sharing;
	}

	private Reply share(Request request) throws IOException {
		PackWorkspace workspace = workspace();
		if (!workspace.sharingState().modpackId().equals(request.packId)) return answer(request, Result.CHANGED, null);
		workspace.setShared(request.packId, request.share);
		sharingChanged.run();
		return answer(request, Result.OK, null);
	}

	// ------------------------------------------------------------------ publish

	private Reply preview(Request request) {
		ModpackExecutor.PreviewResult result = Hosting.executor().preview();
		if (!(result instanceof ModpackExecutor.PreviewReady ready)) {
			return refused(request, ((ModpackExecutor.Rejected) result).detail());
		}
		ModpackExecutor.CandidateState candidate = ready.state();
		ServerScreenJsons.Preview preview = previewOf(candidate.diff().changeSet());
		// The first version has nothing to be guarded against, so publishing it takes no guard.
		if (candidate.parent().isPresent()) preview.guard = candidate.guardToken();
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

	private Reply publish(Request request, HostCommands commands, String notes, HostCommands.Notice notice)
			throws IOException {
		boolean guarded = request.guard != null;
		// The first version is published without a guard, so one that appeared since the preview is a changed pack.
		if (!guarded && Hosting.executor().currentDocument().isPresent()) return answer(request, Result.CHANGED, null);
		ModpackExecutor.PublishResult result = commands.publish(guarded, request.guard, notes, notice);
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

	private Reply revert(Request request, HostCommands commands, String notes, HostCommands.Notice notice)
			throws IOException {
		String current = currentToken();
		if (current == null || !current.equals(request.guard)) return answer(request, Result.CHANGED, null);
		ModpackExecutor.RevertResult result = commands.revertTo(request.seq, notes, notice);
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

	private static String cut(String text, int length) {
		return text.length() <= length ? text : text.substring(0, length);
	}

	// ------------------------------------------------------------------ bounds

	/** The reply as bytes that fit one payload: a list too long for it keeps its first entries, and says how many it lost. */
	static byte[] encode(Reply reply) {
		byte[] encoded = json(reply);
		while (encoded.length > ServerScreenJsons.MAX_REPLY_BYTES) {
			// Aims under the limit, because entries are not all equally long.
			shrink(reply, 0.9 * ServerScreenJsons.MAX_REPLY_BYTES / encoded.length);
			encoded = json(reply);
		}
		return encoded;
	}

	private static byte[] json(Reply reply) {
		return ConfigTools.COMPACT.toJson(reply).getBytes(StandardCharsets.UTF_8);
	}

	private static void shrink(Reply reply, double share) {
		if (reply.preview != null) {
			int before = reply.preview.changes.changes().size();
			reply.preview.changes = first(reply.preview.changes, share);
			reply.preview.hiddenChanges += before - reply.preview.changes.changes().size();
		} else if (reply.version != null) {
			int before = reply.version.changes.changes().size();
			reply.version.changes = first(reply.version.changes, share);
			reply.version.hiddenChanges += before - reply.version.changes.changes().size();
			if (reply.version.restore == null) return;
			before = reply.version.restore.changes().size();
			reply.version.restore = first(reply.version.restore, share);
			reply.version.hiddenRestore += before - reply.version.restore.changes().size();
		} else {
			throw new IllegalStateException("A Server screen reply without a file list is too large");
		}
	}

	private static ChangeSet first(ChangeSet changes, double share) {
		return new ChangeSet(changes.changes().subList(0, (int) (changes.changes().size() * share)), changes.effects());
	}

	/** The text without this computer's folders: paths under the game folder become relative, any other keeps its last part. */
	String withoutPaths(String text) {
		String shown = text;
		for (String root : List.of(
				gameDirectory.toString(),
				DataRootResolver.resolve(gameDirectory).layout().root().toAbsolutePath().normalize().toString(),
				System.getProperty("user.home"))) {
			if (root == null || root.length() < 2) continue;
			shown = shown.replace(root + "/", "").replace(root + "\\", "").replace(root, ".");
		}
		return ABSOLUTE_PATH.matcher(shown).replaceAll(match -> Matcher.quoteReplacement(match.group(1)));
	}
}
