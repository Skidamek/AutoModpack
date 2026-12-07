package xyz.bluspring.knit.loader.api;

/** Compile-time stub of Kilt's Knit API, trimmed to the callback AutoModpack implements; the runtime interface carries more extension points. */
public interface KnitNativeModCompatExtension {
	/** Called before mod scan begins. */
	default void setupModScanning(KnitModScanSetupApi api) {}
}
