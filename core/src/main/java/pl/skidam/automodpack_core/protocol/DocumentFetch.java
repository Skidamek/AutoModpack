package pl.skidam.automodpack_core.protocol;

import java.nio.file.Path;

/**
 * Outcome of one document fetch: the written file, or {@code unchanged} when a conditional request answered UNCHANGED
 * (nothing written). {@code etag} is the host's own validator from a 200, replayed next fetch so foreign hosts whose
 * ETags are not our sha1 can answer 304.
 */
public record DocumentFetch(Path path, boolean unchanged, String etag) {}
