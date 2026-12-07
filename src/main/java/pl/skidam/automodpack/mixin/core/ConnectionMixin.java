package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import net.minecraft.network.Connection;

import pl.skidam.automodpack.networking.server.ModdedClientFlag;

@Mixin(Connection.class)
public abstract class ConnectionMixin implements ModdedClientFlag {
	// Written on the login worker or server thread, read on the server thread at placeNewPlayer.
	@Unique
	private volatile Boolean automodpack$hasAutoModpack;

	@Override
	public Boolean automodpack$hasAutoModpack() {
		return automodpack$hasAutoModpack;
	}

	@Override
	public void automodpack$setHasAutoModpack(boolean hasAutoModpack) {
		automodpack$hasAutoModpack = hasAutoModpack;
	}
}
