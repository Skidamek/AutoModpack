package pl.skidam.automodpack_core.platforms;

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

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.utils.Json;

public record ModrinthAPI(String modrinthID, String requestUrl, String downloadUrl, String fileVersion, String fileName, long fileSize, String releaseType,
		String SHA1Hash, String environment) {
	private static final Logger LOGGER = LogManager.getLogger(ModrinthAPI.class);

	public ModrinthAPI(String modrinthID, String requestUrl, String downloadUrl, String fileVersion, String fileName, long fileSize, String releaseType, String SHA1Hash) {
		this(modrinthID, requestUrl, downloadUrl, fileVersion, fileName, fileSize, releaseType, SHA1Hash, null);
	}

	private static final String BASE_URL = "https://api.modrinth.com/v2";
	private static final Set<String> DOWNLOADABLE_VERSION_STATUSES = Set.of("listed", "archived", "unlisted");
	private static final Set<String> DOWNLOADABLE_PROJECT_STATUSES = Set.of("approved", "archived", "unlisted");

	public static List<ModrinthAPI> getModInfosFromID(String modrinthID) {
		if (modrinthID == null) return null;

		if (modrinthID.isBlank()) return null;

		String modLoader = Environment.current().loader();
		String requestUrl = BASE_URL + "/project/" + modrinthID + "/version?loaders=[\"" + modLoader + "\"]&game_versions=[\"" + Environment.current().mcVersion() + "\"]";
		requestUrl = requestUrl.replaceAll("\"", "%22"); // so important!

		List<ModrinthAPI> modrinthAPIList = new ArrayList<>();

		try {
			JsonArray JSONArray = Json.fromUrlAsArray(requestUrl);

			if (JSONArray == null) {
				LOGGER.warn("Can't find mod for your client, tried link " + requestUrl);
				return null;
			}

			for (JsonElement jsonElement : JSONArray) {
				JsonObject JSONObject = jsonElement.getAsJsonObject();

				String fileVersion = JSONObject.get("version_number").getAsString();
				String releaseType = JSONObject.get("version_type").getAsString();

				JsonObject JSONObjectFiles = JSONObject.getAsJsonArray("files").get(0).getAsJsonObject();

				String downloadUrl = JSONObjectFiles.get("url").getAsString();
				String fileName = JSONObjectFiles.get("filename").getAsString();
				long fileSize = JSONObjectFiles.get("size").getAsLong();
				String SHA1Hash = JSONObjectFiles.get("hashes").getAsJsonObject().get("sha1").getAsString();

				modrinthAPIList.add(new ModrinthAPI(modrinthID, requestUrl, downloadUrl, fileVersion, fileName, fileSize, releaseType, SHA1Hash));
			}
		} catch (IndexOutOfBoundsException e) {
			LOGGER.warn("Can't find mod for your client, tried link " + requestUrl);
		} catch (Exception e) {
			LOGGER.error("Failed to fetch data from Modrinth API", e);
		}

		return modrinthAPIList;
	}

	public static ModrinthAPI getModSpecificVersion(String modrinthID, String modVersion, String mcVersion) {
		if (modrinthID == null || modVersion == null || mcVersion == null) return null;

		if (modrinthID.isBlank() || modVersion.isBlank() || mcVersion.isBlank()) return null;

		String modLoader = Environment.current().loader();
		String requestUrl = BASE_URL + "/project/" + modrinthID + "/version?loaders=[\"" + modLoader + "\"]&game_versions=[\"" + mcVersion + "\"]";
		requestUrl = requestUrl.replaceAll("\"", "%22"); // important!

		try {
			JsonArray JSONArray = Json.fromUrlAsArray(requestUrl);

			if (JSONArray == null) {
				LOGGER.warn("Can't find mod for your client, tried link " + requestUrl);
				return null;
			}

			for (JsonElement jsonElement : JSONArray) {
				JsonObject JSONObject = jsonElement.getAsJsonObject();

				String fileVersion = JSONObject.get("version_number").getAsString();

				if (fileVersion.equals(modVersion)) {
					String releaseType = JSONObject.get("version_type").getAsString();

					JsonObject JSONObjectFiles = JSONObject.getAsJsonArray("files").get(0).getAsJsonObject();

					String downloadUrl = JSONObjectFiles.get("url").getAsString();
					String fileName = JSONObjectFiles.get("filename").getAsString();
					long fileSize = JSONObjectFiles.get("size").getAsLong();
					String SHA1Hash = JSONObjectFiles.get("hashes").getAsJsonObject().get("sha1").getAsString();

					return new ModrinthAPI(modrinthID, requestUrl, downloadUrl, fileVersion, fileName, fileSize, releaseType, SHA1Hash);
				}
			}
		} catch (Exception e) {
			LOGGER.error("Failed to fetch data from Modrinth API", e);
		}

		return null;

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
		JsonObject versions = Json.fromModrinthUrl(requestUrl, listOfSha1);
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
		String releaseType = JSONObject.get("version_type").getAsString();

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

		return new ModrinthAPI(modrinthID, null, downloadUrl, fileVersion, fileName, fileSize, releaseType, sha1, versionEnvironment(JSONObject));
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
			requestUrl = requestUrl.replaceAll("\"", "%22"); // so important!
			slugs.putAll(getProjectSlugs(requestUrl, batch));
		}
		return slugs;
	}

	/** The request url is injectable so tests can serve the endpoint locally. */
	public static Map<String, String> getProjectSlugs(String requestUrl, Collection<String> projectIds) {
		if (projectIds == null || projectIds.isEmpty()) return Map.of();

		Map<String, String> slugs = new LinkedHashMap<>();
		try {
			JsonArray projects = Json.fromUrlAsArray(requestUrl);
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
