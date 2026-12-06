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
import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.audio.AudioHandler;
import com.jagrosh.jmusicbot.audio.QueuedTrack;
import com.jagrosh.jmusicbot.utils.OtherUtil;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Small password-protected web dashboard: shows what the bot is doing and lets the owner restart or update it
 * from a browser. Built on the JDK's own HTTP server, so it adds no dependencies.
 */
public class WebDashboard
{
    private static final Logger LOG = LoggerFactory.getLogger(WebDashboard.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COOKIE = "jmb_session";
    private static final long SESSION_MILLIS = Duration.ofHours(12).toMillis();
    private static final int MAX_FAILURES = 5;
    private static final long LOCKOUT_MILLIS = Duration.ofMinutes(1).toMillis();
    /** Exit code used for "restart me"; non-zero so every Docker restart policy, including on-failure, restarts it. */
    public static final int RESTART_EXIT_CODE = 75;

    private final Bot bot;
    private final BotConfig config;
    private final UpdateService updates;
    private final LogBuffer logs;
    private final byte[] passwordHash;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    private final Map<String, long[]> failures = new ConcurrentHashMap<>(); // ip -> {count, lockedUntil}
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private HttpServer server;

    private WebDashboard(Bot bot)
    {
        this.bot = bot;
        this.config = bot.getConfig();
        this.updates = new UpdateService(config);
        this.logs = LogBuffer.install();
        this.passwordHash = sha256(config.getWebPassword());
    }

    /**
     * Starts the dashboard if {@code web.enabled} is true and a password is set.
     *
     * @return the running dashboard, or null if it is disabled or could not start
     */
    public static WebDashboard startIfEnabled(Bot bot)
    {
        BotConfig config = bot.getConfig();
        if (!config.isWebEnabled())
            return null;
        if (config.getWebPassword() == null || config.getWebPassword().isBlank())
        {
            LOG.error("web.enabled is true but web.password is empty; the web dashboard was NOT started");
            return null;
        }
        try
        {
            WebDashboard dashboard = new WebDashboard(bot);
            dashboard.start();
            return dashboard;
        }
        catch (Exception e)
        {
            LOG.error("Could not start the web dashboard on {}:{}", config.getWebHost(), config.getWebPort(), e);
            return null;
        }
    }

    /** The port actually bound (useful when {@code web.port} is 0). */
    public int getPort()
    {
        return server.getAddress().getPort();
    }

    public void stop()
    {
        server.stop(0);
        logs.stop();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    private void start() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress(config.getWebHost(), config.getWebPort()), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(4, r ->
        {
            Thread t = new Thread(r, "web-dashboard");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        LOG.info("Web dashboard listening on http://{}:{}", config.getWebHost(), config.getWebPort());
        if (!"127.0.0.1".equals(config.getWebHost()) && !"localhost".equals(config.getWebHost()))
            LOG.warn("The web dashboard is not bound to localhost and serves plain HTTP. "
                    + "Only expose it through a VPN (e.g. Tailscale) or an HTTPS reverse proxy.");
    }

    // ---------------------------------------------------------------- routing

    private void handle(HttpExchange ex) throws IOException
    {
        try
        {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            Headers h = ex.getResponseHeaders();
            h.set("X-Content-Type-Options", "nosniff");
            h.set("X-Frame-Options", "DENY");
            h.set("Referrer-Policy", "no-referrer");
            h.set("Cache-Control", "no-store");
            h.set("Content-Security-Policy", "default-src 'none'; script-src 'self' 'unsafe-inline'; "
                    + "style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; "
                    + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'");

            if (method.equals("GET") && (path.equals("/") || path.equals("/index.html")))
            {
                try (InputStream in = WebDashboard.class.getResourceAsStream("/web/dashboard.html"))
                {
                    if (in == null) { send(ex, 404, "text/plain", "dashboard.html missing"); return; }
                    h.set("Content-Type", "text/html; charset=utf-8");
                    send(ex, 200, "text/html; charset=utf-8", in.readAllBytes());
                }
                return;
            }
            if (!path.startsWith("/api/"))
            {
                send(ex, 404, "text/plain", "Not found");
                return;
            }

            boolean post = method.equals("POST");
            if (post && !sameOriginRequest(ex))
            {
                json(ex, 403, Map.of("error", "Cross-site request blocked"));
                return;
            }
            if (path.equals("/api/login") && post) { login(ex); return; }
            if (!authenticated(ex))
            {
                json(ex, 401, Map.of("error", "Not signed in"));
                return;
            }

            switch (path)
            {
                case "/api/logout" -> { logout(ex); }
                case "/api/status" -> json(ex, 200, status());
                case "/api/guilds" -> json(ex, 200, guilds());
                case "/api/logs" -> json(ex, 200, logs(ex));
                case "/api/update/status" -> json(ex, 200, updateStatus());
                case "/api/update/check" -> { if (post) updateCheck(ex); else json(ex, 405, Map.of("error", "Use POST")); }
                case "/api/update/apply" -> { if (post) updateApply(ex); else json(ex, 405, Map.of("error", "Use POST")); }
                case "/api/restart" -> { if (post) restart(ex); else json(ex, 405, Map.of("error", "Use POST")); }
                default ->
                {
                    if (path.startsWith("/api/guilds/") && path.endsWith("/queue"))
                        queue(ex, path.substring("/api/guilds/".length(), path.length() - "/queue".length()));
                    else
                        json(ex, 404, Map.of("error", "Unknown endpoint"));
                }
            }
        }
        catch (Exception e)
        {
            LOG.warn("Web dashboard request failed: {}", e.toString());
            try { json(ex, 500, Map.of("error", "Internal error")); } catch (Exception ignored) { }
        }
        finally
        {
            ex.close();
        }
    }

    // ---------------------------------------------------------------- auth

    /** Blocks cross-site POSTs: needs our custom header, and any Origin must match the Host we were reached on. */
    private boolean sameOriginRequest(HttpExchange ex)
    {
        if (!"dashboard".equals(ex.getRequestHeaders().getFirst("X-Requested-With")))
            return false;
        String origin = ex.getRequestHeaders().getFirst("Origin");
        String host = ex.getRequestHeaders().getFirst("Host");
        if (origin == null)
            return true;
        int i = origin.indexOf("://");
        return host != null && i > 0 && origin.substring(i + 3).equalsIgnoreCase(host);
    }

    private void login(HttpExchange ex) throws IOException
    {
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        long now = System.currentTimeMillis();
        long[] f = failures.computeIfAbsent(ip, k -> new long[2]);
        synchronized (f)
        {
            if (f[1] > now)
            {
                json(ex, 429, Map.of("error", "Too many attempts. Try again in a minute."));
                return;
            }
        }
        JsonNode body = JSON.readTree(readBody(ex));
        String given = body.path("password").asText("");
        boolean ok = MessageDigest.isEqual(sha256(given), passwordHash);
        if (!ok)
        {
            synchronized (f)
            {
                if (++f[0] >= MAX_FAILURES)
                {
                    f[0] = 0;
                    f[1] = now + LOCKOUT_MILLIS;
                }
            }
            LOG.warn("Web dashboard: failed login from {}", ip);
            json(ex, 401, Map.of("error", "Wrong password"));
            return;
        }
        synchronized (f) { f[0] = 0; }
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        sessions.values().removeIf(exp -> exp < now);
        sessions.put(token, now + SESSION_MILLIS);
        ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + token
                + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + (SESSION_MILLIS / 1000));
        LOG.info("Web dashboard: login from {}", ip);
        json(ex, 200, Map.of("ok", true));
    }

    private void logout(HttpExchange ex) throws IOException
    {
        String t = sessionToken(ex);
        if (t != null)
            sessions.remove(t);
        ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
        json(ex, 200, Map.of("ok", true));
    }

    private boolean authenticated(HttpExchange ex)
    {
        String t = sessionToken(ex);
        Long exp = t == null ? null : sessions.get(t);
        if (exp == null)
            return false;
        if (exp < System.currentTimeMillis())
        {
            sessions.remove(t);
            return false;
        }
        return true;
    }

    private static String sessionToken(HttpExchange ex)
    {
        List<String> cookies = ex.getRequestHeaders().get("Cookie");
        if (cookies == null)
            return null;
        for (String line : cookies)
            for (String part : line.split(";"))
            {
                String p = part.trim();
                if (p.startsWith(COOKIE + "="))
                    return p.substring(COOKIE.length() + 1);
            }
        return null;
    }

    private static byte[] sha256(String s)
    {
        try
        {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        }
        catch (java.security.NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- data

    private Map<String, Object> status()
    {
        Runtime rt = Runtime.getRuntime();
        Map<String, Object> m = new LinkedHashMap<>();
        var jda = bot.getJDA();
        m.put("version", OtherUtil.getCurrentVersion());
        m.put("botName", jda == null ? null : jda.getSelfUser().getName());
        m.put("jdaStatus", jda == null ? "STARTING" : jda.getStatus().name());
        m.put("gatewayPing", jda == null ? -1 : jda.getGatewayPing());
        m.put("guildCount", jda == null ? 0 : jda.getGuilds().size());
        m.put("uptimeSeconds", Duration.between(bot.getStartTime(), Instant.now()).toSeconds());
        m.put("javaVersion", System.getProperty("java.version"));
        m.put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / 1048576);
        m.put("heapMaxMb", rt.maxMemory() / 1048576);
        m.put("systemLoad", ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage());
        m.put("jar", System.getenv("JMUSICBOT_JAR"));
        m.put("updateEnabled", config.isWebUpdateEnabled());
        m.put("updateRepo", config.getWebUpdateRepo());
        m.put("launcherSupportsStaging", UpdateService.launcherSupportsStaging());
        m.put("rollbackNotice", UpdateService.rollbackNotice());
        return m;
    }

    private List<Map<String, Object>> guilds()
    {
        List<Map<String, Object>> out = new ArrayList<>();
        var jda = bot.getJDA();
        if (jda == null)
            return out;
        for (Guild g : jda.getGuilds())
        {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", g.getId());
            m.put("name", g.getName());
            m.put("members", g.getMemberCount());
            AudioChannelUnion vc = g.getAudioManager().getConnectedChannel();
            m.put("voiceChannel", vc == null ? null : vc.getName());
            AudioHandler ah = (AudioHandler) g.getAudioManager().getSendingHandler();
            AudioTrack t = ah == null ? null : ah.getPlayer().getPlayingTrack();
            m.put("nowPlaying", t == null ? null : t.getInfo().title);
            m.put("paused", ah != null && ah.getPlayer().isPaused());
            m.put("queueSize", ah == null ? 0 : ah.getQueue().size());
            out.add(m);
        }
        return out;
    }

    private void queue(HttpExchange ex, String guildId) throws IOException
    {
        var jda = bot.getJDA();
        Guild g = null;
        try { g = jda == null ? null : jda.getGuildById(guildId); } catch (NumberFormatException ignored) { }
        if (g == null)
        {
            json(ex, 404, Map.of("error", "Unknown server"));
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        AudioHandler ah = (AudioHandler) g.getAudioManager().getSendingHandler();
        AudioTrack cur = ah == null ? null : ah.getPlayer().getPlayingTrack();
        m.put("nowPlaying", cur == null ? null : trackJson(cur, true));
        List<Map<String, Object>> items = new ArrayList<>();
        int total = 0;
        if (ah != null)
        {
            List<QueuedTrack> list = ah.getQueue().getList();
            total = list.size();
            for (int i = 0; i < Math.min(total, 100); i++)
                items.add(trackJson(list.get(i).getTrack(), false));
        }
        m.put("queue", items);
        m.put("total", total);
        json(ex, 200, m);
    }

    private static Map<String, Object> trackJson(AudioTrack t, boolean withPosition)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", t.getInfo().title);
        m.put("author", t.getInfo().author);
        m.put("lengthMs", t.getInfo().isStream ? -1 : t.getDuration());
        if (withPosition)
            m.put("positionMs", t.getPosition());
        return m;
    }

    private Map<String, Object> logs(HttpExchange ex)
    {
        long after = 0;
        String q = ex.getRequestURI().getQuery();
        if (q != null)
            for (String kv : q.split("&"))
                if (kv.startsWith("after="))
                    try { after = Long.parseLong(kv.substring(6)); } catch (NumberFormatException ignored) { }
        List<LogBuffer.Line> lines = logs.since(after);
        List<Map<String, Object>> out = new ArrayList<>();
        for (LogBuffer.Line l : lines)
            out.add(Map.of("seq", l.seq(), "text", l.text()));
        return Map.of("lines", out);
    }

    // ---------------------------------------------------------------- update + restart

    private Map<String, Object> updateStatus()
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", updates.getState().name());
        m.put("message", updates.getMessage());
        m.put("percent", updates.getPercent());
        m.put("busy", busy.get());
        UpdateService.Release r = updates.getLatest();
        if (r != null)
        {
            m.put("latestVersion", r.version());
            m.put("newer", r.newer());
            m.put("releaseUrl", r.pageUrl());
            m.put("verifiable", r.sha256() != null);
        }
        return m;
    }

    private void updateCheck(HttpExchange ex) throws IOException
    {
        if (!config.isWebUpdateEnabled())
        {
            json(ex, 403, Map.of("error", "Updates from the dashboard are disabled (web.update.enabled)"));
            return;
        }
        try
        {
            updates.check();
            json(ex, 200, updateStatus());
        }
        catch (IOException | InterruptedException e)
        {
            json(ex, 502, Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    private void updateApply(HttpExchange ex) throws IOException
    {
        if (!config.isWebUpdateEnabled())
        {
            json(ex, 403, Map.of("error", "Updates from the dashboard are disabled (web.update.enabled)"));
            return;
        }
        if (!UpdateService.launcherSupportsStaging())
        {
            json(ex, 409, Map.of("error", "This install can't apply updates by itself: it was not started by the "
                    + "Docker image's entrypoint (JMUSICBOT_UPDATER is not set). Update it the way you installed it."));
            return;
        }
        if (!busy.compareAndSet(false, true))
        {
            json(ex, 409, Map.of("error", "An update or restart is already in progress"));
            return;
        }
        Thread t = new Thread(() ->
        {
            try
            {
                String v = updates.downloadAndStage();
                LOG.info("Update to {} staged from the web dashboard; restarting in 3 seconds", v);
                Thread.sleep(3000);
                bot.shutdown(RESTART_EXIT_CODE);
            }
            catch (Exception e)
            {
                LOG.warn("Web dashboard update failed: {}", e.getMessage());
                busy.set(false);
            }
        }, "web-dashboard-update");
        t.setDaemon(true);
        t.start();
        json(ex, 202, Map.of("ok", true));
    }

    private void restart(HttpExchange ex) throws IOException
    {
        if (!busy.compareAndSet(false, true))
        {
            json(ex, 409, Map.of("error", "An update or restart is already in progress"));
            return;
        }
        LOG.info("Restart requested from the web dashboard");
        Thread t = new Thread(() ->
        {
            try { Thread.sleep(1000); } catch (InterruptedException ignored) { }
            bot.shutdown(RESTART_EXIT_CODE);
        }, "web-dashboard-restart");
        t.setDaemon(true);
        t.start();
        json(ex, 202, Map.of("ok", true, "message", "Restarting. This page reconnects once the bot is back."));
    }

    // ---------------------------------------------------------------- io helpers

    private static String readBody(HttpExchange ex) throws IOException
    {
        try (InputStream in = ex.getRequestBody())
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0)
            {
                out.write(buf, 0, n);
                if (out.size() > 4096)
                    throw new IOException("Request body too large");
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static void json(HttpExchange ex, int code, Object body) throws IOException
    {
        send(ex, code, "application/json; charset=utf-8", JSON.writeValueAsBytes(body));
    }

    private static void send(HttpExchange ex, int code, String type, String body) throws IOException
    {
        send(ex, code, type, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException
    {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
    }
}
