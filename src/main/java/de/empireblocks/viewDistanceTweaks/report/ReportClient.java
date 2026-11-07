package de.empireblocks.viewDistanceTweaks.report;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Spricht mit dem Berichte-Dienst. Laeuft immer auf einem eigenen Thread, nie auf dem Server-Thread. */
public final class ReportClient {

    public record Result(boolean ok, String id, String readUrl, String deleteKey, String error) {
        static Result fail(String error) {
            return new Result(false, null, null, null, error);
        }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final String userAgent;

    public ReportClient(String version) {
        this.userAgent = "ViewDistanceTweaks/" + version;
    }

    /** Nur https, fuer Tests und lokale Entwicklung auch http auf dem eigenen Rechner. */
    static boolean urlAllowed(String url) {
        return url.startsWith("https://") || url.startsWith("http://localhost") || url.startsWith("http://127.0.0.1");
    }

    public Result upload(String baseUrl, byte[] gzBody, String trigger) {
        if (!urlAllowed(baseUrl)) return Result.fail("report-upload.url must start with https://");
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/reports"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/gzip")
                    .header("X-VDT-Trigger", trigger)
                    .header("User-Agent", userAgent)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(gzBody)).build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonObject j = parse(res.body());
            if (res.statusCode() != 201) {
                String detail = j != null && j.has("detail") ? j.get("detail").getAsString()
                        : j != null && j.has("error") ? j.get("error").getAsString() : "HTTP " + res.statusCode();
                return Result.fail(detail);
            }
            return new Result(true, j.get("id").getAsString(), j.get("readUrl").getAsString(), j.get("deleteKey").getAsString(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.fail("interrupted");
        } catch (Exception e) {
            return Result.fail(e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : ""));
        }
    }

    /** true wenn geloescht, sonst false (falscher Schluessel oder schon weg). */
    public String delete(String baseUrl, String id, String key) {
        if (!urlAllowed(baseUrl)) return "report-upload.url must start with https://";
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/reports/" + id))
                    .timeout(Duration.ofSeconds(15))
                    .header("X-Delete-Key", key)
                    .header("User-Agent", userAgent)
                    .DELETE().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200 ? null : "HTTP " + res.statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
        }
    }

    private static JsonObject parse(String body) {
        try {
            return JsonParser.parseString(body).getAsJsonObject();
        } catch (Exception e) {
            return null;
        }
    }
}
