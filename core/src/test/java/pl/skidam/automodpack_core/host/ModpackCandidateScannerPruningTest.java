package pl.skidam.automodpack_core.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.modpack.candidate.ExcludedCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;

/** The candidate walk skips subtrees that cannot contribute a file instead of enumerating them, and never follows a redirecting link. */

class ModpackCandidateScannerPruningTest {

	@TempDir
	Path tempDir;

	@Test
	void excludedRuntimeTreesAreNeverWalked() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Files.writeString(
				Files.createDirectories(server.resolve("config")).resolve("keep.toml"), "keep", StandardCharsets.UTF_8);
		Path region = Files.createDirectories(server.resolve("world/region"));
		for (int index = 0; index < 5_000; index++) {
			Files.writeString(region.resolve("r." + index + ".mca"), "chunk", StandardCharsets.UTF_8);
		}
		Files.writeString(
				Files.createDirectories(server.resolve("logs")).resolve("latest.log"), "log", StandardCharsets.UTF_8);
		Files.writeString(
				Files.createDirectories(server.resolve("crash-reports")).resolve("crash.txt"), "crash",
				StandardCharsets.UTF_8);
		Files.writeString(
				Files.createDirectories(server.resolve("automodpack/credentials")).resolve("private-key.pem"), "secret",
				StandardCharsets.UTF_8);

