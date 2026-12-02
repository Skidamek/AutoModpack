package pl.skidam.automodpack.client;

/*? if forge {*/
/*import net.minecraftforge.fml.ModContainer;
import net.minecraftforge.fml.ModList;

import pl.skidam.automodpack.client.ui.screen.InstalledModpacksScreen;
import pl.skidam.automodpack_core.AutoModpack;

/^? if <1.19 {^/
/^import net.minecraftforge.client.ConfigGuiHandler;
^//^?} else {^/
import net.minecraftforge.client.ConfigScreenHandler;
/^?}^/

public final class ForgeClientConfig {
	private ForgeClientConfig() {}

	public static void register() {
		ModContainer container = ModList.get().getModContainerById(AutoModpack.ID + "_mod").orElseThrow();
		/^? if <1.19 {^/
		/^container.registerExtensionPoint(ConfigGuiHandler.ConfigGuiFactory.class, () -> new ConfigGuiHandler.ConfigGuiFactory(parent -> new InstalledModpacksScreen(parent)));
		^//^?} else {^/
		container.registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory.class, () -> new ConfigScreenHandler.ConfigScreenFactory((client, parent) -> new InstalledModpacksScreen(parent)));
		/^?}^/
	}
}
*//*?}*/
