package pl.skidam.automodpack_core.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.HeadRequirementsException;
import pl.skidam.automodpack_core.modpack.generation.HeadRequires;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PackUpdatingException;
import pl.skidam.automodpack_core.protocol.SigningPinMismatchException;
import pl.skidam.automodpack_core.screen.Prompt.Action;
import pl.skidam.automodpack_core.screen.Prompt.Box;
import pl.skidam.automodpack_core.screen.Prompt.Field;
import pl.skidam.automodpack_core.screen.Prompt.Kind;
import pl.skidam.automodpack_core.screen.Prompt.Line;
import pl.skidam.automodpack_core.screen.Prompt.Literal;
import pl.skidam.automodpack_core.screen.Prompt.Match;
import pl.skidam.automodpack_core.screen.Prompt.Paragraph;
import pl.skidam.automodpack_core.screen.Prompt.ReturnTarget;
import pl.skidam.automodpack_core.screen.Prompt.Segments;
import pl.skidam.automodpack_core.screen.Prompt.Text;
import pl.skidam.automodpack_core.screen.Prompt.Tone;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The standard AutoModpack prompts, assembled as pure core values. Every word a standard prompt shows is built here,
 * so a wrong key or format-argument count fails a core test instead of a screen the player sees.
 */
public final class Prompts {
	/** The published security docs every in-game link points at; the path stays in step with docs/security.mdx. */
	public static final String SECURITY_DOCS_URL = "https://moddedmc.wiki/en/project/automodpack/latest/docs/security";

	public static final String CANCEL = "cancel";
	public static final String BACK = "back";
	public static final String RETRY = "retry";
	public static final String ALLOW = "allow";
	/** {@link #ALLOW} with the prompt's box ticked. */
	public static final String ALLOW_ALWAYS = "allowAlways";
	public static final String REFUSE = "refuse";
	public static final String CONTINUE = "continue";
	public static final String SYNC_NOW = "syncNow";
	public static final String SYNC_MODPACK = "syncModpack";
	public static final String JOIN_WITHOUT = "joinWithout";
	public static final String UPDATE = "update";
	public static final String VERIFY = "verify";
	public static final String SKIP = "skip";
	public static final String CONFIRM_SKIP = "confirmSkip";
	public static final String SWITCH = "switch";
	public static final String INSTALL_ANYWAY = "install_anyway";
	public static final String CHANGELOG = "changelog";
	public static final String TIMELINE = "timeline";
	public static final String MODPACKS = "modpacks";
	public static final String CONFIRM = "confirm";
	public static final String HOTWIRE_ACCEPT = "hotwireAccept";

	/** Messages that already say why, so the technical reason would only repeat them. */
	private static final Set<String> SAYS_WHY = Set.of(
			"automodpack.error.packUpdating", "automodpack.error.secretWithheld", "automodpack.error.emptyModpack",
			"automodpack.error.essentialRelay", "automodpack.error.oneClient", "automodpack.error.downloadRefused",
			"automodpack.error.proxySwallowedQueries", "automodpack.requires.body", "automodpack.collision.body");

	private Prompts() {}

	/** Whether {@code answer} allows what the prompt asked about, this once or always. */
	public static boolean accepts(String answer) {
		return ALLOW.equals(answer) || ALLOW_ALWAYS.equals(answer);
	}

	public static Prompt offer(String origin) {
		Draft draft = new Draft(Kind.OFFER, Text.of("automodpack.offer.title"), CANCEL);
		draft.header(displayOrigin(origin));
		draft.body(block("automodpack.offer.serverModpack"), block(Tone.MUTED, "automodpack.offer.syncAnytime"));
		draft.row(
				answer("automodpack.back", CANCEL), answer("automodpack.offer.joinWithout", JOIN_WITHOUT),
				answer("automodpack.offer.syncModpack", SYNC_MODPACK));
		return draft.duringLogin(JOIN_WITHOUT);
	}