		ModpackCandidate candidate = scan(
				server, group(Set.of("**"), Set.of("world/**", "logs/**", "crash-reports/**")));
		assertEquals(Set.of("config/keep.toml"), candidate.manifest().groups().get("main").files().keySet());
		assertEquals(
				Set.of("crash-reports", "logs", "world"),
				candidate.exclusions()
						.stream()
						.map(exclusion -> exclusion.source().logicalPath())
						.collect(Collectors.toSet()),
				"each excluded tree is reported once instead of enumerating its files");
		assertFalse(
				candidate.exclusions()
						.stream()
						.anyMatch(exclusion -> exclusion.source().logicalPath().startsWith("world/")),
				"no file inside world was visited");
		for (ExcludedCandidate exclusion : candidate.exclusions()) {
			assertEquals(ExcludedCandidate.Reason.EXCLUDED_BY_RULE, exclusion.reason());
			assertTrue(exclusion.message().endsWith("/**"), exclusion.message());
		}
	}

	@Test
	void negatedReincludeKeepsItsDirectoryOpen() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path config = Files.createDirectories(server.resolve("config"));
		Files.writeString(config.resolve("keep.toml"), "keep", StandardCharsets.UTF_8);
		Files.writeString(config.resolve("drop.toml"), "drop", StandardCharsets.UTF_8);
		Files.writeString(
				Files.createDirectories(config.resolve("nested")).resolve("drop.toml"), "drop", StandardCharsets.UTF_8);

		ModpackCandidate candidate = scan(server, group(Set.of("config/**"), Set.of("config/**", "!config/keep.toml")));
		assertEquals(Set.of("config/keep.toml"), candidate.manifest().groups().get("main").files().keySet());
		assertEquals(
				Set.of("config/drop.toml", "config/nested"),
				candidate.exclusions()
						.stream()
						.map(exclusion -> exclusion.source().logicalPath())
						.collect(Collectors.toSet()),
				"the re-included directory is still walked, while its deeper excluded subtree is pruned and reported once");
		for (ExcludedCandidate exclusion : candidate.exclusions()) {
			assertEquals(ExcludedCandidate.Reason.EXCLUDED_BY_RULE, exclusion.reason());
		}

		Path groups = Files.createDirectories(tempDir.resolve("negated-groups"));
		Path groupConfig = Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groupConfig.resolve("keep.toml"), "keep", StandardCharsets.UTF_8);
		Files.writeString(groupConfig.resolve("drop.toml"), "drop", StandardCharsets.UTF_8);
		Files.writeString(
				Files.createDirectories(groupConfig.resolve("nested")).resolve("drop.toml"), "drop",
				StandardCharsets.UTF_8);
		ModpackCandidate groupCandidate = scan(
				server, groups, group(Set.of(), Set.of("config/**", "!config/keep.toml")));
		assertEquals(
				Set.of("config/keep.toml"), groupCandidate.manifest().groups().get("main").files().keySet(),
				"a negation reopens a group folder tree exactly as it reopens a synced one");
	}

	@Test
	void excludedGroupFolderTreeIsPrunedAndReportedOnce() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = Files.createDirectories(tempDir.resolve("groups"));
		Path secrets = Files.createDirectories(groups.resolve("main/config/secrets"));
		for (int index = 0; index < 100; index++) {
			Files.writeString(secrets.resolve("s." + index + ".toml"), "secret", StandardCharsets.UTF_8);
		}
		Files.writeString(
				Files.createDirectories(groups.resolve("main/config")).resolve("keep.toml"), "keep",
				StandardCharsets.UTF_8);

		ModpackCandidate candidate = scan(server, groups, group(Set.of(), Set.of("config/secrets/**")));
		assertEquals(Set.of("config/keep.toml"), candidate.manifest().groups().get("main").files().keySet());
		assertEquals(
				Set.of("config/secrets"),
				candidate.exclusions()
						.stream()
						.map(exclusion -> exclusion.source().logicalPath())
						.collect(Collectors.toSet()),
				"the group folder tree is skipped as a whole and reported once");
	}

	@Test
	void redirectingLinksNeverContributeFiles() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path outside = Files.createDirectories(tempDir.resolve("outside"));
		Files.writeString(outside.resolve("secret.txt"), "outside", StandardCharsets.UTF_8);
		Path config = Files.createDirectories(server.resolve("config"));
		Files.writeString(config.resolve("keep.toml"), "keep", StandardCharsets.UTF_8);
		try {
			Files.createSymbolicLink(server.resolve("linked"), outside);
			Files.createSymbolicLink(config.resolve("linked.txt"), outside.resolve("secret.txt"));
		} catch (IOException | UnsupportedOperationException e) {
			Assumptions.assumeTrue(false, "filesystem cannot create symbolic links: " + e.getMessage());
		}

		ModpackCandidate candidate = scan(server, group(Set.of("**"), Set.of()));
		assertEquals(Set.of("config/keep.toml"), candidate.manifest().groups().get("main").files().keySet());
		assertTrue(candidate.exclusions().isEmpty(), "a redirecting link is skipped, not reported as excluded content");
	}

	private ModpackCandidate scan(Path server, ServerConfigJsons.GroupDeclaration group) throws Exception {
		return scan(server, Files.createDirectories(tempDir.resolve("groups")), group);
	}

	private ModpackCandidate scan(Path server, Path groups, ServerConfigJsons.GroupDeclaration group) throws Exception {
		Files.createDirectories(groups.resolve("main"));
		ServerConfigJsons.ModpackFields modpack = new ServerConfigJsons.ModpackFields();
		modpack.exclude = Set.of();
		modpack.editable = Set.of();
		modpack.groups = new LinkedHashMap<>(Map.of("main", group));
		Executor direct = Runnable::run;
		ModpackCandidateScanner.Request request = new ModpackCandidateScanner.Request(
				"abc1234", "Test", "1", "fabric", "1", "1", server, groups, modpack, true, tempDir.resolve("staging"),
				direct, null, null, null, true, PackOwnedFiles.NONE);
		return new ModpackCandidateScanner(null).scan(request);
	}

	private static ServerConfigJsons.GroupDeclaration group(Set<String> fromServer, Set<String> exclude) {
		ServerConfigJsons.GroupDeclaration group = new ServerConfigJsons.GroupDeclaration();
		group.fromServer = new LinkedHashSet<>(fromServer);
		group.exclude = new LinkedHashSet<>(exclude);
		return group;
	}
}
