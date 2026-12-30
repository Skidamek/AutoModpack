package pl.skidam.automodpack_core.auth;

import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.annotations.SerializedName;

import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.EndpointPaths;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.mcholepunch.Marker;

public class ConnectionJsons {

	@JsonAdapter(ConnectionInfo.Adapter.class)
	public static class ConnectionInfo {
		@SerializedName(value = "origin", alternate = "serverAddress")
		public InetSocketAddress origin; // player-entered Minecraft identity and certificate trust root; the primary route updates and secrets flow over
		@SerializedName(value = "endpoint", alternate = "hostAddress")
		public InetSocketAddress endpoint; // server-advertised AutoModpack route; not an authenticated identity
		public ModpackConnectionMode connectionMode;
		public String path; // optional HTTP base path (e.g. "/my-pack"), null when serving from the host root
		public String documentsPath; // optional HTTP documents subfolder under path (e.g. "/v/1.4.0-12"), null when none
		public String marker; // hex mcholepunch marker a proxy assigned this pack's server; null seals HOLEPUNCH lanes under AutoModpack's own
		public List<String> approvedOrigins; // formatted origins the player allowed to serve this pack; origin always stays among them
		public transient String expectedFingerprint; // runtime-only exact certificate pin bound to origin
		public transient String expectedSigningFingerprint; // runtime-only Server fingerprint every /head.sig must verify under

		public ConnectionInfo() {}

		public ConnectionInfo(InetSocketAddress origin, InetSocketAddress endpoint,
				ModpackConnectionMode connectionMode, String expectedFingerprint) {
			this.origin = origin;
			this.endpoint = endpoint;
			this.connectionMode = connectionMode;
			this.expectedFingerprint = expectedFingerprint;
		}

		public boolean isComplete() {
			return origin != null && endpoint != null && connectionMode != null && !origin.getHostString().isBlank()
					&& !endpoint.getHostString().isBlank();
		}

		public String basePath() {
			return path == null ? "" : path;
		}

		public String documentsSubpath() {
			return documentsPath == null ? "" : documentsPath;
		}

		public String documentPrefix() {
			return EndpointPaths.documentPrefix(basePath(), documentsSubpath());
		}

		/** Copies this stored route under fresh runtime trust pins, keeping its endpoint, mode, paths, marker, and approved origins. */
		public ConnectionInfo withTrust(InetSocketAddress routeOrigin, String certificatePin, String signingPin) {
			ConnectionInfo copy = new ConnectionInfo(routeOrigin, endpoint, connectionMode, certificatePin);
			copy.expectedSigningFingerprint = signingPin;
			copy.path = path;
			copy.documentsPath = documentsPath;
			copy.marker = marker;
			approvedOrigins().forEach(copy::approveOrigin);
			return copy;
		}

		public List<String> approvedOrigins() {
			return approvedOrigins == null ? List.of() : approvedOrigins;
		}

		public boolean isApprovedOrigin(InetSocketAddress origin) {
			return origin != null && approvedOrigins().contains(AddressHelpers.formatAddress(origin));
		}

		public void approveOrigin(String formattedOrigin) {
			if (approvedOrigins == null) approvedOrigins = new ArrayList<>();
			if (!approvedOrigins.contains(formattedOrigin)) approvedOrigins.add(formattedOrigin);
		}

		public static final class Adapter implements JsonSerializer<ConnectionInfo>, JsonDeserializer<ConnectionInfo> {
			@Override
			public JsonElement serialize(ConnectionInfo source, Type type, JsonSerializationContext context) {
				JsonObject object = new JsonObject();
				if (source.origin != null) object.addProperty("origin", AddressHelpers.formatAddress(source.origin));
				if (source.endpoint != null) {
					object.addProperty("endpoint", AddressHelpers.formatAddress(source.endpoint));
				}
				object.add("connectionMode", context.serialize(source.connectionMode));
				if (source.path != null) object.addProperty("path", source.path);
				if (source.documentsPath != null) object.addProperty("documentsPath", source.documentsPath);
				if (source.marker != null) object.addProperty("marker", source.marker);
				if (!source.approvedOrigins().isEmpty()) {
					JsonArray approved = new JsonArray();
					source.approvedOrigins().forEach(approved::add);
					object.add("approvedOrigins", approved);
				}
				return object;
			}

