package org.yanoproject.x.objectstore.s3.publication;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.ProxyConfiguration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/** One {@code s3} target. Never logs or echoes an endpoint credential. */
final class S3PublicationStore implements StatePublicationStore {
    private static final Duration TIMEOUT = Duration.ofMinutes(10);

    private final S3Client client;
    private final String bucket;
    private final String prefix;
    private final URI readBase;
    private final HttpClient http;

    private S3PublicationStore(S3Client client, String bucket, String prefix, URI readBase) {
        this.client = client;
        this.bucket = bucket;
        this.prefix = prefix;
        this.readBase = readBase;
        this.http = readBase == null ? null : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
    }

    static S3PublicationStore of(StoreTarget target) {
        URI readBase = target.setting("read-base-url").map(value -> Endpoints.url(target, "read-base-url", true))
                .orElse(null);
        boolean writes = target.setting("access-key-file").isPresent() || target.setting("secret-key-file").isPresent();
        S3Client client = null;
        String bucket = null;
        String prefix = target.setting("prefix").orElse("");
        if (!prefix.isEmpty() && !prefix.endsWith("/")) {
            prefix = prefix + "/";
        }
        if (writes) {
            URI endpoint = Endpoints.url(target, "endpoint", false);
            bucket = target.require("bucket");
            String access = Endpoints.secretFile(target, "access-key-file");
            String secret = Endpoints.secretFile(target, "secret-key-file");
            boolean pathStyle = !"false".equalsIgnoreCase(target.setting("path-style").orElse("true"));
            client = S3Client.builder()
                    .endpointOverride(endpoint)
                    .region(Region.of(target.setting("region").orElse("us-east-1")))
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                    .httpClientBuilder(UrlConnectionHttpClient.builder()
                            .connectionTimeout(Duration.ofSeconds(30))
                            .socketTimeout(TIMEOUT)
                            .proxyConfiguration(ProxyConfiguration.builder().useSystemPropertyValues(false)
                                    .useEnvironmentVariablesValues(false).build()))
                    .overrideConfiguration(override -> override.retryStrategy(RetryMode.STANDARD)
                            .apiCallTimeout(TIMEOUT))
                    // The SHA-256 checksum is computed here and sent as a header, never as a streamed trailer.
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle)
                            .chunkedEncodingEnabled(false).build())
                    .build();
        }
        if (client == null && readBase == null) {
            throw new IllegalArgumentException("an s3 store needs " + target.property("read-base-url")
                    + " for reads, or " + target.property("access-key-file") + " and "
                    + target.property("secret-key-file") + " with " + target.property("endpoint") + " and "
                    + target.property("bucket") + " for writes");
        }
        return new S3PublicationStore(client, bucket, prefix, readBase);
    }

    @Override
    public boolean canWrite() {
        return client != null;
    }

    @Override
    public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException {
        StatePublicationStore.requireKey(key);
        if (client == null) {
            throw new IOException("this s3 store target is read-only");
        }
        byte[] sha256 = sha256(file);
        PutObjectRequest request = PutObjectRequest.builder().bucket(bucket).key(prefix + key)
                .ifNoneMatch("*")
                .checksumSHA256(Base64.getEncoder().encodeToString(sha256))
                .contentLength(size)
                .contentType("application/cbor")
                .build();
        try {
            client.putObject(request, RequestBody.fromFile(file));
            return PutResult.created();
        } catch (S3Exception failure) {
            int status = failure.statusCode();
            if (status == 412 || status == 409) {
                return existing(key, sha256);
            }
            throw new IOException("the s3 store refused the write (HTTP " + status + ")");
        } catch (SdkException failure) {
            throw new IOException("the s3 store is unreachable (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private PutResult existing(String key, byte[] sha256) throws IOException {
        try (InputStream in = client.getObject(GetObjectRequest.builder().bucket(bucket).key(prefix + key).build())) {
            if (MessageDigest.isEqual(sha256(in), sha256)) {
                return PutResult.alreadyPresent();
            }
        } catch (SdkException failure) {
            throw new IOException("the s3 store refused a conflicting write and its object is unreadable");
        }
        throw new IOException("the object already exists with different bytes");
    }

    @Override
    public Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException {
        StatePublicationStore.requireKey(key);
        if (readBase == null) {
            return Optional.empty();
        }
        HttpRequest request = HttpRequest.newBuilder(readBase.resolve(key)).timeout(TIMEOUT).GET().build();
        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading the object");
        }
        if (response.statusCode() == 404 || response.statusCode() == 403) {
            // S3 answers 403 for a missing key when listing is not public.
            response.body().close();
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("the read endpoint answered HTTP " + response.statusCode());
        }
        return Optional.of(bounded(response.body(), maxBytes));
    }

    static InputStream bounded(InputStream in, long limit) {
        return new FilterInputStream(in) {
            private long read;

            @Override
            public int read() throws IOException {
                int value = super.read();
                if (value >= 0 && ++read > limit) {
                    throw new IOException("the object exceeds the expected " + limit + " bytes");
                }
                return value;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                int n = super.read(buffer, offset, length);
                if (n > 0 && (read += n) > limit) {
                    throw new IOException("the object exceeds the expected " + limit + " bytes");
                }
                return n;
            }
        };
    }

    private static byte[] sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return sha256(in);
        }
    }

    private static byte[] sha256(InputStream in) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                digest.update(buffer, 0, n);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
        if (http != null) {
            http.close();
        }
    }
}
