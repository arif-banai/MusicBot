/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jagrosh.jmusicbot.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.utils.OtherUtil;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks GitHub releases for a newer jar and stages it for the next start.
 *
 * <p>The running JVM can't replace its own jar, so an update is only <em>staged</em> at
 * {@code updates/app.jar}. A launcher that understands staging (the Docker entrypoint, which sets
 * {@code JMUSICBOT_UPDATER=1}) picks it up on the next start. The launcher marks the first boot with
 * {@code updates/booting}; {@link #confirmBoot()} removes that marker once Discord is ready, and if the
 * marker is still there at the next start the launcher rolls back to the previous jar.
 */
public class UpdateService
{
    private static final Logger LOG = LoggerFactory.getLogger(UpdateService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern REPO = Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
    private static final long MAX_JAR_BYTES = 300L * 1024 * 1024;
    private static final Path DIR = Path.of("updates");

    public enum State { IDLE, CHECKING, DOWNLOADING, VERIFYING, STAGED, FAILED }

    /** Result of {@link #check()}. */
    public record Release(String version, String assetName, String assetUrl, long size, String sha256,
                          String pageUrl, boolean newer) {}

    private final BotConfig config;
    private final HttpClient http;
    private volatile State state = State.IDLE;
    private volatile String message = "";
    private volatile int percent = 0;
    private volatile Release latest;

    public UpdateService(BotConfig config)
    {
        this.config = config;
        HttpClient.Builder builder = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15));
        if (config.proxyGithub() && config.hasProxy())
            builder.proxy(ProxySelector.of(new InetSocketAddress(config.getProxyHost(), config.getProxyPort())));
        this.http = builder.build();
    }

    /** True when the launcher in use can start a staged jar (the Docker entrypoint sets this). */
    public static boolean launcherSupportsStaging()
    {
        return "1".equals(System.getenv("JMUSICBOT_UPDATER"));
    }

    /** Called once the bot is connected: tells the launcher the staged jar works, so no rollback happens. */
    public static void confirmBoot()
    {
        try
        {
            if (Files.deleteIfExists(DIR.resolve("booting")))
                LOG.info("Staged update booted successfully");
        }
        catch (IOException e)
        {
            LOG.warn("Could not remove the update boot marker: {}", e.getMessage());
        }
    }

    /** Non-null when the launcher rolled back a staged jar that failed to start. */
    public static String rollbackNotice()
    {
        return Files.exists(DIR.resolve("failed.jar"))
                ? "The last staged update did not start and was rolled back (kept as updates/failed.jar)."
                : null;
    }

    public State getState() { return state; }
    public String getMessage() { return message; }
    public int getPercent() { return percent; }
    public Release getLatest() { return latest; }

    /** Looks up the newest release of the configured repository. */
    public synchronized Release check() throws IOException, InterruptedException
    {
        String repo = config.getWebUpdateRepo();
        if (repo == null || !REPO.matcher(repo).matches())
            throw new IOException("web.update.repo must look like owner/name");
        setState(State.CHECKING, "Checking GitHub for the latest release...", 0);
        try
        {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + repo + "/releases/latest"))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "JMusicBot-WebDashboard")
                    .timeout(Duration.ofSeconds(30)).build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200)
                throw new IOException("GitHub returned HTTP " + res.statusCode() + " for " + repo + " (does it have a release?)");
            JsonNode root = JSON.readTree(res.body());
            String tag = root.path("tag_name").asText("");
            String version = tag.startsWith("v") ? tag.substring(1) : tag;

            JsonNode jar = null;
            JsonNode checksum = null;
            for (JsonNode a : root.path("assets"))
            {
                String name = a.path("name").asText("");
                if (name.endsWith(".jar") && (jar == null || name.startsWith("JMusicBot")))
                    jar = a;
            }
            if (jar == null)
                throw new IOException("Release " + tag + " has no .jar asset");
            for (JsonNode a : root.path("assets"))
                if (a.path("name").asText("").equals(jar.path("name").asText() + ".sha256"))
                    checksum = a;

            String sha = null;
            String digest = jar.path("digest").asText("");
            if (digest.startsWith("sha256:"))
                sha = digest.substring(7);
            else if (checksum != null)
                sha = fetchChecksum(checksum.path("browser_download_url").asText());

            String current = OtherUtil.getCurrentVersion();
            boolean newer = !"UNKNOWN".equals(current) && OtherUtil.isNewerVersion(current, version);
            latest = new Release(version, jar.path("name").asText(), jar.path("browser_download_url").asText(),
                    jar.path("size").asLong(), sha, root.path("html_url").asText(""), newer);
            setState(State.IDLE, newer ? "Version " + version + " is available." : "You are up to date.", 0);
            return latest;
        }
        catch (IOException | InterruptedException | RuntimeException e)
        {
            setState(State.FAILED, "Update check failed: " + e.getMessage(), 0);
            throw e;
        }
    }

    private String fetchChecksum(String url) throws IOException, InterruptedException
    {
        requireGithubUrl(URI.create(url));
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "JMusicBot-WebDashboard").timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200)
            return null;
        String first = res.body().trim().split("\\s+")[0].toLowerCase();
        return first.matches("[0-9a-f]{64}") ? first : null;
    }

    /**
     * Downloads the release jar, verifies it and stages it. Blocking; run on a worker thread.
     *
     * @return the staged version
     */
    public synchronized String downloadAndStage() throws IOException, InterruptedException
    {
        Release r = check();
        if (!r.newer())
            throw new IOException("Already up to date (" + OtherUtil.getCurrentVersion() + ")");
        if (r.sha256() == null)
            throw new IOException("This release publishes no SHA-256 checksum, so it cannot be verified. Refusing to install it.");
        if (r.size() > MAX_JAR_BYTES)
            throw new IOException("Release asset is unexpectedly large");
        URI uri = URI.create(r.assetUrl());
        requireGithubUrl(uri);

        Files.createDirectories(DIR);
        Path part = DIR.resolve("app.jar.part");
        try
        {
            setState(State.DOWNLOADING, "Downloading " + r.assetName() + "...", 0);
            HttpResponse<InputStream> res = http.send(HttpRequest.newBuilder(uri)
                    .header("User-Agent", "JMusicBot-WebDashboard").timeout(Duration.ofMinutes(10)).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            if (res.statusCode() != 200)
                throw new IOException("Download failed: HTTP " + res.statusCode());
            requireGithubUrl(res.uri()); // after redirects

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0;
            long expected = Math.max(r.size(), 1);
            try (InputStream in = res.body();
                 var out = Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING))
            {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0)
                {
                    total += n;
                    if (total > MAX_JAR_BYTES)
                        throw new IOException("Download exceeded the size limit");
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    percent = (int) Math.min(99, total * 100 / expected);
                }
            }

            setState(State.VERIFYING, "Verifying checksum...", 99);
            String actual = HexFormat.of().formatHex(md.digest());
            if (!actual.equalsIgnoreCase(r.sha256()))
                throw new IOException("Checksum mismatch (expected " + r.sha256() + ", got " + actual + ")");
            try (JarFile jf = new JarFile(part.toFile()))
            {
                if (jf.getManifest() == null || jf.getManifest().getMainAttributes().getValue("Main-Class") == null)
                    throw new IOException("Downloaded file is not a runnable jar");
            }

            Files.deleteIfExists(DIR.resolve("failed.jar"));
            Files.deleteIfExists(DIR.resolve("booting"));
            Files.move(part, DIR.resolve("app.jar"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            setState(State.STAGED, "Version " + r.version() + " is staged. Restart to apply it.", 100);
            LOG.info("Staged update {} ({} bytes, sha256 verified)", r.version(), total);
            return r.version();
        }
        catch (IOException | InterruptedException | RuntimeException | java.security.NoSuchAlgorithmException e)
        {
            Files.deleteIfExists(part);
            setState(State.FAILED, "Update failed: " + e.getMessage(), 0);
            if (e instanceof IOException io) throw io;
            if (e instanceof InterruptedException ie) throw ie;
            throw new IOException(e.getMessage(), e);
        }
    }

    /** Only ever download from GitHub itself, whatever the API or a redirect says. */
    private static void requireGithubUrl(URI uri) throws IOException
    {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        boolean ok = "https".equals(uri.getScheme())
                && (host.equals("github.com") || host.endsWith(".github.com") || host.endsWith(".githubusercontent.com"));
        if (!ok)
            throw new IOException("Refusing to download from unexpected host: " + host);
    }

    private void setState(State s, String msg, int pct)
    {
        this.state = s;
        this.message = msg;
        this.percent = pct;
    }
}
