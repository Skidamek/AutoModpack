package pl.skidam.automodpack_core.utils;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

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
	private final List<String> ownerFolders;

	public Sha1CollisionException(String message, String sha1, String expectedSha512, String actualSha512,
			String fileName, Path storedObject) {
		this(message, sha1, expectedSha512, actualSha512, fileName, storedObject, List.of());
	}

	private Sha1CollisionException(String message, String sha1, String expectedSha512, String actualSha512,
			String fileName, Path storedObject, List<String> ownerFolders) {
		super(message);
		this.sha1 = sha1;
		this.expectedSha512 = expectedSha512;
		this.actualSha512 = actualSha512;
		this.fileName = fileName;
		this.storedObject = storedObject;
		this.ownerFolders = ownerFolders == null ? List.of() : List.copyOf(ownerFolders);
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

	public List<String> ownerFolders() {
		return ownerFolders;
	}

	/** Returns a copy carrying the other instance folders that hold the colliding object. */
	public Sha1CollisionException withOwners(List<String> owners) {
		List<String> copy = owners == null ? List.of() : List.copyOf(owners);
		String ownerText = copy.isEmpty() ? "" : " (also held by: " + String.join(", ", copy) + ")";
		return new Sha1CollisionException(
				getMessage() + ownerText, sha1, expectedSha512, actualSha512, fileName, storedObject, copy);
	}
}
