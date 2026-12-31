package pl.skidam.automodpack_core.utils;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Two different byte sequences shared the same SHA-1. Never silently replace or reuse an object across a collision:
 * the other pack or file may own the stored bytes.
 */
public final class Sha1CollisionException extends IOException {
	private final String sha1;
	private final String expectedSha512;
	private final String actualSha512;
	private final String fileName;
	private final Path storedObject;

	public Sha1CollisionException(String message, String sha1, String expectedSha512, String actualSha512,
			String fileName, Path storedObject) {
		super(message);
		this.sha1 = sha1;
		this.expectedSha512 = expectedSha512;
		this.actualSha512 = actualSha512;
		this.fileName = fileName;
		this.storedObject = storedObject;
	}

	public String sha1() {
		return sha1;
	}

	public String expectedSha512() {
		return expectedSha512;
	}

	public String actualSha512() {
		return actualSha512;
	}

	public String fileName() {
		return fileName;
	}

	public Path storedObject() {
		return storedObject;
	}
}