	public static Prompt versionOffer(String serverAmVersion, String ourAmVersion, boolean canUpdate) {
		String serverVersion = orEmpty(serverAmVersion);
		Draft draft = new Draft(Kind.OFFER, Text.of("automodpack.versionOffer.title"), CANCEL);
		draft.body(
				block("automodpack.versionOffer.needs", serverVersion, orEmpty(ourAmVersion)),
				canUpdate ? block("automodpack.versionOffer.update")
						: block("automodpack.versionOffer.cannotUpdate", serverVersion));
		draft.row(answer("automodpack.back", CANCEL), answer("automodpack.offer.joinWithout", JOIN_WITHOUT));
		if (canUpdate) draft.add(answer("automodpack.versionOffer.updateButton", UPDATE));
		return draft.duringLogin(JOIN_WITHOUT);
	}

	public static Prompt requiresNewerMod(
			String serverVersion,
			String ourVersion,
			boolean offerUpdate,
			FailureDestination destination) {
		String server = orEmpty(serverVersion);
		String local = orEmpty(ourVersion);
		Draft draft = new Draft(Kind.OFFER, Text.of("automodpack.requires.title"), BACK);
		if (!server.isBlank()) {
			draft.body(block("automodpack.requires.bodyVersion", server, local));
		} else {
			draft.body(block("automodpack.requires.body"));
		}
		draft.body(
				offerUpdate ? block("automodpack.requires.updateOffer", server)
						: block("automodpack.requires.updateManually"));
		draft.row(answer("automodpack.back", BACK));
		if (offerUpdate) draft.add(answer("automodpack.versionOffer.updateButton", UPDATE));
		draft.returnTarget = returnTarget(destination);
		return draft.build();
	}

	/** SHA-1 collision screen: no "install anyway", names the file and any other holding instance folders, and explains both ways out. */
	public static Prompt collision(String fileName, List<String> ownerFolders, FailureDestination destination) {
		Draft draft = new Draft(Kind.FAILURE, Text.of("automodpack.collision.title"), BACK);
		draft.titleTone = Tone.CRITICAL;
		if (fileName != null && !fileName.isBlank()) draft.header(fileName);
		draft.body(block("automodpack.collision.body"));
		if (ownerFolders != null && !ownerFolders.isEmpty()) {
			draft.body(block(Tone.MUTED, "automodpack.collision.owners", String.join(", ", ownerFolders)));
		}
		draft.body(block("automodpack.collision.waysOut"));
		draft.row(answer("automodpack.back", BACK));
		draft.returnTarget = returnTarget(destination);
		return draft.build();
	}

	public static Prompt packBackwards(
			String modpackName,
			long previousHead,
			long newHead,
			boolean lostSha512,
			FailureDestination destination) {
		return packBackwards(modpackName, previousHead, newHead, lostSha512, true, newHead < previousHead, destination);
	}

	public static Prompt packBackwards(
			String modpackName,
			long previousHead,
			long newHead,
			boolean lostSha512,
			boolean offerAccept,
			boolean offerAlways,
			FailureDestination destination) {
		String name = modpackName == null || modpackName.isBlank() ? "Modpack" : modpackName;
		Draft draft = new Draft(Kind.OFFER, Text.of("automodpack.backwards.title"), BACK);
		draft.header(name);
		if (newHead < previousHead && lostSha512) {
			draft.body(block("automodpack.backwards.both", previousHead, newHead));
		} else if (lostSha512) {
			draft.body(block("automodpack.backwards.lostSha512"));
		} else {
			draft.body(block("automodpack.backwards.lowerHead", previousHead, newHead));
		}
		draft.body(block(Tone.MUTED, "automodpack.backwards.explain"));
		draft.row(answer("automodpack.backwards.keepCurrent", BACK));
		if (offerAccept) draft.add(answer("automodpack.backwards.accept", ALLOW));
		if (offerAccept && offerAlways) draft.box = new Box(Text.of("automodpack.backwards.always"), ALLOW_ALWAYS);
		draft.returnTarget = returnTarget(destination);
		return draft.build();
	}

	public static Prompt originChange(String modpackName, String approvedOrigins, String newOrigin) {
		Draft draft = new Draft(Kind.ORIGIN_CHANGE, Text.of("automodpack.originChange.title"), REFUSE);
		draft.body(
				block("automodpack.originChange.installed", modpackName, approvedOrigins),
				block("automodpack.originChange.nowServed", newOrigin), block("automodpack.originChange.explain"),
				block("automodpack.originChange.remember"));
		draft.row(answer("automodpack.originChange.refuse", REFUSE), answer("automodpack.originChange.allow", ALLOW));
		draft.holdsLogin = true;
		return draft.build();
	}

