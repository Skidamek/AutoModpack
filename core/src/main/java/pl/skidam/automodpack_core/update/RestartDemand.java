package pl.skidam.automodpack_core.update;

/** What applying a plan means for a relaunch; preload never produces {@link #OFFERED}. */
public enum RestartDemand {
	REQUIRED,
	OFFERED,
	NONE
}
