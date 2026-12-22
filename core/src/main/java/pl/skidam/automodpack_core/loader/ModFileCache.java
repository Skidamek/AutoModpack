package pl.skidam.automodpack_core.loader;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.BinaryRecordCache;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/** A shared content-keyed mod inspection cache backed by a single binary index file ({@code mod-cache.bin}). */
public class ModFileCache extends BinaryRecordCache<ModFileCache.ModRecord> {
	private static final Logger LOGGER = LogManager.getLogger(ModFileCache.class);
	private static final int FORMAT_VERSION = 7;

	public ModFileCache(Path cacheFile) throws IOException {
		super(cacheFile, "mod metadata");
		Path parent = this.cacheFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		syncFromDisk();
	}

	public JarFacts getModOrNull(Path path, FileCache cache) {
		try {
			JarFacts facts = inspect(path, cache);
			return facts.hasMetadata() ? facts : null;
		} catch (IOException e) {
			LOGGER.error("Failed to compute mod metadata for path: {}", path, e);
			return null;
		}
	}

	public JarFacts getCachedFactsOrNull(String knownSha1, Path path) {
		if (knownSha1 == null || !HashUtils.isSha1(knownSha1)) return null;
		String hash = HashUtils.normalizeSha1(knownSha1);
		String key = loaderKey() + "/" + hash;
		synchronized (lock(key)) {
			ModRecord cached = readRecord(key);
			return cached == null ? null : cached.at(path.toAbsolutePath().normalize());
		}
	}

	/** Whether the bytes are a mod jar and the facts when there are any, from one mount; a service-only jar is a mod without metadata. */
	public JarFacts inspect(Path path, FileCache cache) throws IOException {
		return inspect(path, null, cache);
	}

	public JarFacts inspect(Path path, String knownSha1, FileCache cache) throws IOException {
		Path absPath = path.toAbsolutePath().normalize();
		String hash = contentHash(absPath, knownSha1, cache);
		if (hash == null) return JarFacts.absent();

		String loader = loaderKey();
		String key = loader + "/" + hash;
		synchronized (lock(key)) {
			ModRecord cached = readRecord(key);
			if (cached != null) return cached.at(absPath);

			// A service-only jar is a verdict too, so it is recorded like any other: without it every scan reopened it.
			ModRecord record = new ModRecord(loader, hash, FileInspection.inspect(absPath, hash, cache));
			writeRecord(key, record);
			return record.at(absPath);
		}
	}

	private static String loaderKey() {
		String loader = FileInspection.getLoader();
		return loader == null ? "none" : loader;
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
		return record != null && key.equalsIgnoreCase(record.loader + "/" + record.hash);
	}

	/** Incomplete metadata records and records without cached nested entry paths are rebuilt rather than answered. */
	@Override
	protected boolean isCurrent(ModRecord record) {
		return record.services != null && clientPresenceOf(record.clientPresence) != null
				&& record.environmentFromJarKnown && (record.id == null
						|| (record.isMod && environmentOf(record.environment) != null && nestedPathsCurrent(record)));
	}

