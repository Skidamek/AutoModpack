package pl.skidam.automodpack_core.update;

import java.io.IOException;

import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;

/**
 * One durable client owner's root set: every content-addressed object the owner still needs kept.
 *
 * <p>
 * Collection walks the explicit roots in {@link CasCollector}; an owner that cannot read its own state throws, and the
 * whole sweep refuses to run. An unreadable owner never pins nothing, because an empty pin would let collection delete
 * bytes the owner still needs.
 * </p>
 */
interface GcRoot {
	/** Pins everything this owner still needs; an unreadable owner throws instead of pinning an empty set. */
	void pin(ExpectedSizes retained) throws IOException;

	/** Pins for a routine ownership receipt, where an owner may answer from a parse-light view; collection keeps the strict proof. */
	default void pin(ExpectedSizes retained, boolean receiptOnly) throws IOException {
		pin(retained);
	}
}
