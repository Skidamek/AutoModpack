package pl.skidam.automodpack_core.modpack.generation;

import pl.skidam.automodpack_core.utils.HashUtils;

public record ContentRef(String sha1, long size) implements Comparable<ContentRef> {
	public ContentRef {
		sha1 = HashUtils.requireDigest(sha1, "content SHA-1");
		if (size < 0) throw new IllegalArgumentException("Negative content size for " + sha1);
	}

	@Override
	public int compareTo(ContentRef other) {
		int order = sha1.compareTo(other.sha1);
		return order != 0 ? order : Long.compare(size, other.size);
	}
}
