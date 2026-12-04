package pl.skidam.automodpack_core.utils;

public final class ForceProfilePin {
	private ForceProfilePin() {}

	public static void pinRotational(boolean rotational) {
		ForceProfile.pinnedRotational = rotational;
	}
}
