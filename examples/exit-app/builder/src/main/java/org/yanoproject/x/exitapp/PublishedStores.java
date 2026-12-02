package org.yanoproject.x.exitapp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.RebuildClient;
import org.yanoproject.x.framework.publication.UnixFsCid;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The published-data stores the builder reads ({@code --published}, ADR-059 D8g §7): a local {@code file} store
 * directory, HTTP base URLs and IPFS gateways the hoster configured, and, with {@code auto}, the advisory base URLs
 * the L1 pointers name. Nothing a store serves is trusted: the rebuild checks every object's bytes against the hash
 * and size L1 states, so a store can only be unavailable, never wrong.
 *
 * <ul>
 *   <li>{@code file:<dir>}: objects under their deterministic keys ({@code v1/<namespace>/cs/...}) in {@code dir},
 *       as the {@code file} store plugin writes them;</li>
 *   <li>an HTTP base URL: {@code GET <base><key>} (an S3 bucket's public endpoint, a mirror);</li>
 *   <li>an IPFS gateway: {@code GET <gateway>ipfs/<cid>}, for objects the pointer or manifest names by CID.</li>
 * </ul>
 */
final class PublishedStores implements RebuildClient.PublishedObjects {
    private static final Logger LOG = LoggerFactory.getLogger(PublishedStores.class);
    /** The most advisory base URLs one builder remembers from L1 pointers. */
    static final int MAX_ADVERTISED = 32;

    private final boolean auto;
    private final Optional<Path> dir;
    private final List<String> stores;
    private final List<String> gateways;
    private final Set<String> advertised = new LinkedHashSet<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    PublishedStores(boolean auto, Optional<Path> dir, List<String> stores, List<String> gateways) {
        this.auto = auto;
        this.dir = dir;
        this.stores = stores.stream().map(PublishedStores::base).toList();
        this.gateways = gateways.stream().map(PublishedStores::base).toList();
    }

    /**
     * Parses {@code --published auto|file:<dir>} with the configured HTTP stores and IPFS gateways.
     *
     * @throws IllegalArgumentException naming what is wrong
     */
    static PublishedStores parse(String spec, List<String> stores, List<String> gateways) {
        for (String url : stores) requireHttp(url, "--published-store");
        for (String url : gateways) requireHttp(url, "--published-gateway");
        if (spec.equals("auto")) return new PublishedStores(true, Optional.empty(), stores, gateways);
        if (spec.startsWith("file:") && spec.length() > "file:".length()) {
            Path path = Path.of(spec.substring("file:".length()));
            if (!Files.isDirectory(path)) {
                throw new IllegalArgumentException("--published " + spec + ": " + path + " is not a directory");
            }
            return new PublishedStores(false, Optional.of(path), stores, gateways);
        }
        throw new IllegalArgumentException("--published is auto or file:<dir>, got " + spec);
    }

    private static void requireHttp(String url, String flag) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException(flag + " is an http(s) URL: " + url);
        }
    }

    private static String base(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    /** Remembers the advisory base URLs of a pointer read from L1 ({@code auto} only; http(s) only). */
    synchronized void advertise(PublicationPointerV1 pointer) {
        if (!auto) return;
        for (String url : pointer.baseUrls()) {
            if ((url.startsWith("http://") || url.startsWith("https://")) && advertised.size() < MAX_ADVERTISED
                    && advertised.add(base(url))) {
                LOG.info("published data: L1 names the store {}", base(url));
            }
        }
    }

    /** A one-line description of the sources, for logs and the manifest answer. */
    String describe() {
        List<String> parts = new ArrayList<>();
        dir.ifPresent(path -> parts.add("file:" + path));
        stores.forEach(parts::add);
        gateways.forEach(gateway -> parts.add("ipfs gateway " + gateway));
        if (auto) parts.add("the base URLs the L1 pointers name");
        return String.join(", ", parts);
    }

    boolean auto() {
        return auto;
    }

    @Override
    public Optional<InputStream> open(String key) throws IOException {
        if (!key.matches("[A-Za-z0-9._/-]{1,512}") || key.contains("..") || key.startsWith("/")) {
            throw new IOException("not a publication key: " + key);
        }
        if (dir.isPresent()) {
            Path file = dir.get().resolve(key).normalize();
            if (file.startsWith(dir.get().normalize()) && Files.isRegularFile(file)) {
                return Optional.of(Files.newInputStream(file));
            }
        }
        List<String> bases = new ArrayList<>(stores);
        synchronized (this) {
            bases.addAll(advertised);
        }
        IOException last = null;
        for (String base : bases) {
            try {
                Optional<InputStream> found = get(URI.create(base + key));
                if (found.isPresent()) return found;
            } catch (IOException | IllegalArgumentException unavailable) {
                last = new IOException(base + ": " + unavailable.getMessage(), unavailable);
            }
        }
        if (last != null) throw last;
        return Optional.empty();
    }

    @Override
    public Optional<InputStream> openByCid(byte[] cid) throws IOException {
        String text = UnixFsCid.toText(cid);
        IOException last = null;
        for (String gateway : gateways) {
            try {
                Optional<InputStream> found = get(URI.create(gateway + "ipfs/" + text));
                if (found.isPresent()) return found;
            } catch (IOException | IllegalArgumentException unavailable) {
                last = new IOException(gateway + ": " + unavailable.getMessage(), unavailable);
            }
        }
        if (last != null) throw last;
        return Optional.empty();
    }

    private Optional<InputStream> get(URI uri) throws IOException {
        try {
            HttpResponse<InputStream> response = http.send(HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMinutes(10)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() == 200) return Optional.of(response.body());
            response.body().close();
            if (response.statusCode() == 404) return Optional.empty();
            throw new IOException("HTTP " + response.statusCode());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", interrupted);
        }
    }
}
