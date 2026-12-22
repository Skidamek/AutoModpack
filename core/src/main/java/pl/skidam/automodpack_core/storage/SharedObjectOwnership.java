package pl.skidam.automodpack_core.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Durable, per-instance reachability receipts plus additive in-flight leases for the shared content-addressed store. */
public final class SharedObjectOwnership {
	private static final Pattern LEASE_NAME = Pattern.compile("([0-9a-f]{40})\\.(\\d{1,19})-(\\d{1,19})\\.lease");
	private static final String LEASE_SUFFIX = ".lease";
	private static final AtomicLong LEASE_SEQUENCE = new AtomicLong();
	/**
	 * Filesystem timestamps can lag the process start clock, so a reused PID is only judged stale when its lease clearly
	 * predates this process; the few seconds of grace keep a live lease, never hold a genuinely dead one for long.
	 */
	private static final long PID_REUSE_TOLERANCE_SECONDS = 5;

	private SharedObjectOwnership() {}

	@FunctionalInterface
	public interface ReferencedOperation<T> {
		T run(Set<String> globallyReferencedHashes) throws IOException;
	}

	@FunctionalInterface
	public interface ReferencedHashes {
		Set<String> get() throws IOException;
	}

	/**
	 * An in-flight pin owned by one process: additive to the durable receipts, never a replacement for them, so a
	 * concurrent publish or another lease can only add hashes. A lease can grow while its operation acquires more
	 * objects; the rewrite is ordered with collection by the ownership lock and published atomically. Closing removes
	 * just this lease.
	 */
	public static final class Lease implements AutoCloseable {
		private final Path file;
		private final Path lockFile;
		/** Guarded by the ownership lock: a collection reads the file, never this field. */
		private final Set<String> hashes;
		private final AtomicBoolean closed = new AtomicBoolean();

		private Lease(Path file, Path lockFile, Set<String> hashes) {
			this.file = file;
			this.lockFile = lockFile;
			this.hashes = new TreeSet<>(hashes);
		}

		/** The lease file, for diagnostics and tests. */
		public Path file() {
			return file;
		}

		/** Adds pins without replacing this lease's earlier hashes or any receipt's; a no-op when every hash is already held. */
		public void add(Collection<String> additional) throws IOException {
			Set<String> pins = canonicalPins(additional);
			if (pins.isEmpty()) return;
			withLeaseLock(() -> {
				Set<String> union = new TreeSet<>(hashes);
				union.addAll(pins);
				if (union.size() == hashes.size()) return null;
				DurableFiles.writeVolatile(file, encode(union));
				hashes.clear();
				hashes.addAll(union);
				return null;
			});
		}

