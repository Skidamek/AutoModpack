package pl.skidam.automodpack_core.protocol;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.net.EndpointPaths;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

public final class WireJsons {
	public static final int WIRE_CONTRACT_VERSION = 1;
	public static final int MAX_ACCEPTED_CONTRACT_VERSION = 2;

	public static boolean acceptsContract(int contract) {
		return contract == WIRE_CONTRACT_VERSION || contract == MAX_ACCEPTED_CONTRACT_VERSION;
	}

	private WireJsons() {}

	public static class RouteFields {
		public ModpackConnectionMode mode;
		public String host;
		public Integer port;
		// Optional HTTP base path (e.g. "/my-pack"); null when serving from the host root.
		public String path;
		// Optional HTTP documents subfolder under path (e.g. "/v/1.4.0-12"); null when documents sit at path.
		public String documentsPath;
		// Hex marker the HOLEPUNCH lanes seal under; null means AutoModpack's own.
		public String marker;

		public RouteFields() {}

		public RouteFields(ModpackConnectionMode mode, String host, Integer port) {
			this(mode, host, port, null, null);
		}

		public RouteFields(ModpackConnectionMode mode, String host, Integer port, String path, String documentsPath) {
			this.mode = mode;
			this.host = host;
			this.port = port;
			this.path = path;
			this.documentsPath = documentsPath;
		}

		public static RouteFields fromServerConfig(ServerConfigJsons.ServerConfigFieldsV3 config) {
			String host = config.advertisedEndpointHost == null || config.advertisedEndpointHost.isBlank() ? null
					: config.advertisedEndpointHost;
			Integer port = config.advertisedEndpointPort < 1 ? null : config.advertisedEndpointPort;
			String path = config.connectionMode == ModpackConnectionMode.HTTP
					? EndpointPaths.normalizeOrNull(config.advertisedEndpointPath)
					: null;
			String documentsPath = config.connectionMode == ModpackConnectionMode.HTTP
					? EndpointPaths.normalizeOrNull(config.advertisedDocumentsPath)
					: null;
			return new RouteFields(config.connectionMode, host, port, path, documentsPath);
		}
	}

	/** Names match the manifest's; {@code size} is in bytes like manifest items. */
	public static class PackSummaryFields {
		public String modpackId;
		public String modpackName;
		public int files;
		public long size;

		public PackSummaryFields() {}

		public PackSummaryFields(String modpackId, String modpackName, int files, long size) {
			this.modpackId = modpackId;
			this.modpackName = modpackName;
			this.files = files;
			this.size = size;
		}
	}

	/** How a connect packet's contract relates to this build's. */
	public enum Contract {
		MATCH, MISMATCH_OPTIONAL, MISMATCH_REQUIRED
	}

	// Frozen keys, read by hand so any contract can parse them; a probe is a proxy asking only whether AutoModpack is installed.
	public record ConnectHeader(int contract, boolean required, String version, String mcVersion, boolean probe) {
		/** Throws when {@code json} is not a JSON object; a missing or mistyped {@code required} counts as required. */
		public static ConnectHeader read(String json) {
			JsonObject object = JsonParser.parseString(json).getAsJsonObject();
			return new ConnectHeader(
					intOr(object, "contract", -1), booleanOr(object, "required", true), stringOr(object, "version"),
					stringOr(object, "mcVersion"), booleanOr(object, "probe", false));
		}

		public Contract match() {
			if (acceptsContract(contract)) return Contract.MATCH;
			return required ? Contract.MISMATCH_REQUIRED : Contract.MISMATCH_OPTIONAL;
		}

		private static int intOr(JsonObject object, String key, int fallback) {
			JsonElement value = object.get(key);
			return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber() ? value.getAsInt()
					: fallback;
		}

		private static boolean booleanOr(JsonObject object, String key, boolean fallback) {
			JsonElement value = object.get(key);
			return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
					? value.getAsBoolean()
					: fallback;
		}

		private static String stringOr(JsonObject object, String key) {
			JsonElement value = object.get(key);
			return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
					? value.getAsString()
					: null;
		}
	}

	// pack is null when there is nothing to sync; loader fields are null when the host does not advertise versions.
	public static class AdvertiseFields {
		/** Frozen across contracts, see {@link ConnectHeader}. */
		public int contract = WIRE_CONTRACT_VERSION;
		// Frozen.
		public String version;
		// Frozen.
		public String mcVersion;
		public String loader;
		public String loaderVersion;
		/** Frozen. */
		public boolean required;
		/** True when downloading needs a login-issued secret. */
		public boolean secretRequired;
		public PackSummaryFields pack;
		public RouteFields route;

		public String toJson() {
			return ConfigTools.COMPACT.toJson(this);
		}

		public static AdvertiseFields fromJson(String json) {
			return ConfigTools.parse(json, AdvertiseFields.class);
		}
	}

	/** The unauthenticated login query: route and login secret plus hints the host advertises; authoritative versions come from {@link AdvertiseFields}. */
	public static class ConnectFields {
		/** Frozen across contracts, see {@link ConnectHeader}. */
		public int contract = WIRE_CONTRACT_VERSION;
		/** Hint only; authenticate through the advertisement before acting on it. */
		public String version;
		/** Hint only; authenticate through the advertisement before acting on it. */
		public String mcVersion;
		public String loader;
		/** Frozen. */
		public boolean required;
		public RouteFields route;
		public Secrets.Secret secret;

		public ConnectFields() {}

		public String toJson() {
			return ConfigTools.COMPACT.toJson(this);
		}

		public static ConnectFields fromJson(String json) {
			return ConfigTools.parse(json, ConnectFields.class);
		}
	}

	/**
	 * Play-state notice that a generation is published: {@code contentToken} lets an up-to-date client stop without a
	 * request, {@code force} asks a client that is behind to update now, and {@code reconfigure} says whether it does so
	 * through the configuration phase or by rejoining.
	 */
	public static class LiveSyncFields {
		public int contract = WIRE_CONTRACT_VERSION;
		public String contentToken;
		public boolean force;
		public boolean reconfigure;
		public ConnectFields connect;

		public LiveSyncFields() {}

		public String toJson() {
			return ConfigTools.COMPACT.toJson(this);
		}

		public static LiveSyncFields fromJson(String json) {
			return ConfigTools.parse(json, LiveSyncFields.class);
		}
	}
}
