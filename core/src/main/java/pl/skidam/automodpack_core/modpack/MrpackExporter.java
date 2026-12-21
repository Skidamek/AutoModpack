package pl.skidam.automodpack_core.modpack;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Writes one resolved pack target as a Modrinth modpack archive (format version 1) that other launchers import: files a
 * platform serves become download links, everything else is embedded under {@code overrides/}. Partial configs are left
 * out, because a launcher would write them as whole files. The same target and links always give the same bytes.
 */
public final class MrpackExporter {
	public static final String EXTENSION = ".mrpack";

	private MrpackExporter() {}

	/** One pack file whose public download is wanted, with its bytes in the object store. */
	public record StoredFile(String sha1, long size, Path object, String murmur) {}

	/** Public download URLs by SHA-1, best source first; a file without any is embedded. */
	@FunctionalInterface
	public interface Links {
		Map<String, List<String>> find(Collection<StoredFile> files);

		/** Embeds every file. */
		Links NONE = files -> Map.of();
	}

	/** The game a pack runs on; launchers build the instance from it. */
	public record GameVersion(String minecraft, String loader, String loaderVersion) {
		boolean complete() {
			return present(minecraft) && present(loader) && present(loaderVersion);
		}

		private static boolean present(String value) {
			return value != null && !value.isBlank();
		}
	}

	/** What one export wrote, and the partial configs it left out. */
	public record Receipt(Path archive, int linked, int embedded, List<String> partialConfigs) {
		public Receipt {
			partialConfigs = List.copyOf(partialConfigs);
		}
	}

	/**
	 * Exports {@code target} to {@code archive}, replacing it whole. A pack that does not advertise its versions runs on
	 * whatever game it was applied to, so {@code running} stands in for them.
	 */
	public static Receipt export(
			ModpackContentFields target,
			String name,
			GameVersion running,
			Function<String, Path> objects,
			Links links,
			Path archive) throws IOException {
		Index index = new Index();
		index.versionId = target.contentToken;
		index.name = name;
		index.dependencies = dependencies(target, running);

		List<ModpackContentItem> items = new ArrayList<>();
		List<String> partialConfigs = new ArrayList<>();
		for (ModpackContentItem item : target.list) {
			if (item.merge) partialConfigs.add(item.file);
			else items.add(item);
		}
		items.sort(Comparator.comparing(item -> item.file));
		partialConfigs.sort(Comparator.naturalOrder());

		Map<String, List<String>> urls = links.find(linkable(items, objects));
		List<ModpackContentItem> embedded = new ArrayList<>();
		for (ModpackContentItem item : items) {
			List<String> downloads = linkable(item) ? urls.getOrDefault(LauncherArchive.sha1(item), List.of())
					: List.of();
			if (downloads.isEmpty()) embedded.add(item);
			else index.files.add(linkedFile(item, objects, downloads));
		}
		LauncherArchive.write(archive, "modrinth.index.json", index, embedded, objects);
		return new Receipt(archive, index.files.size(), embedded.size(), partialConfigs);
	}

	private static List<StoredFile> linkable(List<ModpackContentItem> items, Function<String, Path> objects) {
		Map<String, StoredFile> wanted = new LinkedHashMap<>();
		for (ModpackContentItem item : items) {
			if (!linkable(item)) continue;
			String sha1 = LauncherArchive.sha1(item);
			wanted.putIfAbsent(sha1, new StoredFile(sha1, item.size, objects.apply(sha1), item.murmur));
		}
		return List.copyOf(wanted.values());
	}

	/** ATLauncher refuses the whole pack over a linked file in the game directory's root, so those are embedded. */
	private static boolean linkable(ModpackContentItem item) {
		return ModpackContentType.needsPlatformLookup(item.file) && item.file.indexOf('/') > 0;
	}

	private static Map<String, String> dependencies(ModpackContentFields target, GameVersion running)
			throws IOException {
		GameVersion advertised = new GameVersion(target.mcVersion, target.loader, target.loaderVersion);
		GameVersion version = advertised.complete() ? advertised : running;
		if (version == null || !version.complete()) {
			throw new IOException("The pack's Minecraft and mod loader versions are unknown");
		}
		String loader = switch (version.loader().toLowerCase(Locale.ROOT)) {
			case "fabric" -> "fabric-loader";
			case "forge" -> "forge";
			case "neoforge" -> "neoforge";
			default -> throw new IOException("The .mrpack format has no mod loader named " + version.loader());
		};
		Map<String, String> dependencies = new LinkedHashMap<>();
		dependencies.put("minecraft", version.minecraft());
		dependencies.put(loader, version.loaderVersion());
		return dependencies;
	}

	private static IndexFile linkedFile(ModpackContentItem item, Function<String, Path> objects, List<String> downloads)
			throws IOException {
		MessageDigest sha512 = HashUtils.newSha512Digest();
		LauncherArchive.copyVerified(item, objects, new OutputStream() {
			@Override
			public void write(int value) {
				sha512.update((byte) value);
			}

			@Override
			public void write(byte[] bytes, int offset, int length) {
				sha512.update(bytes, offset, length);
			}
		});
		IndexFile file = new IndexFile();
		file.path = LogicalPath.requireCanonical(item.file);
		file.hashes.put("sha1", LauncherArchive.sha1(item));
		file.hashes.put("sha512", HexFormat.of().formatHex(sha512.digest()));
		file.downloads = List.copyOf(downloads);
		file.fileSize = item.size;
		return file;
	}

	/** {@code modrinth.index.json}; the field names are the format's. */
	static final class Index {
		int formatVersion = 1;
		String game = "minecraft";
		String versionId = "";
		String name = "";
		List<IndexFile> files = new ArrayList<>();
		Map<String, String> dependencies = Map.of();
	}

	/** One linked file. The format's optional {@code env} is left out: launchers then install the file on both sides. */
	static final class IndexFile {
		String path = "";
		Map<String, String> hashes = new LinkedHashMap<>();
		List<String> downloads = List.of();
		long fileSize;
	}
}
