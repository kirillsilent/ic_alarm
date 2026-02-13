package app.alarm.sip;

import app.alarm.model.SipAccount;
import app.alarm.model.SipConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.inject.Singleton;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Singleton
public class SipProvisioner {
    private final HttpClient http;
    private final ObjectMapper mapper;

    private static final int PROVISION_PORT = 7000;

    public SipProvisioner(ObjectMapper mapper) {
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public SipProvisionResult provision(SipConfig sipConfig) {
        Endpoint endpoint = parseEndpoint(sipConfig == null ? null : sipConfig.getServer());
        if (endpoint == null || isBlank(endpoint.host)) {
            throw new IllegalArgumentException("SIP server is empty");
        }
        String base = endpoint.scheme + "://" + endpoint.host + ":" + PROVISION_PORT;

        try {
            // Always create a NEW SIP account on each request.
            // (The UI action is "get SIP", not "update existing SIP".)
            SipAccount acc = createAccount(base);
            return new SipProvisionResult(acc.getAccount(), acc.getPassword(), base + "/user/create");
        } catch (Exception e) {
            throw new IllegalStateException("SIP provisioning failed: " + e.getMessage(), e);
        }
    }

    private SipAccount createAccount(String base) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(base + "/user/create"))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        try {
            return sendAndParse(req);
        } catch (HttpError e) {
            // some deployments expose /create without /user prefix
            if (e.statusCode == 404) {
                HttpRequest fallback = HttpRequest.newBuilder()
                        .uri(URI.create(base + "/create"))
                        .timeout(Duration.ofSeconds(20))
                        .GET()
                        .build();
                return sendAndParse(fallback);
            }
            throw e;
        }
    }

    private SipAccount sendAndParse(HttpRequest req) throws Exception {
        HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            String body = new String(resp.body() == null ? new byte[0] : resp.body(), StandardCharsets.UTF_8);
            throw new HttpError(resp.statusCode(), "HTTP " + resp.statusCode() + ": " + body);
        }
        return mapper.readValue(resp.body(), SipAccount.class);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static Endpoint parseEndpoint(String server) {
        if (isBlank(server)) return null;
        String s = server.trim();

        // If user entered a URL, preserve scheme, ignore port/path.
        if (s.startsWith("http://") || s.startsWith("https://")) {
            try {
                URI uri = URI.create(s);
                String host = uri.getHost();
                if (host != null && !host.isBlank()) {
                    String scheme = uri.getScheme() == null ? "http" : uri.getScheme();
                    return new Endpoint(scheme, host);
                }
            } catch (Exception ignored) {
            }
            // fallthrough: treat as host:port/path string without strict URI parsing
            s = s.replaceFirst("^https?://", "");
        }

        // strip path if any
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);

        // IPv6 in brackets: [fe80::1]:5060
        if (s.startsWith("[") && s.contains("]")) {
            int end = s.indexOf(']');
            String host = s.substring(1, end);
            return new Endpoint("http", host);
        }

        // host:port
        int colon = s.lastIndexOf(':');
        if (colon > 0 && colon < s.length() - 1) {
            String maybePort = s.substring(colon + 1);
            if (maybePort.matches("\\d{2,5}")) {
                return new Endpoint("http", s.substring(0, colon));
            }
        }

        // plain host/ip
        return new Endpoint("http", s);
    }

    private static final class Endpoint {
        final String scheme;
        final String host;

        private Endpoint(String scheme, String host) {
            this.scheme = scheme;
            this.host = host;
        }
    }

    private static final class HttpError extends IllegalStateException {
        final int statusCode;

        private HttpError(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }
}

