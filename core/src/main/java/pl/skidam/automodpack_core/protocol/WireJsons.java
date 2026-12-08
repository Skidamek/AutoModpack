package pl.skidam.automodpack_core.protocol;

import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

public final class WireJsons {
	public static final int WIRE_CONTRACT_VERSION = 1;

	private WireJsons() {}

	public static class RouteFields {
		public ModpackConnectionMode mode;
		public String host;
		public Integer port;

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

	public static class TargetFields {
		public String mc;
		public String loader;
		public String loaderVersion;

		public TargetFields() {}

		public TargetFields(String mc, String loader, String loaderVersion) {
			this.mc = mc;
			this.loader = loader;
			this.loaderVersion = loaderVersion;
		}
	}

	public static class PackSummaryFields {
		public String id;
		public String name;
		public int files;
		public long bytes;

		public PackSummaryFields() {}

		public PackSummaryFields(String id, String name, int files, long bytes) {
			this.id = id;
			this.name = name;
			this.files = files;
			this.bytes = bytes;
		}
	}

	/** How a connect packet's contract relates to this build's. */
	public enum Contract {
		MATCH, MISMATCH_OPTIONAL, MISMATCH_REQUIRED
	}

	/**
	 * The part of a connect packet every contract keeps: {@code v}, {@code require}, {@code amVersion} and {@code mcVersion}
	 * never change name or type, so a client can decide what to do with a packet it cannot otherwise read.
	 * Read by hand, never through Gson, so it survives any change to the rest of the packet.
	 */
	public record ConnectHeader(int v, boolean require, String amVersion, String mcVersion) {
		/** Throws when {@code json} is not a JSON object; a missing or mistyped {@code require} counts as required. */
		public static ConnectHeader read(String json) {
			JsonObject object = JsonParser.parseString(json).getAsJsonObject();
			return new ConnectHeader(
					intOr(object, "v", -1), booleanOr(object, "require", true), stringOr(object, "amVersion"),
					stringOr(object, "mcVersion"));
		}

		public Contract contract() {
			if (v == WIRE_CONTRACT_VERSION) return Contract.MATCH;
			return require ? Contract.MISMATCH_REQUIRED : Contract.MISMATCH_OPTIONAL;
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

	public static class ConnectDataFields {
		/** Frozen across contracts, see {@link ConnectHeader}. */
		public int v = WIRE_CONTRACT_VERSION;
		public String amVersion;
		public String mcVersion;
		/** The host's loader and loader version, so a same-Minecraft mismatch can name the exact target to switch to. */
		public String loader;
		public String loaderVersion;
		/** Null accepts any loader; a set accepts only its members. */
		public Set<String> accepts;
		/** Frozen across contracts, see {@link ConnectHeader}. */
		public boolean require;
		public boolean generating;
		public RouteFields route;
		public Secrets.Secret secret;

		public ConnectDataFields() {}

		public ConnectDataFields(String amVersion, String mcVersion, Set<String> accepts, boolean require,
				boolean generating, RouteFields route, Secrets.Secret secret) {
			this(amVersion, mcVersion, null, null, accepts, require, generating, route, secret);
		}

		public ConnectDataFields(String amVersion, String mcVersion, String loader, String loaderVersion,
				Set<String> accepts, boolean require, boolean generating, RouteFields route, Secrets.Secret secret) {
			this.v = WIRE_CONTRACT_VERSION;
			this.amVersion = amVersion;
			this.mcVersion = mcVersion;
			this.loader = loader;
			this.loaderVersion = loaderVersion;
			this.accepts = accepts;
			this.require = require;
			this.generating = generating;
			this.route = route;
			this.secret = secret;
		}

		public String toJson() {
			return ConfigTools.COMPACT.toJson(this);
		}

		public static ConnectDataFields fromJson(String json) {
			return ConfigTools.parse(json, ConnectDataFields.class);
		}
	}

	public static class AdvertiseFields {
		public int v = WIRE_CONTRACT_VERSION;
		public String amVersion;
		public PackSummaryFields pack;
		public PackAbsence.Kind absence;
		public TargetFields target;
		public boolean require;
		/** True when downloading needs a login-issued secret. */
		public boolean authRequired;
		public RouteFields route;
		public String generation;

		public AdvertiseFields() {}

		public String toJson() {
			return ConfigTools.COMPACT.toJson(this);
		}

		public static AdvertiseFields fromJson(String json) {
			return ConfigTools.parse(json, AdvertiseFields.class);
		}
	}
}