	public static Prompt detachedJoin(String modpackName, boolean headMatchesActive) {
		String name = orEmpty(modpackName);
		Draft draft = new Draft(Kind.DETACHED_JOIN, Text.of("automodpack.detached.title"), CONTINUE);
		if (!name.isBlank()) draft.header(name);
		draft.body(
				block("automodpack.detached.localState", name),
				headMatchesActive ? block("automodpack.detached.sameGeneration")
						: block(Tone.DANGER, "automodpack.detached.risk"),
				block("automodpack.detached.syncAnytime"));
		draft.row(
				answer("automodpack.detached.continueJoin", CONTINUE),
				answer("automodpack.detached.syncNow", SYNC_NOW));
		return draft.duringLogin(CONTINUE);
	}

	/** The screen for a failure: a cause the player can act on picks its own screen or words, anything else the caller's. */
	public static Prompt failure(FailureRequest request) {
		Throwable cause = request.cause();
		SigningPinMismatchException identity = Throwables.findCause(cause, SigningPinMismatchException.class);
		if (identity != null) {
			return identityMismatch(
					identity.getOrigin(), identity.getExpectedFingerprint(), identity.getPresentedFingerprint(),
					request.returnDestination());
		}
		Sha1CollisionException collision = Throwables.findCause(cause, Sha1CollisionException.class);
		if (collision != null) {
			return collision(collision.fileName(), collision.ownerFolders(), request.returnDestination());
		}
		HeadRequirementsException requires = Throwables.findCause(cause, HeadRequirementsException.class);
		if (requires != null) {
			String ourVersion = Environment.installed() == null ? "" : Environment.installed().modVersion();
			boolean offerUpdate = ScreenManager.canUpdateMod()
					&& HeadRequires.isNewer(requires.serverAutomodpackVersion(), ourVersion);
			return requiresNewerMod(
					requires.serverAutomodpackVersion(), ourVersion, offerUpdate, request.returnDestination());
		}
		HeadMovedBackwardsException backwards = Throwables.findCause(cause, HeadMovedBackwardsException.class);
		if (backwards != null) {
			boolean offerAccept = ScreenManager.canAcceptBackwards() && request.retryAction() != null;
			return packBackwards(
					backwards.modpackName(), backwards.previousJournalHead(), backwards.newJournalHead(),
					backwards.lostSha512(), offerAccept, backwards.followable(), request.returnDestination());
		}
		CertificatePinMismatchException mismatch = Throwables.findCause(cause, CertificatePinMismatchException.class);
		if (mismatch != null) {
			return pinMismatch(
					mismatch.getOrigin(), mismatch.getExpectedFingerprint(), mismatch.getPresentedFingerprint(),
					request.returnDestination());
		}
		if (Throwables.findCause(cause, PackUpdatingException.class) != null) {
			return error(withMessage(request, "automodpack.error.packUpdating"));
		}
		HttpStatusException status = Throwables.findCause(cause, HttpStatusException.class);
		if (status != null && status.isSecretWithheld()) {
			return error(withMessage(request, "automodpack.error.secretWithheld"));
		}
		if (status != null && status.isRefused() && !SAYS_WHY.contains(request.messageKey())) {
			return error(withMessage(request, "automodpack.error.downloadRefused"));
		}
		return error(request);
	}

	private static FailureRequest withMessage(FailureRequest request, String messageKey) {
		return new FailureRequest(
				request.cause(), messageKey, List.of(), request.category(), request.returnDestination(),
				request.retryAction(), request.diagnosticDetails());
	}

	public static Prompt error(FailureRequest request) {
		Draft draft = new Draft(Kind.FAILURE, Text.of("automodpack.error"), BACK);
		draft.titleTone = Tone.CRITICAL;
		draft.header(Text.of("automodpack.error.category", Text.of(request.category().translationKey())));
		draft.body(block(request.messageKey(), request.translationArguments()));
		if (!SAYS_WHY.contains(request.messageKey())) {
			draft.body(block(Tone.MUTED, "automodpack.error.reason", request.reason()));
		}
		draft.body(block(Tone.MUTED, "automodpack.error.details"));
		draft.row(
				Action.openLogs(Text.of("automodpack.error.openLogs")),
				Action.copy(Text.of("automodpack.error.copyDetails")));
		draft.row(answer("automodpack.back", BACK));
		if (request.retryAction() != null) draft.add(answer("automodpack.error.retry", RETRY));
		draft.copyText = new Literal(request.diagnosticText());
		draft.fullWidth = true;
		draft.parentAnswers = request.retryAction() == null ? Set.of(BACK) : Set.of(BACK, RETRY);
		draft.returnTarget = returnTarget(request.returnDestination());
		return draft.build();
	}

