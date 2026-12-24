package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.client.FileDetails.Change;
import pl.skidam.automodpack_core.client.FileDetails.Inside;
import pl.skidam.automodpack_core.loader.ModDescription;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.text.TextDiff.Kind;
import pl.skidam.automodpack_core.text.TextDiff.Line;

/** What the file viewer reads out of stored files. */
class FileDetailsTest {
	@TempDir
	Path folder;

	@Test
	void fabricModSaysWhoMadeItAndWhatItNeeds() throws IOException {
		ModDescription mod = read("fabric.mod.json", """
				{"id": "tweaks", "name": "\u00a7cTweaks\u202e", "version": "1.0", "environment": "*",
				"authors": ["one", {"name": "two"}], "depends": {"minecraft": "*", "fabric-api": "*"},
				"breaks": {"other": "*"}, "description": "Two\\n lines"}""");
		assertEquals(
				new ModDescription(
						"&cTweaks", "1.0", List.of("one", "two"), ModEnvironment.UNIVERSAL, List.of("fabric-api"),
						"Two lines"),
				mod);
	}

	@Test
	void neoforgeModSaysNothingAboutItsSide() throws IOException {
		ModDescription mod = read("META-INF/neoforge.mods.toml", """
				[[mods]]
				modId = "tweaks"
				version = "2.0"
				authors = "one, two"
				description = '''
				Small fixes.
				'''
				[[dependencies.tweaks]]
				modId = "neoforge"
				type = "required"
				[[dependencies.tweaks]]
				modId = "library"
				type = "required"
				""");
		assertEquals(
				new ModDescription(
						"tweaks", "2.0", List.of("one, two"), ModEnvironment.UNKNOWN, List.of("library"),
						"Small fixes."),
				mod);
	}

	@Test
	void changedFilesInsideComeFirst() throws IOException {
		Path before = zip("a.txt", "same", "b.txt", "old", "gone.txt", "");
		Path after = zip("a.txt", "same", "b.txt", "new", "new.txt", "");
		FileDetails details = FileDetails.read("resourcepacks/pack.zip", after, before);
		assertNull(details.mod());
		assertEquals(
				List.of(
						new Inside("b.txt", Change.CHANGED), new Inside("gone.txt", Change.REMOVED),
						new Inside("new.txt", Change.ADDED), new Inside("a.txt", Change.NONE)),
				details.inside());
		assertEquals(3, details.insideCount());
		assertEquals(3, details.insideChanged());
	}

	@Test
	void changedTextKeepsThreeLinesAroundAChange() throws IOException {
		List<String> lines = IntStream.rangeClosed(1, 12).mapToObj(line -> "line " + line).toList();
		String before = String.join("\n", lines) + "\n";
		FileDetails details = FileDetails
				.read("config/a.txt", file(before.replace("line 6\n", "line six\nextra\n")), file(before));
		assertEquals(
				List.of(
						new Line(Kind.GAP, ""), new Line(Kind.SAME, "line 3"), new Line(Kind.SAME, "line 4"),
						new Line(Kind.SAME, "line 5"), new Line(Kind.REMOVED, "line 6"),
						new Line(Kind.ADDED, "line six"), new Line(Kind.ADDED, "extra"), new Line(Kind.SAME, "line 7"),
						new Line(Kind.SAME, "line 8"), new Line(Kind.SAME, "line 9"), new Line(Kind.GAP, "")),
				details.text());
	}

	@Test
	void linesBothTextsShareStayUnchanged() throws IOException {
		FileDetails details = FileDetails.read("config/a.txt", file("x\nb\ny\nd\n"), file("a\nb\nc\nd\n"));
		assertEquals(
				List.of(
						new Line(Kind.REMOVED, "a"), new Line(Kind.ADDED, "x"), new Line(Kind.SAME, "b"),
						new Line(Kind.REMOVED, "c"), new Line(Kind.ADDED, "y"), new Line(Kind.SAME, "d")),
				details.text());
	}

	@Test
	void binaryAndBrokenFilesHaveNothingToShow() throws IOException {
		assertNull(FileDetails.read("config/a.dat", file("a\0b"), null).text());
		assertNull(FileDetails.read("mods/broken.jar", file("not a jar"), null).inside());
	}

	private ModDescription read(String path, String metadata) throws IOException {
		return FileDetails.read("mods/tweaks.jar", zip(path, metadata), null).mod();
	}

	private Path file(String content) throws IOException {
		return Files.writeString(Files.createTempFile(folder, "file", ""), content);
	}

	private Path zip(String... namesAndContents) throws IOException {
		Path file = Files.createTempFile(folder, "zip", "");
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
			for (int index = 0; index < namesAndContents.length; index += 2) {
				zip.putNextEntry(new ZipEntry(namesAndContents[index]));
				zip.write(namesAndContents[index + 1].getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}
		return file;
	}
}
