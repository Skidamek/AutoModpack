package pl.skidam.automodpack_core.export;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.PublicFile;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Writes a Modrinth modpack archive (format version 1). The same items and links always give the same bytes. */
final class MrpackExporter {
	private MrpackExporter() {}

	static LauncherPacks.Archive export(
			List<ModpackContentItem> items,
			String name,
			String version,
			GameVersion game,
			Function<String, Path> objects,
			Function<ModpackContentItem, PublicFile> served,
			Path archive) throws IOException {
		Index index = new Index();
		index.versionId = version;
		index.name = name;
		index.dependencies = dependencies(game);
		List<ModpackContentItem> embedded = new ArrayList<>();
		for (ModpackContentItem item : items) {
			String url = served.apply(item).url();
			if (url == null) embedded.add(item);
			else index.files.add(linkedFile(item, objects, url));
		}
		LauncherArchive.write(archive, "modrinth.index.json", index, embedded, objects);
		return new LauncherPacks.Archive(archive, index.files.size(), embedded.size());
	}

	private static Map<String, String> dependencies(GameVersion game) throws IOException {
		String loader = switch (game.loader().toLowerCase(Locale.ROOT)) {
			case "fabric" -> "fabric-loader";
			case "forge" -> "forge";
			case "neoforge" -> "neoforge";
			default -> throw new IOException("The .mrpack format has no mod loader named " + game.loader());
		};
		Map<String, String> dependencies = new LinkedHashMap<>();
		dependencies.put("minecraft", game.minecraft());
		dependencies.put(loader, game.loaderVersion());
		return dependencies;
	}

	private static IndexFile linkedFile(ModpackContentItem item, Function<String, Path> objects, String url)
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
		// Prism warns players about a file with any link outside Modrinth, so a second source would do harm.
		file.downloads = List.of(url);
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
