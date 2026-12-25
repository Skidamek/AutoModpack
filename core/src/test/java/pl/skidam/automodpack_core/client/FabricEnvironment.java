package pl.skidam.automodpack_core.client;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;

/** Runs a test class as a Fabric 1.20.1 game and gives the process its own environment back afterwards. */
final class FabricEnvironment implements BeforeAllCallback, AfterAllCallback {
	private Environment previous;

	@Override
	public void beforeAll(ExtensionContext context) {
		previous = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
	}

	@Override
	public void afterAll(ExtensionContext context) {
		TestEnvironment.restore(previous);
	}
}
