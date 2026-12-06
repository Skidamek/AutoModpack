package pl.skidam.automodpack_core.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;

/** The fixtures every split apply-scenario test needs; helpers here must stay behavior-identical for every user. */
final class ApplyScenariosFixtures {
	static final String F = "config/shared.toml";
	static final String E = "config/editable.toml";
	static final String G = "config/other.toml";

	private ApplyScenariosFixtures() {}

	static Environment installEnvironment() {
		return TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
	}

	static void restoreEnvironment(Environment previous) {
		TestEnvironment.restore(previous);
	}

	static Map<String, String> files(String... pairs) {
		Map<String, String> files = new LinkedHashMap<>();
		for (int index = 0; index < pairs.length; index += 2) files.put(pairs[index], pairs[index + 1]);
		return files;
	}

	static Path write(Path path, byte[] bytes) throws Exception {
		Files.createDirectories(path.getParent());
		return Files.write(path, bytes);
	}
}
