package pl.skidam.automodpack_core.protocol;

import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The URL contract's one route table: the reserved document names and the content-addressed objects. */
public final class ContractRoutes {
	public static final String ADVERTISE_KEY = "advertise";
	/** The signed binding of the served head and journal; unauthenticated like the advertisement. */
	public static final String HEAD_SIGNATURE_KEY = "head.sig";
	/** The signature over the served advertisement; served wherever the advertisement is, never exported. */
	public static final String ADVERTISE_SIGNATURE_KEY = "advertise.sig";

	private ContractRoutes() {}

	/** The hosting key a request target names, or null when the target names no route. */
	public static String key(String target) {
		if (target.equals("/" + ADVERTISE_KEY)) return ADVERTISE_KEY;
		if (target.equals("/" + HEAD_SIGNATURE_KEY)) return HEAD_SIGNATURE_KEY;
		if (target.equals("/" + ADVERTISE_SIGNATURE_KEY)) return ADVERTISE_SIGNATURE_KEY;
		if (target.equals("/" + GenerationHosting.HEAD_DOCUMENT_KEY)) return GenerationHosting.HEAD_DOCUMENT_KEY;
		if (target.equals("/" + GenerationHosting.JOURNAL_KEY)) return GenerationHosting.JOURNAL_KEY;
		if (target.startsWith("/objects/")) {
			String sha1 = target.substring("/objects/".length());
			return HashUtils.isSha1(sha1) ? HashUtils.normalizeSha1(sha1) : null;
		}
		return null;
	}
}
