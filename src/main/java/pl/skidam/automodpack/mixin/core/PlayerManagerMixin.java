package pl.skidam.automodpack.mixin.core;

import pl.skidam.automodpack_core.config.ServerConfigStore;

import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import pl.skidam.automodpack.modpack.GameHelpers;
import pl.skidam.automodpack.networking.server.ModdedClientFlag;

/*? if >1.20.3 {*/
import net.minecraft.server.network.CommonListenerCookie;
/*?}*/


@Mixin(PlayerList.class)
public class PlayerManagerMixin {

/*? if >1.20.3 {*/
	@WrapMethod(method = "placeNewPlayer")
	private void onPlayerConnect(Connection connection, ServerPlayer player, CommonListenerCookie clientData, Operation<Void> original) {
		original.call(connection, player, clientData);
/*?} else {*/
/*@WrapMethod(method = "placeNewPlayer")
private void onPlayerConnect(Connection connection, ServerPlayer player, Operation<Void> original) {
original.call(connection, player);
*//*?}*/
		Boolean hasAutoModpack = ((ModdedClientFlag) connection).automodpack$hasAutoModpack();
		// Null when AutoModpack's login check never decided, e.g. a singleplayer connection; that only skips the nag (see #292).
		if (hasAutoModpack == null) return;
		if (ServerConfigStore.current().nagUnModdedClients && !hasAutoModpack) GameHelpers.sendNag(player, ServerConfigStore.current());
	}
}
