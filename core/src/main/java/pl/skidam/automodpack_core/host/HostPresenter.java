package pl.skidam.automodpack_core.host;

import static pl.skidam.automodpack_core.host.ReplySink.Tone.GRAY;
import static pl.skidam.automodpack_core.host.ReplySink.Tone.GREEN;
import static pl.skidam.automodpack_core.host.ReplySink.Tone.PLAIN;
import static pl.skidam.automodpack_core.host.ReplySink.Tone.RED;
import static pl.skidam.automodpack_core.host.ReplySink.Tone.WHITE;
import static pl.skidam.automodpack_core.host.ReplySink.Tone.YELLOW;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.host.ReplySink.Segment;
import pl.skidam.automodpack_core.host.ReplySink.Tone;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The operator-facing surface of {@link HostCommands}: the wording and layout of usage text, status lines, activity
 * tables, generation headlines and history entries. Command orchestration stays in {@code HostCommands}; this
 * class owns what the operator sees.
 */
final class HostPresenter {
	// Instants carry no clock fields, so the formatters need the zone to resolve them through; server-local matches the console's own clock.
	private static final DateTimeFormatter ACTIVITY_CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
			.withZone(ZoneId.systemDefault());
	private static final DateTimeFormatter ACTIVITY_PRECISE_CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
			.withZone(ZoneId.systemDefault());
	private static final int ACTIVITY_SHOWN_ENTRIES = 5;

	private final ReplySink sink;
	private final Function<String, String> quoting;

	HostPresenter(ReplySink sink, Function<String, String> quoting) {
		this.sink = sink;
		this.quoting = quoting;
	}

