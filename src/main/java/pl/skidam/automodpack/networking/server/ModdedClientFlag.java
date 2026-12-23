package pl.skidam.automodpack.networking.server;

/** Whether the client on a connection runs AutoModpack, decided during login and read when the player is placed. Implemented on Connection by ConnectionMixin. */
public interface ModdedClientFlag {
	/** Null until the login check decided. */
	Boolean automodpack$hasAutoModpack();

	void automodpack$setHasAutoModpack(boolean hasAutoModpack);

	/** The Server screen version the client named in its login answer; 0 when it has none. */
	byte automodpack$serverScreenVersion();

	void automodpack$setServerScreenVersion(byte version);

	boolean automodpack$consumePendingConfigSync();

	void automodpack$setPendingConfigSync(boolean pending);
}
