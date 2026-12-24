package pl.skidam.automodpack_core.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PackUpdatingException;
import pl.skidam.automodpack_core.protocol.SigningPinMismatchException;
import pl.skidam.automodpack_core.screen.Prompt.Action;
import pl.skidam.automodpack_core.screen.Prompt.ActionRow;
import pl.skidam.automodpack_core.screen.Prompt.Field;
import pl.skidam.automodpack_core.screen.Prompt.Header;
import pl.skidam.automodpack_core.screen.Prompt.Kind;
import pl.skidam.automodpack_core.screen.Prompt.Line;
import pl.skidam.automodpack_core.screen.Prompt.Match;
import pl.skidam.automodpack_core.screen.Prompt.Paragraph;
import pl.skidam.automodpack_core.screen.Prompt.ReturnTarget;
import pl.skidam.automodpack_core.screen.Prompt.Role;
import pl.skidam.automodpack_core.screen.Prompt.Segments;
import pl.skidam.automodpack_core.screen.Prompt.Text;
import pl.skidam.automodpack_core.screen.Prompt.Tone;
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

	private Prompts() {}

	public static Prompt offer(String origin) {
		return base(Kind.OFFER, Text.of("automodpack.offer.title"), Tone.NORMAL)
				.headers(List.of(new Header(new Prompt.Literal(displayOrigin(origin)), Tone.MUTED, false)))
				.body(
						List.of(
								Paragraph.block(Text.of("automodpack.offer.serverModpack"), Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.offer.syncAnytime"), Tone.MUTED)))
				.rows(
						List.of(
								ActionRow.footer(
										Action.answer(Text.of("automodpack.back"), Role.SECONDARY, CANCEL),
										Action.answer(
												Text.of("automodpack.offer.joinWithout"), Role.OPTIONAL, JOIN_WITHOUT),
										Action.answer(
												Text.of("automodpack.offer.syncModpack"), Role.PRIMARY, SYNC_MODPACK))))
				.holdsLogin(true)
				.closeAnswer(CANCEL)
				.parentAnswers(Set.of(JOIN_WITHOUT))
				.returnTarget(ReturnTarget.LOGIN)
				.build();
	}

	public static Prompt versionOffer(String serverAmVersion, String ourAmVersion, boolean canUpdate) {
		String serverVersion = serverAmVersion == null ? "" : serverAmVersion;
		String ourVersion = ourAmVersion == null ? "" : ourAmVersion;
		List<Paragraph> body = new ArrayList<>();
		body.add(Paragraph.block(Text.of("automodpack.versionOffer.needs", serverVersion, ourVersion), Tone.NORMAL));
		if (canUpdate) {
			body.add(Paragraph.block(Text.of("automodpack.versionOffer.update"), Tone.NORMAL));
		} else {
			body.add(Paragraph.block(Text.of("automodpack.versionOffer.cannotUpdate", serverVersion), Tone.NORMAL));
		}
		List<Action> footer = new ArrayList<>();
		footer.add(Action.answer(Text.of("automodpack.back"), Role.SECONDARY, CANCEL));
		footer.add(Action.answer(Text.of("automodpack.offer.joinWithout"), Role.OPTIONAL, JOIN_WITHOUT));
		if (canUpdate) {
			footer.add(Action.answer(Text.of("automodpack.versionOffer.updateButton"), Role.PRIMARY, UPDATE));
		}
		return base(Kind.OFFER, Text.of("automodpack.versionOffer.title"), Tone.NORMAL).body(body)
				.rows(List.of(ActionRow.footer(footer.toArray(Action[]::new))))
				.holdsLogin(true)
				.closeAnswer(CANCEL)
				.parentAnswers(Set.of(JOIN_WITHOUT))
				.returnTarget(ReturnTarget.LOGIN)
				.build();
	}

	public static Prompt originChange(String modpackName, String approvedOrigins, String newOrigin) {
		return base(Kind.ORIGIN_CHANGE, Text.of("automodpack.originChange.title"), Tone.NORMAL)
				.body(
						List.of(
								Paragraph.block(
										Text.of("automodpack.originChange.installed", modpackName, approvedOrigins),
										Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.originChange.nowServed", newOrigin), Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.originChange.explain"), Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.originChange.remember"), Tone.NORMAL)))
				.rows(
						List.of(
								ActionRow.footer(
										Action.answer(
												Text.of("automodpack.originChange.refuse"), Role.SECONDARY, REFUSE),
										Action.answer(Text.of("automodpack.originChange.allow"), Role.PRIMARY, ALLOW))))
				.holdsLogin(true)
				.closeAnswer(REFUSE)
				.build();
	}

	public static Prompt detachedJoin(String modpackName, boolean headMatchesActive) {
		String name = modpackName == null ? "" : modpackName;
		List<Header> headers = name.isBlank() ? List.of()
				: List.of(new Header(new Prompt.Literal(name), Tone.MUTED, false));
		return base(Kind.DETACHED_JOIN, Text.of("automodpack.detached.title"), Tone.NORMAL).headers(headers)
				.body(
						List.of(
								Paragraph.block(Text.of("automodpack.detached.localState", name), Tone.NORMAL),
								Paragraph.block(
										Text.of(
												headMatchesActive ? "automodpack.detached.sameGeneration"
														: "automodpack.detached.risk"),
										headMatchesActive ? Tone.NORMAL : Tone.DANGER),
								Paragraph.block(Text.of("automodpack.detached.syncAnytime"), Tone.NORMAL)))
				.rows(
						List.of(
								ActionRow.footer(
										Action.answer(
												Text.of("automodpack.detached.continueJoin"), Role.SECONDARY, CONTINUE),
										Action.answer(
												Text.of("automodpack.detached.syncNow"), Role.PRIMARY, SYNC_NOW))))
				.holdsLogin(true)
				.closeAnswer(CONTINUE)
				.parentAnswers(Set.of(CONTINUE))
				.returnTarget(ReturnTarget.LOGIN)
				.build();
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
		return error(request);
	}

	private static FailureRequest withMessage(FailureRequest request, String messageKey) {
		return new FailureRequest(
				request.cause(), messageKey, List.of(), request.category(), request.returnDestination(),
				request.retryAction(), request.diagnosticDetails());
	}

	public static Prompt error(FailureRequest request) {
		List<Action> footer = new ArrayList<>();
		footer.add(Action.answer(Text.of("automodpack.back"), Role.SECONDARY, BACK));
		if (request.retryAction() != null) {
			footer.add(Action.answer(Text.of("automodpack.error.retry"), Role.PRIMARY, RETRY));
		}
		return base(Kind.FAILURE, Text.of("automodpack.error"), Tone.CRITICAL).headers(
				List.of(
						new Header(
								Text.of("automodpack.error.category", Text.of(request.category().translationKey())),
								Tone.MUTED, false)))
				.body(
						List.of(
								Paragraph.block(
										Text.of(request.messageKey(), request.translationArguments()), Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.error.details"), Tone.MUTED)))
				.rows(
						List.of(
								ActionRow.auxiliary(
										Action.openLogs(Text.of("automodpack.error.openLogs")),
										Action.copy(Text.of("automodpack.error.copyDetails"))),
								ActionRow.footer(footer.toArray(Action[]::new))))
				.closeAnswer(BACK)
				.copyText(new Prompt.Literal(request.diagnosticText()))
				.fullWidth(true)
				.parentAnswers(request.retryAction() == null ? Set.of(BACK) : Set.of(BACK, RETRY))
				.returnTarget(returnTarget(request.returnDestination()))
				.build();
	}

	public static Prompt pinMismatch(String origin, String expectedFingerprint, String presentedFingerprint) {
		return pinMismatch(origin, expectedFingerprint, presentedFingerprint, FailureDestination.CURRENT_SCREEN);
	}

	public static Prompt pinMismatch(
			String origin,
			String expectedFingerprint,
			String presentedFingerprint,
			FailureDestination destination) {
		String originText = origin == null ? "" : origin;
		String expected = expectedFingerprint == null ? "" : expectedFingerprint;
		String presented = presentedFingerprint == null ? "" : presentedFingerprint;
		String copy = "Origin: " + originText + "\nExpected fingerprint: " + expected + "\nPresented fingerprint: "
				+ presented;
		return mismatch(
				"automodpack.pinMismatch.title", "automodpack.pinMismatch", "automodpack.pinMismatch.dont", originText,
				expected, fingerprintLine("automodpack.pinMismatch.presented", presented), copy,
				"#certificate-mismatch", destination);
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
		String originText = origin == null ? "" : origin;
		String expected = expectedFingerprint == null ? "" : expectedFingerprint;
		Line presented = presentedFingerprint == null
				? new Segments(
						List.of(
								Text.of("automodpack.identityMismatch.presented"), new Prompt.Literal(" "),
								Text.of("automodpack.identityMismatch.unsigned")))
				: fingerprintLine("automodpack.identityMismatch.presented", presentedFingerprint);
		String copy = "Origin: " + originText + "\nExpected Server fingerprint: " + expected
				+ "\nPresented Server fingerprint: " + (presentedFingerprint == null ? "none" : presentedFingerprint);
		return mismatch(
				"automodpack.identityMismatch.title", "automodpack.identityMismatch", "automodpack.pinMismatch.dont",
				originText, expected, presented, copy, "#server-identity-mismatch", destination);
	}

	private static Prompt mismatch(
			String titleKey,
			String bodyPrefix,
			String dontKey,
			String originText,
			String expected,
			Line presented,
			String copy,
			String docsAnchor,
			FailureDestination destination) {
		return base(Kind.PIN_MISMATCH, Text.of(titleKey), Tone.CRITICAL)
				.headers(List.of(new Header(new Prompt.Literal(originText), Tone.MUTED, false)))
				.body(
						List.of(
								Paragraph.block(Text.of(bodyPrefix + ".happened"), Tone.NORMAL),
								Paragraph.block(fingerprintLine(bodyPrefix + ".pinned", expected), Tone.MUTED),
								Paragraph.line(presented, Tone.MUTED),
								Paragraph.block(Text.of(bodyPrefix + ".meaning"), Tone.NORMAL),
								Paragraph.block(Text.of(bodyPrefix + ".do"), Tone.NORMAL),
								Paragraph.block(Text.of(dontKey), Tone.DANGER)))
				.rows(
						List.of(
								ActionRow.auxiliary(
										Action.copy(Text.of("automodpack.error.copyDetails")),
										Action.openUri(
												Text.of("automodpack.learnmore"), SECURITY_DOCS_URL + docsAnchor)),
								ActionRow.footer(Action.answer(Text.of("automodpack.back"), Role.SECONDARY, BACK))))
				.closeAnswer(BACK)
				.copyText(new Prompt.Literal(copy))
				.parentAnswers(Set.of(BACK))
				.returnTarget(returnTarget(destination))
				.build();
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
		String expected = fingerprint == null ? "" : fingerprint;
		String acceptable = accepted == null ? expected : accepted;
		String originDisplay = displayOrigin(origin);
		String title = serverFingerprint ? "automodpack.validation.server.title" : "automodpack.validation.title";
		String label = serverFingerprint ? "automodpack.validation.fingerprint.label"
				: "automodpack.validation.certificate.label";
		Line fieldLabel = Text.of("automodpack.validation.fingerprint.field");
		// A pinned address carries the Server fingerprint, so only a server that proved one can be checked with it.
		Line placeholder = serverFingerprint ? new Prompt.Literal(originDisplay + "#amp2=...") : fieldLabel;
		return base(Kind.VALIDATION, Text.of(title), Tone.NORMAL)
				.headers(List.of(new Header(new Prompt.Literal(originDisplay), Tone.MUTED, false)))
				.body(
						List.of(
								Paragraph.block(Text.of("automodpack.validation.identity.purpose"), Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.validation.identity.paste"), Tone.NORMAL)))
				.stack(
						List.of(
								Paragraph.line(
										new Segments(
												List.of(
														Text.of(label),
														new Prompt.Literal(
																" " + NetUtils.shortenFingerprint(expected, 16)))),
										Tone.MUTED)))
				.fieldHint(List.of(Paragraph.line(Text.of("automodpack.validation.identity.automatic"), Tone.MUTED)))
				.field(
						new Field(
								fieldLabel, placeholder, new Prompt.Literal(acceptable), Match.FINGERPRINT,
								Text.of("automodpack.validation.failed")))
				.rows(
						List.of(
								ActionRow.footer(
										Action.answer(Text.of("automodpack.back"), Role.SECONDARY, CANCEL),
										Action.openUri(
												Text.of("automodpack.learnmore"),
												SECURITY_DOCS_URL + "#make-the-screen-never-appear"),
										Action.answer(Text.of("automodpack.skip"), Role.OPTIONAL, SKIP),
										Action.answer(Text.of("automodpack.validation.verify"), Role.PRIMARY, VERIFY))))
				.holdsLogin(true)
				.closeAnswer(CANCEL)
				.parentAnswers(Set.of(CANCEL))
				.returnTarget(ReturnTarget.MULTIPLAYER)
				.build();
	}

	public static Prompt skipVerification(String origin) {
		Line phrase = Text.of("automodpack.validation.skip.requiredText");
		return base(Kind.SKIP, Text.of("automodpack.validation.skip.title"), Tone.NORMAL)
				.headers(List.of(new Header(new Prompt.Literal(displayOrigin(origin)), Tone.MUTED, false)))
				.body(
						List.of(
								Paragraph.block(Text.of("automodpack.validation.skip.warning1"), Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.validation.skip.warning2"), Tone.NORMAL),
								Paragraph.block(Text.of("automodpack.validation.skip.instruction"), Tone.WARNING)))
				.stack(List.of(Paragraph.line(Text.of("automodpack.validation.skip.confirm.text", phrase), Tone.MUTED)))
				.field(
						new Field(
								phrase, new Prompt.Literal(""), phrase, Match.PHRASE,
								Text.of("automodpack.validation.skip.failed")))
				.rows(
						List.of(
								ActionRow.footer(
										Action.answer(Text.of("automodpack.back"), Role.SECONDARY, BACK),
										Action.answer(Text.of("automodpack.skip"), Role.PRIMARY, CONFIRM_SKIP))))
				.holdsLogin(true)
				.enabledAfterSeconds(10)
				.closeAnswer(BACK)
				.build();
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
		List<Paragraph> body = new ArrayList<>();
		for (String paragraph : paragraphs) body.add(Paragraph.block(new Prompt.Literal(paragraph), Tone.NORMAL));
		List<Action> footer = new ArrayList<>();
		boolean offers = canSwitch || canInstallAnyway;
		footer.add(Action.answer(Text.of("automodpack.back"), offers ? Role.SECONDARY : Role.PRIMARY, BACK));
		if (canInstallAnyway) {
			footer.add(
					Action.answer(
							Text.of("automodpack.crossVersion.installAnyway"),
							canSwitch ? Role.SECONDARY : Role.PRIMARY, INSTALL_ANYWAY));
		}
		if (canSwitch) footer.add(Action.answer(Text.of("automodpack.crossVersion.switch"), Role.PRIMARY, SWITCH));
		return base(Kind.CROSS_VERSION, Text.of(titleKey), Tone.NORMAL).body(body)
				.rows(List.of(ActionRow.footer(footer.toArray(Action[]::new))))
				.closeAnswer(BACK)
				.build();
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
		List<Paragraph> body = new ArrayList<>();
		if (loadedLive) {
			body.add(Paragraph.block(Text.of("automodpack.restart.hotwireLoaded"), Tone.SUCCESS));
		} else {
			body.add(Paragraph.block(Text.of("automodpack.restart.description"), Tone.NORMAL));
			if (status.kind() == LiveLoadStatus.Kind.LOADED_WITH_OTHER_CHANGES) {
				body.add(Paragraph.block(Text.of("automodpack.restart.hotwireLoadedPartial"), Tone.MUTED));
			} else if (status.kind() == LiveLoadStatus.Kind.NOT_ACCEPTED) {
				body.add(Paragraph.block(Text.of("automodpack.restart.hotwireNotAccepted"), Tone.MUTED));
			} else if (status.kind() == LiveLoadStatus.Kind.BLOCKED) {
				body.add(
						Paragraph.block(
								status.detail().isEmpty() ? Text.of("automodpack.restart.hotwireBlockedGeneric")
										: Text.of("automodpack.restart.hotwireBlocked", status.detail()),
								Tone.WARNING));
			}
		}
		List<Action> auxiliary = new ArrayList<>();
		boolean hasChangelogs = false;
		if (changelogs != null) {
			ChangeSet.Summary summary = changelogs.changeSet().summary();
			int added = summary.addedFiles();
			int modified = summary.modifiedFiles();
			int removed = summary.removedFiles();
			int preserved = summary.preservedFiles();
			int unsafe = summary.unsafeFiles();
			boolean hasDiff = added > 0 || modified > 0 || removed > 0 || preserved > 0 || unsafe > 0;
			if (hasDiff) {
				boolean first = true;
				if (added > 0) {
					body.add(diff(first, "+" + added + " ", Text.of("automodpack.summary.kind.added"), Tone.SUCCESS));
					first = false;
				}
				if (modified > 0) {
					body.add(
							diff(
									first, "~" + modified + " ", Text.of("automodpack.summary.kind.modified"),
									Tone.WARNING));
					first = false;
				}
				if (removed > 0) {
					body.add(
							diff(first, "-" + removed + " ", Text.of("automodpack.summary.kind.removed"), Tone.DANGER));
					first = false;
				}
				if (preserved > 0) {
					body.add(
							first ? Paragraph.block(Text.of("automodpack.summary.kind.kept", preserved), Tone.MUTED)
									: Paragraph.line(Text.of("automodpack.summary.kind.kept", preserved), Tone.MUTED));
					first = false;
				}
				if (unsafe > 0) {
					body.add(diff(first, "!" + unsafe + " ", Text.of("automodpack.summary.kind.unsafe"), Tone.DANGER));
					first = false;
				}
			}
			List<String> reasons = changelogs.restartReasons();
			if (!loadedLive && !reasons.isEmpty()) {
				body.add(Paragraph.block(Text.of("automodpack.restart.reasonsTitle"), Tone.WARNING));
				for (String reason : reasons) {
					List<String> args = changelogs.restartReasonArgs(reason);
					body.add(
							Paragraph.line(
									args.isEmpty() ? Text.of("automodpack.restart.reason." + reason)
											: Text.of("automodpack.restart.reason." + reason, args.toArray()),
									Tone.MUTED));
				}
			}
			if (preserved > 0) {
				body.add(Paragraph.block(Text.of("automodpack.restart.preservedFiles", preserved), Tone.MUTED));
			}
			String notes = changelogs.latestPatchNotes();
			if (!notes.isBlank()) {
				body.add(Paragraph.block(Text.of("automodpack.patchNotes.latest"), Tone.MUTED));
				body.add(Paragraph.line(new Prompt.Markdown(notes), Tone.NORMAL));
			}
			hasChangelogs = added > 0 || modified > 0 || removed > 0 || !notes.isBlank();
			if (preserved > 0) {
				auxiliary.add(
						Action.answer(
								Text.of("automodpack.management.preservedFilesCount", preserved), Role.OPTIONAL,
								TIMELINE));
			}
		}
		List<ActionRow> rows = new ArrayList<>();
		if (!auxiliary.isEmpty()) rows.add(ActionRow.auxiliary(auxiliary.toArray(Action[]::new)));
		// The side doors sit between the pair, so the screen keeps one row instead of a second one above it.
		List<Action> footer = new ArrayList<>();
		Action modpacks = Action.answer(Text.of("automodpack.packManager.button"), Role.OPTIONAL, MODPACKS);
		if (loadedLive) {
			// Continue finishes a held join, and switching or removing its pack underneath would break that join.
			if (!canContinueToGame) footer.add(modpacks);
			if (hasChangelogs) {
				footer.add(Action.answer(Text.of("automodpack.changelog.view"), Role.OPTIONAL, CHANGELOG));
			}
			if (canContinueToGame) {
				footer.add(Action.answer(Text.of("automodpack.restart.continue"), Role.PRIMARY, CONTINUE).withBold());
			} else {
				footer.add(Action.answer(Text.of("automodpack.restart.cancel"), Role.PRIMARY, CANCEL));
			}
		} else {
			footer.add(Action.answer(Text.of("automodpack.restart.cancel"), Role.SECONDARY, CANCEL));
			footer.add(modpacks);
			if (hasChangelogs) {
				footer.add(Action.answer(Text.of("automodpack.changelog.view"), Role.OPTIONAL, CHANGELOG));
			}
			footer.add(Action.answer(Text.of("automodpack.restart.confirm"), Role.PRIMARY, CONFIRM).withBold());
		}
		rows.add(ActionRow.footer(footer.toArray(Action[]::new)));
		String closeAnswer = loadedLive && canContinueToGame ? CONTINUE : CANCEL;
		return base(Kind.RESTART, Text.of("automodpack.restart." + updateType), Tone.NORMAL).body(body)
				.rows(rows)
				.holdsLogin(loadedLive && canContinueToGame)
				.closeAnswer(closeAnswer)
				.build();
	}

	/** "Pinned certificate: 3f9a1c7b…e7f8091a" on one line; the full value is in Copy details. */
	private static Line fingerprintLine(String labelKey, String fingerprint) {
		return new Segments(
				List.of(Text.of(labelKey), new Prompt.Literal(" " + NetUtils.shortenFingerprint(fingerprint))));
	}

	private static Paragraph diff(boolean first, String prefix, Line kind, Tone tone) {
		return new Paragraph(new Segments(List.of(new Prompt.Literal(prefix), kind)), tone, first);
	}

	private static String displayOrigin(String origin) {
		if (origin == null || origin.isBlank()) return "";
		return origin.endsWith(":25565") ? origin.substring(0, origin.length() - 6) : origin;
	}

	private static ReturnTarget returnTarget(FailureDestination destination) {
		return destination == FailureDestination.MULTIPLAYER ? ReturnTarget.MULTIPLAYER : ReturnTarget.CURRENT;
	}

	/**
	 * Hotwire's one-time opening prompt, framed by AutoModpack and drawn in AutoModpack's own theme from Hotwire's
	 * text. Only selecting the accept action accepts it; Esc and Cancel leave Hotwire's consent untouched.
	 */
	public static Prompt hotwireOpening(String titleText, List<String> lines, int waitSeconds, String acceptText) {
		List<Paragraph> body = new ArrayList<>();
		body.add(Paragraph.block(Text.of("automodpack.hotwireOpening.lead"), Tone.NORMAL));
		for (String line : lines) {
			if (line == null || line.isBlank()) continue;
			body.add(Paragraph.block(new Prompt.Literal(line), Tone.NORMAL));
		}
		body.add(Paragraph.block(Text.of("automodpack.hotwireOpening.outcome"), Tone.MUTED));
		String title = titleText == null || titleText.isBlank() ? "Hotwire" : titleText;
		String accept = acceptText == null || acceptText.isBlank() ? "OK" : acceptText;
		return base(Kind.TEXT, new Prompt.Literal(title), Tone.NORMAL).body(body)
				.rows(
						List.of(
								ActionRow.footer(
										Action.answer(Text.of("automodpack.cancel"), Role.SECONDARY, CANCEL),
										Action.answer(new Prompt.Literal(accept), Role.PRIMARY, HOTWIRE_ACCEPT)
												.withBold())))
				.enabledAfterSeconds(Math.max(0, waitSeconds))
				.closeAnswer(CANCEL)
				.parentAnswers(Set.of(CANCEL))
				.returnTarget(ReturnTarget.CURRENT)
				.build();
	}

	private static Builder base(Kind kind, Line title, Tone titleTone) {
		return new Builder(kind, title, titleTone);
	}

	private static final class Builder {
		private final Kind kind;
		private final Line title;
		private final Tone titleTone;
		private List<Header> headers = List.of();
		private List<Paragraph> body = List.of();
		private List<Paragraph> stack = List.of();
		private List<Paragraph> fieldHint = List.of();
		private List<ActionRow> rows = List.of();
		private Field field;
		private boolean holdsLogin;
		private int enabledAfterSeconds;
		private String closeAnswer;
		private Line copyText;
		private boolean fullWidth;
		private Set<String> parentAnswers = Set.of();
		private ReturnTarget returnTarget = ReturnTarget.CURRENT;

		private Builder(Kind kind, Line title, Tone titleTone) {
			this.kind = kind;
			this.title = title;
			this.titleTone = titleTone;
		}

		private Builder headers(List<Header> headers) {
			this.headers = headers;
			return this;
		}

		private Builder body(List<Paragraph> body) {
			this.body = body;
			return this;
		}

		private Builder stack(List<Paragraph> stack) {
			this.stack = stack;
			return this;
		}

		private Builder fieldHint(List<Paragraph> fieldHint) {
			this.fieldHint = fieldHint;
			return this;
		}

		private Builder field(Field field) {
			this.field = field;
			return this;
		}

		private Builder rows(List<ActionRow> rows) {
			this.rows = rows;
			return this;
		}

		private Builder holdsLogin(boolean holdsLogin) {
			this.holdsLogin = holdsLogin;
			return this;
		}

		private Builder enabledAfterSeconds(int enabledAfterSeconds) {
			this.enabledAfterSeconds = enabledAfterSeconds;
			return this;
		}

		private Builder closeAnswer(String closeAnswer) {
			this.closeAnswer = closeAnswer;
			return this;
		}

		private Builder copyText(Line copyText) {
			this.copyText = copyText;
			return this;
		}

		private Builder fullWidth(boolean fullWidth) {
			this.fullWidth = fullWidth;
			return this;
		}

		private Builder parentAnswers(Set<String> parentAnswers) {
			this.parentAnswers = parentAnswers;
			return this;
		}

		private Builder returnTarget(ReturnTarget returnTarget) {
			this.returnTarget = returnTarget;
			return this;
		}

		private Prompt build() {
			return new Prompt(
					kind, title, titleTone, headers, body, stack, fieldHint, rows, field, holdsLogin,
					enabledAfterSeconds, closeAnswer, copyText, fullWidth, parentAnswers, returnTarget);
		}
	}
}
