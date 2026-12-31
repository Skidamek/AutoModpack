package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The server's custom waiting track, published in the head document as the sha1 of the convention file
 * {@code automodpack/host-modpack/waiting-music.ogg} and stored like any object at {@code objects/<sha1>}. The
 * session starts as soon as the host session exists and resolves to one of three plays: the CAS object at once when
 * its hash is the advertised one (no request at all), a live stream of the object fetch when the store is missing it
 * (decoded as they arrive, promoted for every later sync), or the bundled track when the head advertises none, the
 * object is missing, the fetch fails before playable audio, or the body is over the guardrail. The bundled track never
 * plays while a fetch is still in flight, and a stream that fails mid-play ends in silence rather than in an
 * interrupting switch. A play with no route to fetch through takes {@link #bundled}, so nothing downstream has to
 * reason about a missing transport.
 */
public final class WaitingMusic {
	private static final Logger LOGGER = LogManager.getLogger(WaitingMusic.class);

	static final Object LOCK = new Object();
	/**
	 * Serializes begin validation, lease acquisition, and lease release on one FIFO lane over the shared background
	 * executor so a render thread never hashes CAS bytes or takes the ownership file lock, and so endRun always
	 * completes before the next start without owning a permanent thread.
	 */
	private static final SerialExecutor LIFECYCLE = new SerialExecutor(DownloadClient.NET_EXECUTOR::execute);

	private static volatile Session current;

	/** The run's live session, or null when no transport owns one; the audio layer reads it at screen open. */
	public static Session current() {
		return current;
	}

	/** Ends the run's session; a later download starts a fresh one. Lease release is ordered on the lifecycle lane. */
	public static void endRun() {
		synchronized (LOCK) {
			Session session = current;
			current = null;
			if (session != null) {
				session.end();
				LIFECYCLE.execute(session::releaseLease);
			}
		}
	}

	/** Starts the run's session over a live route: a CAS hit plays at once, a fresh track streams in. */
	public static Session start(PackTransport transport, ClientStorage storage, String advertisedSha1) {
		return start(transport, storage, advertisedSha1, null);
	}

	public static Session start(
			PackTransport transport,
			ClientStorage storage,
			String advertisedSha1,
			String expectedSha512) {
		return begin(storage, advertisedSha1, expectedSha512, Objects.requireNonNull(transport, "transport"));
	}

	/** Starts the run's session with no route to fetch through: a cached object or the bundled track, never a request. */
	public static Session bundled(ClientStorage storage, String advertisedSha1) {
		return bundled(storage, advertisedSha1, null);
	}

	public static Session bundled(ClientStorage storage, String advertisedSha1, String expectedSha512) {
		return begin(storage, advertisedSha1, expectedSha512, null);
	}

	private static Session begin(
			ClientStorage storage,
			String advertisedSha1,
			String expectedSha512,
			PackTransport transport) {
		String sha1 = advertisedSha1 == null ? "" : advertisedSha1.trim().toLowerCase(Locale.ROOT);
		String sha512 = expectedSha512 == null || !HashUtils.isSha512(expectedSha512) ? null
				: HashUtils.normalizeSha512(expectedSha512);
		synchronized (LOCK) {
			Session existing = current;
			if (existing != null && existing.advertisedSha1.equals(sha1)
					&& Objects.equals(existing.expectedSha512, sha512)) {
				return existing;
			}
			if (existing != null) {
				existing.end();
				LIFECYCLE.execute(existing::releaseLease);
			}
			Session session = new Session(storage, sha1, sha512);
			current = session;
			LIFECYCLE.execute(() -> {
				try {
					session.begin(transport);
				} catch (Throwable failure) {
					LOGGER.warn("Could not start the waiting music session; playing the bundled track", failure);
					session.completeKind(Kind.BUNDLED);
					session.releaseLease();
				}
			});
			return session;
		}
	}

	public enum Kind {
		LOOP, STREAM, BUNDLED
	}

	public static final class Session {
		private final ClientStorage storage;
		private final String advertisedSha1;
		private final String expectedSha512;
		private final LinkedBlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
		private final CompletableFuture<Kind> kind = new CompletableFuture<>();
		private volatile boolean fetchAlive = true;
		private volatile IOException fetchError;
		private volatile byte[] residual;
		private volatile Path loopFile;
		private volatile SharedObjectOwnership.Lease musicLease;
		private volatile boolean ended;

		private Session(ClientStorage storage, String advertisedSha1, String expectedSha512) {
			this.storage = storage;
			this.advertisedSha1 = advertisedSha1;
			this.expectedSha512 = expectedSha512;
		}

		/**
		 * Blocks until the play decision exists: LOOP plays {@code loopFile()} (null = bundled asset), STREAM plays {@code audio()}.
		 * Null once {@code stopped} turns true. The player stops by flag, never by interrupt: an interrupt during a Forge class or
		 * resource read closes the jar's channel for the rest of the session.
		 */
		public Kind kind(BooleanSupplier stopped) throws InterruptedException {
			while (!stopped.getAsBoolean()) {
				try {
					Kind decided = kind.get(100, TimeUnit.MILLISECONDS);
					// A finished fetch promotes the object; later plays must loop that file. STREAM is one-shot:
					// the ogg bytes are already consumed and JOrbis cannot reopen them from the middle or from EOF.
					return loopFile != null ? Kind.LOOP : decided;
				} catch (TimeoutException e) {
					// The fetch is still in flight; bundled must not win this wait.
				} catch (ExecutionException e) {
					return loopFile != null ? Kind.LOOP : Kind.BUNDLED;
				}
			}
			return null;
		}

		/** The live stream of a STREAM session; blocks while the server is slow, ends at EOF or once {@code stopped} turns true, fails when the fetch did. */
		public InputStream audio(BooleanSupplier stopped) {
			return new InputStream() {
				@Override
				public int read() throws IOException {
					byte[] one = new byte[1];
					int read = read(one, 0, 1);
					return read < 0 ? -1 : one[0] & 0xFF;
				}

				@Override
				public int read(byte[] buffer, int offset, int length) throws IOException {
					byte[] chunk = residual;
					while (chunk == null) {
						if (stopped.getAsBoolean()) return -1;
						if (!fetchAlive) {
							if (chunks.isEmpty()) {
								Throwable cause = fetchError;
								if (cause != null) {
									throw new IOException("The custom waiting music stream failed", cause);
								}
								return -1;
							}
							chunk = chunks.poll();
							continue;
						}
						try {
							chunk = chunks.poll(100, TimeUnit.MILLISECONDS);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							throw new IOException("The custom waiting music stream was interrupted", e);
						}
					}
					int copy = Math.min(chunk.length, length);
					System.arraycopy(chunk, 0, buffer, offset, copy);
					residual = copy < chunk.length ? Arrays.copyOfRange(chunk, copy, chunk.length) : null;
					return copy;
				}
			};
		}

		/** The cached file a LOOP session plays; null means the bundled asset. */
		public Path loopFile() {
			return loopFile;
		}

		private void completeKind(Kind value) {
			kind.complete(value);
		}

		private void end() {
			ended = true;
			completeKind(Kind.BUNDLED);
		}

		private void begin(PackTransport transport) {
			Path object = HashUtils.isSha1(advertisedSha1) ? storage.objectFile(advertisedSha1) : null;
			boolean cached = object != null && !superseded() && holdsPlayable(object);
			if (!cached && object != null && transport != null && !superseded()) {
				try {
					// A lease adds this in-flight pin beside the instance's durable receipt; publishing the receipt here would drop
					// download pins another subsystem reserved for the same run.
					musicLease = ClientObjectStore.acquireLease(storage, Set.of(advertisedSha1));
				} catch (IOException e) {
					LOGGER.warn("Could not pin the waiting music object during fetch", e);
				}
			}

			synchronized (LOCK) {
				if (superseded() || object == null || !cached && transport == null) {
					completeKind(Kind.BUNDLED);
				} else if (cached) {
					loopFile = object;
					completeKind(Kind.LOOP);
				} else {
					CompletableFuture.runAsync(() -> fetch(transport, object), DownloadClient.NET_EXECUTOR);
				}
			}
		}

		private boolean superseded() {
			return ended || current != this;
		}

		private boolean holdsPlayable(Path object) {
			try {
				if (!Files.isRegularFile(object)) return false;
				long size = Files.size(object);
				if (size > StoragePaths.WAITING_MUSIC_MAX_BYTES
						|| !FileIntegrity.matchesNamed(object, size, advertisedSha1, storage.identity().files)) {
					return false;
				}
				if (expectedSha512 != null) {
					String actual = storage.identity().sha512.getOrComputeSha512Immutable(object);
					if (!expectedSha512.equalsIgnoreCase(actual)) {
						LOGGER.warn(
								"Cached waiting music object {} failed SHA-512 verification; playing bundled track",
								advertisedSha1);
						return false;
					}
				}
				return true;
			} catch (IOException e) {
				LOGGER.warn("Could not read the cached waiting music object; fetching it again", e);
				return false;
			}
		}

		/** The object fetch streams the advertised track; a verified body is promoted into CAS for every later sync. */
		private void fetch(PackTransport transport, Path object) {
			Path temp = null;
			try {
				temp = Files.createTempFile(storage.stagingDirectory(), ".waiting-music.", ".ogg");
				OutputStream tap = new OutputStream() {
					@Override
					public void write(byte[] buffer, int offset, int length) {
						byte[] copy = new byte[length];
						System.arraycopy(buffer, offset, copy, 0, length);
						chunks.offer(copy);
						completeKind(Kind.STREAM);
					}

					@Override
					public void write(int b) {
						write(new byte[]{(byte) b}, 0, 1);
					}
				};
				transport
						.downloadSmallObject(
								advertisedSha1.getBytes(StandardCharsets.UTF_8), temp,
								StoragePaths.WAITING_MUSIC_MAX_BYTES, tap)
						.join();
				if (Files.size(temp) > StoragePaths.WAITING_MUSIC_MAX_BYTES) {
					throw new IOException(
							"The served waiting music exceeds the " + StoragePaths.WAITING_MUSIC_MAX_BYTES
									+ " byte guardrail");
				}
				HashUtils.ContentDigests digests = HashUtils.digestBoth(temp);
				if (!advertisedSha1.equals(digests.sha1())) {
					throw new IOException("The served waiting music does not match the advertised hash");
				}
				if (expectedSha512 != null && !expectedSha512.equalsIgnoreCase(digests.sha512())) {
					throw new Sha1CollisionException(
							"The served waiting music matches SHA-1 but failed SHA-512 verification", advertisedSha1,
							expectedSha512, digests.sha512(), StoragePaths.WAITING_MUSIC_FILE, object);
				}
				publish(object, temp, digests.sha512());
			} catch (Exception e) {
				Throwable cause = Throwables.unwrap(e);
				fetchError = cause instanceof IOException io ? io : new IOException(cause);
				completeKind(Kind.BUNDLED);
				if (HttpStatusException.verdictOf(cause) != HttpStatusException.Verdict.MISSING) {
					LOGGER.warn("The custom waiting music fetch failed", e);
				}
				deleteQuietly(temp);
			} finally {
				// Last, so a listener that finds the fetch over also finds why instead of taking it for the track's end.
				fetchAlive = false;
			}
		}

		private void publish(Path object, Path temp, String sha512) throws IOException {
			Path parent = object.getParent();
			if (parent != null) Files.createDirectories(parent);
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									temp, object, Files.size(temp), advertisedSha1, VerifiedFileTransfer.How.MOVE,
									VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
									VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(storage.identity().files)
							.expectedSha512(sha512)
							.sha512Cache(storage.identity().sha512)
							.fileName(StoragePaths.WAITING_MUSIC_FILE));
			loopFile = object;
			LOGGER.info("Stored the server's custom waiting music ({})", ByteFormat.formatSize(Files.size(object)));
		}

		private void deleteQuietly(Path path) {
			try {
				ImmutableFiles.deleteIfExists(path);
			} catch (IOException ignored) {
				// Best-effort cleanup; callers do not depend on the file being gone.
			}
		}

		private void releaseLease() {
			SharedObjectOwnership.Lease lease = musicLease;
			musicLease = null;
			if (lease == null) return;
			try {
				lease.close();
			} catch (IOException e) {
				LOGGER.warn("Could not release the waiting music object pin", e);
			}
		}
	}
}
