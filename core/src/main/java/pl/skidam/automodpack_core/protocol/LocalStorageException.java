package pl.skidam.automodpack_core.protocol;

import java.io.IOException;

/** This computer's own files could not be read or written: never the server's fault, and asking the server again cannot help. */
public class LocalStorageException extends IOException {
	public LocalStorageException(String message, Throwable cause) {
		super(message, cause);
	}
}
