package pl.skidam.automodpack.networking.server;

import pl.skidam.automodpack_core.auth.Secrets;

/** What login learned about the client on a connection: whether it runs AutoModpack and the download secret it got. Implemented on Connection by ConnectionMixin. */
public interface ModdedClientFlag {
	/** Null until the login check decided. */
	Boolean automodpack$hasAutoModpack();

	void automodpack$setHasAutoModpack(boolean hasAutoModpack);

	/** The Server screen version the client named in its login answer; 0 when it has none. */
	byte automodpack$serverScreenVersion();

	void automodpack$setServerScreenVersion(byte version);

	/** The download secret this connection was given, or null. */
	Secrets.Secret automodpack$downloadSecret();

	void automodpack$setDownloadSecret(Secrets.Secret secret);

	boolean automodpack$consumePendingConfigSync();

	void automodpack$setPendingConfigSync(boolean pending);
}
