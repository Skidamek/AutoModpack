package pl.skidam.automodpack_core.platforms;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.protocol.HttpClientPool;

/**
 * One fingerprint match. {@code fileId} is 0 when CurseForge no longer offers the file. {@code classId} is 0 when it did
 * not describe the project, and {@link #WITHDRAWN_PROJECT} when it no longer offers the project.
 */
@SuppressWarnings("deprecation")
public record CurseForgeAPI(
		String downloadUrl,
		String fileVersion,
		String fileName,
		String fileSize,
		String sha1Hash,
		int modId,
		int fileId,
		int classId,
		String projectPageUrl) {
	private static final Logger LOGGER = LogManager.getLogger(CurseForgeAPI.class);

	private static final String KEY = "JDJhJDEwJHNrbDRkNFkyTVI2Yy5uWmhWM3VWSy5HQmVLZDNNTDRSS3lNbnM4RFpxajkxSGpmL0hZcmNT";
	public static final String API_HOST = "api.curseforge.com";
	public static final String CDN_HOST = "edge.forgecdn.net";
	public static final String BASE_URL = "https://" + API_HOST + "/v1";

	/** The one endpoint the API key is provisioned for; the key never travels anywhere else. */
	public record TrustedEndpoint(String scheme, String host, int port) {
		public static final TrustedEndpoint PRODUCTION = new TrustedEndpoint("https", API_HOST, 443);

		public void refuseForeign(String requestUrl) throws IOException {
			URL url = new URL(requestUrl);
			if (!scheme.equalsIgnoreCase(url.getProtocol()) || !host.equalsIgnoreCase(url.getHost())
					|| url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != port)) {
				throw new IOException("Refusing to send the CurseForge API key to an untrusted endpoint");
			}
		}
	}

	private static final int WITHDRAWN_PROJECT = -1;

	/** Whether the project behind this match answered; without it, a missing page is an outage and not CurseForge's verdict. */
	boolean describesProject() {
		return classId != 0 || projectPageUrl != null;
	}

	/** Whether CurseForge knows this file but no longer offers its project to anyone. */
	boolean projectWithdrawn() {
		return classId == WITHDRAWN_PROJECT;
	}

	/** The page that downloads this exact file in a browser, or null when CurseForge offers players no such page. */
	public String browserDownloadUrl() {
		return browserDownloadUrl(projectPageUrl, fileId);
	}

	static String browserDownloadUrl(String projectPageUrl, int fileId) {
		if (fileId <= 0 || projectPageUrl == null || projectPageUrl.isBlank()) return null;
		int end = projectPageUrl.length();
		while (end > 0 && projectPageUrl.charAt(end - 1) == '/') end--;
		return projectPageUrl.substring(0, end) + "/download/" + fileId;
	}

	// key - sha1, value - murmur
	// https://docs.curseforge.com/?java#get-fingerprints-matches
	public static List<CurseForgeAPI> getModInfosFromFingerPrints(Map<String, String> hashes) {
		return getModInfosFromFingerPrints(BASE_URL, TrustedEndpoint.PRODUCTION, hashes);
	}

	/** The request base url and the endpoint the key is provisioned for travel together, so the pin always holds; tests point both at a local server. */
	public static List<CurseForgeAPI> getModInfosFromFingerPrints(
			String baseUrl,
			TrustedEndpoint endpoint,
			Map<String, String> hashes) {
		if (hashes == null || hashes.isEmpty()) return List.of();
		return PlatformBatches.ask("CurseForge", new ArrayList<>(hashes.entrySet()), batch -> {
			Map<String, String> fingerprints = new LinkedHashMap<>();
			for (Map.Entry<String, String> entry : batch) fingerprints.put(entry.getKey(), entry.getValue());
			return exactMatches(baseUrl, endpoint, fingerprints);
		});
	}

	private static List<CurseForgeAPI> exactMatches(
			String baseUrl,
			TrustedEndpoint endpoint,
			Map<String, String> hashes) {
		try {
			JsonObject response = fromCurseForgeUrl(
					baseUrl + "/fingerprints", endpoint, murmurRequest(hashes.values().stream().toList()));
			if (response == null || !response.has("data") || !response.get("data").isJsonObject()) {
				LOGGER.warn(
						"CurseForge could not be asked about {} fingerprints at {}", hashes.size(),
						baseUrl + "/fingerprints");
				return null;
			}
			List<CurseForgeAPI> hits = new LinkedList<>();
			for (JsonElement match : response.getAsJsonObject("data").getAsJsonArray("exactMatches")) {
				CurseForgeAPI info = parseJsonObject(match.getAsJsonObject(), hashes);
				if (info != null) hits.add(info);
			}
			Map<Integer, Project> listed = getListedProjects(hits, baseUrl, endpoint);
			if (listed == null) return hits;
			hits.replaceAll(info -> info.withProject(listed.get(info.modId())));
			return hits;
		} catch (IOException | JsonParseException | IllegalStateException e) {
			// A malformed payload is an unavailable answer, never a crash that strands the lookup future.
			LOGGER.error("Failed to fetch data from CurseForge API", e);
			return null;
		}
	}

	/** CurseForge assigns `project-{id}` as the slug/name/page of unlisted or deleted projects. */
	public static boolean isPlaceholderSlug(String slug) {
		if (slug == null || slug.length() < 9 || !slug.regionMatches(true, 0, "project-", 0, 8)) return false;
		for (int i = 8; i < slug.length(); i++) {
			char character = slug.charAt(i);
			if (character < '0' || character > '9') return false;
		}
		return true;
	}

	public static boolean isPlaceholderProjectPage(String url) {
		if (url == null || url.isBlank()) return false;
		int end = url.length();
		while (end > 0 && url.charAt(end - 1) == '/') end--;
		int start = url.lastIndexOf('/', end - 1) + 1;
		return start > 0 && start < end && isPlaceholderSlug(url.substring(start, end));
	}

	/** Whether CurseForge still offers this project or file; both carry the same flag. */
	public static boolean isAvailable(JsonObject listing) {
		if (listing == null || !listing.has("isAvailable") || listing.get("isAvailable").isJsonNull()) return false;
		return listing.get("isAvailable").getAsBoolean();
	}

	public static String publicProjectPageUrl(String websiteUrl, String slug) {
		if (websiteUrl != null && !websiteUrl.isBlank() && !isPlaceholderProjectPage(websiteUrl)) return websiteUrl;
		if (slug != null && !slug.isBlank() && !isPlaceholderSlug(slug)) {
			return "https://www.curseforge.com/minecraft/mc-mods/" + slug;
		}
		return null;
	}

	private static CurseForgeAPI parseJsonObject(JsonObject JSONObject, Map<String, String> hashes) {
		if (JSONObject == null) {
			LOGGER.error("CurseForgeAPI Can't parse null object");
			return null;
		}

		JsonObject fileJson = JSONObject.get("file").getAsJsonObject();
		JsonArray fileHashes = fileJson.getAsJsonArray("hashes");

		String sha1 = null;
		for (JsonElement hashElement : fileHashes) {
			JsonObject hashObject = hashElement.getAsJsonObject();
			// sha1 - https://docs.curseforge.com/?java#tocS_FileHash
			if (hashObject.get("algo").getAsInt() != 1) continue;
			String hash = hashObject.get("value").getAsString();
			if (hashes.containsKey(hash)) {
				sha1 = hash;
				break;
			}
		}

		if (sha1 == null) {
			// The file's own sha1 is only assigned on the found path, so the receipt names what was asked for instead.
			LOGGER.error("CurseForgeAPI response file carries none of the requested SHA1 hashes: {}", hashes.keySet());
			return null;
		}

		// The download url may be null; the match itself already confirmed the exact file.
		String downloadUrl = fileJson.get("downloadUrl").isJsonNull() ? null
				: fileJson.get("downloadUrl").getAsString();
		String fileName = fileJson.get("fileName").getAsString();
		String fileVersion = fileJson.get("displayName").isJsonNull() ? null
				: fileJson.get("displayName").getAsString();
		String fileSize = String.valueOf(fileJson.get("fileLength").getAsLong());
		int modId = fileJson.has("modId") && !fileJson.get("modId").isJsonNull() ? fileJson.get("modId").getAsInt() : 0;
		int fileId = isAvailable(fileJson) && fileJson.has("id") ? fileJson.get("id").getAsInt() : 0;

		return new CurseForgeAPI(downloadUrl, fileVersion, fileName, fileSize, sha1, modId, fileId, 0, null);
	}

	/** What a listed project adds to its files; the page url may be null. */
	private record Project(int classId, String pageUrl) {}

	/** Listed projects keyed by mod id. Null means the bulk lookup failed, which costs the pages but never the confirmed fingerprint hits. */
	private static Map<Integer, Project> getListedProjects(
			List<CurseForgeAPI> infos,
			String baseUrl,
			TrustedEndpoint endpoint) {
		List<Integer> modIds = infos.stream().map(CurseForgeAPI::modId).filter(id -> id > 0).distinct().toList();
		if (modIds.isEmpty()) return new HashMap<>();
		List<Map.Entry<Integer, Project>> entries = PlatformBatches.ask("CurseForge mods", modIds, 256, batch -> {
			JsonObject response;
			try {
				JsonObject request = new JsonObject();
				JsonArray modIdArray = new JsonArray();
				batch.forEach(modIdArray::add);
				request.add("modIds", modIdArray);
				response = fromCurseForgeUrl(baseUrl + "/mods", endpoint, request);
			} catch (IOException e) {
				LOGGER.warn(
						"CurseForge would not list the projects of {} confirmed fingerprints; their page urls stay unset",
						batch.size(), e);
				return null;
			}
			if (response == null || !response.has("data") || !response.get("data").isJsonArray()) return null;
			List<Map.Entry<Integer, Project>> batchListed = new ArrayList<>();
			for (JsonElement element : response.getAsJsonArray("data")) {
				JsonObject project = element.getAsJsonObject();
				if (!project.has("id") || !isAvailable(project)) continue;
				String websiteUrl = null;
				if (project.has("links") && project.get("links").isJsonObject()) {
					JsonElement website = project.getAsJsonObject("links").get("websiteUrl");
					if (website != null && !website.isJsonNull() && !website.getAsString().isBlank()) {
						websiteUrl = website.getAsString();
					}
				}
				String slug = project.has("slug") && !project.get("slug").isJsonNull()
						? project.get("slug").getAsString()
						: null;
				int classId = project.has("classId") && !project.get("classId").isJsonNull()
						? project.get("classId").getAsInt()
						: 0;
				batchListed.add(
						Map.entry(
								project.get("id").getAsInt(),
								new Project(classId, publicProjectPageUrl(websiteUrl, slug))));
			}
			return batchListed;
		});
		if (entries == null) return null;
		Map<Integer, Project> listed = new HashMap<>();
		for (Map.Entry<Integer, Project> entry : entries) listed.put(entry.getKey(), entry.getValue());
		return listed;
	}

	private CurseForgeAPI withProject(Project project) {
		if (project == null) {
			return new CurseForgeAPI(
					null, fileVersion, fileName, fileSize, sha1Hash, modId, 0, WITHDRAWN_PROJECT, null);
		}
		return new CurseForgeAPI(
				downloadUrl, fileVersion, fileName, fileSize, sha1Hash, modId, fileId, project.classId(),
				project.pageUrl());
	}

	private static JsonObject murmurRequest(List<String> murmurHashes) {
		JsonObject request = new JsonObject();
		JsonArray fingerprints = new JsonArray();
		murmurHashes.forEach(fingerprints::add);
		request.add("fingerprints", fingerprints);
		return request;
	}

	/** The parsed body of an answered request; anything else is an IOException carrying the status, so a refusal can never read as an empty answer. */
	private static JsonObject fromCurseForgeUrl(String requestUrl, TrustedEndpoint endpoint, JsonObject requestBody)
			throws IOException {
		endpoint.refuseForeign(requestUrl);
		Map<String, String> headers = Map
				.of("Content-Type", "application/json", "Accept", "application/json", "x-api-key", summonKey());
		byte[] body = requestBody.toString().getBytes(StandardCharsets.UTF_8);
		// The key must never see a redirect target, so this request never follows one.
		HttpClientPool.Response response = HttpClientPool.request(requestUrl, headers, body, false);
		int code = response.statusCode();
		if (code == 200) return parseObject(response.body());
		if (code == 401) throw new IOException("CurseForge API authorization failed with HTTP 401");
		throw new IOException(requestUrl + " responded " + code);
	}

	/** The body parsed as a JSON object; an array body is not an answer. */
	private static JsonObject parseObject(byte[] body) {
		JsonElement element = new JsonParser()
				.parse(new InputStreamReader(new ByteArrayInputStream(body), StandardCharsets.UTF_8)); // Needed to parse by deprecated method because of older minecraft versions (<1.17.1)
		if (!element.isJsonArray()) return element.getAsJsonObject();
		return null;
	}

	public static String summonKey() {
		return new String(Base64.getDecoder().decode(KEY), StandardCharsets.UTF_8);
	}

}
