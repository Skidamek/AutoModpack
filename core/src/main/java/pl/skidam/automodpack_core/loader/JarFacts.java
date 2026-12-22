package pl.skidam.automodpack_core.loader;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

import pl.skidam.automodpack_core.fs.FileCache;

/**
 * Everything one jar answered in a single mount: whether it is a mod at all, the ids, dependencies, environment and
 * client presence its own or nested metadata declares, the loader-service files it actually ships, and which loaders
 * may take it. A service-only jar is a mod whose metadata is absent; {@code services} is that jar's identity. A
 * NeoForge JarJar GAMELIBRARY wrapper is a mod whose metadata may live in the nested jar. Incomplete metadata with no
 * services, no loader artifact type, and no JarJar nested mod is not a mod. {@code mods} lists every mod the jar
 * brings with the rules it declares, nested jars included.
 *
 * <p>
 * Immutable: the nested tree is a set of the same value, so a caller can hand the facts around without reopening the
 * archive. {@link FileInspection} is the one extractor; {@link ModFileCache} is the content-keyed cache of these facts.
 * </p>
 */
public record JarFacts(
		boolean mod,
		Set<String> ids,
		String hash,
		String version,
		Path path,
		Set<String> deps,
		Set<JarFacts> nestedMods,
		String id,
		ModEnvironment environment,
		ClientPresence clientPresence,
		Set<String> services,
		Set<String> compatibleLoaders,
		List<DeclaredMod> mods) {

	public JarFacts {
		ids = ids == null || ids.isEmpty() ? Set.of() : Set.copyOf(ids);
		deps = deps == null || deps.isEmpty() ? Set.of() : Set.copyOf(deps);
		nestedMods = nestedMods == null || nestedMods.isEmpty() ? Set.of() : Set.copyOf(nestedMods);
		environment = environment == null ? ModEnvironment.UNIVERSAL : environment;
		clientPresence = clientPresence == null ? ClientPresence.OPTIONAL : clientPresence;
		services = services == null || services.isEmpty() ? Set.of() : Set.copyOf(services);
		compatibleLoaders = compatibleLoaders == null || compatibleLoaders.isEmpty() ? Set.of()
				: Set.copyOf(compatibleLoaders);
		mods = mods == null ? List.of() : List.copyOf(mods);
	}

	/** A declared jar without the outer jar's incoming facts; used for nested trees and synthetic values. */
	public JarFacts(Set<String> ids, String hash, String version, Path path, Set<String> deps,
			Set<JarFacts> nestedMods) {
		this(true, ids, hash, version, path, deps, nestedMods, null, null, null, Set.of(), Set.of(), List.of());
	}

	/** A jar with no readable metadata: a mod when its services, artifact type or nested jar say so, never described. */
	static JarFacts absent(boolean mod, Set<String> services, Set<String> compatibleLoaders, List<DeclaredMod> mods) {
		return new JarFacts(
				mod, Set.of(), null, null, null, Set.of(), Set.of(), null, ModEnvironment.UNKNOWN,
				ClientPresence.OPTIONAL, services, compatibleLoaders, mods);
	}

	static JarFacts absent() {
		return absent(false, Set.of(), Set.of(), List.of());
	}

	/** The content-hashed facts of a file, reusing a caller-verified SHA-1 so CAS objects are never re-hashed. */
	public static JarFacts inspect(Path file, FileCache cache) {
		return FileInspection.inspect(file, cache);
	}

	/** Facts from one mount without a content hash, for callers that only need identity or classification. */
	static JarFacts inspect(Path file) {
		return FileInspection.inspectWithoutHash(file);
	}

	/** Whether the file is a mod or an early-service jar, with no cache and no metadata: for loader call sites that only need the yes. */
	static boolean isMod(Path file) {
		return FileInspection.isMod(file);
	}

	/** The version a mod jar declares, read without hashing or a cache; early boot uses this. */
	public static String getModVersion(Path file) {
		return FileInspection.getModVersion(file);
	}

	/** Whether this jar nests a mod sharing one of its own ids; early-service hosting asks this from an open archive. */
	public static boolean hasNestedModWithSameId(ZipFile jar) {
		return FileInspection.hasNestedModWithSameId(jar);
	}

	/** Whether this jar declared readable metadata; a service-only or nested-only jar is a mod without one. */
	public boolean hasMetadata() {
		return id != null;
	}

	/** What players know this jar's own mod by, or null when it declares none. */
	public String displayName() {
		for (DeclaredMod declared : mods) {
			if (declared.id().equals(id)) return declared.name();
		}
		return id;
	}

	/** Whether this jar is loadable by the named loader. */
	public boolean isCompatibleWith(String loader) {
		return loader != null && compatibleLoaders.contains(loader);
	}

	/** Whether this jar ships any of the named services. The wanted set is the caller's question, not a catalog this value stores. */
	public boolean providesAny(Set<String> wanted) {
		if (wanted == null || wanted.isEmpty() || services.isEmpty()) return false;
		for (String service : services) {
			if (wanted.contains(service)) return true;
		}
		return false;
	}

	/** What a joining client is allowed to do with this jar; a jar with no metadata promises nothing, so it is optional. */
	public boolean clientMayBeAbsent() {
		return clientPresence != ClientPresence.REQUIRED;
	}

	/** The same jar with the facts only the outer mount can answer: the services it ships, its loaders and every mod in it. */
	JarFacts withIncomingFacts(Set<String> services, Set<String> compatibleLoaders, List<DeclaredMod> mods) {
		return new JarFacts(
				mod, ids, hash, version, path, deps, nestedMods, id, environment, clientPresence, services,
				compatibleLoaders, mods);
	}
}
