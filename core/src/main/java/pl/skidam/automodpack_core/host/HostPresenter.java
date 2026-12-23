package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The operator-facing surface of {@link HostCommands}: the hosting screen's overview and outcome mapping, plus the
 * wording and layout of usage text, status lines, activity tables, generation headlines and history entries. Command
 * orchestration stays in {@code HostCommands}; this class owns what the operator sees.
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

	// ------------------------------------------------------------------ hosting screen

	/**
	 * The overview the hosting screen renders; it reads the same files the command layer does, so it runs on a
	 * background thread. {@code host} is this process's host server, or null.
	 */
	/** An open world answers with what it really serves, a failed host included; without one, with what the next world would. */
	static HostCommands.Overview readOverview(Path gameDirectory, NettyServer host, HostRole live) throws IOException {
		HostSource source = (live != null ? live : HostRole.open(EnvironmentType.CLIENT, gameDirectory, null)).source();
		GenerationStore store = generationStore(gameDirectory);
		Optional<HostCommands.Generated> generated = store.loadCurrent()
				.map(
						current -> new HostCommands.Generated(
								current.manifest().modpackId(), current.manifest().modpackName(),
								current.contentToken()));
		return new HostCommands.Overview(
				source, generated, generated.isPresent() ? store.history(5) : List.of(),
				signingFingerprint(gameDirectory, host));
	}

	/** Maps a screen-triggered generation to the semantic outcome the screen shows; the caller supplies the already-resolved role and executor. */
	static HostCommands.Outcome generateOutcome(boolean preview, HostRole role, ModpackExecutor executor) {
		if (role == null) return HostCommands.Outcome.refused("The modpack host is not running");
		Optional<String> refusal = role.generationRefusal();
		if (refusal.isPresent()) return HostCommands.Outcome.refused(refusal.get());
		if (preview) {
			ModpackExecutor.PreviewResult result = executor.preview();
			if (result instanceof ModpackExecutor.PreviewReady ready) {
				return new HostCommands.Outcome(
						HostCommands.OutcomeKind.PREVIEW, ready.state().contentToken(), ready.state().summary().files(),
						ready.absence().map(PackAbsence::detail).orElse(""));
			}
			return HostCommands.Outcome.refused(((ModpackExecutor.Rejected) result).detail());
		}
		ModpackExecutor.PublishResult result = executor.publish();
		if (result instanceof ModpackExecutor.Published published) {
			return new HostCommands.Outcome(
					HostCommands.OutcomeKind.PUBLISHED, published.state().contentToken(),
					published.state().summary().files(), "");
		}
		if (result instanceof ModpackExecutor.NoChanges noChanges) {
			return new HostCommands.Outcome(
					HostCommands.OutcomeKind.NO_CHANGES, noChanges.state().contentToken(),
					noChanges.state().summary().files(), "");
		}
		if (result instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) {
			return new HostCommands.Outcome(HostCommands.OutcomeKind.NOTHING, null, 0, nothing.absence().detail());
		}
		return HostCommands.Outcome.refused(((ModpackExecutor.Rejected) result).detail());
	}

	private static GenerationStore generationStore(Path gameDirectory) {
		DataRootResolver.Location location = DataRootResolver.resolve(gameDirectory, false);
		return new GenerationStore(
				gameDirectory.resolve(StoragePaths.SERVER_DIR), location.layout().objectsDirectory(), location, null);
	}

	/** The Server fingerprint, read from the running host's key or the key file; opening the menu never creates a key. */
	private static String signingFingerprint(Path gameDirectory, NettyServer host) {
		Path file = gameDirectory.resolve(StoragePaths.SIGNING_KEY_FILE);
		SigningKeyStore keys = host != null && host.signingKeys().file().equals(file) ? host.signingKeys()
				: new SigningKeyStore(file);
		return keys.existingFingerprint();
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

	void line(String text, ReplySink.Tone tone, boolean broadcast) {
		sink.line(text, tone, broadcast);
	}

	void error(String text) {
		line(text, ReplySink.Tone.RED, false);
	}

	void failure(String text, boolean broadcast) {
		line("FAILED: " + text, ReplySink.Tone.RED, broadcast);
	}

	void warning(String text, boolean broadcast) {
		line("WARNING: " + text, ReplySink.Tone.YELLOW, broadcast);
	}

	private void warnings(List<String> warnings, boolean broadcast) {
		warnings.forEach(text -> warning(text, broadcast));
	}

	void detail(String label, ReplySink.Tone labelTone, String value, ReplySink.Tone valueTone, boolean broadcast) {
		sink.send(
				List.of(
						ReplySink.Segment.text(label, labelTone), ReplySink.Segment.text(" - ", ReplySink.Tone.WHITE),
						ReplySink.Segment.text(value, valueTone)),
				broadcast);
	}

	void copyable(
			String label,
			ReplySink.Tone labelTone,
			String display,
			String copyValue,
			ReplySink.Tone valueTone,
			boolean broadcast) {
		sink.send(
				List.of(
						ReplySink.Segment.text(label, labelTone), ReplySink.Segment.text(" - ", ReplySink.Tone.WHITE),
						ReplySink.Segment.copyable(display, valueTone, copyValue)),
				broadcast);
	}

	// ------------------------------------------------------------------ about, permissions, invite

	void about(String version) {
		detail("AutoModpack", ReplySink.Tone.GREEN, version, ReplySink.Tone.WHITE, false);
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
			line(usage, ReplySink.Tone.YELLOW, false);
		}
	}

	void fingerprint(String signingFingerprint) {
		copyable(
				"Server fingerprint", ReplySink.Tone.WHITE, signingFingerprint, signingFingerprint,
				ReplySink.Tone.GREEN, false);
		line(
				"Share a pinned address so players verify without a prompt: /automodpack invite <address>",
				ReplySink.Tone.GRAY, false);
	}

	void fingerprintDnsUsage() {
		line("Usage: /automodpack host fingerprint dns <minecraft-hostname>", ReplySink.Tone.RED, false);
	}

	void dnsRecord(String record) {
		copyable(
				"Publish this TXT record in DNS for the Minecraft hostname players use (enable DNSSEC if your provider supports it).",
				ReplySink.Tone.WHITE, record, record, ReplySink.Tone.GREEN, false);
	}

	void inviteUsage() {
		line("Usage: /automodpack invite <minecraft-address>", ReplySink.Tone.RED, false);
	}

	void invite(String pinned, String address) {
		copyable("Pinned AutoModpack join address", ReplySink.Tone.WHITE, pinned, pinned, ReplySink.Tone.GREEN, false);
		copyable(
				"Plain Minecraft address (players without AutoModpack)", ReplySink.Tone.WHITE, address, address,
				ReplySink.Tone.YELLOW, false);
		line(
				"Pin bootstrap file (no secret, safe to share): /automodpack host bootstrap pin "
						+ quoting.apply(address),
				ReplySink.Tone.GRAY, false);
		line(
				"Install bootstrap file (holds a secret, trusted players only): /automodpack host bootstrap install "
						+ quoting.apply(address),
				ReplySink.Tone.GRAY, false);
	}

	void bootstrapExported(
			String absolutePath,
			LauncherPacks packs,
			String serverName,
			String signingFingerprint,
			boolean install) {
		if (packs != null) {
			line(
					"Packs with only AutoModpack, for players to import into their launcher:", ReplySink.Tone.GREEN,
					false);
			packFiles(packs);
			if (packs.mrpack().linked() == 0) {
				line(
						"This AutoModpack version was not found on Modrinth, so the .mrpack holds it and launchers will warn players about it.",
						ReplySink.Tone.YELLOW, false);
			}
			if (packs.curseForge().linked() == 0) {
				line(
						"This AutoModpack version was not found on CurseForge, so the .zip holds it. Players have to choose All Files when the CurseForge app asks.",
						ReplySink.Tone.YELLOW, false);
			}
		}
		copyable(
				"Bootstrap file exported", ReplySink.Tone.GREEN, absolutePath, absolutePath, ReplySink.Tone.YELLOW,
				false);
		copyable(
				"Or copy it to clients that have AutoModpack as", ReplySink.Tone.WHITE,
				"automodpack/automodpack-bootstrap.json", "automodpack/automodpack-bootstrap.json",
				ReplySink.Tone.YELLOW, false);
		if (serverName != null && !serverName.isBlank()) {
			line("Clients will also get '" + serverName + "' added to their server list", ReplySink.Tone.GRAY, false);
		}
		line("Pins Server fingerprint " + NetUtils.shortenFingerprint(signingFingerprint), ReplySink.Tone.GRAY, false);
		if (install) {
			line(
					"These files include a download secret. Send them only to players you trust.",
					ReplySink.Tone.YELLOW, false);
		}
	}

	void secretNeedsCoveredFront(String address) {
		line(
				"Something in front of this server handles TLS. If its certificate does not cover " + address
						+ ", set [secrets] validate = false, or players cannot download the pack.",
				ReplySink.Tone.YELLOW, false);
	}

	// ------------------------------------------------------------------ host control

	void hostStatus(boolean running) {
		String status = running ? "running" : "not running";
		detail(
				"Modpack hosting status", ReplySink.Tone.GREEN, status,
				running ? ReplySink.Tone.GREEN : ReplySink.Tone.RED, false);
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
						"Modpack hosting " + action + "!", ReplySink.Tone.GREEN,
						"HTTP contract over HTTPS on port " + bindPort, ReplySink.Tone.WHITE, true);
			} else {
				line("Modpack hosting " + action + "!", ReplySink.Tone.GREEN, true);
			}
		} else if (!modpackHost) {
			line("Built-in modpack hosting is disabled by modpackHost.", ReplySink.Tone.YELLOW, false);
		} else if (mode == ModpackConnectionMode.HTTP && bindPort == -1) {
			line(
					"HTTP with bindPort -1 is only advertised; the URL contract must be served externally over HTTPS.",
					ReplySink.Tone.YELLOW, false);
		} else {
			line("Couldn't start server!", ReplySink.Tone.RED, true);
		}
	}

	/** The verdict of a stop that already happened; the caller sends the "stopping" line while it still knows the host was up. */
	void hostStopResult(boolean wasRunning, boolean stopped) {
		if (!stopped) {
			line("Couldn't stop server!", ReplySink.Tone.RED, true);
		} else if (wasRunning) {
			line("Modpack hosting stopped!", ReplySink.Tone.RED, true);
		} else {
			line("Modpack hosting is not running!", ReplySink.Tone.RED, false);
		}
	}

	void activity(ActivityTracker.Snapshot snapshot) {
		sink.send(activitySegments(snapshot), false);
	}

	private static List<ReplySink.Segment> activitySegments(ActivityTracker.Snapshot snapshot) {
		String summary = "Activity since " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.startedMillis()))
				+ ": " + snapshot.totalRequests() + " requests · " + ByteFormat.formatSize(snapshot.totalBytes())
				+ " from " + snapshot.players().size() + " players";
		if (snapshot.writeThroughput() > 0) {
			summary += " · " + ByteFormat.formatSpeed(snapshot.writeThroughput()) + " out";
		}
		summary += " · 401s: " + snapshot.unauthorized() + (snapshot.lastUnauthorizedMillis() == 0 ? ""
				: " (last " + ACTIVITY_CLOCK.format(Instant.ofEpochMilli(snapshot.lastUnauthorizedMillis())) + ")");
		summary += " · unchanged checks: " + snapshot.unchangedChecks();
		List<String> playerLines = new ArrayList<>();
		for (ActivityTracker.PlayerStats player : snapshot.players()) {
			playerLines.add(
					player.name() + ": " + player.requests() + " requests · " + ByteFormat.formatSize(player.bytes())
							+ " · last " + ACTIVITY_PRECISE_CLOCK.format(Instant.ofEpochMilli(player.lastMillis())));
		}

		List<ReplySink.Segment> segments = new ArrayList<>();
		segments.add(
				ReplySink.Segment.hover(
						summary, ReplySink.Tone.YELLOW, playerLines.isEmpty() ? null : String.join("\n", playerLines)));
		appendEntries(segments, "Last: ", snapshot.recent(), false);
		appendEntries(segments, "In flight (" + snapshot.inFlight().size() + "): ", snapshot.inFlight(), true);
		return segments;
	}

	private static void appendEntries(
			List<ReplySink.Segment> segments,
			String label,
			List<ActivityTracker.Entry> entries,
			boolean inFlight) {
		if (entries.isEmpty()) return;
		segments.add(ReplySink.Segment.text("\n" + label, ReplySink.Tone.YELLOW));
		for (int i = 0; i < Math.min(ACTIVITY_SHOWN_ENTRIES, entries.size()); i++) {
			if (i > 0) segments.add(ReplySink.Segment.text(" · ", ReplySink.Tone.WHITE));
			segments.add(activityEntry(entries.get(i), inFlight));
		}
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
		String visible = ACTIVITY_CLOCK.format(Instant.ofEpochMilli(entry.startMillis())) + " "
				+ (entry.actor() != null ? entry.actor() : entry.address()) + " " + ByteFormat.formatETA(seconds) + " "
				+ size + " " + condensedName(entry);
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

	// ------------------------------------------------------------------ generation

	void generationStarting(boolean preview) {
		line(preview ? "Preparing modpack preview..." : "Generating modpack...", ReplySink.Tone.YELLOW, !preview);
	}

	/** A preview answers what the scan found, so an unpublishable candidate previews truthfully and says next to itself that publishing it is refused. */
	void preview(long start, ModpackExecutor.PreviewResult result) {
		if (result instanceof ModpackExecutor.PreviewReady ready) {
			headline("PREVIEW READY", start, "guard token ", ready.state().guardToken(), ReplySink.Tone.GREEN, false);
			generationDetails(ready.state(), true, false);
			ready.state().boot().problems().forEach(problem -> bootProblem(problem, false));
			ready.absence()
					.ifPresent(
							absence -> line(
									"PUBLISHING THIS WOULD BE REFUSED: " + absence.detail(), ReplySink.Tone.YELLOW,
									false));
			if (ready.state().parent().isEmpty()) {
				line(
						"Guarded publication is unavailable until an unguarded root publication exists",
						ReplySink.Tone.YELLOW, false);
			}
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			line("PREVIEW FAILED: " + rejected.detail(), ReplySink.Tone.RED, false);
		}
	}

	void publication(long start, ModpackExecutor.PublishResult result) {
		if (result instanceof ModpackExecutor.Published published) {
			headline(
					"PUBLISHED", start, "content token ", published.state().contentToken(), ReplySink.Tone.GREEN, true);
			generationDetails(published.state(), false, true);
			bootSummary(published.state().boot());
			warnings(published.warnings(), true);
			hostingFailure(published.hostingFailure());
		} else if (result instanceof ModpackExecutor.NoChanges noChanges) {
			headline(
					"NO_CHANGES", start, "content token ", noChanges.state().contentToken(), ReplySink.Tone.YELLOW,
					true);
			generationDetails(noChanges.state(), false, true);
			bootSummary(noChanges.state().boot());
			warnings(noChanges.warnings(), true);
			hostingFailure(noChanges.hostingFailure());
		} else if (result instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) {
			line("FAILED: " + nothing.absence().detail(), ReplySink.Tone.RED, true);
		} else if (result instanceof ModpackExecutor.Rejected rejected) {
			line("FAILED: " + rejected.detail(), ReplySink.Tone.RED, true);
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
				ReplySink.Tone.YELLOW, true);
	}

	private void bootProblem(BootReport.Problem problem, boolean broadcast) {
		line(problem.headline(), problem.byDefault() ? ReplySink.Tone.RED : ReplySink.Tone.YELLOW, broadcast);
		for (String text : problem.lines()) line("  " + text, ReplySink.Tone.WHITE, broadcast);
	}

	void revertStarting(long targetSeq) {
		line("Reverting the modpack to #" + targetSeq + "...", ReplySink.Tone.YELLOW, true);
	}

	void reverted(long start, ModpackExecutor.Reverted reverted) {
		headline(
				"REVERTED to #" + reverted.targetSeq(), start, "content token ", reverted.current().contentToken(),
				ReplySink.Tone.GREEN, true);
		warnings(reverted.warnings(), true);
		hostingFailure(reverted.hostingFailure());
	}

	void notesReplaced(long start, ModpackExecutor.NotesReplaced replaced) {
		line("NOTES REPLACED on #" + replaced.entry().seq() + elapsed(start), ReplySink.Tone.GREEN, true);
		line("Patch notes: " + firstLine(replaced.entry().notes()), ReplySink.Tone.GRAY, false);
		warnings(replaced.warnings(), true);
		hostingFailure(replaced.hostingFailure());
	}

	/** The preview the operator confirms: the target entry and the exact diff the confirmed revert publishes. */
	void revertTarget(GenerationStore.RevertPreview preview) {
		JournalEntry target = preview.target();
		detail(
				"Revert target", ReplySink.Tone.YELLOW, "#" + target.seq() + " " + target.createdAt(),
				ReplySink.Tone.WHITE, true);
		copyable(
				"Target content", ReplySink.Tone.WHITE, target.contentToken(), target.contentToken(),
				ReplySink.Tone.YELLOW, false);
		if (!target.notes().isBlank()) {
			line("Target patch notes: " + firstLine(target.notes()), ReplySink.Tone.GRAY, false);
		}
		JournalEntry.Summary changes = preview.summary();
		line(
				"Changes from current: +" + changes.added() + " added, " + changes.changed() + " changed, "
						+ changes.removed() + " removed",
				ReplySink.Tone.YELLOW, false);
	}

	void history(List<JournalEntry> history, Set<Long> restorable) {
		if (history.isEmpty()) {
			line("No published modpack content.", ReplySink.Tone.YELLOW, false);
			return;
		}
		for (JournalEntry entry : history) {
			line("ENTRY " + entry.seq() + " " + entry.createdAt(), ReplySink.Tone.WHITE, false);
			if (!restorable.contains(entry.seq())) {
				line("Its files were deleted, so you cannot revert to it.", ReplySink.Tone.GRAY, false);
			}
			copyable(
					"Content token", ReplySink.Tone.WHITE, shortToken(entry.contentToken()),
					shortToken(entry.contentToken()), ReplySink.Tone.YELLOW, false);
			JournalEntry.Summary summary = entry.summary();
			detail(
					"Changes", ReplySink.Tone.WHITE,
					"+" + summary.added() + " ~" + summary.changed() + " -" + summary.removed(), ReplySink.Tone.YELLOW,
					false);
			if (entry.restoreOf() >= 0) {
				detail("Restores", ReplySink.Tone.WHITE, "#" + entry.restoreOf(), ReplySink.Tone.YELLOW, false);
			}
			if (!entry.notes().isBlank()) line("Patch notes: " + firstLine(entry.notes()), ReplySink.Tone.GRAY, false);
		}
	}

	/** The generation is committed, but the live host still serves the previous view; the next publish, even an unchanged one, retries the swap. */
	void hostingFailure(Optional<Throwable> failure) {
		failure.ifPresent(
				cause -> line(
						"HOSTING SWAP FAILED: " + Throwables.detail(cause)
								+ ". The new version is saved, but players still get the previous one. Fix the cause, then run /automodpack generate again.",
						ReplySink.Tone.RED, true));
	}

	/** The one-line outcome of a generation: status, elapsed time and a short token that click-copies the full one. */
	private void headline(
			String status,
			long start,
			String tokenLabel,
			String token,
			ReplySink.Tone statusTone,
			boolean broadcast) {
		List<ReplySink.Segment> segments = new ArrayList<>();
		segments.add(ReplySink.Segment.text(status + elapsed(start), statusTone));
		segments.add(ReplySink.Segment.text(" - ", ReplySink.Tone.WHITE));
		segments.add(ReplySink.Segment.text(tokenLabel, ReplySink.Tone.WHITE));
		segments.add(ReplySink.Segment.copyable(shortToken(token), ReplySink.Tone.WHITE, token));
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
		line(diffLine.toString(), ReplySink.Tone.WHITE, broadcast);
		if (!detail) return;
		for (String change : state.diff().humanReadableChanges()) line("Change: " + change, ReplySink.Tone.GRAY, false);
		for (var exclusion : state.summary().excluded()) {
			line(
					String.format(
							Locale.ROOT, "Excluded: %s/%s - %s (%s)", exclusion.source().groupId(),
							exclusion.source().logicalPath(), exclusion.reason().name().toLowerCase(Locale.ROOT),
							exclusion.message()),
					ReplySink.Tone.GRAY, false);
		}
		state.patchNotesSource()
				.ifPresent(
						source -> line(
								"Patch notes: " + source.name().toLowerCase(Locale.ROOT), ReplySink.Tone.WHITE, false));
	}

	// ------------------------------------------------------------------ groups and storage

	void groupOverview(List<String> lines) {
		for (String text : lines) line(text, ReplySink.Tone.WHITE, false);
	}

	void groupUnknown(String groupId) {
		line("Unknown group id: " + groupId + ". Run /automodpack groups for the list.", ReplySink.Tone.RED, false);
	}

	void groupImport(GroupInspector.ImportResult result) {
		if (!result.imported().isEmpty()) {
			line(
					"Imported group(s) into server.toml: " + String.join(", ", result.imported()), ReplySink.Tone.GREEN,
					false);
			line("Run /automodpack generate to publish the updated group list.", ReplySink.Tone.GRAY, false);
		}
		if (!result.skipped().isEmpty()) {
			line("Skipped: " + String.join(", ", result.skipped()), ReplySink.Tone.YELLOW, false);
		}
		for (String warning : result.warnings()) line(warning, ReplySink.Tone.RED, false);
		if (result.imported().isEmpty() && result.skipped().isEmpty() && result.warnings().isEmpty()) {
			line("No undeclared non-empty group folders found under host-modpack/.", ReplySink.Tone.YELLOW, false);
		}
	}

	private void packFiles(LauncherPacks packs) {
		String mrpack = packs.mrpack().file().toString();
		copyable(
				"Modrinth App, Prism, ATLauncher and others", ReplySink.Tone.WHITE, mrpack, mrpack,
				ReplySink.Tone.YELLOW, false);
		String curseForge = packs.curseForge().file().toString();
		copyable("CurseForge app", ReplySink.Tone.WHITE, curseForge, curseForge, ReplySink.Tone.YELLOW, false);
	}

	void packsExported(ModpackExecutor.PacksExported exported) {
		LauncherPacks packs = exported.packs();
		line("Exported the modpack, for players to import into their launcher:", ReplySink.Tone.GREEN, true);
		packFiles(packs);
		line(
				"Players download " + packs.mrpack().linked() + " files of the .mrpack and "
						+ packs.curseForge().linked() + " files of the .zip from Modrinth or CurseForge. The other "
						+ packs.mrpack().embedded() + " and " + packs.curseForge().embedded() + " are inside.",
				ReplySink.Tone.GRAY, false);
		if (!packs.partialConfigs().isEmpty()) {
			line(
					"Left out merged config files (" + packs.partialConfigs().size()
							+ "), which only AutoModpack can apply: " + String.join(", ", packs.partialConfigs()),
					ReplySink.Tone.YELLOW, false);
		}
		if (!exported.leftOutGroups().isEmpty()) {
			line(
					"Left out groups that not every player gets by default: "
							+ String.join(", ", exported.leftOutGroups()),
					ReplySink.Tone.YELLOW, false);
		}
	}

	void storage(GenerationStore.StorageReport report) {
		line("Modpack storage", ReplySink.Tone.GREEN, false);
		detail(
				"Journal", ReplySink.Tone.WHITE,
				report.journalEntries() + " entries, " + report.journalBytes() + " bytes", ReplySink.Tone.YELLOW,
				false);
		detail(
				"Objects", ReplySink.Tone.WHITE, report.objectCount() + " files, " + report.objectBytes() + " bytes",
				ReplySink.Tone.YELLOW, false);
	}

	void storageCollected(GenerationStore.CollectionSummary result, int keep, boolean confirmed) {
		String kept = keep == 1 ? "only the current version" : "the newest " + keep + " versions";
		if (result.deletedObjects() == 0) {
			line("Nothing to delete when you keep " + kept + ".", ReplySink.Tone.GREEN, false);
			return;
		}
		String files = result.deletedObjects() + " files, " + ByteFormat.formatSize(result.deletedBytes());
		line(
				(confirmed ? "Deleted " : "This deletes ") + files + ", and keeps " + kept + ".",
				confirmed ? ReplySink.Tone.GREEN : ReplySink.Tone.YELLOW, false);
		if (result.lostVersions() > 0) {
			line("Older versions you can no longer revert to: " + result.lostVersions(), ReplySink.Tone.YELLOW, false);
		}
		if (!confirmed) {
			line(
					"Confirmation required: /automodpack generate storage collect " + (keep == 1 ? "" : keep + " ")
							+ "confirm",
					ReplySink.Tone.YELLOW, false);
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
