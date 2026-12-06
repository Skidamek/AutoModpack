package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Objects;

/** The identity of the secrets document as the refresher last saw it, so an unchanged file is never read again. */
record DocumentStamp(FileTime lastModified, long size, Object fileKey) {
	static final DocumentStamp ABSENT = new DocumentStamp(null, -1L, null);

	static DocumentStamp read(Path file) throws IOException {
		try {
			BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
			return new DocumentStamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
		} catch (NoSuchFileException e) {
			return ABSENT;
		}
	}

	boolean matches(DocumentStamp other) {
		return other != null && size == other.size && Objects.equals(lastModified, other.lastModified) && Objects.equals(fileKey, other.fileKey);
	}
}
