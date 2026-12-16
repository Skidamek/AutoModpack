package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Objects;

/** The identity of a watched file as the refresher last saw it, so an unchanged file is never read again. */
record FileStamp(FileTime lastModified, long size, Object fileKey) {
	static final FileStamp ABSENT = new FileStamp(null, -1L, null);

	static FileStamp read(Path file, LinkOption... options) throws IOException {
		try {
			BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, options);
			return new FileStamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
		} catch (NoSuchFileException e) {
			return ABSENT;
		}
	}

	boolean matches(FileStamp other) {
		return other != null && size == other.size && Objects.equals(lastModified, other.lastModified)
				&& Objects.equals(fileKey, other.fileKey);
	}
}
