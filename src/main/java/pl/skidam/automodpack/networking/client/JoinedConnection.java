package pl.skidam.automodpack.networking.client;

/** A connection the player joins with, unlike the ones that only ping a server for the server list. */
public interface JoinedConnection {
	void automodpack$joining();
}
