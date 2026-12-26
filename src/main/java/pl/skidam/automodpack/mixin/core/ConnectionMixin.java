package pl.skidam.automodpack.mixin.core;

import java.util.concurrent.atomic.AtomicBoolean;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import net.minecraft.network.Connection;

import pl.skidam.automodpack.networking.server.ModdedClientFlag;
import pl.skidam.automodpack_core.auth.Secrets;

@Mixin(Connection.class)
public abstract class ConnectionMixin implements ModdedClientFlag {
	// Written on the login worker or server thread, read on the server thread at placeNewPlayer.
	@Unique
	private volatile Boolean automodpack$hasAutoModpack;

	@Unique
	private volatile byte automodpack$serverScreenVersion;

	@Unique
	private volatile Secrets.Secret automodpack$downloadSecret;

	@Unique
	private final AtomicBoolean automodpack$pendingConfigSync = new AtomicBoolean();

	@Override
	public Boolean automodpack$hasAutoModpack() {
		return automodpack$hasAutoModpack;
	}

	@Override
	public void automodpack$setHasAutoModpack(boolean hasAutoModpack) {
		automodpack$hasAutoModpack = hasAutoModpack;
	}

	@Override
	public byte automodpack$serverScreenVersion() {
		return automodpack$serverScreenVersion;
	}

	@Override
	public void automodpack$setServerScreenVersion(byte version) {
		automodpack$serverScreenVersion = version;
	}

	@Override
	public Secrets.Secret automodpack$downloadSecret() {
		return automodpack$downloadSecret;
	}

	@Override
	public void automodpack$setDownloadSecret(Secrets.Secret secret) {
		automodpack$downloadSecret = secret;
	}

	@Override
	public boolean automodpack$consumePendingConfigSync() {
		return automodpack$pendingConfigSync.getAndSet(false);
	}

	@Override
	public void automodpack$setPendingConfigSync(boolean pending) {
		automodpack$pendingConfigSync.set(pending);
	}
}
