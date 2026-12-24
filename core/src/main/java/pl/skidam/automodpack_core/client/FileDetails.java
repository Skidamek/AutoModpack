package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import pl.skidam.automodpack_core.loader.ModDescription;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.text.PlainText;
import pl.skidam.automodpack_core.text.TextDiff;

/**
 * What a file on this computer holds, and what changed in it from the file it replaces. A jar has {@code mod}, a jar or
 * zip has {@code inside}, a text file has {@code text}; the others are null, all of them for other binary files.
 */
public record FileDetails(
		ModDescription mod,
		ModDescription modBefore,
		List<Inside> inside,
		int insideCount,
		boolean compared,
		List<TextDiff.Line> text) {
	private static final int MAX_TEXT_BYTES = 512 * 1024;

	public enum Change {
		NONE, ADDED, CHANGED, REMOVED
	}

	/** One file in a jar or zip. */
	public record Inside(String path, Change change) {}

	/** Reads {@code file}, which the pack keeps at {@code path}; {@code before} is the file it replaces, or null. */
	public static FileDetails read(String path, Path file, Path before) throws IOException {
		if (ModpackContentType.isPublishable(path)) {
			try {
				return archive(file, before);
			} catch (ZipException notAnArchive) {
				return new FileDetails(null, null, null, 0, false, null);
			}
		}
		String text = text(file);
		String old = text == null || before == null ? null : text(before);
		List<TextDiff.Line> lines = null;
		if (text != null) lines = old == null ? TextDiff.whole(text) : TextDiff.between(old, text);
		return new FileDetails(null, null, null, 0, old != null, lines == null ? null : cleaned(lines));
	}

	/** How many files inside changed. */
	public int insideChanged() {
		return (int) inside.stream().filter(file -> file.change() != Change.NONE).count();
	}

	private static FileDetails archive(Path file, Path before) throws IOException {
		try (ZipFile zip = new ZipFile(file.toFile(), StandardCharsets.UTF_8)) {
			Map<String, ZipEntry> files = files(zip);
			ModDescription mod = ModDescription.read(zip);
			if (before == null) {
				return new FileDetails(mod, null, compare(files, files), files.size(), false, null);
			}
			try (ZipFile old = new ZipFile(before.toFile(), StandardCharsets.UTF_8)) {
				return new FileDetails(
						mod, ModDescription.read(old), compare(files(old), files), files.size(), true, null);
			}
		}
	}

	private static Map<String, ZipEntry> files(ZipFile zip) {
		Map<String, ZipEntry> files = new HashMap<>();
		zip.stream().filter(entry -> !entry.isDirectory()).forEach(entry -> files.put(entry.getName(), entry));
		return files;
	}

	/** By path, the ones that changed first. */
	private static List<Inside> compare(Map<String, ZipEntry> before, Map<String, ZipEntry> after) {
		Map<String, ZipEntry> all = new TreeMap<>(before);
		all.putAll(after);
		List<Inside> changed = new ArrayList<>();
		List<Inside> same = new ArrayList<>();
		for (String path : all.keySet()) {
			Change change = change(before.get(path), after.get(path));
			(change == Change.NONE ? same : changed).add(new Inside(PlainText.oneLine(path), change));
		}
		changed.addAll(same);
		return List.copyOf(changed);
	}

	private static Change change(ZipEntry before, ZipEntry after) {
		if (before == null) return Change.ADDED;
		if (after == null) return Change.REMOVED;
		return before.getCrc() == after.getCrc() && before.getSize() == after.getSize() ? Change.NONE : Change.CHANGED;
	}

	/** The file as text, or null when it is not text or too long to read here. */
	private static String text(Path file) throws IOException {
		if (Files.size(file) > MAX_TEXT_BYTES) return null;
		byte[] bytes;
		try (InputStream in = Files.newInputStream(file)) {
			bytes = in.readNBytes(MAX_TEXT_BYTES);
		}
		for (byte b : bytes) {
			if (b == 0) return null;
		}
		try {
			return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
		} catch (CharacterCodingException binary) {
			return null;
		}
	}

	private static List<TextDiff.Line> cleaned(List<TextDiff.Line> lines) {
		return lines.stream().map(line -> new TextDiff.Line(line.kind(), PlainText.clean(line.text()))).toList();
	}
}
