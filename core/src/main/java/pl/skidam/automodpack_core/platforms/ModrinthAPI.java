package pl.skidam.automodpack_core.platforms;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.protocol.HttpClientPool;
import pl.skidam.automodpack_core.utils.HashUtils;

public record ModrinthAPI(
		String modrinthID,
		String downloadUrl,
		String fileVersion,
		String fileName,
		long fileSize,
		String SHA1Hash,
		String environment,
		String sha512) {
	private static final Logger LOGGER = LogManager.getLogger(ModrinthAPI.class);

	public ModrinthAPI(String modrinthID, String downloadUrl, String fileVersion, String fileName, long fileSize,
			String SHA1Hash) {
		this(modrinthID, downloadUrl, fileVersion, fileName, fileSize, SHA1Hash, null, null);
	}

	public ModrinthAPI(String modrinthID, String downloadUrl, String fileVersion, String fileName, long fileSize,
			String SHA1Hash, String environment) {
		this(modrinthID, downloadUrl, fileVersion, fileName, fileSize, SHA1Hash, environment, null);
	}

	public static JsonArray fromUrlAsArray(String url) {
		JsonElement element = element(url, Map.of(), null);
		if (element != null && element.isJsonArray()) return element.getAsJsonArray();
		return null;
	}

	public static JsonObject fromModrinthUrl(final String requestUrl, List<String> listOfSha1) {
		if (listOfSha1 == null || listOfSha1.isEmpty()) return null;

		JsonObject jsonObject = new JsonObject();
		JsonArray hashes = new JsonArray();
		listOfSha1.forEach(hashes::add);
		jsonObject.add("hashes", hashes);
		jsonObject.addProperty("algorithm", "sha1");

		JsonElement element = element(
				requestUrl, Map.of("Content-Type", "application/json", "Accept", "application/json"),
				jsonObject.toString().getBytes(StandardCharsets.UTF_8));
		if (element != null && !element.isJsonArray()) return element.getAsJsonObject();
		return null;
	}

	/** The body parsed as JSON on 200; null on any other status or transport failure - both are already retried and status-logged by the pool. */
	private static JsonElement element(String url, Map<String, String> headers, byte[] body) {
		try {
			HttpClientPool.Response response = HttpClientPool.request(url, headers, body, true);
			if (response.statusCode() == 200) return PlatformBatches.json(response);
			LOGGER.warn("{} responded {} code", url, response.statusCode());
		} catch (IOException e) {
			LOGGER.warn("Failed to fetch {}", url, e);
		}
		return null;
	}

	private static final String BASE_URL = "https://api.modrinth.com/v2";
	private static final Set<String> DOWNLOADABLE_VERSION_STATUSES = Set.of("listed", "archived", "unlisted");
	private static final Set<String> DOWNLOADABLE_PROJECT_STATUSES = Set.of("approved", "archived", "unlisted");

	public static List<ModrinthAPI> getModInfosFromID(String modrinthID) {
		return versions(modrinthID, Environment.current().mcVersion());
	}

	public static ModrinthAPI getModSpecificVersion(String modrinthID, String modVersion, String mcVersion) {
		if (modrinthID == null || modVersion == null || mcVersion == null || modrinthID.isBlank()
				|| modVersion.isBlank() || mcVersion.isBlank()) {
			return null;
		}
		List<ModrinthAPI> versions = versions(modrinthID, mcVersion);
		if (versions != null) {
			for (ModrinthAPI candidate : versions) {
				if (modVersion.equals(candidate.fileVersion())) return candidate;
			}
		}
		return null;
	}

	private static List<ModrinthAPI> versions(String modrinthID, String mcVersion) {
		if (modrinthID == null || modrinthID.isBlank()) return null;
		String requestUrl = BASE_URL + "/project/" + modrinthID + "/version?loaders=[\""
				+ Environment.current().loader() + "\"]&game_versions=[\"" + mcVersion + "\"]";
		requestUrl = requestUrl.replaceAll("\"", "%22");
		List<ModrinthAPI> result = new ArrayList<>();
		try {
			JsonArray versions = fromUrlAsArray(requestUrl);
			if (versions == null) {
				LOGGER.warn("Can't find mod for your client, tried link " + requestUrl);
				return null;
			}
			for (JsonElement element : versions) {
				JsonObject version = element.getAsJsonObject();
				JsonArray files = version.getAsJsonArray("files");
				if (files.isEmpty()) {
					LOGGER.warn("Can't find mod for your client, tried link " + requestUrl);
					continue;
				}
				JsonObject file = files.get(0).getAsJsonObject();
				JsonObject hashes = file.get("hashes").getAsJsonObject();
				result.add(
						new ModrinthAPI(
								modrinthID, file.get("url").getAsString(), version.get("version_number").getAsString(),
								file.get("filename").getAsString(), file.get("size").getAsLong(),
								hashes.get("sha1").getAsString(), versionEnvironment(version), sha512Of(hashes)));
			}
		} catch (Exception e) {
			LOGGER.error("Failed to fetch data from Modrinth API", e);
		}
		return result;
	}

	// https://docs.modrinth.com/#tag/version-files/operation/versionsFromHashes
	public static List<ModrinthAPI> getModsInfosFromListOfSHA1(List<String> listOfSha1) {
		return getModsInfosFromListOfSHA1(BASE_URL + "/version_files", listOfSha1);
	}

	/** The request url is injectable so tests can serve the endpoint locally. Every requested hash Modrinth does not name is matched against nothing; null means the platform could not be asked. */
	public static List<ModrinthAPI> getModsInfosFromListOfSHA1(String requestUrl, List<String> listOfSha1) {
		if (listOfSha1 == null || listOfSha1.isEmpty()) return List.of();
		return PlatformBatches.ask("Modrinth", listOfSha1, hashes -> versionFiles(requestUrl, hashes));
	}

	private static List<ModrinthAPI> versionFiles(String requestUrl, List<String> listOfSha1) {
		JsonObject versions = fromModrinthUrl(requestUrl, listOfSha1);
		if (versions == null) {
			LOGGER.warn("Modrinth could not be asked about {} hashes at {}", listOfSha1.size(), requestUrl);
			return null;
		}
		List<ModrinthAPI> hits = new ArrayList<>();
		for (Map.Entry<String, JsonElement> requested : versions.entrySet()) {
			if (!requested.getValue().isJsonObject()) continue;
			// The map key names the exact requested hash, so a version carrying several files resolves each hash to its own file.
			ModrinthAPI modrinthAPI = parseJsonObject(requested.getValue().getAsJsonObject(), requested.getKey());
			if (modrinthAPI != null) hits.add(modrinthAPI);
		}
		return hits;
	}

	private static ModrinthAPI parseJsonObject(JsonObject version, String requestedSha1) {
		if (version == null || !isDownloadableVersion(version)) return null;
		String modrinthID = version.get("project_id").getAsString();
		String fileVersion = version.get("version_number").getAsString();
		// some projects can have more than one file under the same version
		for (JsonElement fileElement : version.getAsJsonArray("files")) {
			JsonObject file = fileElement.getAsJsonObject();
			JsonObject hashes = file.getAsJsonObject("hashes");
			String sha1 = hashes.get("sha1").getAsString();
			if (requestedSha1 == null || !sha1.equalsIgnoreCase(requestedSha1)) continue;
			return new ModrinthAPI(
					modrinthID, file.get("url").getAsString(), fileVersion, file.get("filename").getAsString(),
					file.get("size").getAsLong(), sha1, versionEnvironment(version), sha512Of(hashes));
		}
		return null;
	}

	private static String sha512Of(JsonObject hashes) {
		if (hashes == null || !hashes.has("sha512") || !hashes.get("sha512").isJsonPrimitive()) return null;
		String value = hashes.get("sha512").getAsString();
		return HashUtils.isSha512(value) ? HashUtils.normalizeSha512(value) : null;
	}

	private static String versionEnvironment(JsonObject version) {
		if (version == null || !version.has("environment") || !version.get("environment").isJsonPrimitive()) return "";
		return version.get("environment").getAsString();
	}

	/** The human project slug of every given project id that is publicly downloadable; ids without a slug or a downloadable status are absent, and null means the platform could not be asked. */
	public static Map<String, String> getProjectSlugs(Collection<String> projectIds) {
		if (projectIds == null || projectIds.isEmpty()) return Map.of();
		List<String> unique = projectIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
		if (unique.isEmpty()) return Map.of();
		List<Map.Entry<String, String>> entries = PlatformBatches.ask("Modrinth projects", unique, 100, batch -> {
			String requestUrl = BASE_URL + "/projects?ids="
					+ batch.stream().map(id -> "\"" + id + "\"").collect(Collectors.joining(",", "[", "]"));
			requestUrl = requestUrl.replaceAll("\"", "%22");
			Map<String, String> batchSlugs = getProjectSlugs(requestUrl, batch);
			return batchSlugs == null ? null : new ArrayList<>(batchSlugs.entrySet());
		});
		if (entries == null) return null;
		Map<String, String> slugs = new LinkedHashMap<>();
		for (Map.Entry<String, String> entry : entries) slugs.put(entry.getKey(), entry.getValue());
		return slugs;
	}

	/** The request url is injectable so tests can serve the endpoint locally; null means a transport or HTTP failure, as opposed to an answer listing fewer projects. */
	public static Map<String, String> getProjectSlugs(String requestUrl, Collection<String> projectIds) {
		if (projectIds == null || projectIds.isEmpty()) return Map.of();

		Map<String, String> slugs = new LinkedHashMap<>();
		try {
			JsonArray projects = fromUrlAsArray(requestUrl);
			if (projects == null) return null;
			for (JsonElement element : projects) {
				JsonObject project = element.getAsJsonObject();
				if (!isDownloadableProject(project) || !project.has("id") || !project.has("slug")
						|| project.get("slug").isJsonNull()) {
					continue;
				}
				String slug = project.get("slug").getAsString();
				if (slug.isBlank()) continue;
				slugs.put(project.get("id").getAsString(), slug);
			}
		} catch (Exception e) {
			LOGGER.error("Failed to fetch project slugs from Modrinth API", e);
			return null;
		}
		return slugs;
	}

	/** Modrinth has no CurseForge `isAvailable`; a missing or non-downloadable version status is not a public hit. */
	public static boolean isDownloadableVersion(JsonObject version) {
		return hasDownloadableStatus(version, DOWNLOADABLE_VERSION_STATUSES);
	}

	/** Approved, archived, and unlisted projects still serve files; draft/private/rejected/withheld do not. */
	public static boolean isDownloadableProject(JsonObject project) {
		return hasDownloadableStatus(project, DOWNLOADABLE_PROJECT_STATUSES);
	}

	private static boolean hasDownloadableStatus(JsonObject object, Set<String> allowed) {
		if (object == null || !object.has("status") || object.get("status").isJsonNull()) return false;
		String status = object.get("status").getAsString();
		return status != null && allowed.contains(status.toLowerCase(Locale.ROOT));
	}

	/** The project page of one file type and project slug. */
	public static String getMainPageUrl(String fileType, String projectSlug) {
		return "https://modrinth.com/" + fileType + "/" + projectSlug;
	}
}
