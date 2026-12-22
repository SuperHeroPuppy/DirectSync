package net.supersnetwork.direct_sync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Optional;

/** Looks for released Direct Sync builds exclusively in its official Modrinth project. */
final class OfficialUpdate {
    private static final Logger LOGGER = LoggerFactory.getLogger("Direct Sync");
    private static final String PROJECT = "direct-sync";
    private static final String API = "https://api.modrinth.com/v2/project/";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private static long lastCheck;
    private static Optional<Release> latest = Optional.empty();

    record Release(String version, String filename, long size, String sha512, URI url) {}

    private OfficialUpdate() {}

    static synchronized boolean stage(Path gameDir, String currentVersion, ClientSettings settings) {
        if (settings.blocked(SyncProtocol.SELF_MOD_ID)) return false;
        Path current;
        try {
            current = SyncProtocol.rootMods(gameDir.resolve("mods")).get(SyncProtocol.SELF_MOD_ID);
            if (current == null) return false;
            if (System.currentTimeMillis() - lastCheck > 300_000) {
                lastCheck = System.currentTimeMillis();
                latest = Optional.empty();
                latest = findRelease();
            }
            if (latest.isEmpty()) return OfficialSelfUpdate.pending(gameDir);
            Release release = latest.get();
            if (compare(release.version(), currentVersion) < 0 || SyncProtocol.hash(current, "SHA-512").equals(release.sha512())) {
                OfficialSelfUpdate.discard(gameDir);
                return false;
            }
            Path directory = OfficialSelfUpdate.directory(gameDir);
            Files.createDirectories(directory);
            Path staged = OfficialSelfUpdate.jar(gameDir);
            if (!Files.isRegularFile(staged) || Files.size(staged) != release.size()
                    || !SyncProtocol.hash(staged, "SHA-512").equals(release.sha512())) {
                Path temp = directory.resolve("update.part");
                try {
                    download(release, temp);
                    Files.move(temp, staged, StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(temp); }
            }
            ModMetadata.Info info = ModMetadata.read(staged);
            if (!SyncProtocol.SELF_MOD_ID.equals(info.modId()) || !release.version().equals(info.version())) {
                throw new IOException("Official release JAR metadata does not match its version");
            }
            SyncProtocol.ModFile entry = new SyncProtocol.ModFile(release.filename(), SyncProtocol.SELF_MOD_ID,
                    release.size(), SyncProtocol.sha256(staged));
            OfficialSelfUpdate.record(gameDir, entry, SyncProtocol.sha256(current));
            return true;
        } catch (Exception e) {
            LOGGER.debug("Official Direct Sync update check unavailable: {}", e.toString());
            return OfficialSelfUpdate.pending(gameDir);
        }
    }

    private static Optional<Release> findRelease() throws Exception {
        JsonElement projectResponse = getJson(URI.create(API + PROJECT));
        if (projectResponse == null) return Optional.empty();
        JsonObject project = projectResponse.getAsJsonObject();
        if (!PROJECT.equals(project.get("slug").getAsString()) || !"mod".equals(project.get("project_type").getAsString())) return Optional.empty();
        String id = project.get("id").getAsString();
        if (!id.matches("[A-Za-z0-9]{8}")) return Optional.empty();
        JsonElement response = getJson(URI.create(API + id + "/version?loaders=%5B%22fabric%22%5D&game_versions=%5B%221.20.1%22%5D"));
        if (response == null) return Optional.empty();
        return selectRelease(response.getAsJsonArray(), id);
    }

    static Optional<Release> selectRelease(JsonArray versions, String projectId) {
        Release best = null;
        for (JsonElement element : versions) {
            JsonObject version = element.getAsJsonObject();
            if (!projectId.equals(version.get("project_id").getAsString()) || !"release".equals(version.get("version_type").getAsString())
                    || !"listed".equals(version.get("status").getAsString())
                    || !version.getAsJsonArray("game_versions").contains(new com.google.gson.JsonPrimitive("1.20.1"))
                    || !version.getAsJsonArray("loaders").contains(new com.google.gson.JsonPrimitive("fabric"))) continue;
            String number = version.get("version_number").getAsString();
            if (!number.matches("R[0-9]+(?:\\.[0-9]+)*")) continue;
            for (JsonElement fileElement : version.getAsJsonArray("files")) {
                JsonObject file = fileElement.getAsJsonObject();
                if (!file.get("primary").getAsBoolean()) continue;
                String filename = file.get("filename").getAsString();
                String sha512 = file.getAsJsonObject("hashes").get("sha512").getAsString();
                long size = file.get("size").getAsLong();
                URI url = URI.create(file.get("url").getAsString());
                if (!SyncProtocol.validName(filename) || !sha512.matches("[0-9a-f]{128}") || size < 1 || size > SyncProtocol.MAX_JAR_BYTES
                        || !PublicSources.Provider.MODRINTH.accepts(url) || !url.getPath().startsWith("/data/" + projectId + "/versions/")) continue;
                if (best == null || compare(number, best.version()) > 0) best = new Release(number, filename, size, sha512, url);
            }
        }
        return Optional.ofNullable(best);
    }

    static int compare(String left, String right) {
        if (!right.matches("R[0-9]+(?:\\.[0-9]+)*")) return 1; // Pre-release development builds precede R1.
        String[] a = left.substring(1).split("\\.");
        String[] b = right.substring(1).split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            BigInteger x = i < a.length ? new BigInteger(a[i]) : BigInteger.ZERO;
            BigInteger y = i < b.length ? new BigInteger(b[i]) : BigInteger.ZERO;
            int comparison = x.compareTo(y);
            if (comparison != 0) return comparison;
        }
        return 0;
    }

    private static HttpRequest request(URI uri) {
        return HttpRequest.newBuilder(uri).header("User-Agent", "SuperHeroPuppy/DirectSync")
                .timeout(Duration.ofSeconds(10)).GET().build();
    }

    private static JsonElement getJson(URI uri) throws Exception {
        HttpResponse<InputStream> response = HTTP.send(request(uri), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() == 404 || response.statusCode() == 403) return null;
            if (response.statusCode() != 200) throw new IOException("Modrinth API HTTP " + response.statusCode());
            byte[] bytes = in.readNBytes(8 * 1024 * 1024 + 1);
            if (bytes.length > 8 * 1024 * 1024) throw new IOException("Modrinth response too large");
            return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private static void download(Release release, Path temp) throws Exception {
        HttpResponse<InputStream> response = HTTP.send(request(release.url()), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body(); var out = Files.newOutputStream(temp)) {
            if (response.statusCode() != 200) throw new IOException("Official Modrinth download HTTP " + response.statusCode());
            long received = 0;
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) != -1) {
                received += count;
                if (received > release.size()) throw new IOException("Official update exceeds its published size");
                out.write(buffer, 0, count);
            }
        }
        if (Files.size(temp) != release.size() || !SyncProtocol.hash(temp, "SHA-512").equals(release.sha512())) {
            throw new IOException("Official update SHA-512 mismatch");
        }
    }
}