	public static Prompt pinMismatch(String origin, String expectedFingerprint, String presentedFingerprint) {
		return pinMismatch(origin, expectedFingerprint, presentedFingerprint, FailureDestination.CURRENT_SCREEN);
	}

	public static Prompt pinMismatch(
			String origin,
			String expectedFingerprint,
			String presentedFingerprint,
			FailureDestination destination) {
		String presented = orEmpty(presentedFingerprint);
		return mismatch(
				"automodpack.pinMismatch", "fingerprint", origin, expectedFingerprint, presented,
				fingerprintLine("automodpack.pinMismatch.presented", presented), "#certificate-mismatch", destination);
	}

	/**
	 * The server lost or changed the identity pinned for its address: its signed head is missing, invalid, or names
	 * another key. {@code presentedFingerprint} is null when the server proved no identity at all.
	 */
	public static Prompt identityMismatch(
			String origin,
			String expectedFingerprint,
			String presentedFingerprint,
			FailureDestination destination) {
		String presentedKey = "automodpack.identityMismatch.presented";
		Line presented = presentedFingerprint == null
				? segments(Text.of(presentedKey), new Literal(" "), Text.of("automodpack.identityMismatch.unsigned"))
				: fingerprintLine(presentedKey, presentedFingerprint);
		return mismatch(
				"automodpack.identityMismatch", "Server fingerprint", origin, expectedFingerprint,
				presentedFingerprint == null ? "none" : presentedFingerprint, presented, "#server-identity-mismatch",
				destination);
	}

	/** {@code what} names the fingerprint in the copied details, which stay English for bug reports. */
	private static Prompt mismatch(
			String keyPrefix,
			String what,
			String origin,
			String expectedFingerprint,
			String presentedFingerprint,
			Line presented,
			String docsAnchor,
			FailureDestination destination) {
		String originText = orEmpty(origin);
		String expected = orEmpty(expectedFingerprint);
		Draft draft = new Draft(Kind.PIN_MISMATCH, Text.of(keyPrefix + ".title"), BACK);
		draft.titleTone = Tone.CRITICAL;
		draft.header(originText);
		draft.body(
				block(keyPrefix + ".happened"),
				Paragraph.block(fingerprintLine(keyPrefix + ".pinned", expected), Tone.MUTED),
				Paragraph.line(presented, Tone.MUTED), block(keyPrefix + ".meaning"), block(keyPrefix + ".do"),
				block(Tone.DANGER, "automodpack.pinMismatch.dont"));
		draft.row(
				Action.copy(Text.of("automodpack.error.copyDetails")),
				Action.openUri(Text.of("automodpack.learnmore"), SECURITY_DOCS_URL + docsAnchor));
		draft.row(answer("automodpack.back", BACK));
		draft.copyText = new Literal(
				"Origin: " + originText + "\nExpected " + what + ": " + expected + "\nPresented " + what + ": "
						+ presentedFingerprint);
		draft.parentAnswers = Set.of(BACK);
		draft.returnTarget = returnTarget(destination);
		return draft.build();
	}

	/** The Verify step for a server that proves no Server fingerprint: it shows and accepts the certificate's. */
	public static Prompt fingerprintVerification(String fingerprint, String origin) {
		return fingerprintVerification(fingerprint, fingerprint, false, origin);
	}

