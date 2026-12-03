package pl.skidam.automodpack_core.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.StorageJsons;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileLocks;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Durable, per-instance reachability receipts for the shared content-addressed store. */
public final class SharedObjectOwnership {
	private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

	private SharedObjectOwnership() {}

	@FunctionalInterface
	public interface ReferencedOperation<T> {
		T run(Set<String> globallyReferencedHashes) throws IOException;
	}

	/** Whether this owner already has a readable receipt file on disk (used to avoid redundant boot-time history sweeps). */
	public static boolean hasReceipt(DataRootResolver.Location location, String component) {
		try {
			String canonicalComponent = requireComponent(component);
			Path receipt = location.layout().objectOwnersDirectory().resolve(location.ownerId() + "." + canonicalComponent + ".json");
			return Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS) && Files.size(receipt) > 0;
		} catch (IOException e) {
			return false;
		}
	}

	/** Publishes the owner's complete current receipt before state starts depending on it. */
	public static void publish(DataRootResolver.Location location, String component, Set<String> referencedHashes) throws IOException {
		withLock(location, () -> {
			writeOwner(location, component, canonical(referencedHashes));
			return null;
		});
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
	public static <T> T withGlobalReferences(DataRootResolver.Location location, String component, Set<String> referencedHashes, ReferencedOperation<T> operation) throws IOException {
		Set<String> canonical = canonical(referencedHashes);
		return withLock(location, () -> {
			writeOwner(location, component, canonical);
			return operation.run(readAllOwners(location.layout()));
		});
	}

	private static void writeOwner(DataRootResolver.Location location, String component, Set<String> hashes) throws IOException {
		String canonicalComponent = requireComponent(component);
		Path owners = location.layout().objectOwnersDirectory();
		FileTrees.createManagedDirectory(owners, "shared object ownership directory");
		StorageJsons.ObjectOwnershipFields fields = new StorageJsons.ObjectOwnershipFields();
		fields.ownerId = location.ownerId();
		fields.component = canonicalComponent;
		fields.ownerPath = location.ownerPath().toString();
		fields.objectHashes = List.copyOf(hashes);
		Path target = owners.resolve(location.ownerId() + "." + canonicalComponent + ".json");
		byte[] serialized = ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8);
		if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.size(target) == serialized.length && Arrays.equals(Files.readAllBytes(target), serialized)) return;
		DurableFiles.writeAtomic(target, serialized);
	}

	/** Collects every trusted pin. An unreadable receipt is set aside and blocks deletion until its owner republishes a valid receipt. */
	private static Set<String> readAllOwners(DataRootResolver.Layout layout) throws IOException {
		Path owners = layout.objectOwnersDirectory();
		if (!Files.exists(owners, LinkOption.NOFOLLOW_LINKS)) return Set.of();
		if (FileTrees.isRedirectingLink(owners) || !Files.isDirectory(owners, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Shared object ownership root is not a directory: " + owners);
		TreeSet<String> result = new TreeSet<>();
		try (Stream<Path> paths = Files.list(owners)) {
			List<Path> entries = paths.toList();
			Set<String> names = new HashSet<>();
			for (Path path : entries) names.add(path.getFileName().toString());
			for (Path path : entries) {
				String name = path.getFileName().toString();
				int corruptMarker = name.indexOf(DurableFiles.CORRUPT_ASIDE_MARKER);
				if (corruptMarker >= 0 && !names.contains(name.substring(0, corruptMarker)))
					throw new IOException("Cannot collect shared objects until the ownership receipt is refreshed: " + path);
			}
			for (Path path : entries) {
				if (path.getFileName().toString().endsWith(DurableFiles.TEMPORARY_SUFFIX)) {
					// A crash during a receipt write leaves a transient ConfigTools temporary; it is never a receipt.
					Files.deleteIfExists(path);
					continue;
				}
				if (path.getFileName().toString().contains(DurableFiles.CORRUPT_ASIDE_MARKER)) continue;
				try {
					result.addAll(readOwner(path));
				} catch (IOException | RuntimeException unusable) {
					DurableFiles.setAside(path, "Shared object ownership receipt " + path.getFileName(), unusable);
					throw new IOException("Cannot collect shared objects until the ownership receipt is refreshed: " + path.getFileName(), unusable);
				}
			}
		}
		return Collections.unmodifiableSet(result);
	}

	private static Set<String> readOwner(Path path) throws IOException {
		if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.getFileName().toString().endsWith(".json"))
			throw new IOException("Shared object ownership root contains an unsupported entry: " + path);
		StorageJsons.ObjectOwnershipFields fields = ConfigTools.read(path, StorageJsons.ObjectOwnershipFields.class)
				.orElseThrow(() -> new IOException("Shared object ownership receipt is empty: " + path));
		String ownerId = requireOwnerId(fields.ownerId);
		if (fields.ownerPath == null || fields.ownerPath.isBlank()) throw new IOException("Shared object ownership receipt has no owner path: " + path);
		String receiptId = path.getFileName().toString().substring(0, path.getFileName().toString().length() - ".json".length());
		String expectedReceiptId = ownerId + "." + requireComponent(fields.component);
		if (!expectedReceiptId.equals(receiptId) || fields.objectHashes == null) throw new IOException("Shared object ownership identity is invalid: " + path);
		Set<String> hashes = canonical(Set.copyOf(fields.objectHashes));
		if (!List.copyOf(hashes).equals(fields.objectHashes)) throw new IOException("Shared object ownership receipt is not canonical: " + path);
		return hashes;
	}

	private static String requireOwnerId(String ownerId) throws IOException {
		if (!HashUtils.isCanonicalSha1(ownerId)) throw new IOException("Invalid shared object ownership owner ID: " + ownerId);
		return ownerId;
	}

	private static Set<String> canonical(Set<String> hashes) throws IOException {
		TreeSet<String> result = new TreeSet<>();
		for (String hash : hashes) {
			if (!HashUtils.isSha1(hash)) throw new IOException("Invalid shared object ownership hash: " + hash);
			result.add(HashUtils.normalizeSha1(hash));
		}
		return Collections.unmodifiableSet(result);
	}

	private static String requireComponent(String component) throws IOException {
		if (component == null || component.isBlank() || !component.chars().allMatch(value -> value >= 'a' && value <= 'z'))
			throw new IOException("Invalid shared object ownership component: " + component);
		return component;
	}

	private static <T> T withLock(DataRootResolver.Location location, FileLocks.LockedOperation<T> operation) throws IOException {
		Path lockPath = location.layout().objectOwnershipLockFile();
		FileTrees.createManagedDirectory(location.root(), "shared data directory");
		ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(lockPath, ignored -> new ReentrantLock());
		jvmLock.lock();
		try {
			return FileLocks.withLock(lockPath, LinkOption.NOFOLLOW_LINKS, operation);
		} finally {
			jvmLock.unlock();
		}
	}
}
