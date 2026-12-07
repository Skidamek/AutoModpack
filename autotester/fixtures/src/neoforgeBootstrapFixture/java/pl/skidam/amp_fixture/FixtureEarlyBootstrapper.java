package pl.skidam.amp_fixture;

import org.slf4j.LoggerFactory;

import net.neoforged.fml.loading.ProgramArgs;
import net.neoforged.neoforgespi.EarlyBootstrapper;

public class FixtureEarlyBootstrapper implements EarlyBootstrapper {
	@Override
	public String name() {
		return "amp-fixture";
	}

	@Override
	public void bootstrap(ProgramArgs args) {
		// Client only: the dedicated server's option parser rejects unknown options, the client's ignores them.
		if (args.hasValue("accessToken")) args.put("ampFixtureMarker", "early");
		LoggerFactory.getLogger("amp-fixture").info("AMP_FIXTURE_EARLY_BOOTSTRAP");
	}
}