	/**
	 * Shows {@code fingerprint}, a Server fingerprint when {@code serverFingerprint} and a certificate's otherwise; a
	 * paste matching any line of {@code accepted} verifies.
	 */
	public static Prompt fingerprintVerification(
			String fingerprint,
			String accepted,
			boolean serverFingerprint,
			String origin) {
		String expected = orEmpty(fingerprint);
		String originDisplay = displayOrigin(origin);
		String title = serverFingerprint ? "automodpack.validation.server.title" : "automodpack.validation.title";
		String label = serverFingerprint ? "automodpack.validation.fingerprint.label"
				: "automodpack.validation.certificate.label";
		Line fieldLabel = Text.of("automodpack.validation.fingerprint.field");
		// A pinned address carries the Server fingerprint, so only a server that proved one can be checked with it.
		Line placeholder = serverFingerprint ? new Literal(originDisplay + "#amp2=...") : fieldLabel;
		Draft draft = new Draft(Kind.VALIDATION, Text.of(title), CANCEL);
		draft.header(originDisplay);
		draft.body(block("automodpack.validation.identity.purpose"), block("automodpack.validation.identity.paste"));
		Line shown = segments(Text.of(label), new Literal(" " + NetUtils.shortenFingerprint(expected, 16)));
		draft.stack = List.of(Paragraph.line(shown, Tone.MUTED));
		draft.fieldHint = List.of(Paragraph.line(Text.of("automodpack.validation.identity.automatic"), Tone.MUTED));
		draft.field = new Field(
				fieldLabel, placeholder, new Literal(accepted == null ? expected : accepted), Match.FINGERPRINT,
				Text.of("automodpack.validation.failed"));
		draft.row(
				answer("automodpack.back", CANCEL),
				Action.openUri(Text.of("automodpack.learnmore"), SECURITY_DOCS_URL + "#make-the-screen-never-appear"),
				answer("automodpack.skip", SKIP), answer("automodpack.validation.verify", VERIFY));
		draft.holdsLogin = true;
		draft.parentAnswers = Set.of(CANCEL);
		draft.returnTarget = ReturnTarget.MULTIPLAYER;
		return draft.build();
	}

	public static Prompt skipVerification(String origin) {
		Line phrase = Text.of("automodpack.validation.skip.requiredText");
		Draft draft = new Draft(Kind.SKIP, Text.of("automodpack.validation.skip.title"), BACK);
		draft.header(displayOrigin(origin));
		draft.body(
				block("automodpack.validation.skip.warning1"), block("automodpack.validation.skip.warning2"),
				block(Tone.WARNING, "automodpack.validation.skip.instruction"));
		draft.stack = List.of(Paragraph.line(Text.of("automodpack.validation.skip.confirm.text", phrase), Tone.MUTED));
		draft.field = new Field(
				phrase, new Literal(""), phrase, Match.PHRASE, Text.of("automodpack.validation.skip.failed"));
		draft.row(answer("automodpack.back", BACK), answer("automodpack.skip", CONFIRM_SKIP));
		draft.holdsLogin = true;
		draft.enabledAfterSeconds = 10;
		return draft.build();
	}

	public static Prompt crossVersion(String titleKey, List<String> paragraphs, boolean canSwitch) {
		return crossVersion(titleKey, paragraphs, canSwitch, false);
	}

	/** A host built for other versions: switch the launcher instance for the next start, or install the pack now and switch by hand. */
	public static Prompt crossVersion(
			String titleKey,
			List<String> paragraphs,
			boolean canSwitch,
			boolean canInstallAnyway) {
		Draft draft = new Draft(Kind.CROSS_VERSION, Text.of(titleKey), BACK);
		for (String paragraph : paragraphs) draft.body(Paragraph.block(new Literal(paragraph), Tone.NORMAL));
		draft.row(answer("automodpack.back", BACK));
		if (canInstallAnyway) draft.add(answer("automodpack.crossVersion.installAnyway", INSTALL_ANYWAY));
		if (canSwitch) draft.add(answer("automodpack.crossVersion.switch", SWITCH));
		return draft.build();
	}

	public static Prompt restart(UpdateType updateType, Changelogs changelogs) {
		return restart(updateType, changelogs, LiveLoadStatus.UNAVAILABLE, false);
	}

