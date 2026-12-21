package pl.skidam.automodpack.init;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;

/*? if fabric {*/
import pl.skidam.automodpack.client.ClientModConfigReload;
import pl.skidam.automodpack.client.ClientOptionsReload;
import pl.skidam.automodpack.client.ClientShaderReload;
import pl.skidam.automodpack.client.HotwireLiveMods;
import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack_core.screen.ScreenManager;


public class FabricInit {
	private static final Logger LOGGER = LogManager.getLogger(FabricInit.class);


	public static void onInitialize() {

		Environment.markGameStarted();

		long start = System.currentTimeMillis();
		LOGGER.debug("Launching AutoModpack...");

		Common.init();

		if (Environment.current().isServer()) {
			Common.serverInit();
		} else {
			ScreenManager.install(new ScreenImpl());
			ClientOptionsReload.install();
			ClientShaderReload.installIfPresent();
			ClientModConfigReload.installIfPresent();
			HotwireLiveMods.installIfPresent();
		}

		LOGGER.debug("AutoModpack launched! took " + (System.currentTimeMillis() - start) + "ms");
	}
}
/*?}*/
