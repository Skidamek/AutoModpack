package pl.skidam.automodpack_core.client;

/**
 * Whether an apply installs the pack for the first time or advances an installed one. It drives the first-install
 * consent, the launch restart type, and the in-game full-download restart type; the flow's entry never decides it.
 */
enum InstallKind {
	FIRST_INSTALL, INSTALLED
}
