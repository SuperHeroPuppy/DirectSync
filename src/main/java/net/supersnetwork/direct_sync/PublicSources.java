package net.supersnetwork.direct_sync;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Public download links are tied to the exact server manifest entry. */
final class PublicSources {
    static final int MAX_BYTES = 512 * 1024;
    private static final String HEADER = "directsync-sources/1";

    enum Provider {
        MODRINTH("Modrinth");

        final String displayName;

        Provider(String displayName) {
            this.displayName = displayName;
        }

        boolean accepts(URI uri) {
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443) || uri.toASCIIString().length() > 1024) return false;
            return "cdn.modrinth.com".equalsIgnoreCase(host);
        }
    }

    record Source(Provider provider, URI url) {
        Source {
            if (!provider.accepts(url)) throw new IllegalArgumentException("Invalid public download URL");
        }
    }

    private PublicSources() {}

    static String serialize(List<SyncProtocol.ModFile> manifest, Map<String, Source> sources) {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        for (SyncProtocol.ModFile entry : manifest) {
            Source source = sources.get(entry.name());
            if (source != null) {
                out.append(entry.name()).append('\t').append(entry.sha256()).append('\t')
                        .append(source.provider()).append('\t').append(source.url().toASCIIString()).append('\n');
            }
        }
        return out.toString();
    }

    static Map<String, Source> parse(String text, List<SyncProtocol.ModFile> manifest) throws IOException {
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IOException("Public source list is too large");
        String[] lines = text.split("\\r?\\n");
        if (lines.length == 0 || !HEADER.equals(lines[0])) throw new IOException("Unsupported public source list");
        Map<String, SyncProtocol.ModFile> wanted = new HashMap<>();
        for (SyncProtocol.ModFile entry : manifest) wanted.put(entry.name(), entry);
        Map<String, Source> result = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String[] fields = lines[i].split("\\t", -1);
            if (fields.length != 4) throw new IOException("Invalid public source entry");
            SyncProtocol.ModFile entry = wanted.get(fields[0]);
            if (entry == null || !entry.sha256().equals(fields[1])) continue;
            try {
                Source source = new Source(Provider.valueOf(fields[2]), URI.create(fields[3]));
                result.putIfAbsent(entry.name(), source);
            } catch (IllegalArgumentException ignored) {
                // An invalid link remains a manual download.
            }
        }
        return Map.copyOf(result);
    }

}
