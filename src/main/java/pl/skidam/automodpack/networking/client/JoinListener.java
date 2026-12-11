package pl.skidam.automodpack.networking.client;

import net.minecraft.network.Connection;

public interface JoinListener {
	Connection automodpack$connection();

	void automodpack$markIntentionalDisconnect();
}
