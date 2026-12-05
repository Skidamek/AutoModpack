package pl.skidam.automodpack_core.platforms;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedList;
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
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.utils.HttpClientPool;

public record ModrinthAPI(String modrinthID, String downloadUrl, String fileVersion, String fileName, long fileSize, String SHA1Hash, String environment) {
	private static final Logger LOGGER = LogManager.getLogger(ModrinthAPI.class);

	public ModrinthAPI(String modrinthID, String downloadUrl, String fileVersion, String fileName, long fileSize, String SHA1Hash) {
		this(modrinthID, downloadUrl, fileVersion, fileName, fileSize, SHA1Hash, null);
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

		JsonElement element = element(requestUrl, Map.of("Content-Type", "application/json", "Accept", "application/json"),
				jsonObject.toString().getBytes(StandardCharsets.UTF_8));
		if (element != null && !element.isJsonArray()) return element.getAsJsonObject();
		return null;
	}

	/** The body parsed as JSON on 200; null on any other status or transport failure - both are already retried and status-logged by the pool. */
	@SuppressWarnings("deprecation")
	private static JsonElement element(String url, Map<String, String> headers, byte[] body) {
		try {
			HttpClientPool.Response response = HttpClientPool.request(url, headers, body, true);
			if (response.statusCode() == 200) {
				try (InputStreamReader reader = new InputStreamReader(new ByteArrayInputStream(response.body()), StandardCharsets.UTF_8)) {
					return new JsonParser().parse(reader); // Needed to parse by deprecated method because of older minecraft versions (<1.17.1)
				}
			}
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
		if (modrinthID == null || modVersion == null || mcVersion == null || modrinthID.isBlank() || modVersion.isBlank() || mcVersion.isBlank()) return null;
		List<ModrinthAPI> versions = versions(modrinthID, mcVersion);
		if (versions == null) return null;
		for (ModrinthAPI candidate : versions) if (modVersion.equals(candidate.fileVersion())) return candidate;
		return null;
	}

	private static List<ModrinthAPI> versions(String modrinthID, String mcVersion) {
		if (modrinthID == null || modrinthID.isBlank()) return null;
		String requestUrl = BASE_URL + "/project/" + modrinthID + "/version?loaders=[\"" + Environment.current().loader() + "\"]&game_versions=[\"" + mcVersion + "\"]";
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
				JsonObject file = version.getAsJsonArray("files").get(0).getAsJsonObject();
				result.add(new ModrinthAPI(modrinthID, file.get("url").getAsString(), version.get("version_number").getAsString(), file.get("filename").getAsString(),
						file.get("size").getAsLong(), file.get("hashes").getAsJsonObject().get("sha1").getAsString()));
			}
		} catch (IndexOutOfBoundsException e) {
			LOGGER.warn("Can't find mod for your client, tried link " + requestUrl);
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
		List<ModrinthAPI> hits = new LinkedList<>();
		Set<String> wantedSha1s = Set.copyOf(listOfSha1);
		for (String key : versions.keySet()) {
			ModrinthAPI modrinthAPI = parseJsonObject(versions.getAsJsonObject(key), wantedSha1s);
			if (modrinthAPI != null) hits.add(modrinthAPI);
		}
		return hits;
	}

	private static ModrinthAPI parseJsonObject(JsonObject JSONObject, Set<String> wantedSha1s) {
		if (JSONObject == null || !isDownloadableVersion(JSONObject)) return null;

		String modrinthID = JSONObject.get("project_id").getAsString();
		String fileVersion = JSONObject.get("version_number").getAsString();

		JsonArray filesArray = JSONObject.getAsJsonArray("files");
		JsonObject JSONObjectFile = null;

		String sha1 = wantedSha1s.size() == 1 ? wantedSha1s.iterator().next() : null;

		// some projects can have more than one file under the same version
		for (JsonElement fileElement : filesArray) {
			JsonObject fileObject = fileElement.getAsJsonObject();
			JsonObject hashesObject = fileObject.getAsJsonObject("hashes");
			String sha1Hash = hashesObject.get("sha1").getAsString();

			if (sha1 != null && sha1.equals(sha1Hash)) {
				JSONObjectFile = fileObject;
				break;
			} else if (wantedSha1s.contains(sha1Hash)) {
				JSONObjectFile = fileObject;
				break;
			}
		}

		if (JSONObjectFile == null) {
			if (sha1 != null) LOGGER.error("Can't find file with SHA1 hash: " + sha1);
			return null;
		}

		String downloadUrl = JSONObjectFile.get("url").getAsString();
		String fileName = JSONObjectFile.get("filename").getAsString();
		long fileSize = JSONObjectFile.get("size").getAsLong();
		if (sha1 == null) sha1 = JSONObjectFile.get("hashes").getAsJsonObject().get("sha1").getAsString();

		return new ModrinthAPI(modrinthID, downloadUrl, fileVersion, fileName, fileSize, sha1, versionEnvironment(JSONObject));
	}

	private static String versionEnvironment(JsonObject version) {
		if (version == null || !version.has("environment") || !version.get("environment").isJsonPrimitive()) return "";
		return version.get("environment").getAsString();
	}

	/** The human project slug of every given project id that is publicly downloadable; ids without a slug or a downloadable status are absent. */
	public static Map<String, String> getProjectSlugs(Collection<String> projectIds) {
		if (projectIds == null || projectIds.isEmpty()) return Map.of();
		List<String> unique = projectIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
		if (unique.isEmpty()) return Map.of();
		Map<String, String> slugs = new LinkedHashMap<>();
		for (int start = 0; start < unique.size(); start += 100) {
			List<String> batch = unique.subList(start, Math.min(unique.size(), start + 100));
			String requestUrl = BASE_URL + "/projects?ids=" + batch.stream().map(id -> "\"" + id + "\"").collect(Collectors.joining(",", "[", "]"));
			requestUrl = requestUrl.replaceAll("\"", "%22");
			slugs.putAll(getProjectSlugs(requestUrl, batch));
		}
		return slugs;
	}

	/** The request url is injectable so tests can serve the endpoint locally. */
	public static Map<String, String> getProjectSlugs(String requestUrl, Collection<String> projectIds) {
		if (projectIds == null || projectIds.isEmpty()) return Map.of();

		Map<String, String> slugs = new LinkedHashMap<>();
		try {
			JsonArray projects = fromUrlAsArray(requestUrl);
			if (projects == null) return Map.of();
			for (JsonElement element : projects) {
				JsonObject project = element.getAsJsonObject();
				if (!isDownloadableProject(project) || !project.has("id") || !project.has("slug") || project.get("slug").isJsonNull()) continue;
				String slug = project.get("slug").getAsString();
				if (slug.isBlank()) continue;
				slugs.put(project.get("id").getAsString(), slug);
			}
		} catch (Exception e) {
			LOGGER.error("Failed to fetch project slugs from Modrinth API", e);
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