	private static boolean nestedPathsCurrent(ModRecord record) {
		if (record.nestedMods == null) return false;
		for (ModRecord nested : record.nestedMods) {
			try {
				if (nested.entryPath == null || !LogicalPath.requireCanonical(nested.entryPath).equals(nested.entryPath)
						|| !nestedPathsCurrent(nested)) {
					return false;
				}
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
		writeStringSet(out, record.ids);
		writeString(out, record.hash);
		writeString(out, record.loader);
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
		out.writeInt(record.mods.size());
		for (DeclaredMod mod : record.mods) writeDeclaredMod(out, mod);
	}

	private static void writeDeclaredMod(DataOutputStream out, DeclaredMod mod) throws IOException {
		writeString(out, mod.loader());
		writeString(out, mod.id());
		writeString(out, mod.name());
		writeString(out, mod.version());
		writeStringSet(out, mod.provides());
		writeString(out, mod.environment().name());
		out.writeBoolean(mod.nested());
		out.writeInt(mod.requirements().size());
		for (ModRequirement requirement : mod.requirements()) {
			writeString(out, requirement.kind().name());
			writeString(out, requirement.modId());
			out.writeInt(requirement.ranges().size());
			for (String range : requirement.ranges()) writeString(out, range);
		}
	}

	private static DeclaredMod readDeclaredMod(DataInputStream in) throws IOException {
		String loader = readString(in);
		String id = readString(in);
		String name = readString(in);
		String version = readString(in);
		Set<String> provides = readStringSet(in);
		ModEnvironment environment = environmentOf(readString(in));
		boolean nested = in.readBoolean();
		List<ModRequirement> requirements = new ArrayList<>();
		for (int left = readCount(in); left > 0; left--) {
			ModRequirement.Kind kind = kindOf(readString(in));
			String modId = readString(in);
			List<String> ranges = new ArrayList<>();
			for (int count = readCount(in); count > 0; count--) ranges.add(readString(in));
			requirements.add(new ModRequirement(kind, modId, ranges));
		}
		if (id == null || environment == null) throw new IOException("Incomplete declared mod");
		return new DeclaredMod(loader, id, name, version, provides, environment, nested, requirements);
	}

	private static ModRecord readModRecord(DataInputStream in) throws IOException {
		ModRecord record = new ModRecord();
		record.isMod = in.readBoolean();
		record.ids = readStringSet(in);
		record.hash = readString(in);
		record.loader = readString(in);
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
		List<DeclaredMod> mods = new ArrayList<>();
		for (int left = readCount(in); left > 0; left--) mods.add(readDeclaredMod(in));
		record.mods = mods;
		return record;
	}

	static final class ModRecord {
		private boolean isMod;
		private Set<String> ids;
		private String hash;
		private String loader;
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
		private List<DeclaredMod> mods = List.of();

		private ModRecord() {}

		private ModRecord(String loader, String contentHash, JarFacts facts) {
			this(loader, contentHash, facts, null);
		}

		private ModRecord(String contentHash, JarFacts facts, String entryPath) {
			this(null, contentHash, facts, entryPath);
		}

		private ModRecord(String loader, String contentHash, JarFacts facts, String entryPath) {
			hash = contentHash;
			this.loader = loader;
			this.entryPath = entryPath;
			isMod = facts.mod();
			services = facts.services();
			compatibleLoaders = facts.compatibleLoaders();
			environmentFromJarKnown = true;
			clientPresence = facts.clientPresence().name();
			mods = facts.mods();
			id = facts.id();
			if (id == null) return;
			ids = facts.ids();
			version = facts.version();
			deps = facts.deps();
			nestedMods = facts.nestedMods()
					.stream()
					.map(
							nested -> new ModRecord(
									nested.hash(), nested,
									nested.path() == null ? null : LogicalPath.normalize(nested.path().toString())))
					.collect(Collectors.toSet());
			environment = facts.environment().name();
		}

		private JarFacts at(Path path) {
			Set<String> shipped = services == null ? Set.of() : services;
			Set<String> loaders = compatibleLoaders == null ? Set.of() : compatibleLoaders;
			if (id == null) return JarFacts.absent(isMod, shipped, loaders, mods);
			Set<String> modIds = ids == null ? Set.of() : ids;
			Set<String> modDeps = deps == null ? Set.of() : deps;
			Set<JarFacts> nested = Set.of();
			if (nestedMods != null) {
				nested = nestedMods.stream()
						.map(record -> record.at(record.entryPath == null ? null : Path.of(record.entryPath)))
						.collect(Collectors.toSet());
			}
			return new JarFacts(
					true, modIds, hash, version, path, modDeps, nested, id, environmentOf(environment),
					clientPresenceOf(clientPresence), shipped, loaders, mods);
		}
	}

	private static ModEnvironment environmentOf(String name) {
		for (ModEnvironment environment : ModEnvironment.values()) {
			if (environment.name().equals(name)) return environment;
		}
		return null;
	}

	private static ModRequirement.Kind kindOf(String name) throws IOException {
		for (ModRequirement.Kind kind : ModRequirement.Kind.values()) {
			if (kind.name().equals(name)) return kind;
		}
		throw new IOException("Unknown requirement kind: " + name);
	}

	private static ClientPresence clientPresenceOf(String name) {
		for (ClientPresence presence : ClientPresence.values()) {
			if (presence.name().equals(name)) return presence;
		}
		return null;
	}
}
