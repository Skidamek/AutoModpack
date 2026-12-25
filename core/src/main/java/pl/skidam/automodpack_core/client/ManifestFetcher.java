package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.CertificateTrustCancelledException;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.LaneTrust;
import pl.skidam.automodpack_core.protocol.ManualVerify;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PackTransport.DocumentConditional;
import pl.skidam.automodpack_core.protocol.PackUpdatingException;
import pl.skidam.automodpack_core.protocol.SigningPinMismatchException;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ClientGenerationCatalog;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Throwables;

/** Fetches the server's head modpack document over one transfer session, conditionally on the locally installed hashes. */
public final class ManifestFetcher {
	private static final Logger LOGGER = LogManager.getLogger(ManifestFetcher.class);

	private ManifestFetcher() {}

	public enum ManifestFetchState {
		SUCCESS, OPERATION_FAILED, CONNECTION_FAILED
	}

	public record ManifestFetchResult(
			ManifestFetchState state,
			GenerationJsons.HeadDocumentFields content,
			PackTransport transport,
			Throwable failure) {
		public boolean successful() {
			return state == ManifestFetchState.SUCCESS;
		}
	}

	public static ManifestFetchResult requestServerModpackContent(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			boolean allowAskingUser,
			String selectedModpackId) {
		TransportAbandonment abandonment = new TransportAbandonment();
		try {
			// Non-interactive fetch: the budget is a best-effort surrender, not a hard bound - individual DNS, connect,
			// handshake and control phases carry their own absolute deadlines, while the abandonment closes whatever
			// transport the chain has opened if this outer surrender wins. A prompt owns the time, so only a
			// non-interactive wait has a budget.
			return await(
					requestServerModpackContentAsync(
							storage, connectionInfo, secret, allowAskingUser, selectedModpackId, abandonment),
					abandonment::abandon, allowAskingUser ? null : NetworkTimings.NONINTERACTIVE_MANIFEST_BUDGET);
		} catch (Exception e) {
			return new ManifestFetchResult(ManifestFetchState.CONNECTION_FAILED, null, null, Throwables.unwrap(e));
		}
	}

