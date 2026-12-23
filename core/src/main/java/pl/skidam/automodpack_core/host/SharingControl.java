package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.util.Optional;

/** The switch between hosting and not hosting that only a world's owner has. A dedicated server always hosts. */
public interface SharingControl {
	/** What a dedicated server has. */
	SharingControl NONE = new SharingControl() {
		@Override
		public Optional<ServerScreenJsons.Sharing> current() {
			return Optional.empty();
		}

		@Override
		public boolean set(String packId, boolean shared) {
			return false;
		}
	};

	Optional<ServerScreenJsons.Sharing> current() throws IOException;

	/** Shares or stops sharing that pack; false when it is not the one {@link #current} names. */
	boolean set(String packId, boolean shared) throws IOException;
}
