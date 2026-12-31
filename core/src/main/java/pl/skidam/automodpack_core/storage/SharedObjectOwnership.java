package pl.skidam.automodpack_core.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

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

	/**
	 * An instance nobody can find any more, by the folder it was last seen in, with the owner IDs it left receipts under.
	 * {@code replaced} means another instance is in that folder now.
	 */
	public record MissingInstance(String folder, boolean replaced, Set<String> ownerIds) {}

	/**
	 * Every missing instance, sorted by folder. A deleted, a moved, and an unplugged instance all look the same, so nothing
	 * here is safe to drop unasked. A moved one that started again is safe too, because it published receipts of its own.
	 */
	public static List<MissingInstance> missingInstances(DataRootResolver.Location location) throws IOException {
		return withLock(location, () -> readMissingInstances(location));
	}

	/** Deletes the receipts of the instances still missing from {@code folders} and returns their owner IDs. */
	public static Set<String> forgetInstances(DataRootResolver.Location location, Set<String> folders)
			throws IOException {
		if (folders.isEmpty()) return Set.of();
		return withLock(location, () -> {
			Set<String> forgotten = new TreeSet<>();
			for (MissingInstance missing : readMissingInstances(location)) {
				if (folders.contains(missing.folder())) forgotten.addAll(missing.ownerIds());
			}
			for (Path receipt : receipts(location.layout())) {
				if (forgotten.contains(ownerOf(receipt))) Files.deleteIfExists(receipt);
			}
			return forgotten;
		});
	}

	/** The instance folders whose durable receipt holds {@code sha1}, for collision messages. */
	public static Sha1CollisionException withOwners(
			DataRootResolver.Location location,
			Sha1CollisionException collision) {
		return collision.withOwners(ownersHolding(location, collision.sha1()));
	}

	public static List<String> ownersHolding(DataRootResolver.Location location, String sha1) {
		if (location == null || !HashUtils.isSha1(sha1)) return List.of();
		String needle = HashUtils.normalizeSha1(sha1);
		Set<String> folders = new TreeSet<>();
		try {
			for (Path path : receipts(location.layout())) {
				try {
					StorageJsons.ObjectOwnershipFields receipt = readReceipt(path);
					if (receipt.objectHashes != null && receipt.objectHashes.contains(needle)
							&& receipt.ownerPath != null && !receipt.ownerPath.isBlank()) {
						folders.add(receipt.ownerPath);
					}
				} catch (IOException | RuntimeException unreadable) {
					// A single unreadable receipt must not hide the owners that can still be named.
				}
			}
		} catch (IOException unreadable) {
			return List.of();
		}
		return List.copyOf(folders);
	}

	/** What one owner's readable receipts say: where it was last seen, and which components hold objects. */
	private static final class Owner {
		private String folder;
		private FileTime seen;
		private boolean somewhere;
		private final Set<String> components = new HashSet<>();
	}

	private static List<MissingInstance> readMissingInstances(DataRootResolver.Location location) throws IOException {
		Map<String, Owner> owners = new TreeMap<>();
		Set<String> unknown = new HashSet<>();
		for (Path path : receipts(location.layout())) {
			StorageJsons.ObjectOwnershipFields receipt;
			FileTime written;
			try {
				receipt = readReceipt(path);
				written = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS);
			} catch (IOException | RuntimeException unusable) {
				// The next collection sets it aside; until then nobody can tell where this instance is.
				unknown.add(ownerOf(path));
				continue;
			}
			Owner owner = owners.computeIfAbsent(receipt.ownerId, ignored -> new Owner());
			if (!receipt.objectHashes.isEmpty()) owner.components.add(receipt.component);
			// Builds up to rc.10 kept the ID of a moved instance, so its receipts can name both folders.
			if (!isGone(receipt.ownerPath)) owner.somewhere = true;
			if (owner.seen != null && owner.seen.compareTo(written) >= 0) continue;
			owner.seen = written;
			owner.folder = receipt.ownerPath;
		}
		Map<String, MissingInstance> missing = new TreeMap<>();
		for (Map.Entry<String, Owner> entry : owners.entrySet()) {
			String id = entry.getKey();
			Owner owner = entry.getValue();
			if (unknown.contains(id) || id.equals(location.ownerId())) continue;
			if (owner.somewhere && !isReplaced(id, owner, owners)) continue;
			missing.computeIfAbsent(
					owner.folder, folder -> new MissingInstance(folder, owner.somewhere, new TreeSet<>()))
					.ownerIds()
					.add(id);
		}
		return List.copyOf(missing.values());
	}

	/**
	 * Whether the instance that is in the folder now has its own receipt for everything this one holds. Without them this
	 * may be the same instance under an older ID, which nothing else protects until it starts.
	 */
	private static boolean isReplaced(String id, Owner owner, Map<String, Owner> owners) {
		String current;
		try {
			current = DataRootResolver.ownerIdentity(Path.of(owner.folder));
		} catch (IOException | InvalidPathException unreadable) {
			return false;
		}
		if (current == null) return false;
		Owner successor = owners.get(current);
		return !current.equals(id) && successor != null && owner.folder.equals(successor.folder)
				&& successor.components.containsAll(owner.components);
	}

	/** Only a definite no counts: a folder that cannot be checked is there. */
	private static boolean isGone(String folder) {
		try {
			Path path = Path.of(folder);
			return path.isAbsolute() && Files.notExists(path);
		} catch (InvalidPathException foreign) {
			return false;
		}
	}

	private static List<Path> receipts(DataRootResolver.Layout layout) throws IOException {
		Path owners = layout.objectOwnersDirectory();
		if (!Files.isDirectory(owners, LinkOption.NOFOLLOW_LINKS)) return List.of();
		try (Stream<Path> paths = Files.list(owners)) {
			return paths.filter(path -> path.getFileName().toString().endsWith(".json")).toList();
		}
	}

	/** The owner ID a receipt is named after. */
	private static String ownerOf(Path receipt) {
		return receipt.getFileName().toString().split("\\.", 2)[0];
	}

	/** Updates this owner and runs one collection decision against one locked global snapshot. */
	public static <T> T withGlobalReferences(
			DataRootResolver.Location location,
			String component,
			Set<String> referencedHashes,
			ReferencedOperation<T> operation) throws IOException {
		return withVerifiedReferences(location, component, () -> referencedHashes, operation);
	}

	/**
	 * The same decision without publishing anything: {@code referencedHashes} stands in for this owner's durable
	 * receipt, so a preview sees what a collection with these references would. The receipts of {@code forgottenOwners}
	 * count as already deleted.
	 */
	public static <T> T previewGlobalReferences(
			DataRootResolver.Location location,
			String component,
			Set<String> referencedHashes,
			Set<String> forgottenOwners,
			ReferencedOperation<T> operation) throws IOException {
		Set<String> canonical = canonical(referencedHashes);
		String own = receiptName(location, component);
		return withLock(location, () -> {
			Set<String> referenced = new TreeSet<>(
					readAllOwners(
							location.layout(), receipt -> receipt.getFileName().toString().equals(own)
									|| forgottenOwners.contains(ownerOf(receipt))));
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
		if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) != serialized.length
				|| !Arrays.equals(Files.readAllBytes(target), serialized)) {
			DurableFiles.writeAtomic(target, serialized);
		}
		// Only now that this receipt names everything can the one this instance wrote under its old ID go.
		String legacy = DataRootResolver.legacyOwnerIdentity(location.ownerPath());
		if (legacy == null || legacy.equals(location.ownerId())) return;
		if (Files.deleteIfExists(owners.resolve(legacy + "." + canonicalComponent + ".json"))) {
			FileTrees.delete(location.layout().stagingDirectory().resolve(legacy));
		}
	}

	/** Collects every trusted pin from durable receipts and live leases. An unreadable receipt is set aside and blocks deletion until its owner republishes a valid receipt. */
	private static Set<String> readAllOwners(DataRootResolver.Layout layout) throws IOException {
		return readAllOwners(layout, receipt -> false);
	}

	private static Set<String> readAllOwners(DataRootResolver.Layout layout, Predicate<Path> skippedReceipt)
			throws IOException {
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
				if (path.getFileName().toString().endsWith(LEASE_SUFFIX)) {
					readLease(path, result);
					continue;
				}
				if (skippedReceipt.test(path)) continue;
				try {
					result.addAll(readReceipt(path).objectHashes);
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
		long pid;
		try {
			pid = Long.parseLong(lease.group(2));
		} catch (NumberFormatException e) {
			throw new IOException("Shared object ownership lease has an unreadable identity: " + path, e);
		}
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

	private static StorageJsons.ObjectOwnershipFields readReceipt(Path path) throws IOException {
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
		return fields;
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
