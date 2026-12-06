package pl.skidam.automodpack_core.config;

import java.nio.file.Path;

/** Shared fixtures for the split config tests; helpers here must stay behavior-identical. */
final class ConfigTestFixtures {

	private ConfigTestFixtures() {}

	static Path server(Path dir) {
		return dir.resolve("server.toml");
	}
}
