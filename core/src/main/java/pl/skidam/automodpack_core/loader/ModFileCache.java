package pl.skidam.automodpack_core.loader;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.BinaryRecordCache;
import pl.skidam.automodpack_core.utils.cache.FileCache;
import pl.skidam.automodpack_core.utils.cache.SharedCacheRegistry;

/** A shared content-keyed mod inspection cache backed by a single binary index file ({@code mod-cache.bin}). */
public class ModFileCache extends BinaryRecordCache<ModFileCache.ModRecord> {
	private static final Logger LOGGER = LogManager.getLogger(ModFileCache.class);
	private static final int FORMAT_VERSION = 2;

	private static final SharedCacheRegistry<ModFileCache> REGISTRY = new SharedCacheRegistry<>();

	public static ModFileCache open(Path path) throws IOException {
		return REGISTRY.acquire(path, ModFileCache::new, ModFileCache::syncFromDisk);
	}

	private ModFileCache(Path cacheFile) {
		super(cacheFile, "mod metadata");
	}

	public FileInspection.Mod getOrComputeMod(Path file, FileCache cache) throws IOException {
		return getOrComputeMod(file, null, cache);
	}

	public FileInspection.Mod getOrComputeMod(Path file, String knownSha1, FileCache cache) throws IOException {
		return inspect(file, knownSha1, cache).metadata();
	}

	public FileInspection.Mod getModOrNull(Path path, FileCache cache) {
		return getModOrNull(path, null, cache);
	}

	/** Looks up already-cached mod inspection by known SHA-1 without touching the filesystem. */
	public FileInspection.Inspection getCachedInspectionOrNull(String knownSha1, Path path) {
		if (knownSha1 == null || !HashUtils.isSha1(knownSha1)) return null;
		String hash = HashUtils.normalizeSha1(knownSha1);
		synchronized (lock(hash)) {
			ModRecord cached = readRecord(hash);
			return cached == null ? null : cached.at(path.toAbsolutePath().normalize());
		}
	}

	/** Looks up already-cached mod metadata by known SHA-1 without touching the filesystem. */
	public FileInspection.Mod getCachedModOrNull(String knownSha1, Path path) {
		FileInspection.Inspection inspection = getCachedInspectionOrNull(knownSha1, path);
		return inspection == null ? null : inspection.metadata();
	}

	/** The metadata when there is any, with an unreadable file reading as none. */
	public FileInspection.Mod getModOrNull(Path path, String knownSha1, FileCache cache) {
		try {
			return inspect(path, knownSha1, cache).metadata();
		} catch (IOException e) {
			LOGGER.error("Failed to compute mod metadata for path: {}", path, e);
			return null;
		}
	}

	/** Whether the bytes are a mod jar and the metadata when there is any, from one mount; a service-only jar is a mod without metadata. */
	public FileInspection.Inspection inspect(Path path, FileCache cache) throws IOException {
		return inspect(path, null, cache);
	}

	public FileInspection.Inspection inspect(Path path, String knownSha1, FileCache cache) throws IOException {
		Path absPath = path.toAbsolutePath().normalize();
		String hash = contentHash(absPath, knownSha1, cache);
		if (hash == null) return new FileInspection.Inspection(false, null, Set.of());

		synchronized (lock(hash)) {
			ModRecord cached = readRecord(hash);
			if (cached != null) return cached.at(absPath);

			// A service-only jar is a verdict too, so it is recorded like any other: without it every scan reopened it.
			ModRecord record = new ModRecord(hash, FileInspection.inspect(absPath, hash, cache));
			writeRecord(hash, record);
			return record.at(absPath);
		}
	}

	private static String contentHash(Path file, String knownSha1, FileCache cache) throws IOException {
		if (knownSha1 != null && HashUtils.isSha1(knownSha1)) {
			String sha1 = HashUtils.normalizeSha1(knownSha1);
			if (FileIntegrity.matchesNamed(file, Files.size(file), sha1, cache)) return sha1;
		}
		String hash = cache.getOrComputeHash(file);
		return hash == null ? null : hash.toLowerCase(Locale.ROOT);
	}

	@Override
	protected boolean belongsTo(ModRecord record, String key) {
		return record != null && key.equalsIgnoreCase(record.hash);
	}

	/** Incomplete metadata records and records without cached nested entry paths are rebuilt rather than answered. */
	@Override
	protected boolean isCurrent(ModRecord record) {
		return record.services != null && clientPresenceOf(record.clientPresence) != null && record.environmentFromJarKnown
				&& (record.id == null || (record.isMod && environmentOf(record.environment) != null && nestedPathsCurrent(record)));
	}

	private static boolean nestedPathsCurrent(ModRecord record) {
		if (record.nestedMods == null) return false;
		for (ModRecord nested : record.nestedMods) {
			try {
				if (nested.entryPath == null || !LogicalPath.requireCanonical(nested.entryPath).equals(nested.entryPath) || !nestedPathsCurrent(nested)) return false;
			} catch (IllegalArgumentException e) {
				return false;
			}
		}
		return true;
	}

