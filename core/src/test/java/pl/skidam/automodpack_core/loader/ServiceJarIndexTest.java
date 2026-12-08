package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceJarIndexTest {
	private static final String CANDIDATE = "META-INF/services/test.Candidate";
	private static final String OTHER = "META-INF/services/test.Other";

	@TempDir
	Path temporaryDirectory;

	@Test
	void implementationsKeepServiceFileOrder() throws IOException {
		Path jar = jar(Map.of(CANDIDATE, "test.Two\ntest.One\n"));

		assertEquals(
				List.of("test.Two", "test.One"),
				ServiceJarIndex.facts(jar, Set.of(CANDIDATE), List.of(CANDIDATE)).implsOf(CANDIDATE));
	}

	@Test
	void servicesOutsideTheKnownSetAreIgnored() throws IOException {
		Path jar = jar(Map.of(CANDIDATE, "test.CandidateImpl\n", OTHER, "test.OtherImpl\n"));

		assertEquals(Set.of(CANDIDATE), ServiceJarIndex.facts(jar, Set.of(CANDIDATE), List.of(CANDIDATE)).services());
	}

	@Test
	void aJarWithoutKnownServicesSkipsTheImplementationRead() throws IOException {
		Path jar = jar(Map.of(OTHER, "test.OtherImpl\n"));

		ServiceJarIndex.Facts<Void> facts = ServiceJarIndex.facts(jar, Set.of(CANDIDATE), List.of(CANDIDATE));

		assertEquals(Set.of(), facts.services());
		assertEquals(List.of(), facts.implsOf(CANDIDATE));
	}

	private Path jar(Map<String, String> serviceFiles) throws IOException {
		Path jar = Files.createTempFile(temporaryDirectory, "service-jar-", ".jar");
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			for (Map.Entry<String, String> entry : new LinkedHashMap<>(serviceFiles).entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}
		return jar;
	}
}