	/** The connection-mode argument; the valid values travel with the refusal so a typo names its own fix. */
	static ModpackConnectionMode parseConnectionMode(String value) {
		try {
			return ModpackConnectionMode.valueOf(value.toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			String modes = String.join(", ", Arrays.stream(ModpackConnectionMode.values()).map(Enum::name).toList());
			throw new IllegalArgumentException("Unknown connection mode '" + value + "'; valid values: " + modes);
		}
	}

	// ------------------------------------------------------------------ wording primitives

	void line(String text, Tone tone, boolean broadcast) {
		sink.line(text, tone, broadcast);
	}

	void error(String text) {
		line(text, RED);
	}

	void failure(String text, boolean broadcast) {
		line("FAILED: " + text, RED, broadcast);
	}

	/** A line for the command's sender alone. */
	void line(String text, Tone tone) {
		line(text, tone, false);
	}

	private void detail(String label, Tone labelTone, String value, Tone valueTone) {
		detail(label, labelTone, value, valueTone, false);
	}

	private void detail(String label, Tone labelTone, String value, Tone valueTone, boolean broadcast) {
		labelled(label, labelTone, Segment.text(value, valueTone), broadcast);
	}

	private void copyable(String label, Tone labelTone, String value, Tone valueTone) {
		labelled(label, labelTone, Segment.copyable(value, valueTone, value), false);
	}

	private void labelled(String label, Tone labelTone, Segment value, boolean broadcast) {
		sink.send(List.of(Segment.text(label, labelTone), Segment.text(" - ", WHITE), value), broadcast);
	}

	// ------------------------------------------------------------------ about, permissions, invite

	void about(String version) {
		detail("AutoModpack", GREEN, version, WHITE);
		for (String usage : List.of(
				"/automodpack generate [notes <text...>]", "/automodpack generate preview [notes <text...>]",
				"/automodpack generate if-content <guard-token> [notes <text...>]",
				"/automodpack generate revert <seq> confirm [notes <text...>]",
				"/automodpack generate replace-notes [text...]",
				"/automodpack generate history/storage [collect [keep] confirm]/export-http [all] <dir>/export-packs [all]",
				"/automodpack host start/stop/restart/activity", "/automodpack host fingerprint [dns <hostname>]",
				"/automodpack host bootstrap pin|install <address> [name <name>]",
				"/automodpack invite <minecraft-address>", "/automodpack config reload",
				"/automodpack groups [group-id]")) {
			line(usage, YELLOW);
		}
	}

	void fingerprint(String signingFingerprint) {
		copyable("Server fingerprint", WHITE, signingFingerprint, GREEN);
		line("Share a pinned address so players verify without a prompt: /automodpack invite <address>", GRAY);
	}

	void fingerprintDnsUsage() {
		line("Usage: /automodpack host fingerprint dns <minecraft-hostname>", RED);
	}

	void dnsRecord(String record) {
		copyable(
				"Publish this TXT record in DNS for the Minecraft hostname players use (enable DNSSEC if your provider supports it).",
				WHITE, record, GREEN);
	}

	void inviteUsage() {
		line("Usage: /automodpack invite <minecraft-address>", RED);
	}

	void invite(String pinned, String address) {
		copyable("Pinned AutoModpack join address", WHITE, pinned, GREEN);
		copyable("Plain Minecraft address (players without AutoModpack)", WHITE, address, YELLOW);
		line(
				"Pin bootstrap file (no secret, safe to share): /automodpack host bootstrap pin "
						+ quoting.apply(address),
				GRAY);
		line(
				"Install bootstrap file (holds a secret, trusted players only): /automodpack host bootstrap install "
						+ quoting.apply(address),
				GRAY);
	}

	void bootstrapExported(
			String absolutePath,
			LauncherPacks packs,
			String serverName,
			String signingFingerprint,
			boolean install) {
		if (packs != null) {
			line("Packs with only AutoModpack, for players to import into their launcher:", GREEN);
			packFiles(packs);
			if (packs.mrpack().linked() == 0) {
				line(
						"This AutoModpack version was not found on Modrinth, so the .mrpack holds it and launchers will warn players about it.",
						YELLOW);
			}
			if (packs.curseForge().linked() == 0) {
				line(
						"This AutoModpack version was not found on CurseForge, so the .zip holds it. Players have to choose All Files when the CurseForge app asks.",
						YELLOW);
			}
		}
		copyable("Bootstrap file exported", GREEN, absolutePath, YELLOW);
		copyable(
				"Or copy it to clients that have AutoModpack as", WHITE, "automodpack/automodpack-bootstrap.json",
				YELLOW);
		if (serverName != null && !serverName.isBlank()) {
			line("Clients will also get '" + serverName + "' added to their server list", GRAY);
		}
		line("Pins Server fingerprint " + NetUtils.shortenFingerprint(signingFingerprint), GRAY);
		if (install) {
			line("These files include a download secret. Send them only to players you trust.", YELLOW);
		}
	}

	void secretNeedsCoveredFront(String address) {
		line(
				"Something in front of this server handles TLS. If its certificate does not cover " + address
						+ ", set [secrets] validate = false, or players cannot download the pack.",
				YELLOW);
	}

	// ------------------------------------------------------------------ host control

	void hostStatus(boolean running) {
		String status = running ? "running" : "not running";
		detail("Modpack hosting status", GREEN, status, running ? GREEN : RED);
	}

	/** The outcome of a start or restart, read from the config the server actually ended up on. */
	void hostStartOutcome(
			String action,
			boolean running,
			boolean modpackHost,
			ModpackConnectionMode mode,
			int bindPort) {
		if (running) {
			if (mode == ModpackConnectionMode.HTTP) {
				detail(
						"Modpack hosting " + action + "!", GREEN, "HTTP contract over HTTPS on port " + bindPort, WHITE,
						true);
			} else {
				line("Modpack hosting " + action + "!", GREEN, true);
			}
		} else if (!modpackHost) {
			line("Built-in modpack hosting is disabled by modpackHost.", YELLOW);
		} else if (mode == ModpackConnectionMode.HTTP && bindPort == -1) {
			line(
					"HTTP with bindPort -1 is only advertised; the URL contract must be served externally over HTTPS.",
					YELLOW);
		} else {
			line("Couldn't start server!", RED, true);
		}
	}

	/** The verdict of a stop that already happened; the caller sends the "stopping" line while it still knows the host was up. */
	void hostStopResult(boolean wasRunning, boolean stopped) {
		if (!stopped) {
			line("Couldn't stop server!", RED, true);
		} else if (wasRunning) {
			line("Modpack hosting stopped!", RED, true);
		} else {
			line("Modpack hosting is not running!", RED);
		}
	}

	void activity(ActivityTracker.Snapshot snapshot) {
		sink.send(activitySegments(snapshot), false);
	}

	private static List<Segment> activitySegments(ActivityTracker.Snapshot snapshot) {
		List<ActivityTracker.PlayerStats> players = snapshot.players()
				.stream()
				.filter(player -> player.name() != null)
				.toList();
		String summary = "Activity since " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.startedMillis()))
				+ ": " + snapshot.totalRequests() + " requests · " + ByteFormat.formatSize(snapshot.totalBytes())
				+ " from " + players.size() + " players";
		if (snapshot.writeThroughput() > 0) {
			summary += " · " + ByteFormat.formatSpeed(snapshot.writeThroughput()) + " out";
		}
		summary += " · 401s: " + snapshot.unauthorized() + (snapshot.lastUnauthorizedMillis() == 0 ? ""
				: " (last " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.lastUnauthorizedMillis())) + ")");
		List<String> playerLines = new ArrayList<>();
		for (ActivityTracker.PlayerStats player : players) {
			playerLines.add(
					player.name() + ": " + player.requests() + " requests · " + ByteFormat.formatSize(player.bytes())
							+ " · last " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(player.lastMillis())));
		}

		List<Segment> segments = new ArrayList<>();
		segments.add(Segment.hover(summary, YELLOW, playerLines.isEmpty() ? null : String.join("\n", playerLines)));
		appendEntries(segments, "Last: ", snapshot.recent(), false);
		appendEntries(segments, "In flight (" + snapshot.inFlight().size() + "): ", snapshot.inFlight(), true);
		return segments;
	}

	private static void appendEntries(
			List<Segment> segments,
			String label,
			List<ActivityTracker.Entry> entries,
			boolean inFlight) {
		if (entries.isEmpty()) return;
		segments.add(Segment.text("\n" + label, YELLOW));
		for (int i = 0; i < Math.min(ACTIVITY_SHOWN_ENTRIES, entries.size()); i++) {
			if (i > 0) segments.add(Segment.text(" · ", WHITE));
			segments.add(activityEntry(entries.get(i), inFlight));
		}
	}

	private static Segment activityEntry(ActivityTracker.Entry entry, boolean inFlight) {
		long endMillis = inFlight ? System.currentTimeMillis() : entry.endMillis();
		long seconds = (endMillis - entry.startMillis()) / 1000;
		List<String> hover = new ArrayList<>();
		hover.add("started " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(entry.startMillis())));
		hover.add(entry.displayName());
		if (entry.routeKey() != null && entry.routeKey().length() == 40) hover.add("sha1 " + entry.routeKey());
		hover.add("address " + entry.address());
		String size = ByteFormat.formatSize(entry.bytes());
		String visible = ACTIVITY_CLOCK.format(Instant.ofEpochMilli(entry.startMillis())) + " "
				+ (entry.actor() != null ? entry.actor() : entry.address()) + " " + ByteFormat.formatETA(seconds) + " "
				+ size + " " + condensedName(entry);
		if (inFlight) {
			hover.add("in flight");
		} else {
			hover.add("finished " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(entry.endMillis())));
			visible += entry.status() == ActivityTracker.STATUS_DROPPED ? " (cut)" : " (" + entry.status() + ")";
		}
		return Segment.hover(visible, PLAIN, String.join("\n", hover));
	}

	private static String condensedName(ActivityTracker.Entry entry) {
		String name = entry.displayName();
		int slash = name.lastIndexOf('/');
		return slash < 0 ? name : name.substring(slash + 1);
	}

	// ------------------------------------------------------------------ generation

	void generationStarting(boolean preview) {
		line(preview ? "Preparing modpack preview..." : "Generating modpack...", YELLOW, !preview);
	}

	/** A preview answers what the scan found, so an unpublishable candidate previews truthfully and says next to itself that publishing it is refused. */
	void preview(long start, ModpackExecutor.PreviewResult result) {
		if (result instanceof ModpackExecutor.PreviewReady ready) {
			headline("PREVIEW READY", start, "guard token ", ready.state().guardToken(), GREEN, false);
			generationDetails(ready.state(), true, false);
			ready.state().boot().problems().forEach(problem -> bootProblem(problem, false));
			ready.absence().ifPresent(absence -> line("PUBLISHING THIS WOULD BE REFUSED: " + absence.detail(), YELLOW));
			if (ready.state().parent().isEmpty()) {
				line("Guarded publication is unavailable until an unguarded root publication exists", YELLOW);
			}
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			line("PREVIEW FAILED: " + rejected.detail(), RED);
		}
	}

	void publication(long start, ModpackExecutor.PublishResult result) {
		if (result instanceof ModpackExecutor.CommittedOutcome outcome) {
			boolean changed = result instanceof ModpackExecutor.Published;
			ModpackExecutor.CandidateState state = result instanceof ModpackExecutor.Published published
					? published.state()
					: ((ModpackExecutor.NoChanges) result).state();
			headline(
					changed ? "PUBLISHED" : "NO_CHANGES", start, "content token ", state.contentToken(),
					changed ? GREEN : YELLOW, true);
			generationDetails(state, false, true);
			bootSummary(state.boot());
			committed(outcome);
		} else if (result instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) {
			failure(nothing.absence().detail(), true);
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			failure(rejected.detail(), true);
		}
	}

	/** A publish spells out only what every default player runs into, and points at the preview for the rest. */
	private void bootSummary(BootReport report) {
		report.byDefault().forEach(problem -> bootProblem(problem, true));
		int others = report.problems().size() - report.byDefault().size();
		if (others == 0) return;
		line(
				"Some group choices have problems with their mods: " + others
						+ ". Run /automodpack generate preview to see them.",
				YELLOW, true);
	}

	private void bootProblem(BootReport.Problem problem, boolean broadcast) {
		line(problem.headline(), problem.byDefault() ? RED : YELLOW, broadcast);
		for (String text : problem.lines()) line("  " + text, WHITE, broadcast);
	}

	void revertStarting(long targetSeq) {
		line("Reverting the modpack to #" + targetSeq + "...", YELLOW, true);
	}

	void reverted(long start, ModpackExecutor.Reverted reverted) {
		headline(
				"REVERTED to #" + reverted.targetSeq(), start, "content token ", reverted.current().contentToken(),
				GREEN, true);
		committed(reverted);
	}

	void notesReplaced(long start, ModpackExecutor.NotesReplaced replaced) {
		line("NOTES REPLACED on #" + replaced.entry().seq() + elapsed(start), GREEN, true);
		line("Patch notes: " + firstLine(replaced.entry().notes()), GRAY);
		committed(replaced);
	}

	/** The preview the operator confirms: the target entry and the exact diff the confirmed revert publishes. */
	void revertTarget(GenerationStore.RevertPreview preview) {
		JournalEntry target = preview.target();
		detail("Revert target", YELLOW, "#" + target.seq() + " " + target.createdAt(), WHITE, true);
		copyable("Target content", WHITE, target.contentToken(), YELLOW);
		if (!target.notes().isBlank()) {
			line("Target patch notes: " + firstLine(target.notes()), GRAY);
		}
		JournalEntry.Summary changes = preview.summary();
		line(
				"Changes from current: +" + changes.added() + " added, " + changes.changed() + " changed, "
						+ changes.removed() + " removed",
				YELLOW);
	}

	void history(List<JournalEntry> history, Set<Long> restorable) {
		if (history.isEmpty()) {
			line("No published modpack content.", YELLOW);
			return;
		}
		for (JournalEntry entry : history) {
			line("ENTRY " + entry.seq() + " " + entry.createdAt(), WHITE);
			if (!restorable.contains(entry.seq())) {
				line("Its files were deleted, so you cannot revert to it.", GRAY);
			}
			copyable("Content token", WHITE, shortToken(entry.contentToken()), YELLOW);
			JournalEntry.Summary summary = entry.summary();
			detail(
					"Changes", WHITE, "+" + summary.added() + " ~" + summary.changed() + " -" + summary.removed(),
					YELLOW);
			if (entry.restoreOf() >= 0) {
				detail("Restores", WHITE, "#" + entry.restoreOf(), YELLOW);
			}
			if (!entry.notes().isBlank()) line("Patch notes: " + firstLine(entry.notes()), GRAY);
		}
	}

	/**
	 * What a commit still has to say. After a failed swap the live host serves the previous view; the next publish, even
	 * an unchanged one, retries it.
	 */
	private void committed(ModpackExecutor.CommittedOutcome outcome) {
		for (String text : outcome.commit().warnings()) line("WARNING: " + text, YELLOW, true);
		Throwable cause = outcome.hostingSwapFailure();
		if (cause == null) return;
		line(
				"HOSTING SWAP FAILED: " + Throwables.detail(cause)
						+ ". The new version is saved, but players still get the previous one. Fix the cause, then run /automodpack generate again.",
				RED, true);
	}

	/** The one-line outcome of a generation: status, elapsed time and a short token that click-copies the full one. */
	private void headline(
			String status,
			long start,
			String tokenLabel,
			String token,
			Tone statusTone,
			boolean broadcast) {
		List<Segment> segments = new ArrayList<>();
		segments.add(Segment.text(status + elapsed(start), statusTone));
		segments.add(Segment.text(" - ", WHITE));
		segments.add(Segment.text(tokenLabel, WHITE));
		segments.add(Segment.copyable(shortToken(token), WHITE, token));
		sink.send(segments, broadcast);
	}

	/** The diff line always; the per-file and exclusion detail only on explicit inspection (preview), which stays sender-only. */
	private void generationDetails(ModpackExecutor.CandidateState state, boolean detail, boolean broadcast) {
		var diff = state.diff().summary();
		StringBuilder diffLine = new StringBuilder(
				String.format(
						Locale.ROOT, "Diff: +%d ~%d -%d", diff.addedFiles(), diff.modifiedFiles(),
						diff.removedFiles()));
		int exclusions = state.summary().exclusions();
		if (exclusions > 0) diffLine.append(String.format(Locale.ROOT, " (%d excluded)", exclusions));
		if (diff.metadataChanges() > 0) {
			diffLine.append(String.format(Locale.ROOT, " (%d metadata)", diff.metadataChanges()));
		}
		line(diffLine.toString(), WHITE, broadcast);
		if (!detail) return;
		for (String change : state.diff().humanReadableChanges()) line("Change: " + change, GRAY);
		for (var exclusion : state.summary().excluded()) {
			line(
					String.format(
							Locale.ROOT, "Excluded: %s/%s - %s (%s)", exclusion.source().groupId(),
							exclusion.source().logicalPath(), exclusion.reason().name().toLowerCase(Locale.ROOT),
							exclusion.message()),
					GRAY);
		}
		state.patchNotesSource()
				.ifPresent(source -> line("Patch notes: " + source.name().toLowerCase(Locale.ROOT), WHITE));
	}

	// ------------------------------------------------------------------ groups and storage

	void groupOverview(List<String> lines) {
		for (String text : lines) line(text, WHITE);
	}

	void groupUnknown(String groupId) {
		line("Unknown group id: " + groupId + ". Run /automodpack groups for the list.", RED);
	}

	void groupImport(GroupInspector.ImportResult result) {
		if (!result.imported().isEmpty()) {
			line("Imported group(s) into server.toml: " + String.join(", ", result.imported()), GREEN);
			line("Run /automodpack generate to publish the updated group list.", GRAY);
		}
		if (!result.skipped().isEmpty()) {
			line("Skipped: " + String.join(", ", result.skipped()), YELLOW);
		}
		for (String warning : result.warnings()) line(warning, RED);
		if (result.imported().isEmpty() && result.skipped().isEmpty() && result.warnings().isEmpty()) {
			line("No undeclared non-empty group folders found under host-modpack/.", YELLOW);
		}
	}

	private void packFiles(LauncherPacks packs) {
		String mrpack = packs.mrpack().file().toString();
		copyable("Modrinth App, Prism, ATLauncher and others", WHITE, mrpack, YELLOW);
		String curseForge = packs.curseForge().file().toString();
		copyable("CurseForge app", WHITE, curseForge, YELLOW);
	}

	void packsExported(ModpackExecutor.PacksExported exported) {
		LauncherPacks packs = exported.packs();
		line("Exported the modpack, for players to import into their launcher:", GREEN, true);
		packFiles(packs);
		line(
				"Players download " + packs.mrpack().linked() + " files of the .mrpack and "
						+ packs.curseForge().linked() + " files of the .zip from Modrinth or CurseForge. The other "
						+ packs.mrpack().embedded() + " and " + packs.curseForge().embedded() + " are inside.",
				GRAY);
		if (!packs.partialConfigs().isEmpty()) {
			line(
					"Left out merged config files (" + packs.partialConfigs().size()
							+ "), which only AutoModpack can apply: " + String.join(", ", packs.partialConfigs()),
					YELLOW);
		}
		if (!exported.leftOutGroups().isEmpty()) {
			line(
					"Left out groups that not every player gets by default: "
							+ String.join(", ", exported.leftOutGroups()),
					YELLOW);
		}
	}

	void storage(GenerationStore.StorageReport report) {
		line("Modpack storage", GREEN);
		detail("Journal", WHITE, report.journalEntries() + " entries, " + report.journalBytes() + " bytes", YELLOW);
		detail("Objects", WHITE, report.objectCount() + " files, " + report.objectBytes() + " bytes", YELLOW);
	}

	void storageCollected(GenerationStore.CollectionSummary result, int keep, boolean confirmed) {
		String kept = keep == 1 ? "only the current version" : "the newest " + keep + " versions";
		if (result.deletedObjects() == 0) {
			line("Nothing to delete when you keep " + kept + ".", GREEN);
			return;
		}
		String files = result.deletedObjects() + " files, " + ByteFormat.formatSize(result.deletedBytes());
		line(
				(confirmed ? "Deleted " : "This deletes ") + files + ", and keeps " + kept + ".",
				confirmed ? GREEN : YELLOW);
		if (result.lostVersions() > 0) {
			line("Older versions you can no longer revert to: " + result.lostVersions(), YELLOW);
		}
		if (!confirmed) {
			line(
					"Confirmation required: /automodpack generate storage collect " + (keep == 1 ? "" : keep + " ")
							+ "confirm",
					YELLOW);
		}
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
}
