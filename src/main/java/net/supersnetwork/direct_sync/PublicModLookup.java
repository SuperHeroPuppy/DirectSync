package net.supersnetwork.direct_sync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves exact public Modrinth files without sending individual mod names or JAR contents. */
final class PublicModLookup {
    private static final Logger LOGGER = LoggerFactory.getLogger("Direct Sync");
    private static final String API = "https://api.modrinth.com/v2/";
    private static final String USER_AGENT = "SuperHeroPuppy/DirectSync (https://github.com/SuperHeroPuppy/DirectSync)";
    private static final int BATCH_SIZE = 64;
    private static final int MAX_RESPONSE = 16 * 1024 * 1024;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    record Match(PublicSources.Source source, String projectId) {}
    record Lookup(Map<String, Match> matches, Set<String> checked) {}

    private PublicModLookup() {}

    static Map<String, PublicSources.Source> resolve(List<SyncProtocol.ModFile> manifest, Map<String, Path> paths) {
        Map<String, Long> hashes = new HashMap<>();
        Map<String, String> fileHashes = new HashMap<>();
        for (SyncProtocol.ModFile entry : manifest) {
            try {
                Path path = paths.get(entry.name());
                if (!SyncProtocol.matches(path, entry)) throw new IOException("Server JAR changed during scan");
                String hash = SyncProtocol.hash(path, "SHA-512");
                hashes.put(hash, entry.size());
                fileHashes.put(entry.name(), hash);
            } catch (IOException e) {
                LOGGER.warn("Could not identify public source for {}: {}", entry.name(), e.toString());
            }
        }
        Lookup lookup = lookup(hashes);
        Map<String, PublicSources.Source> sources = new HashMap<>();
        fileHashes.forEach((name, hash) -> {
            Match match = lookup.matches().get(hash);
            if (match != null) sources.put(name, match.source());
        });
        return Map.copyOf(sources);
    }

    static Lookup lookup(Map<String, Long> hashes) {
        Map<String, Match> matches = new HashMap<>();
        Set<String> checked = new HashSet<>();
        List<String> ordered = new ArrayList<>(hashes.keySet());
        for (int start = 0; start < ordered.size(); start += BATCH_SIZE) {
            List<String> batch = ordered.subList(start, Math.min(start + BATCH_SIZE, ordered.size()));
            try {
                JsonArray requested = new JsonArray();
                batch.forEach(requested::add);
                JsonObject body = new JsonObject();
                body.add("hashes", requested);
                body.addProperty("algorithm", "sha512");
                JsonObject versions = json(request(API + "version_files").header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()).getAsJsonObject();
                for (String hash : batch) {
                    JsonElement version = versions.get(hash);
                    if (version == null || !version.isJsonObject()) continue;
                    JsonObject info = version.getAsJsonObject();
                    String project = info.get("project_id").getAsString();
                    if (!project.matches("[A-Za-z0-9]{8}")) continue;
                    for (JsonElement element : info.getAsJsonArray("files")) {
                        JsonObject file = element.getAsJsonObject();
                        if (!hash.equals(file.getAsJsonObject("hashes").get("sha512").getAsString())
                                || file.get("size").getAsLong() != hashes.get(hash)) continue;
                        try {
                            URI url = URI.create(file.get("url").getAsString());
                            matches.put(hash, new Match(new PublicSources.Source(PublicSources.Provider.MODRINTH, url), project));
                        } catch (IllegalArgumentException ignored) {}
                        break;
                    }
                }
                checked.addAll(batch);
            } catch (Exception e) {
                LOGGER.warn("Modrinth public file lookup failed: {}", e.toString());
            }
        }
        return new Lookup(Map.copyOf(matches), Set.copyOf(checked));
    }

    static Map<String, List<URI>> projectIcons(Set<String> projectIds) {
        Map<String, List<URI>> icons = new HashMap<>();
        List<String> projects = new ArrayList<>(projectIds);
        for (int start = 0; start < projects.size(); start += 32) {
            List<String> batch = projects.subList(start, Math.min(start + 32, projects.size()));
            try {
                JsonArray ids = new JsonArray();
                batch.forEach(ids::add);
                JsonArray data = json(request(API + "projects?ids=" + URLEncoder.encode(ids.toString(), StandardCharsets.UTF_8)).GET().build()).getAsJsonArray();
                for (JsonElement item : data) {
                    JsonObject project = item.getAsJsonObject();
                    String id = project.get("id").getAsString();
                    if (!batch.contains(id)) continue;
                    List<URI> urls = new ArrayList<>();
                    for (String field : List.of("icon_url", "raw_icon_url")) {
                        JsonElement value = project.get(field);
                        if (value == null || !value.isJsonPrimitive()) continue;
                        try {
                            URI uri = URI.create(value.getAsString());
                            if (PublicSources.Provider.MODRINTH.accepts(uri) && !urls.contains(uri)) urls.add(uri);
                        } catch (IllegalArgumentException ignored) {}
                    }
                    icons.put(id, List.copyOf(urls));
                }
            } catch (Exception e) {
                LOGGER.debug("Could not resolve Modrinth icons: {}", e.toString());
            }
        }
        return Map.copyOf(icons);
    }

    static byte[] downloadIcon(URI uri) throws Exception {
        if (!PublicSources.Provider.MODRINTH.accepts(uri)) throw new IOException("Invalid icon URL");
        HttpResponse<InputStream> response = HTTP.send(request(uri.toString()).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Modrinth icon HTTP " + response.statusCode());
            byte[] bytes = in.readNBytes(ModMetadata.MAX_ICON_BYTES + 1);
            if (bytes.length > ModMetadata.MAX_ICON_BYTES) throw new IOException("Modrinth icon too large");
            return bytes;
        }
    }

    private static HttpRequest.Builder request(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
                .header("User-Agent", USER_AGENT).header("Accept", "application/json, image/*");
    }

    private static JsonElement json(HttpRequest request) throws Exception {
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
            byte[] bytes = in.readNBytes(MAX_RESPONSE + 1);
            if (bytes.length > MAX_RESPONSE) throw new IOException("Modrinth response too large");
            return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
        }
    }
}