	public static Prompt restart(
			UpdateType updateType,
			Changelogs changelogs,
			LiveLoadStatus liveLoad,
			boolean canContinueToGame) {
		LiveLoadStatus status = liveLoad == null ? LiveLoadStatus.UNAVAILABLE : liveLoad;
		boolean loadedLive = status.kind() == LiveLoadStatus.Kind.LOADED;
		boolean held = loadedLive && canContinueToGame;
		Draft draft = new Draft(Kind.RESTART, Text.of("automodpack.restart." + updateType), held ? CONTINUE : CANCEL);
		draft.holdsLogin = held;
		draft.body(
				loadedLive ? block(Tone.SUCCESS, "automodpack.restart.hotwireLoaded")
						: block("automodpack.restart.description"));
		switch (status.kind()) {
			case LOADED_WITH_OTHER_CHANGES -> draft.body(block(Tone.MUTED, "automodpack.restart.hotwireLoadedPartial"));
			case NOT_ACCEPTED -> draft.body(block(Tone.MUTED, "automodpack.restart.hotwireNotAccepted"));
			case BLOCKED -> draft.body(
					status.detail().isEmpty() ? block(Tone.WARNING, "automodpack.restart.hotwireBlockedGeneric")
							: block(Tone.WARNING, "automodpack.restart.hotwireBlocked", status.detail()));
			default -> {
			}
		}
		boolean hasChangelogs = changelogs != null && addChangelogs(draft, changelogs, loadedLive);
		// The side doors sit between the pair, so the screen keeps one row instead of a second one above it.
		draft.row();
		if (!loadedLive) draft.add(answer("automodpack.restart.cancel", CANCEL));
		// Continue finishes a held join, and switching or removing its pack underneath would break that join.
		if (!held) draft.add(answer("automodpack.packManager.button", MODPACKS));
		if (hasChangelogs) draft.add(answer("automodpack.changelog.view", CHANGELOG));
		Action last = answer("automodpack.restart.confirm", CONFIRM).withBold();
		if (loadedLive) last = answer("automodpack.restart.cancel", CANCEL);
		if (held) last = answer("automodpack.restart.continue", CONTINUE).withBold();
		draft.add(last);
		return draft.build();
	}

	/** Says what the update did; returns whether there is enough of it to open the changelog for. */
	private static boolean addChangelogs(Draft draft, Changelogs changelogs, boolean loadedLive) {
		ChangeSet.Summary summary = changelogs.changeSet().summary();
		int preserved = summary.preservedFiles();
		int first = draft.body.size();
		draft.diff("+", summary.addedFiles(), "added", Tone.SUCCESS, first);
		draft.diff("~", summary.modifiedFiles(), "modified", Tone.WARNING, first);
		draft.diff("-", summary.removedFiles(), "removed", Tone.DANGER, first);
		boolean changed = draft.body.size() > first;
		if (preserved > 0) {
			Line kept = Text.of("automodpack.summary.kind.kept", preserved);
			draft.body(new Paragraph(kept, Tone.MUTED, !changed));
		}
		draft.diff("!", summary.unsafeFiles(), "unsafe", Tone.DANGER, first);
		List<String> reasons = loadedLive ? List.of() : changelogs.restartReasons();
		if (!reasons.isEmpty()) draft.body(block(Tone.WARNING, "automodpack.restart.reasonsTitle"));
		for (String reason : reasons) {
			Object[] args = changelogs.restartReasonArgs(reason).toArray();
			draft.body(Paragraph.line(Text.of("automodpack.restart.reason." + reason, args), Tone.MUTED));
		}
		if (preserved > 0) {
			draft.body(block(Tone.MUTED, "automodpack.restart.preservedFiles", preserved));
			draft.row(Action.answer(Text.of("automodpack.management.preservedFilesCount", preserved), TIMELINE));
		}
		String notes = changelogs.latestPatchNotes();
		if (!notes.isBlank()) {
			draft.body(
					block(Tone.MUTED, "automodpack.patchNotes.latest"),
					Paragraph.line(new Prompt.Markdown(notes), Tone.NORMAL));
		}
		return changed || !notes.isBlank();
	}

