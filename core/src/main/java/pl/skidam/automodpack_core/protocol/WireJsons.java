package pl.skidam.automodpack_core.protocol;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

public final class WireJsons {
	public static final int WIRE_CONTRACT_VERSION = 1;

	private WireJsons() {}

	public static class RouteFields {
		public ModpackConnectionMode mode;
		public String host;
		public Integer port;
		/** Hex mcholepunch marker HOLEPUNCH lanes seal under; only a proxy routing per server sets it, null means AutoModpack's own. */
		public String marker;

		public RouteFields() {}

		public RouteFields(ModpackConnectionMode mode, String host, Integer port) {
			this.mode = mode;
			this.host = host;
			this.port = port;
		}

		public static RouteFields fromServerConfig(ServerConfigJsons.ServerConfigFieldsV3 config) {
			String host = config.advertisedEndpointHost == null || config.advertisedEndpointHost.isBlank() ? null
					: config.advertisedEndpointHost;
			Integer port = config.advertisedEndpointPort < 1 ? null : config.advertisedEndpointPort;
			return new RouteFields(config.connectionMode, host, port);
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

	/**
	 * The part of every contract that never changes name or type: {@code contract}, {@code required}, {@code version}
	 * and {@code mcVersion}, so a client can decide what to do with a packet it cannot otherwise read. Read by hand,
	 * never through Gson, so it survives any change to the rest of the packet.
	 */
	public record ConnectHeader(int contract, boolean required, String version, String mcVersion) {
		/** Throws when {@code json} is not a JSON object; a missing or mistyped {@code required} counts as required. */
		public static ConnectHeader read(String json) {
			JsonObject object = JsonParser.parseString(json).getAsJsonObject();
			return new ConnectHeader(
					intOr(object, "contract", -1), booleanOr(object, "required", true), stringOr(object, "version"),
					stringOr(object, "mcVersion"));
		}

		public Contract match() {
			if (contract == WIRE_CONTRACT_VERSION) return Contract.MATCH;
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

	/**
	 * What a host says about itself, served by GET /advertise. Top level describes the host; {@code pack} is null when
	 * there is nothing to sync; {@code loader} fields are null when the host does not advertise versions to sync.
	 */
	public static class AdvertiseFields {
		/** Frozen across contracts, see {@link ConnectHeader}. */
		public int contract = WIRE_CONTRACT_VERSION;
		/** The host's running AutoModpack version. Frozen. */
		public String version;
		/** The host's Minecraft version. Frozen. */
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

	/** The login query: the advertisement plus what only a login can carry. */
	public static class ConnectFields extends AdvertiseFields {
		public Secrets.Secret secret;

		public static ConnectFields fromJson(String json) {
			return ConfigTools.parse(json, ConnectFields.class);
		}
	}
}
