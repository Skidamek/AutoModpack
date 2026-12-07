package pl.skidam.amp_fixture;

import org.slf4j.LoggerFactory;

import net.neoforged.fml.loading.ProgramArgs;
import net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper;

public class FixtureGraphicsBootstrapper implements GraphicsBootstrapper {
	@Override
	public String name() {
		return "amp-fixture";
	}

	@Override
	public void bootstrap(ProgramArgs args) {
		LoggerFactory.getLogger("amp-fixture").info("AMP_FIXTURE_GRAPHICS_BOOTSTRAP marker={}", args.get("ampFixtureMarker"));
	}

	@Override
	public void bootstrap(String[] args) {
		LoggerFactory.getLogger("amp-fixture").info("AMP_FIXTURE_GRAPHICS_BOOTSTRAP_ARRAY");
	}
}