	/**
	 * Hotwire's one-time opening prompt, framed by AutoModpack and drawn in AutoModpack's own theme from Hotwire's
	 * text. Only selecting the accept action accepts it; Esc and Cancel leave Hotwire's consent untouched.
	 */
	public static Prompt hotwireOpening(String titleText, List<String> lines, int waitSeconds, String acceptText) {
		String title = titleText == null || titleText.isBlank() ? "Hotwire" : titleText;
		String accept = acceptText == null || acceptText.isBlank() ? "OK" : acceptText;
		Draft draft = new Draft(Kind.TEXT, new Literal(title), CANCEL);
		draft.body(block("automodpack.hotwireOpening.lead"));
		for (String line : lines) {
			if (line != null && !line.isBlank()) draft.body(Paragraph.block(new Literal(line), Tone.NORMAL));
		}
		draft.body(block(Tone.MUTED, "automodpack.hotwireOpening.outcome"));
		draft.row(answer("automodpack.cancel", CANCEL), Action.answer(new Literal(accept), HOTWIRE_ACCEPT).withBold());
		draft.enabledAfterSeconds = Math.max(0, waitSeconds);
		draft.parentAnswers = Set.of(CANCEL);
		return draft.build();
	}

	private static Paragraph block(String key, Object... args) {
		return block(Tone.NORMAL, key, args);
	}

	private static Paragraph block(Tone tone, String key, Object... args) {
		return Paragraph.block(Text.of(key, args), tone);
	}

	private static Action answer(String labelKey, String answer) {
		return Action.answer(Text.of(labelKey), answer);
	}

	private static Line segments(Line... parts) {
		return new Segments(List.of(parts));
	}

	/** "Pinned certificate: 3f9a1c7b…e7f8091a" on one line; the full value is in Copy details. */
	private static Line fingerprintLine(String labelKey, String fingerprint) {
		return segments(Text.of(labelKey), new Literal(" " + NetUtils.shortenFingerprint(fingerprint)));
	}

	private static String orEmpty(String text) {
		return text == null ? "" : text;
	}

	private static String displayOrigin(String origin) {
		if (origin == null || origin.isBlank()) return "";
		return origin.endsWith(":25565") ? origin.substring(0, origin.length() - 6) : origin;
	}

	private static ReturnTarget returnTarget(FailureDestination destination) {
		return destination == FailureDestination.MULTIPLAYER ? ReturnTarget.MULTIPLAYER : ReturnTarget.CURRENT;
	}

	/** A prompt being put together; every field starts at what most prompts want. */
	private static final class Draft {
		private final Kind kind;
		private final Line title;
		private final String closeAnswer;
		private final List<Line> headers = new ArrayList<>();
		private final List<Paragraph> body = new ArrayList<>();
		private final List<List<Action>> rows = new ArrayList<>();
		private Tone titleTone = Tone.NORMAL;
		private List<Paragraph> stack = List.of();
		private List<Paragraph> fieldHint = List.of();
		private Field field;
		private Box box;
		private boolean holdsLogin;
		private int enabledAfterSeconds;
		private Line copyText;
		private boolean fullWidth;
		private Set<String> parentAnswers = Set.of();
		private ReturnTarget returnTarget = ReturnTarget.CURRENT;

		private Draft(Kind kind, Line title, String closeAnswer) {
			this.kind = kind;
			this.title = title;
			this.closeAnswer = closeAnswer;
		}

		private void header(String text) {
			header(new Literal(text));
		}

		private void header(Line line) {
			headers.add(line);
		}

		private void body(Paragraph... paragraphs) {
			body.addAll(List.of(paragraphs));
		}

		/** "+3 added", when there is something to count; the line at {@code first} opens the block. */
		private void diff(String sign, int count, String kindKey, Tone tone, int first) {
			if (count == 0) return;
			Line line = segments(new Literal(sign + count + " "), Text.of("automodpack.summary.kind." + kindKey));
			body.add(new Paragraph(line, tone, body.size() == first));
		}

		/** Starts a new row of buttons. */
		private void row(Action... actions) {
			rows.add(new ArrayList<>(List.of(actions)));
		}

		/** One more button at the end of the last row. */
		private void add(Action action) {
			rows.get(rows.size() - 1).add(action);
		}

		/** A question a held login waits on, where {@code goesOn} lets the join go on behind the prompt. */
		private Prompt duringLogin(String goesOn) {
			holdsLogin = true;
			parentAnswers = Set.of(goesOn);
			returnTarget = ReturnTarget.LOGIN;
			return build();
		}

		private Prompt build() {
			return new Prompt(
					kind, title, titleTone, headers, body, stack, fieldHint, rows, field, box, holdsLogin,
					enabledAfterSeconds, closeAnswer, copyText, fullWidth, parentAnswers, returnTarget);
		}
	}
}