			@Override
			public ConnectionInfo deserialize(JsonElement json, Type type, JsonDeserializationContext context)
					throws JsonParseException {
				if (!json.isJsonObject()) throw new JsonParseException("ConnectionInfo must be an object");
				JsonObject object = json.getAsJsonObject();
				try {
					InetSocketAddress origin = parseAddress(object, "origin", "serverAddress", true);
					InetSocketAddress endpoint = parseAddress(object, "endpoint", "hostAddress", false);
					JsonElement modeElement = object.get("connectionMode");
					ModpackConnectionMode connectionMode = modeElement == null || modeElement.isJsonNull()
							? ModpackConnectionMode.HOLEPUNCH
							: context.deserialize(modeElement, ModpackConnectionMode.class);
					ConnectionInfo connection = new ConnectionInfo(origin, endpoint, connectionMode, null);
					JsonElement pathElement = object.get("path");
					if (pathElement != null && pathElement.isJsonPrimitive()) {
						connection.path = EndpointPaths.normalizeOrNull(pathElement.getAsString());
					}
					JsonElement documentsPathElement = object.get("documentsPath");
					if (documentsPathElement != null && documentsPathElement.isJsonPrimitive()) {
						connection.documentsPath = EndpointPaths.normalizeOrNull(documentsPathElement.getAsString());
					}
					EndpointPaths.requireHttpForPaths(connectionMode, connection.path, connection.documentsPath);
					JsonElement marker = object.get("marker");
					if (marker != null && marker.isJsonPrimitive()) {
						connection.marker = Marker.fromHex(marker.getAsString()).hex();
					}
					JsonElement approved = object.get("approvedOrigins");
					if (approved != null && approved.isJsonArray()) {
						for (JsonElement element : approved.getAsJsonArray()) {
							if (element.isJsonPrimitive()) connection.approveOrigin(element.getAsString());
						}
					}
					return connection;
				} catch (IllegalArgumentException e) {
					throw new JsonParseException("Invalid ConnectionInfo", e);
				}
			}

			private InetSocketAddress parseAddress(JsonObject object, String name, String alternate, boolean origin) {
				JsonElement value = object.has(name) ? object.get(name) : object.get(alternate);
				if (value == null || value.isJsonNull()) return null;
				return origin ? AddressHelpers.parseOrigin(value.getAsString())
						: AddressHelpers.parseEndpoint(value.getAsString());
			}
		}
	}

	public static class ConnectionRecordFields {
		public ConnectionInfo connection;
		public Map<String, Secrets.Secret> secrets = new HashMap<>();
		public Boolean allowUnverifiedLaunchWrites;
		/** When {@code allowUnverifiedLaunchWrites} lapses; absent in records written before the lease, which never lapse until the next update stamps them. */
		public Long trustedUntilMillis;
		public Boolean unseenLaunchApply;
		/** The optional groups those launch updates brought, for the notice to name; absent when there are none. */
		public List<String> unseenLaunchGroups;
		/** Optional groups updates added that the player has yet to look at; absent when there are none. */
		public List<String> newGroups;
	}

	public static class KnownHostsFields {
		public Map<String, CertificateTrustEntry> hosts = new HashMap<>();
	}

	@JsonAdapter(CertificateTrustEntry.Adapter.class)
	public static class CertificateTrustEntry {
		public String fingerprint;
		public String reason;

		public CertificateTrustEntry() {}

		public CertificateTrustEntry(String fingerprint, String reason) {
			this.fingerprint = fingerprint;
			this.reason = reason;
		}

		public static final class Adapter implements JsonDeserializer<CertificateTrustEntry> {
			@Override
			public CertificateTrustEntry deserialize(JsonElement json, Type type, JsonDeserializationContext context)
					throws JsonParseException {
				if (json.isJsonPrimitive()) return new CertificateTrustEntry(json.getAsString(), Reason.TOFU.name());
				var object = json.getAsJsonObject();
				String reason = object.has("reason") ? object.get("reason").getAsString() : Reason.TOFU.name();
				return new CertificateTrustEntry(object.get("fingerprint").getAsString(), reason);
			}
		}
	}

	/** {@code known-signers.json}: the Server fingerprint pinned per origin, keyed exactly like {@code known-hosts.json}, under its own lock. */
	public static class KnownSignersFields {
		public Map<String, SignerTrustEntry> hosts = new HashMap<>();
	}

	public static class SignerTrustEntry {
		public String fingerprint;
		public String suite;
		public String reason;

		public SignerTrustEntry() {}

		public SignerTrustEntry(String fingerprint, String suite, String reason) {
			this.fingerprint = fingerprint;
			this.suite = suite;
			this.reason = reason;
		}
	}

	/** Why an origin is pinned; the vocabulary of {@link CertificateTrustEntry#reason} and {@link SignerTrustEntry#reason}. RATCHET: a signed head verified over a bound lane or an unsigned DNS {@code amp2} first join. */
	public enum Reason {
		ADDRESS_PIN, TOFU, SEED, RATCHET
	}

	public static class KnownHostsBootstrapFields {
		public String origin;
		public String fingerprint;
		public String signingFingerprint;
		public String modpackId;
		public String endpoint;
		public ModpackConnectionMode connectionMode;
		public String path;
		public String documentsPath;
		public String secret;
		public String serverName;
	}
}
