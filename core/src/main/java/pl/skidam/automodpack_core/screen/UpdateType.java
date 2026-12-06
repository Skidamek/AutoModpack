package pl.skidam.automodpack_core.screen;

import java.util.Locale;

public enum UpdateType {
	FULL, UPDATE, SELECT, AUTOMODPACK;

	@Override
	public String toString() {
		return name().toLowerCase(Locale.ROOT);
	}
}