	@Override
	protected int formatVersion() {
		return FORMAT_VERSION;
	}

	@Override
	protected void writeValue(DataOutputStream out, ModRecord record) throws IOException {
		writeModRecord(out, record);
	}

	@Override
	protected ModRecord readValue(DataInputStream in) throws IOException {
		return readModRecord(in);
	}

	private static void writeModRecord(DataOutputStream out, ModRecord record) throws IOException {
		out.writeBoolean(record.isMod);
		writeStringSet(out, record.IDs);
		writeString(out, record.hash);
		writeString(out, record.version);
		writeStringSet(out, record.deps);
		if (record.nestedMods == null) {
			out.writeInt(-1);
		} else {
			out.writeInt(record.nestedMods.size());
			for (ModRecord nested : record.nestedMods) writeModRecord(out, nested);
		}
		writeString(out, record.entryPath);
		writeString(out, record.id);
		writeStringSet(out, record.services);
		writeStringSet(out, record.compatibleLoaders);
		writeString(out, record.environment);
		writeString(out, record.clientPresence);
		out.writeBoolean(record.environmentFromJarKnown);
	}

	private static ModRecord readModRecord(DataInputStream in) throws IOException {
		ModRecord record = new ModRecord();
		record.isMod = in.readBoolean();
		record.IDs = readStringSet(in);
		record.hash = readString(in);
		record.version = readString(in);
		record.deps = readStringSet(in);
		int nestedCount = readCount(in);
		if (nestedCount >= 0) {
			Set<ModRecord> nested = new LinkedHashSet<>(Math.max(4, nestedCount * 2));
			for (int i = 0; i < nestedCount; i++) nested.add(readModRecord(in));
			record.nestedMods = nested;
		}
		record.entryPath = readString(in);
		record.id = readString(in);
		record.services = readStringSet(in);
		record.compatibleLoaders = readStringSet(in);
		record.environment = readString(in);
		record.clientPresence = readString(in);
		record.environmentFromJarKnown = in.readBoolean();
		return record;
	}

	@Override
	protected boolean releaseFromRegistry() {
		return REGISTRY.release(cacheFile, this);
	}

	static final class ModRecord {
		private boolean isMod;
		private Set<String> IDs;
		private String hash;
		private String version;
		private Set<String> deps;
		private Set<ModRecord> nestedMods;
		private String entryPath;
		private String id;
		private Set<String> services;
		private Set<String> compatibleLoaders;
		private String environment;
		private String clientPresence;
		/** Written by every record, so one that inferred environment from a loader dependency side is rebuilt. */
		private boolean environmentFromJarKnown;

		private ModRecord() {}

		private ModRecord(String contentHash, FileInspection.Inspection inspection) {
			this(contentHash, inspection, null);
		}

		private ModRecord(String contentHash, FileInspection.Inspection inspection, String entryPath) {
			hash = contentHash;
			this.entryPath = entryPath;
			isMod = inspection.mod();
			services = inspection.services();
			compatibleLoaders = inspection.compatibleLoaders();
			environmentFromJarKnown = true;
			clientPresence = inspection.clientPresence().name();
			FileInspection.Mod mod = inspection.metadata();
			if (mod == null) return;
			IDs = mod.IDs();
			version = mod.version();
			deps = mod.deps();
			nestedMods = mod.nestedMods().stream().map(nested -> new ModRecord(nested.hash(), new FileInspection.Inspection(true, nested, Set.of()),
					nested.path() == null ? null : LogicalPath.normalize(nested.path().toString()))).collect(Collectors.toSet());
			id = mod.id();
			environment = mod.environment().name();
		}

		private FileInspection.Inspection at(Path path) {
			Set<String> shipped = services == null ? Set.of() : services;
			Set<String> loaders = compatibleLoaders == null ? Set.of() : compatibleLoaders;
			if (id == null) return new FileInspection.Inspection(isMod, null, shipped, loaders);
			Set<String> modIds = IDs == null ? Set.of() : IDs;
			Set<String> modDeps = deps == null ? Set.of() : deps;
			Set<FileInspection.Mod> nested = nestedMods == null
					? Set.of()
					: nestedMods.stream().map(record -> record.at(record.entryPath == null ? null : Path.of(record.entryPath)).metadata()).collect(Collectors.toSet());
			return new FileInspection.Inspection(true, new FileInspection.Mod(modIds, hash, version, path, modDeps, nested, id, environmentOf(environment), clientPresenceOf(clientPresence)), shipped, loaders);
		}
	}

	private static ModEnvironment environmentOf(String name) {
		for (ModEnvironment environment : ModEnvironment.values()) if (environment.name().equals(name)) return environment;
		return null;
	}

	private static ClientPresence clientPresenceOf(String name) {
		for (ClientPresence presence : ClientPresence.values()) if (presence.name().equals(name)) return presence;
		return null;
	}
}
