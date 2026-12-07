package xyz.bluspring.knit.loader.api;

import java.nio.file.Path;

/** Compile-time stub of Kilt's Knit API; never bundled, provided at runtime by Kilt. */
public interface KnitModScanSetupApi extends KnitApi {
	/** Adds a directory to scan for mods. */
	void addModDirectory(Path path);
}
