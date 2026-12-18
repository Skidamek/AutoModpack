package pl.skidam.automodpack.networking.server;

import net.minecraft.network.Connection;

/*? if >=1.20.2 {*/
import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
/*?}*/

/** Mixin bridge for server packet listeners to expose their connection and configuration sync task. */
public interface ServerConfigSyncReceiver {
	Connection automodpack$connection();

	/*? if >=1.20.2 {*/
	default void automodpack$handleConfigConnect(ConfigConnectPayload payload) {}
	/*?}*/
}
