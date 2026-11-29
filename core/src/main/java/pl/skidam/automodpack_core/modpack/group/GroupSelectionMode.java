package pl.skidam.automodpack_core.modpack.group;

/** REQUIRED always installs, RECOMMENDED starts selected, OPTIONAL starts unselected, AUTOMATIC installs only when a selected group requires it. */
public enum GroupSelectionMode {
	REQUIRED,
	RECOMMENDED,
	OPTIONAL,
	AUTOMATIC;

	public boolean alwaysInstalled() {
		return this == REQUIRED;
	}

	public boolean arrivesSelected() {
		return this == REQUIRED || this == RECOMMENDED;
	}

	public boolean choosable() {
		return this == RECOMMENDED || this == OPTIONAL;
	}

	public boolean automatic() {
		return this == AUTOMATIC;
	}
}
