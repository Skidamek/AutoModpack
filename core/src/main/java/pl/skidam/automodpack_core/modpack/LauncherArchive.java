package pl.skidam.automodpack_core.modpack;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The shape launcher pack formats share: a zip with one JSON index and the pack's own files under {@code overrides/}. */
public final class LauncherArchive {
	static final String OVERRIDES = "overrides";
	private static final int NAME_LENGTH = 40;
	/** The zip format stores local time, so one fixed local date keeps the archive identical in every timezone. */
	private static final LocalDateTime ENTRY_TIME = LocalDateTime.of(1980, 2, 1, 0, 0);

	private LauncherArchive() {}

	/** The pack's name as a file name every system accepts, without an extension; the length keeps a toast that shows it on a small screen. */
	public static String fileName(String packName, String fallback) {
		String safe = packName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "-").strip();
		int characters = Math.min(NAME_LENGTH, safe.codePointCount(0, safe.length()));
		safe = safe.substring(0, safe.offsetByCodePoints(0, characters)).strip();
		return safe.isEmpty() ? fallback : safe;
	}

	/** Writes the whole archive beside {@code archive} and swaps it in, so a failure leaves the earlier one alone. */
	static void write(
			Path archive,
			String indexName,
			Object index,
			List<ModpackContentItem> embedded,
			Function<String, Path> objects) throws IOException {
		Path parent = archive.toAbsolutePath().normalize().getParent();
		if (parent == null) throw new IOException("Not a file path: " + archive);
		Files.createDirectories(parent);
		Path temporary = parent
				.resolve("." + archive.getFileName() + "." + UUID.randomUUID() + DurableFiles.TEMPORARY_SUFFIX);
		try {
			try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(temporary))) {
				putEntry(zip, indexName);
				zip.write(ConfigTools.GSON.toJson(index).getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
				for (ModpackContentItem item : embedded) {
					putEntry(zip, OVERRIDES + "/" + LogicalPath.requireCanonical(item.file));
					copyVerified(item, objects, zip);
					zip.closeEntry();
				}
			}
			FileTrees.forceFile(temporary);
			DurableFiles.replace(temporary, archive);
			FileTrees.forceDirectory(parent);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static void putEntry(ZipOutputStream zip, String name) throws IOException {
		ZipEntry entry = new ZipEntry(name);
		entry.setTimeLocal(ENTRY_TIME);
		zip.putNextEntry(entry);
	}

	/** The archive leaves AutoModpack's own checks behind, so stored bytes are proven against the pack on their way in. */
	static void copyVerified(ModpackContentItem item, Function<String, Path> objects, OutputStream out)
			throws IOException {
		Path object = objects.apply(sha1(item));
		if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("The stored copy of " + item.file + " is missing");
		}
		MessageDigest digest = HashUtils.newSha1Digest();
		long size = 0;
		byte[] buffer = new byte[32 * 1024];
		try (InputStream in = Files.newInputStream(object)) {
			int read;
			while ((read = in.read(buffer)) != -1) {
				digest.update(buffer, 0, read);
				out.write(buffer, 0, read);
				size += read;
			}
		}
		if (size != item.size || !HexFormat.of().formatHex(digest.digest()).equals(sha1(item))) {
			throw new IOException("The stored copy of " + item.file + " is damaged");
		}
	}

	static String sha1(ModpackContentItem item) {
		return HashUtils.normalizeSha1(item.sha1);
	}
}