		@Override
		public void close() throws IOException {
			if (!closed.compareAndSet(false, true)) return;
			// Closing under the ownership lock is what makes a concurrent add either fully land before the delete or
			// see the closed flag instead of recreating the file after collection already read it.
			FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
				Files.deleteIfExists(file);
				return null;
			});
		}

		private <T> T withLeaseLock(FileLocks.LockedOperation<T> operation) throws IOException {
			if (closed.get()) throw new IOException("Shared object ownership lease is closed: " + file);
			return FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
				if (closed.get()) throw new IOException("Shared object ownership lease is closed: " + file);
				return operation.run();
			});
		}
	}

	/** Publishes the owner's complete current receipt before state starts depending on it. */
	public static void publish(DataRootResolver.Location location, String component, Set<String> referencedHashes)
			throws IOException {
		withLock(location, () -> {
			writeOwner(location, component, canonical(referencedHashes));
			return null;
		});
	}

	/**
	 * Adds a lease file for objects an operation is still acquiring. The write is ordered with collection decisions by
	 * the ownership lock and published atomically without forcing, so it costs well under the full receipt write.
	 */
	public static Lease acquireLease(Path ownershipDirectory, String ownerId, Collection<String> hashes)
			throws IOException {
		Path owners = Objects.requireNonNull(ownershipDirectory, "ownership directory").toAbsolutePath().normalize();
		String owner = requireOwnerId(HashUtils.normalizeSha1(ownerId));
		Set<String> pins = canonicalPins(hashes);
		Path parent = owners.getParent();
		if (parent != null) FileTrees.createManagedDirectory(parent, "shared data directory");
		Path lockFile = lockFileFor(owners);
		return FileLocks.withLock(lockFile, LinkOption.NOFOLLOW_LINKS, () -> {
			FileTrees.createManagedDirectory(owners, "shared object ownership directory");
			Path lease = owners.resolve(
					owner + "." + ProcessHandle.current().pid() + "-" + LEASE_SEQUENCE.incrementAndGet()
							+ LEASE_SUFFIX);
			DurableFiles.writeVolatile(lease, encode(pins));
			return new Lease(lease, lockFile, pins);
		});
	}

	/** Adds a lease owned by one instance's location. */
	public static Lease acquireLease(DataRootResolver.Location location, Collection<String> hashes) throws IOException {
		Objects.requireNonNull(location, "location");
		return acquireLease(location.layout().objectOwnersDirectory(), location.ownerId(), hashes);
	}

	private static byte[] encode(Set<String> pins) {
		StringBuilder content = new StringBuilder();
		for (String pin : pins) content.append(pin).append('\n');
		return content.toString().getBytes(StandardCharsets.UTF_8);
	}

	/** Deletes another owner's receipt that {@code location}'s owner has superseded. */
	public static void retire(DataRootResolver.Location location, String ownerId, String component) throws IOException {
		String receipt = requireOwnerId(HashUtils.normalizeSha1(ownerId)) + "." + requireComponent(component) + ".json";
		withLock(location, () -> {
			Files.deleteIfExists(location.layout().objectOwnersDirectory().resolve(receipt));
			return null;
		});
	}

	/** Updates this owner and runs one collection decision against one locked global snapshot. */
	public static <T> T withGlobalReferences(
			DataRootResolver.Location location,
			String component,
			Set<String> referencedHashes,
			ReferencedOperation<T> operation) throws IOException {
		Set<String> canonical = canonical(referencedHashes);
		return withLock(location, () -> {
			writeOwner(location, component, canonical);
			return operation.run(readAllOwners(location.layout()));
		});
	}

	/**
	 * The same decision without publishing anything: {@code referencedHashes} stands in for this owner's durable
	 * receipt, so a preview sees what a collection with these references would.
	 */
	public static <T> T previewGlobalReferences(
			DataRootResolver.Location location,
			String component,
			Set<String> referencedHashes,
			ReferencedOperation<T> operation) throws IOException {
		Set<String> canonical = canonical(referencedHashes);
		return withLock(location, () -> {
			Set<String> referenced = new TreeSet<>(readAllOwners(location.layout(), receiptName(location, component)));
			referenced.addAll(canonical);
			return operation.run(Collections.unmodifiableSet(referenced));
		});
	}

	private static String receiptName(DataRootResolver.Location location, String component) throws IOException {
		return location.ownerId() + "." + requireComponent(component) + ".json";
	}

	/**
	 * Acquires the ownership lock first and only then asks for the owner's complete reference set, so a caller can
	 * verify its lock-free state snapshot did not advance while the lock was pending and re-snapshot once before
	 * publishing the receipt.
	 */
	public static <T> T withVerifiedReferences(
			DataRootResolver.Location location,
			String component,
			ReferencedHashes referencedHashes,
			ReferencedOperation<T> operation) throws IOException {
		Objects.requireNonNull(referencedHashes, "referenced hashes");
		Objects.requireNonNull(operation, "operation");
		return withLock(location, () -> {
			Set<String> canonical = canonical(Objects.requireNonNull(referencedHashes.get(), "hashes"));
			writeOwner(location, component, canonical);
			return operation.run(readAllOwners(location.layout()));
		});
	}

	private static void writeOwner(DataRootResolver.Location location, String component, Set<String> hashes)
			throws IOException {
		String canonicalComponent = requireComponent(component);
		Path owners = location.layout().objectOwnersDirectory();
		FileTrees.createManagedDirectory(owners, "shared object ownership directory");
		StorageJsons.ObjectOwnershipFields fields = new StorageJsons.ObjectOwnershipFields();
		fields.ownerId = location.ownerId();
		fields.component = canonicalComponent;
		fields.ownerPath = location.ownerPath().toString();
		fields.objectHashes = List.copyOf(hashes);
		Path target = owners.resolve(receiptName(location, canonicalComponent));
		byte[] serialized = ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8);
		if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.size(target) == serialized.length
				&& Arrays.equals(Files.readAllBytes(target), serialized)) {
			return;
		}
		DurableFiles.writeAtomic(target, serialized);
	}

	/** Collects every trusted pin from durable receipts and live leases. An unreadable receipt is set aside and blocks deletion until its owner republishes a valid receipt. */
	private static Set<String> readAllOwners(DataRootResolver.Layout layout) throws IOException {
		return readAllOwners(layout, null);
	}

	private static Set<String> readAllOwners(DataRootResolver.Layout layout, String skippedReceipt) throws IOException {
		Path owners = layout.objectOwnersDirectory();
		if (!Files.exists(owners, LinkOption.NOFOLLOW_LINKS)) return Set.of();
		if (FileTrees.isRedirectingLink(owners) || !Files.isDirectory(owners, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Shared object ownership root is not a directory: " + owners);
		}
		TreeSet<String> result = new TreeSet<>();
		try (Stream<Path> paths = Files.list(owners)) {
			List<Path> entries = paths.toList();
			Set<String> names = new HashSet<>();
			for (Path path : entries) names.add(path.getFileName().toString());
			for (Path path : entries) {
				String name = path.getFileName().toString();
				int corruptMarker = name.indexOf(DurableFiles.CORRUPT_ASIDE_MARKER);
				if (corruptMarker >= 0 && !names.contains(name.substring(0, corruptMarker))) {
					throw new IOException(
							"Cannot collect shared objects until the ownership receipt is refreshed: " + path);
				}
			}
			for (Path path : entries) {
				if (path.getFileName().toString().endsWith(DurableFiles.TEMPORARY_SUFFIX)) {
					// A crash during a receipt or lease write leaves a transient ConfigTools temporary; it is never a receipt.
					Files.deleteIfExists(path);
					continue;
				}
				if (path.getFileName().toString().contains(DurableFiles.CORRUPT_ASIDE_MARKER)) continue;
				if (path.getFileName().toString().equals(skippedReceipt)) continue;
				if (path.getFileName().toString().endsWith(LEASE_SUFFIX)) {
					readLease(path, result);
					continue;
				}
				try {
					result.addAll(readOwner(path));
				} catch (IOException | RuntimeException unusable) {
					DurableFiles.setAside(path, "Shared object ownership receipt " + path.getFileName(), unusable);
					throw new IOException(
							"Cannot collect shared objects until the ownership receipt is refreshed: "
									+ path.getFileName(),
							unusable);
				}
			}
		}
		return Collections.unmodifiableSet(result);
	}

	/** Adds a live lease's pins; a lease whose process is gone is reaped so a crash cannot pin bytes forever. */
	private static void readLease(Path path, Set<String> result) throws IOException {
		String name = path.getFileName().toString();
		Matcher lease = LEASE_NAME.matcher(name);
		if (!lease.matches()) {
			throw new IOException("Shared object ownership root contains an unsupported entry: " + path);
		}
		if (Files.isSymbolicLink(path)) {
			throw new IOException("Shared object ownership lease is not a regular file: " + path);
		}
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
			if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return;
			throw new IOException("Shared object ownership lease is not a regular file: " + path);
		}
		long pid = parseLeaseNumber(lease.group(2), path);
		if (!leaseOwnerAlive(path, pid)) {
			Files.deleteIfExists(path);
			return;
		}
		List<String> lines;
		try {
			lines = Files.readAllLines(path, StandardCharsets.UTF_8);
		} catch (NoSuchFileException gone) {
			// The owner closed the lease while this decision listed the directory; its pins are no longer needed.
			return;
		}
		for (String line : lines) {
			String hash = line.strip();
			if (hash.isEmpty()) continue;
			if (!HashUtils.isCanonicalSha1(hash)) {
				throw new IOException("Shared object ownership lease is not canonical: " + path);
			}
			result.add(hash);
		}
	}

	private static long parseLeaseNumber(String value, Path path) throws IOException {
		try {
			return Long.parseLong(value);
		} catch (NumberFormatException e) {
			throw new IOException("Shared object ownership lease has an unreadable identity: " + path, e);
		}
	}

	/** Whether the lease's PID still names the process that wrote it, not a later process that reused the PID. */
	private static boolean leaseOwnerAlive(Path path, long pid) throws IOException {
		Optional<ProcessHandle> process = ProcessHandle.of(pid).filter(ProcessHandle::isAlive);
		if (process.isEmpty()) return false;
		Optional<Instant> started = process.orElseThrow().info().startInstant();
		if (started.isEmpty()) return true;
		Instant written;
		try {
			written = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant();
		} catch (NoSuchFileException gone) {
			return false;
		}
		return !written.isBefore(started.orElseThrow().minusSeconds(PID_REUSE_TOLERANCE_SECONDS));
	}

	private static Set<String> readOwner(Path path) throws IOException {
		if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
				|| !path.getFileName().toString().endsWith(".json")) {
			throw new IOException("Shared object ownership root contains an unsupported entry: " + path);
		}
		StorageJsons.ObjectOwnershipFields fields = ConfigTools.read(path, StorageJsons.ObjectOwnershipFields.class)
				.orElseThrow(() -> new IOException("Shared object ownership receipt is empty: " + path));
		String ownerId = requireOwnerId(fields.ownerId);
		if (fields.ownerPath == null || fields.ownerPath.isBlank()) {
			throw new IOException("Shared object ownership receipt has no owner path: " + path);
		}
		String receiptId = path.getFileName()
				.toString()
				.substring(0, path.getFileName().toString().length() - ".json".length());
		String expectedReceiptId = ownerId + "." + requireComponent(fields.component);
		if (!expectedReceiptId.equals(receiptId) || fields.objectHashes == null) {
			throw new IOException("Shared object ownership identity is invalid: " + path);
		}
		Set<String> hashes = canonical(Set.copyOf(fields.objectHashes));
		if (!List.copyOf(hashes).equals(fields.objectHashes)) {
			throw new IOException("Shared object ownership receipt is not canonical: " + path);
		}
		return hashes;
	}

	private static String requireOwnerId(String ownerId) throws IOException {
		if (!HashUtils.isCanonicalSha1(ownerId)) {
			throw new IOException("Invalid shared object ownership owner ID: " + ownerId);
		}
		return ownerId;
	}

	private static Set<String> canonical(Set<String> hashes) throws IOException {
		return ObjectStoreMaintenance.canonicalPins(hashes, "shared object ownership");
	}

	private static Set<String> canonicalPins(Collection<String> hashes) throws IOException {
		return ObjectStoreMaintenance.canonicalPins(
				new HashSet<>(Objects.requireNonNull(hashes, "hashes")), "shared object ownership lease");
	}

	private static String requireComponent(String component) throws IOException {
		if (component == null || component.isBlank()
				|| !component.chars().allMatch(value -> value >= 'a' && value <= 'z')) {
			throw new IOException("Invalid shared object ownership component: " + component);
		}
		return component;
	}

	private static <T> T withLock(DataRootResolver.Location location, FileLocks.LockedOperation<T> operation)
			throws IOException {
		Path lockPath = location.layout().objectOwnershipLockFile();
		FileTrees.createManagedDirectory(location.root(), "shared data directory");
		return FileLocks.withLock(lockPath, LinkOption.NOFOLLOW_LINKS, operation);
	}

	/** The ownership lock lives beside the receipts directory, matching {@link DataRootResolver.Layout#objectOwnershipLockFile()}. */
	private static Path lockFileFor(Path owners) {
		Path parent = owners.getParent();
		return (parent == null ? owners : parent).resolve("object-owners.lock");
	}
}
