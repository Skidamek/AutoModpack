package pl.skidam.automodpack.init;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.AutoModpack;

import pl.skidam.automodpack_core.env.Environment;

/*? if forge {*/
/*import pl.skidam.automodpack.client.ForgeClientConfig;
import pl.skidam.automodpack.client.ClientModConfigReload;
import pl.skidam.automodpack.client.ClientOptionsReload;
import pl.skidam.automodpack.client.ClientShaderReload;
import pl.skidam.automodpack.client.HotwireLiveMods;
import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.modpack.Commands;
import pl.skidam.automodpack_core.screen.ScreenManager;

import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;


@Mod(AutoModpack.ID + "_mod")
public class ForgeInit {
	private static final Logger LOGGER = LogManager.getLogger(ForgeInit.class);


	public ForgeInit() {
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
			ForgeClientConfig.register();
		}


		LOGGER.debug("AutoModpack launched! took " + (System.currentTimeMillis() - start) + "ms");
	}

	@Mod.EventBusSubscriber(modid = AutoModpack.ID + "_mod")
	public static class events {
		@SubscribeEvent
		public static void onCommandsRegister(RegisterCommandsEvent event) {
			Commands.register(event.getDispatcher());
		}
	}
}
*//*?}*/