	/** One blocking wait over a fetch; a null budget waits for the prompt that owns the time. */
	static <T> T await(CompletableFuture<T> future, Runnable onTimeout, Duration budget) throws Exception {
		try {
			return budget == null ? future.get() : future.get(budget.toMillis(), TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			if (onTimeout != null) onTimeout.run();
			throw e;
		} catch (InterruptedException e) {
			// The caller may be gone, but whatever the chain already opened must still be closed.
			if (onTimeout != null) onTimeout.run();
			Thread.currentThread().interrupt();
			throw e;
		} catch (ExecutionException e) {
			Throwable cause = Throwables.unwrap(e);
			if (cause instanceof Exception exception) throw exception;
			throw new IOException(cause);
		}
	}

	// ---- Async versions (non-blocking, used by login packet flow) ----

	public static CompletableFuture<ManifestFetchResult> requestServerModpackContentAsync(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			boolean allowAskingUser,
			String selectedModpackId) {
		return requestServerModpackContentAsync(
				storage, connectionInfo, secret, allowAskingUser, selectedModpackId, new TransportAbandonment());
	}

	private static CompletableFuture<ManifestFetchResult> requestServerModpackContentAsync(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			Secrets.Secret secret,
			boolean allowAskingUser,
			String selectedModpackId,
			TransportAbandonment abandonment) {
		ManifestFetchState connectionFailedState = ManifestFetchState.CONNECTION_FAILED;
		if (!connectionInfo.isComplete()) {
			return CompletableFuture.completedFuture(
					new ManifestFetchResult(
							connectionFailedState, null, null,
							new IllegalArgumentException("Connection origin or endpoint is missing")));
		}

		CompletableFuture<ManifestFetchResult> fetch = DownloadClient
				.createAsync(
						connectionInfo, secret == null ? null : secret.secret(),
						manualValidationCallbackAsync(storage, connectionInfo, allowAskingUser))
				.thenCompose(transport -> {
					abandonment.opened.set(transport);
					return fetchModpackContentAsync(
							storage, connectionInfo, transport,
							ModpackId.isValid(selectedModpackId) ? selectedModpackId : null)
							.handle((fetched, error) -> {
								if (error != null || fetched == null) {
									transport.close();
									Throwable cause = error == null
											? new IOException("Server returned no usable modpack content")
											: Throwables.unwrap(error);
									ManifestFetchState state = classify(cause).serverUnreachable()
											? ManifestFetchState.CONNECTION_FAILED
											: ManifestFetchState.OPERATION_FAILED;
									return new ManifestFetchResult(state, null, null, cause);
								}
								return new ManifestFetchResult(ManifestFetchState.SUCCESS, fetched, transport, null);
							});
				})
				.exceptionally(error -> {
					Throwable cause = Throwables.unwrap(error);
					return new ManifestFetchResult(connectionFailedState, null, null, cause);
				});
		// The last word on abandonment: a completion that lands after the surrender (a lookup or body that outlived
		// its budget) closes the transport nobody consumed, instead of leaking it.
		return fetch.whenComplete((result, error) -> abandonment.closeIfAbandoned());
	}

	/**
	 * The non-interactive fetch's surrender handle: the opened transport reference plus the flag saying the budget gave
	 * up. On timeout the caller abandons, which closes whatever the reference holds; any chain completion after that
	 * closes the transport too, covering both a late client creation and a late successful result.
	 */
	private static final class TransportAbandonment {
		private final AtomicReference<PackTransport> opened = new AtomicReference<>();
		private final AtomicBoolean abandoned = new AtomicBoolean();

		void abandon() {
			abandoned.set(true);
			closeOpened();
		}

		/** The chain's last word: closes the transport when the surrender landed first; a normal completion was consumed by the caller. */
		void closeIfAbandoned() {
			if (abandoned.get()) closeOpened();
		}

		private void closeOpened() {
			PackTransport transport = opened.get();
			if (transport != null) transport.close();
		}
	}

	/**
	 * One conditional fetch of the head document and its journal vouch. A mirror the verified signature already names is
	 * not requested at all (see {@link Mirrors}); otherwise the mirror's sha1 rides along as the validator, and a match
	 * short-circuits the transfer or is confirmed by the body hash. Either way only the transfer is saved: every caller
	 * still verifies the local projection against the content, so a corrupted or removed file is repaired even when the
	 * server head never moved.
	 */
	private static CompletableFuture<GenerationJsons.HeadDocumentFields> fetchModpackContentAsync(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			DownloadClient transport,
			String selectedModpackId) {
		return fetchSignedContent(storage, connectionInfo, transport, selectedModpackId, true)
				.exceptionallyCompose(error -> {
					if (!(Throwables.unwrap(error) instanceof PackUpdatingException)) {
						return CompletableFuture.failedFuture(error);
					}
					LOGGER.warn(
							"The signed head from {} disagrees with the head or journal it served; fetching all three again without validators",
							connectionInfo.endpoint.getHostString());
					return fetchSignedContent(storage, connectionInfo, transport, selectedModpackId, false);
				});
	}

	/**
	 * One attempt under the content rule. {@code /head.sig} leads and is judged before any head byte is requested: under
	 * a signing pin it must verify under exactly that key, or the attempt is an identity mismatch and nothing is
	 * downloaded. A verified signature then vouches for the head and journal by SHA-256 before either reaches a mirror.
	 * The first attempt may use validators; the second, after a hash skew, fetches all three unconditionally.
	 */
	private static CompletableFuture<GenerationJsons.HeadDocumentFields> fetchSignedContent(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			DownloadClient transport,
			String selectedModpackId,
			boolean firstAttempt) {
		String pin = transport.signingPin();
		DownloadClient.HeadSignatureFetch initial = firstAttempt ? transport.consumeInitialHeadSignature() : null;
		CompletableFuture<DownloadClient.HeadSignatureFetch> headSignature = initial != null
				? CompletableFuture.completedFuture(initial)
				: fetchHeadSignature(transport);
		return headSignature.thenCompose(fetch -> {
			HeadSignature signature;
			try {
				signature = judgeSignature(connectionInfo, pin, fetch);
			} catch (SigningPinMismatchException mismatch) {
				return CompletableFuture.failedFuture(mismatch);
			}
			SignedHead signed = signature == null ? null
					: new SignedHead(
							signature, pin != null, fetch.lane(), firstAttempt, transport.shouldPersistSigningPin());
			return fetchContent(storage, connectionInfo, transport, selectedModpackId, firstAttempt, signed);
		});
	}

	/** What one verified {@code /head.sig} asks of the head and journal it travelled with. */
	private record SignedHead(
			HeadSignature signature,
			boolean required,
			LaneTrust lane,
			boolean firstAttempt,
			boolean persistSigningPin) {}

	/** A document the client already holds, in the shape of a 304: the mirror stands for it and is still hashed against the signature. */
	private static final DocumentFetch HELD_LOCALLY = new DocumentFetch(null, true, null);

	/**
	 * What the selected pack's mirrors stand in for. The sha1s are request validators, null when a mirror cannot vouch.
	 * A held document is exactly what the verified signature names, so asking for it could only return the same bytes.
	 * The head counts as held only while it is also the installed generation: a newer head that was fetched but never
	 * installed still needs downloads, so the server must accept the secret again before the client acts on it.
	 */
	private record Mirrors(String headSha1, String journalSha1, boolean headHeld, boolean journalHeld) {
		static final Mirrors NONE = new Mirrors(null, null, false, false);

		static Mirrors read(ClientStorage storage, String modpackId, SignedHead signed) {
			try {
				Path headFile = storage.historyHeadFile(modpackId);
				Path journalFile = storage.historyJournalFile(modpackId);
				GenerationJsons.HeadDocumentFields head = new PackMirror(storage).headDocument(modpackId);
				boolean hasJournal = Files.exists(journalFile, LinkOption.NOFOLLOW_LINKS);
				return new Mirrors(
						head == null ? null : HashUtils.getHash(headFile),
						hasJournal ? HashUtils.getHash(journalFile) : null,
						signed != null && head != null && installed(storage, head)
								&& sha256Hex(headFile).equals(signed.signature().headSha256()),
						signed != null && hasJournal
								&& sha256Hex(journalFile).equals(signed.signature().journalSha256()));
			} catch (IOException | RuntimeException e) {
				// A mirror that cannot be read costs only the optimization: the fetch proceeds unconditionally.
				LOGGER.warn("Cannot use cached modpack data for {}; fetching from the server", modpackId, e);
				return NONE;
			}
		}

		/** The policy counts beside the content token, because a publish that only changes the policy keeps the token. */
		private static boolean installed(ClientStorage storage, GenerationJsons.HeadDocumentFields head)
				throws IOException {
			ActivePointerView active = storage.activePointer();
			return active != null && active.belongsTo(head.policy.modpackId)
					&& active.contentToken().equals(head.contentToken) && active.manifestSha1().equals(head.policySha1);
		}
	}

	private static CompletableFuture<DownloadClient.HeadSignatureFetch> fetchHeadSignature(DownloadClient transport) {
		return transport.fetchHeadSignature().exceptionallyCompose(error -> {
			if (!classify(error).retryableLaneLoss()) return CompletableFuture.failedFuture(error);
			LOGGER.debug("The head signature fetch lost its lane; fetching it again on a fresh one", error);
			return transport.fetchHeadSignature();
		});
	}

	/**
	 * The identity half of the content rule. With a signing pin, a missing, malformed, unverifiable or foreign
	 * {@code /head.sig} is an identity mismatch. Without one, the signature is optional: an rc.8 server serves none, and
	 * an invalid one is ignored, exactly as before signing existed. Returns the verified signature, or null.
	 */
	static HeadSignature judgeSignature(
			ConnectionJsons.ConnectionInfo connectionInfo,
			String pin,
			DownloadClient.HeadSignatureFetch fetch) throws SigningPinMismatchException {
		String origin = AddressHelpers.formatAddress(connectionInfo.origin);
		if (fetch.body() == null) {
			if (pin != null) {
				throw new SigningPinMismatchException(origin, pin, null, "the server published no signed head");
			}
			return null;
		}
		HeadSignature signature;
		try {
			signature = HeadSignature.parse(fetch.body());
		} catch (GeneralSecurityException invalid) {
			if (pin != null) {
				throw new SigningPinMismatchException(
						origin, pin, null, "its signed head is invalid: " + invalid.getMessage());
			}
			LOGGER.warn("Ignoring the invalid signed head from {}: {}", origin, invalid.getMessage());
			return null;
		}
		if (pin != null && !pin.equals(signature.fingerprint())) {
			throw new SigningPinMismatchException(
					origin, pin, signature.fingerprint(), "its signed head names a different key");
		}
		return signature;
	}

	private static CompletableFuture<GenerationJsons.HeadDocumentFields> fetchContent(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			PackTransport transport,
			String selectedModpackId,
			boolean conditional,
			SignedHead signed) {
		final HostValidatorCache validators = HostValidatorCache.load(storage);
		final InetSocketAddress endpoint = connectionInfo.endpoint;
		final Mirrors mirrors = selectedModpackId != null && conditional
				? Mirrors.read(storage, selectedModpackId, signed)
				: Mirrors.NONE;
		final String headExpected = mirrors.headSha1();
		final String journalExpected = mirrors.journalSha1();
		// The host's own cached etag rides behind the vouched sha1 (never alone - a 304 must always stand for "the
		// vouched mirror is current"), so foreign hosts whose ETags are not our sha1 can answer 304 too.
		DocumentConditional headConditional = headExpected == null ? null
				: new DocumentConditional(headExpected, validators.get(endpoint, GenerationHosting.HEAD_DOCUMENT_KEY));
		DocumentConditional journalConditional = journalExpected == null ? null
				: new DocumentConditional(journalExpected, validators.get(endpoint, GenerationHosting.JOURNAL_KEY));

		// When the mirror vouches, the journal request is decided before either request is sent, so it pipelines behind
		// the head: a matching pair answers in one round trip, and a moved head still hands back the journal that head
		// wants - the same request the sequential chain would have issued after parsing. The head leads the wire: it is
		// the gate whose answer decides everything else, and on a close-framed host its body ends the lane only after
		// both requests are in flight.
		Path headTemp = newFetchTemp(storage.modpackContentTempFile());
		CompletableFuture<DocumentFetch> headFetched = mirrors.headHeld()
				? CompletableFuture.completedFuture(HELD_LOCALLY)
				: fetchHead(transport, headTemp, headConditional);
		CompletableFuture<DocumentFetch> journalFetched;
		if (mirrors.journalHeld()) {
			journalFetched = CompletableFuture.completedFuture(HELD_LOCALLY);
		} else if (headExpected == null) {
			journalFetched = null;
		} else {
			journalFetched = fetchPipelinedJournal(transport, storage, journalConditional);
		}
		return headFetched
				.thenComposeAsync(
						fetch -> applyFetchedHead(
								storage, connectionInfo, transport, selectedModpackId, headExpected, journalExpected,
								journalFetched, fetch, validators, signed),
						DownloadClient.NET_EXECUTOR)
				.whenComplete((ignored, error) -> deleteFetchTemp(headTemp))
				.exceptionallyCompose(error -> {
					// A held head used no lane: what failed is the journal, which already had its own fresh-lane retry.
					if (mirrors.headHeld() || !classify(error).retryableLaneLoss()) {
						return CompletableFuture.failedFuture(error);
					}
					LOGGER.debug(
							"The head fetch lost its lane; fetching head and journal sequentially on a fresh one",
							error);
					Path retryTemp = newFetchTemp(storage.modpackContentTempFile());
					return fetchHead(transport, retryTemp, headConditional)
							.thenComposeAsync(
									fetch -> applyFetchedHead(
											storage, connectionInfo, transport, selectedModpackId, headExpected,
											journalExpected,
											mirrors.journalHeld() ? CompletableFuture.completedFuture(HELD_LOCALLY)
													: fetchJournal(transport, storage, journalConditional),
											fetch, validators, signed),
									DownloadClient.NET_EXECUTOR)
							.whenComplete((ignored, failure) -> deleteFetchTemp(retryTemp));
				});
	}

	private static CompletableFuture<DocumentFetch> fetchHead(
			PackTransport transport,
			Path temp,
			DocumentConditional headConditional) {
		return transport.downloadDocument(
				GenerationHosting.HEAD_DOCUMENT_KEY.getBytes(StandardCharsets.UTF_8), temp, headConditional,
				(IntConsumer) null);
	}

	/** The two independent wire verdicts a failure carries: whether the host was reachable, and whether the failed lane can be re-issued. */
	public record Failure(boolean serverUnreachable, boolean retryableLaneLoss) {}

	/**
	 * One cause-chain walk answers both questions. Reachability can hide behind completion wrappers and nested causes,
	 * while lane recovery is about the failure the transfer actually threw: only a top-level IO failure that is not a
	 * refused or unresolved route, a rejected secret, or a missing document can be re-issued on a fresh lane.
	 */
	public static Failure classify(Throwable error) {
		Throwable cause = Throwables.unwrap(error);
		boolean unreachable = false;
		for (Throwable current = cause; current != null; current = current.getCause()) {
			if (current instanceof ConnectException || current instanceof UnknownHostException
					|| current instanceof NoRouteToHostException || current instanceof SocketTimeoutException
					|| current instanceof TimeoutException || current instanceof SocketException) {
				unreachable = true;
				break;
			}
		}
		boolean laneLoss = cause instanceof IOException && !(cause instanceof PackUpdatingException)
				&& !(cause instanceof ConnectException) && !(cause instanceof UnknownHostException)
				&& !(cause instanceof NoRouteToHostException)
				&& HttpStatusException.verdictOf(cause) != HttpStatusException.Verdict.UNAUTHORIZED
				&& HttpStatusException.verdictOf(cause) != HttpStatusException.Verdict.MISSING;
		return new Failure(unreachable, laneLoss);
	}

	/** One full journal fetch into a temp of its own; the winner's caller deletes it after its last consumer has run. */
	private static CompletableFuture<DocumentFetch> fetchJournal(
			PackTransport transport,
			ClientStorage storage,
			DocumentConditional journalConditional) {
		Path temp = newFetchTemp(storage.journalTempFile());
		return transport
				.downloadDocument(
						GenerationHosting.JOURNAL_KEY.getBytes(StandardCharsets.UTF_8), temp, journalConditional,
						(IntConsumer) null)
				.whenComplete((fetch, error) -> {
					// A success is consumed and deleted by its caller; a failure has no consumer, so it cleans up after itself.
					if (error != null) deleteFetchTemp(temp);
				});
	}

	/** A fresh temp per attempt: neither a retry nor another fetch running beside this one ever shares its bytes. */
	private static Path newFetchTemp(Path base) {
		return base.resolveSibling(base.getFileName() + "." + UUID.randomUUID() + DurableFiles.TEMPORARY_SUFFIX);
	}

	/**
	 * The pipelined journal fetch shares the head's lane, and a close-framed head body ends at EOF and spends that lane,
	 * so the pipelined journal response never parses behind it. One re-issue on a fresh lane recovers it; a status
	 * verdict (a rejected secret, a missing document) is the server's answer and never retries.
	 */
	private static CompletableFuture<DocumentFetch> fetchPipelinedJournal(
			PackTransport transport,
			ClientStorage storage,
			DocumentConditional journalConditional) {
		return fetchJournal(transport, storage, journalConditional).exceptionallyCompose(error -> {
			Throwable cause = Throwables.unwrap(error);
			if (!classify(error).retryableLaneLoss()) return CompletableFuture.failedFuture(error);
			LOGGER.debug("The pipelined journal fetch lost its lane; fetching the journal again on a fresh one", cause);
			return fetchJournal(transport, storage, journalConditional);
		});
	}

	private static void deleteFetchTemp(Path file) {
		if (file == null) return;
		try {
			Files.deleteIfExists(file);
		} catch (IOException e) {
			LOGGER.warn("Failed to remove the temporary download {}", file, e);
		}
	}

	/**
	 * The hash half of the content rule, run before any mirror write: a verified signature must vouch for the exact head
	 * and journal bytes (served, or the mirror's when a validator matched). A skew on the first attempt asks for one
	 * unconditional refetch; on the second it is "the pack is being updated" when the pin requires the signature, and
	 * otherwise only costs the ratchet. A pinless signature that vouches over a BOUND lane pins its key (the ratchet).
	 */
	private static CompletableFuture<GenerationJsons.HeadDocumentFields> applyFetchedHead(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			PackTransport transport,
			String selectedModpackId,
			String headExpected,
			String journalExpected,
			CompletableFuture<DocumentFetch> journalFetched,
			DocumentFetch fetch,
			HostValidatorCache validators,
			SignedHead signed) {
		if (signed == null) {
			return applyVerifiedHead(
					storage, connectionInfo, transport, selectedModpackId, headExpected, journalExpected,
					journalFetched, fetch, validators);
		}
		CompletableFuture<DocumentFetch> requested = journalFetched;
		if (requested == null) {
			requested = fetchJournal(
					transport, storage,
					journalExpected == null ? null
							: new DocumentConditional(
									journalExpected,
									validators.get(connectionInfo.endpoint, GenerationHosting.JOURNAL_KEY)));
		}
		CompletableFuture<DocumentFetch> journal = requested;
		return journal.handle((journalFetch, journalError) -> {
			if (journalError != null) {
				// Without a journal nothing can vouch; a pinless signature leaves the old tolerance in charge.
				if (signed.required()) {
					return CompletableFuture.<GenerationJsons.HeadDocumentFields>failedFuture(journalError);
				}
				return applyVerifiedHead(
						storage, connectionInfo, transport, selectedModpackId, headExpected, journalExpected, journal,
						fetch, validators);
			}
			boolean vouched;
			try {
				Path head = fetch.unchanged() && fetch.path() == null ? storage.historyHeadFile(selectedModpackId)
						: fetch.path();
				Path journalBytes = journalFetch.unchanged() && journalFetch.path() == null
						? storage.historyJournalFile(selectedModpackId)
						: journalFetch.path();
				vouched = sha256Hex(head).equals(signed.signature().headSha256())
						&& sha256Hex(journalBytes).equals(signed.signature().journalSha256());
			} catch (IOException | RuntimeException e) {
				deleteFetchTemp(journalFetch.path());
				return CompletableFuture.<GenerationJsons.HeadDocumentFields>failedFuture(e);
			}
			if (!vouched) {
				deleteFetchTemp(journalFetch.path());
				if (signed.firstAttempt() || signed.required()) {
					return CompletableFuture.<GenerationJsons.HeadDocumentFields>failedFuture(
							new PackUpdatingException(AddressHelpers.formatAddress(connectionInfo.origin)));
				}
				LOGGER.warn(
						"The signed head from {} still disagrees with the served head or journal; not pinning its key",
						connectionInfo.endpoint.getHostString());
			} else
				if ((!signed.required() && signed.lane() == LaneTrust.BOUND
						&& leafPinPersisted(storage, connectionInfo)) || signed.persistSigningPin()) {
							ratchet(storage, connectionInfo, signed.signature());
						}
			return applyVerifiedHead(
					storage, connectionInfo, transport, selectedModpackId, headExpected, journalExpected,
					CompletableFuture.completedFuture(journalFetch), fetch, validators);
		}).thenCompose(next -> next);
	}

	/**
	 * A Direct Connect {@code #amp1=} pin is session-only and never imports trust. A session with no leaf pin (CA,
	 * DNS, or Verify/Skip, which already saved the leaf) or a saved leaf pin in {@code known-hosts.json} may ratchet.
	 */
	private static boolean leafPinPersisted(ClientStorage storage, ConnectionJsons.ConnectionInfo connectionInfo) {
		if (connectionInfo.expectedFingerprint == null) return true;
		try {
			ConnectionJsons.CertificateTrustEntry saved = OriginTrustStore.get(storage, connectionInfo.origin);
			return saved != null && connectionInfo.expectedFingerprint.equals(saved.fingerprint);
		} catch (IOException e) {
			LOGGER.warn("Could not read known-hosts to check whether the leaf pin is saved", e);
			return false;
		}
	}

	/** A verified signed head over a BOUND lane or an unsigned DNS {@code amp2} first join pins its key for the origin: from here on every fetch must verify under it. */
	private static void ratchet(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			HeadSignature signature) {
		try {
			OriginTrustStore.saveSigner(
					storage, connectionInfo.origin, signature.fingerprint(), ConnectionJsons.Reason.RATCHET);
			LOGGER.info(
					"Pinned Server fingerprint {} for {}", NetUtils.shortenFingerprint(signature.fingerprint()),
					AddressHelpers.formatAddress(connectionInfo.origin));
		} catch (IOException e) {
			// The ratchet is a strengthening, never a gate: this fetch stays as safe as it was without it.
			LOGGER.warn(
					"Could not save the Server fingerprint for {}", AddressHelpers.formatAddress(connectionInfo.origin),
					e);
		}
	}

	private static String sha256Hex(Path file) throws IOException {
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("every JDK ships SHA-256", e);
		}
		try (InputStream in = Files.newInputStream(file)) {
			byte[] buffer = new byte[64 * 1024];
			for (int read; (read = in.read(buffer)) > 0;) digest.update(buffer, 0, read);
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	/** Applies one head fetch answer: parses the served or mirrored document, writes a fresh fetch through to the mirror, then syncs the journal vouch. */
	private static CompletableFuture<GenerationJsons.HeadDocumentFields> applyVerifiedHead(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			PackTransport transport,
			String selectedModpackId,
			String headExpected,
			String journalExpected,
			CompletableFuture<DocumentFetch> journalFetched,
			DocumentFetch fetch,
			HostValidatorCache validators) {
		InetSocketAddress endpoint = connectionInfo.endpoint;
		GenerationJsons.HeadDocumentFields content;
		ClientGenerationCatalog.FetchedHeadPin pinned = null;
		if (fetch.unchanged()) {
			// The validator is the only thing that can make UNCHANGED a truthful answer; anything else is a broken or
			// hostile server, and no mirror may be trusted on its word.
			if (headExpected == null) {
				return CompletableFuture
						.failedFuture(new IOException("Server answered UNCHANGED to an unconditional head request"));
			}
			// A conditional match: the server sent nothing, or it ignored the validator and the body hashed to the
			// expectation - either way the mirror holds exactly those bytes, so the content reads from there. A body
			// that did arrive verified the mirror byte-for-byte, so its etag is cacheable.
			Path source = fetch.path() != null ? fetch.path() : storage.historyHeadFile(selectedModpackId);
			content = ModpackContentTools.readHeadDocument(source);
			if (fetch.path() != null) validators.put(endpoint, GenerationHosting.HEAD_DOCUMENT_KEY, fetch.etag());
		} else {
			LOGGER.info("Fetched modpack data from the server");
			content = ModpackContentTools.readHeadDocument(fetch.path());
			if (content != null) {
				try {
					// Pin the fetched policy and waiting track before the policy bytes reach the CAS or the mirror swaps.
					pinned = new ClientGenerationCatalog(storage).pinFetchedHead(content);
					// Write-through before the caller's temp deletion; the swap moves the temp into the mirror.
					new PackMirror(storage).replaceHeadFrom(fetch.path());
					// The mirror now holds the served bytes, so the served etag stands for them and may be replayed.
					validators.put(endpoint, GenerationHosting.HEAD_DOCUMENT_KEY, fetch.etag());
				} catch (IOException | RuntimeException e) {
					closePin(pinned);
					if (journalFetched != null) {
						journalFetched.whenComplete(
								(journal, error) -> deleteFetchTemp(journal == null ? null : journal.path()));
					}
					return CompletableFuture.failedFuture(e);
				}
			}
		}
		if (content == null) {
			closePin(pinned);
			// The pipelined journal fetch, if any, lands with nobody to consume it: sweep its temp once it settles.
			if (journalFetched != null) {
				journalFetched
						.whenComplete((journal, error) -> deleteFetchTemp(journal == null ? null : journal.path()));
			}
			return CompletableFuture.completedFuture(null);
		}
		if (pinned == null) {
			try {
				pinned = new ClientGenerationCatalog(storage).pinFetchedHead(content);
			} catch (IOException | RuntimeException e) {
				if (journalFetched != null) {
					journalFetched
							.whenComplete((journal, error) -> deleteFetchTemp(journal == null ? null : journal.path()));
				}
				return CompletableFuture.failedFuture(e);
			}
		}
		ClientGenerationCatalog.FetchedHeadPin heldPin = pinned;
		CompletableFuture<Boolean> journalSync = syncJournalMirror(
				storage, connectionInfo, transport, content, journalExpected, journalFetched, validators);
		CompletableFuture<Boolean> handedOff = journalSync.whenComplete((journalRefetched, journalError) -> {
			closePin(heldPin);
		});
		if (!fetch.unchanged()) return handedOff.thenApply(journalRefetched -> content);
		// The validator matched, so the head mirror - and the journal that vouched for it - already hold what the
		// server serves: a journal fetch that keeps failing even after its fresh-lane re-issue must not discard a
		// good head. The callers still verify the local projection against the content, which is what repairs a
		// corrupted or removed mirror.
		return handedOff.handle((journalRefetched, journalError) -> {
			if (journalError != null) {
				LOGGER.warn(
						"The journal fetch for modpack {} kept failing; keeping the current head mirror without its journal sync",
						selectedModpackId, Throwables.unwrap(journalError));
			}
			return content;
		});
	}

	private static void closePin(ClientGenerationCatalog.FetchedHeadPin pin) {
		if (pin == null) return;
		try {
			pin.close();
		} catch (IOException e) {
			LOGGER.warn("Could not hand the fetched head pin over to the ownership receipt", e);
		}
	}

	/**
	 * After a successful head fetch the pack's durable history artifacts must vouch for it: the head policy document
	 * is stored in the client CAS under its own hash (the mirror's entries name it), and the journal is synced even
	 * when the content token is unchanged, because head notes can be replaced without a new generation. The whole
	 * journal file is fetched under the reserved key - conditionally when the mirror's own hash can serve as the
	 * validator - and swapped in whole. A journal fetch already pipelined beside the head request is the same request
	 * this method would have issued. Returns whether the journal was actually refetched.
	 */
	private static CompletableFuture<Boolean> syncJournalMirror(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			PackTransport transport,
			GenerationJsons.HeadDocumentFields content,
			String journalExpected,
			CompletableFuture<DocumentFetch> journalFetched,
			HostValidatorCache validators) {
		if (content == null) return CompletableFuture.completedFuture(false);
		String modpackId;
		PackMirror mirror = new PackMirror(storage);
		try {
			modpackId = ModpackId.requireValid(content.policy.modpackId);
		} catch (RuntimeException e) {
			if (journalFetched != null) {
				journalFetched
						.whenComplete((journal, error) -> deleteFetchTemp(journal == null ? null : journal.path()));
			}
			return CompletableFuture.failedFuture(e);
		}
		if (journalFetched == null) {
			journalFetched = fetchJournal(
					transport, storage,
					journalExpected == null ? null
							: new DocumentConditional(
									journalExpected,
									validators.get(connectionInfo.endpoint, GenerationHosting.JOURNAL_KEY)));
		}
		return journalFetched.thenComposeAsync(fetch -> {
			try {
				if (fetch.unchanged() && journalExpected == null) {
					throw new IOException("Server answered UNCHANGED to an unconditional journal request");
				}
				// A conditional match means the served journal equals the mirror's own bytes: nothing to replace.
				if (!fetch.unchanged()) {
					LOGGER.info("Fetched modpack history from the server for {}", modpackId);
					mirror.replaceJournalFrom(modpackId, fetch.path());
					// The mirror now holds the served bytes, so the served etag stands for them and may be replayed.
					validators.put(connectionInfo.endpoint, GenerationHosting.JOURNAL_KEY, fetch.etag());
				}
				return CompletableFuture.completedFuture(!fetch.unchanged());
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			} finally {
				// A conditional match wrote nothing; a fresh journal was moved into the mirror, so this is already gone.
				deleteFetchTemp(fetch.path());
			}
		}, DownloadClient.NET_EXECUTOR);
	}

	/**
	 * The player's Verify step for one unvouched certificate: a stored pin for exactly this certificate answers at once;
	 * otherwise the player compares the offered fingerprint, and accepting saves the certificate pin plus the Server
	 * fingerprint when the step offered one.
	 */
	static Function<ManualVerify, CompletableFuture<Boolean>> manualValidationCallbackAsync(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			boolean allowAskingUser) {
		String originHost = connectionInfo.origin.getHostString();
		return verify -> {
			if (storedPinMatches(storage, connectionInfo.origin, verify.certificateFingerprint())) {
				return CompletableFuture.completedFuture(true);
			}

			LOGGER.warn(
					"First contact with AutoModpack endpoint {}:{} for Minecraft server {}: its certificate {} must be trusted by the player or a published fingerprint",
					connectionInfo.endpoint.getHostString(), connectionInfo.endpoint.getPort(), originHost,
					verify.certificateFingerprint());
			if (allowAskingUser) return askUserAboutCertificateAsync(storage, connectionInfo, verify);

			return CompletableFuture.completedFuture(false);
		};
	}

	private static boolean storedPinMatches(ClientStorage storage, InetSocketAddress origin, String fingerprint) {
		if (storage == null) return OriginTrustStore.matches(origin, fingerprint);
		try {
			ConnectionJsons.CertificateTrustEntry entry = OriginTrustStore.get(storage, origin);
			return entry != null && fingerprint.equals(entry.fingerprint);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to load certificate trust", e);
		}
	}

	/** The advertise probe's Verify step, keyed to the current game directory's storage. */
	static Function<ManualVerify, CompletableFuture<Boolean>> manualValidationCallbackAsync(
			ConnectionJsons.ConnectionInfo connectionInfo,
			boolean allowAskingUser) {
		return manualValidationCallbackAsync(null, connectionInfo, allowAskingUser);
	}

	private static CompletableFuture<Boolean> askUserAboutCertificateAsync(
			ClientStorage storage,
			ConnectionJsons.ConnectionInfo connectionInfo,
			ManualVerify verify) {
		String originHost = connectionInfo.origin.getHostString();
		LOGGER.info(
				"Asking user to verify certificate for Minecraft server {} from AutoModpack endpoint {}:{}", originHost,
				connectionInfo.endpoint.getHostString(), connectionInfo.endpoint.getPort());

		if (!ScreenManager.hasScreen()) {
			LOGGER.warn("No screen available, cannot ask user");
			return CompletableFuture.completedFuture(false);
		}

		CompletableFuture<Boolean> result = new CompletableFuture<>();
		Runnable trustAction = () -> {
			LOGGER.info("Certificate trust accepted by the player for {}", originHost);
			// The prompt drops whatever this throws, so a failed save has to reach the waiting join through the result.
			try {
				if (storage == null) OriginTrustStore.saveVerified(connectionInfo.origin, verify);
				else OriginTrustStore.saveVerified(storage, connectionInfo.origin, verify);
				result.complete(true);
			} catch (IOException | RuntimeException e) {
				result.completeExceptionally(new IOException("Failed to save certificate trust", e));
			}
		};
		Runnable cancelAction = () -> {
			LOGGER.info("Certificate trust cancelled by the player for {}", originHost);
			result.completeExceptionally(new CertificateTrustCancelledException());
		};
		ScreenManager
				.validation(verify, AddressHelpers.formatAddress(connectionInfo.origin), trustAction, cancelAction);
		return result;
	}
}
