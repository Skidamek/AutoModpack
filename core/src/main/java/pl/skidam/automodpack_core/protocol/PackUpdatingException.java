package pl.skidam.automodpack_core.protocol;

import java.io.IOException;

/**
 * The server's signed head verified, but the head or journal it serves does not hash to it, even after one fetch
 * without validators: a bucket mid-sync or a stale cache. The pack is being updated; nothing was downloaded, and the
 * identity is not in question.
 */
public final class PackUpdatingException extends IOException {
	public PackUpdatingException(String origin) {
		super("The modpack on " + origin
				+ " is being updated right now: its signed head and the files it serves disagree. Try again in a moment");
	}
}
