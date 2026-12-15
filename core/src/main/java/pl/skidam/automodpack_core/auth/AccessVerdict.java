package pl.skidam.automodpack_core.auth;

/** The three outcomes of checking whether a download bearer may proceed. */
public enum AccessVerdict {
	ALLOWED, DENIED, UNAVAILABLE
}
