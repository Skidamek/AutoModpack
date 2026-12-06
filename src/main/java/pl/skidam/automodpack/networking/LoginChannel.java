package pl.skidam.automodpack.networking;

import java.util.Locale;

import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack_core.AutoModpack;

/** The fixed login channels AutoModpack speaks; the names and query ids are part of the shipped wire protocol. */
public enum LoginChannel {
	HANDSHAKE(-100),
	CONNECT(-102);

	private final int queryId;

	LoginChannel(int queryId) {
		this.queryId = queryId;
	}

	public int queryId() {
		return queryId;
	}

	public Identifier id() {
		return Common.id(name().toLowerCase(Locale.ROOT));
	}

	public static LoginChannel byId(Identifier id) {
		if (id == null || !id.getNamespace().equalsIgnoreCase(AutoModpack.ID)) return null;
		return switch (id.getPath().toLowerCase(Locale.ROOT)) {
			case "handshake" -> HANDSHAKE;
			case "connect" -> CONNECT;
			default -> null;
		};
	}

	public static LoginChannel byQueryId(int queryId) {
		return switch (queryId) {
			case -100 -> HANDSHAKE;
			case -102 -> CONNECT;
			default -> null;
		};
	}
}
