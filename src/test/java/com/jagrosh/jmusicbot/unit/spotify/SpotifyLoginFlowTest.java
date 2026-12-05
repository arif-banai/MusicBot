/*
 * Copyright 2026 Arif Banai (arif-banai)
 *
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
package com.jagrosh.jmusicbot.unit.spotify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jagrosh.jdautilities.command.CommandClient;
import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.BotConfig;
import com.jagrosh.jmusicbot.audio.PlayerManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin.State;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValues;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyWebValuesProvider;
import com.jagrosh.jmusicbot.commands.v1.CommandFactory;
import com.jagrosh.jmusicbot.commands.v1.owner.DebugCmd;
import com.jagrosh.jmusicbot.commands.v2.owner.SpotifyLoginSlashCmd;
import com.jagrosh.jmusicbot.listener.SpotifyLoginListener;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterfaceManager;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ModalCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The owner's Spotify login: the startup and "cookie rejected" DM, the button and
 * {@code /spotify login} that open the popup form, the form's submission (run against a local
 * server that answers like Spotify's token endpoints), the {@code /debug} line and where the
 * command is registered. No real cookie is used anywhere.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("Spotify login flow Tests")
class SpotifyLoginFlowTest
{
    /** Not a real cookie; checked never to reach a reply or the log. */
    private static final String COOKIE = "SECRETCOOKIE123";

    private static final String SECRET_OUTDATED_LOG = "Spotify login needs updated Spotify values "
            + "(turn on playback.spotify.autoUpdate or update the bot); the cookie is fine.";

    private static final long OWNER = 111L;
    private static final long STRANGER = 222L;

    /** {@code accessTokenExpirationTimestampMs} in every token fixture. */
    private static final long EXPIRY = 1_796_265_983_564L;

    @TempDir
    Path dir;

    private final AtomicLong now = new AtomicLong(1_796_262_700_123L);
    private final List<RecordedRequest> tokenRequests = Collections.synchronizedList(new ArrayList<>());
    private volatile Function<RecordedRequest, MockResponse> tokenHandler = request -> json("token-response.json");

    private MockWebServer server;
    private HttpInterfaceManager httpManager;
    private SpotifyWebValuesProvider values;
    private String base;
    private Path cookieFile;

    private Bot bot;
    private BotConfig config;
    private SpotifyService spotify;
    private PlayerManager players;
    private SpotifyAudioSourceManager source;
    private JDA jda;
    private PrivateChannel dm;
    private final List<MessageCreateData> dms = Collections.synchronizedList(new ArrayList<>());

    private ListAppender<ILoggingEvent> logs;
    /** The bot's own loggers; checked never to log the cookie. */
    private Logger botLogger;
    private Level previousLevel;

    @BeforeEach
    void setUp() throws Exception
    {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher()
        {
            @Override
            public MockResponse dispatch(RecordedRequest request)
            {
                String path = request.getPath();
                if(path.startsWith("/api/server-time"))
                    return json("server-time.json");
                if(path.startsWith("/api/token"))
                {
                    tokenRequests.add(request);
                    return tokenHandler.apply(request);
                }
                return new MockResponse().setResponseCode(404);
            }
        });
        server.start();
        httpManager = HttpClientTools.createDefaultThreadLocalManager();
        values = new SpotifyWebValuesProvider(SpotifyWebValues.bundled());
        String url = server.url("/").toString();
        base = url.substring(0, url.length() - 1);
        cookieFile = dir.resolve("spotifycookie.txt");

        bot = mock(Bot.class);
        config = mock(BotConfig.class);
        spotify = mock(SpotifyService.class);
        players = mock(PlayerManager.class);
        source = mock(SpotifyAudioSourceManager.class);
        when(bot.getConfig()).thenReturn(config);
        when(config.getOwnerId()).thenReturn(OWNER);
        when(config.isSpotifyEnabled()).thenReturn(true);
        when(config.isSpotifyLoginEnabled()).thenReturn(true);
        when(bot.getSpotify()).thenReturn(spotify);
        when(bot.getPlayerManager()).thenReturn(players);
        when(players.source(SpotifyAudioSourceManager.class)).thenReturn(source);
        when(source.getHttpInterface()).thenAnswer(inv -> httpManager.getInterface());

        jda = mock(JDA.class);
        // READY can arrive before Bot has its JDA: the listener keeps the one startup() gets.
        when(bot.getJDA()).thenReturn(null);
        dm = mock(PrivateChannel.class);
        @SuppressWarnings("unchecked")
        CacheRestAction<PrivateChannel> open = mock(CacheRestAction.class);
        when(jda.openPrivateChannelById(OWNER)).thenReturn(open);
        when(open.flatMap(any())).thenAnswer(inv ->
        {
            Function<PrivateChannel, ?> then = inv.getArgument(0);
            then.apply(dm);
            return mock(RestAction.class);
        });
        when(dm.sendMessage(any(MessageCreateData.class))).thenAnswer(inv ->
        {
            dms.add(inv.getArgument(0));
            return mock(MessageCreateAction.class);
        });

        botLogger = (Logger) LoggerFactory.getLogger("com.jagrosh.jmusicbot");
        logs = new ListAppender<>();
        logs.start();
        previousLevel = botLogger.getLevel();
        botLogger.setLevel(Level.DEBUG);
        botLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() throws Exception
    {
        botLogger.detachAppender(logs);
        botLogger.setLevel(previousLevel);
        for(ILoggingEvent event : logs.list)
            assertFalse(event.getFormattedMessage().contains(COOKIE), "the cookie reached the log: " + event.getFormattedMessage());
        httpManager.close();
        server.shutdown();
    }

    // ---- helpers ----

    private SpotifyLogin useLogin()
    {
        SpotifyLogin login = new SpotifyLogin(cookieFile, values, base, now::get);
        when(spotify.login()).thenReturn(login);
        return login;
    }

    /** A listener that runs its background work on the calling thread. */
    private SpotifyLoginListener listener()
    {
        return new SpotifyLoginListener(bot, Runnable::run);
    }

    private List<String> warnings()
    {
        return logs.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private void writeCookie(String content) throws Exception
    {
        Files.writeString(cookieFile, content, StandardCharsets.UTF_8);
    }

    private static String text(String name)
    {
        try(InputStream in = SpotifyLoginFlowTest.class.getResourceAsStream("/spotify/" + name))
        {
            assertNotNull(in, "missing fixture: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        catch(Exception e)
        {
            throw new IllegalStateException(e);
        }
    }

    private static MockResponse json(String fixture)
    {
        return new MockResponse().setBody(text(fixture)).setHeader("Content-Type", "application/json");
    }

    private static User user(long id)
    {
        User user = mock(User.class);
        when(user.getIdLong()).thenReturn(id);
        when(user.getId()).thenReturn(Long.toString(id));
        return user;
    }

    /** The reply action handed out by the last {@link #button} event. */
    private ReplyCallbackAction buttonReply;

    private ButtonInteractionEvent button(String id, long userId)
    {
        ButtonInteractionEvent event = mock(ButtonInteractionEvent.class);
        when(event.getComponentId()).thenReturn(id);
        User user = user(userId);
        when(event.getUser()).thenReturn(user);
        buttonReply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(event.reply(anyString())).thenReturn(buttonReply);
        when(event.replyModal(any(Modal.class))).thenReturn(mock(ModalCallbackAction.class));
        return event;
    }

    /** A submitted login form, recording what the deferred reply was edited to. */
    private static final class Submission
    {
        final ModalInteractionEvent event = mock(ModalInteractionEvent.class);
        final InteractionHook hook = mock(InteractionHook.class);
        final ReplyCallbackAction deferred = mock(ReplyCallbackAction.class, RETURNS_SELF);
        final ReplyCallbackAction replied = mock(ReplyCallbackAction.class, RETURNS_SELF);
        final List<String> replies = Collections.synchronizedList(new ArrayList<>());

        Submission(String modalId, long userId, String value)
        {
            when(event.getModalId()).thenReturn(modalId);
            User user = user(userId);
            when(event.getUser()).thenReturn(user);
            ModalMapping mapping = mock(ModalMapping.class);
            when(mapping.getAsString()).thenReturn(value);
            when(mapping.getCustomId()).thenReturn("spotify_cookie");
            when(event.getValue("spotify_cookie")).thenReturn(mapping);
            when(event.getValues()).thenReturn(List.of(mapping));
            when(event.deferReply(anyBoolean())).thenReturn(deferred);
            when(event.deferReply()).thenReturn(deferred);
            when(event.getHook()).thenReturn(hook);
            when(event.reply(anyString())).thenAnswer(inv ->
            {
                replies.add(inv.getArgument(0));
                return replied;
            });
            when(hook.editOriginal(anyString())).thenAnswer(inv ->
            {
                replies.add(inv.getArgument(0));
                return mock(WebhookMessageEditAction.class);
            });
        }
    }

    private Submission submit(long userId, String value)
    {
        Submission submission = new Submission("spotify_login_modal", userId, value);
        listener().onModalInteraction(submission.event);
        return submission;
    }

    private static String notAccepted(String reason)
    {
        return "Spotify didn't accept that cookie (" + reason + "). Nothing was saved.";
    }

    private void assertOneLoginDm()
    {
        assertEquals(1, dms.size(), "expected exactly one login DM");
        MessageCreateData message = dms.get(0);
        assertEquals(SpotifyLoginListener.DM_TEXT, message.getContent());
        Button button = message.getComponents().get(0).asActionRow().getButtons().get(0);
        assertEquals("spotify_login", button.getCustomId());
        assertEquals("Log in to Spotify", button.getLabel());
    }

    // ---- startup DM ----

    @Test
    @DisplayName("the DM text is the one the plan pins")
    void dmText()
    {
        assertEquals("Spotify login is on but the bot isn't logged in. Use a spare Spotify account, not your main one.\n"
                + "1) Log into open.spotify.com in a browser.\n"
                + "2) Copy the sp_dc cookie: https://arif-banai.github.io/MusicBot/features/spotify/#logging-in\n"
                + "3) Press Log in to Spotify below.", SpotifyLoginListener.DM_TEXT);
    }

    @Test
    @DisplayName("startup with login on and no cookie DMs the owner once, with the button")
    void startupNoCookieDms()
    {
        useLogin();
        SpotifyLoginListener listener = listener();

        listener.startup(jda);
        listener.startup(jda);

        assertOneLoginDm();
        assertTrue(tokenRequests.isEmpty());
    }

    @Test
    @DisplayName("startup with a blank cookie file DMs the owner")
    void startupBlankFileDms() throws Exception
    {
        writeCookie("  \n");
        useLogin();

        listener().startup(jda);

        assertOneLoginDm();
    }

    @Test
    @DisplayName("startup with a working cookie checks it and sends no DM")
    void startupOkNoDm() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = useLogin();

        listener().startup(jda);

        assertEquals(1, tokenRequests.size(), "the cookie is checked at startup");
        assertEquals(State.OK, login.state());
        assertTrue(dms.isEmpty());
    }

    @Test
    @DisplayName("startup with a rejected cookie DMs exactly once")
    void startupRejectedDmsOnce() throws Exception
    {
        writeCookie(COOKIE);
        tokenHandler = request -> new MockResponse().setResponseCode(401);
        SpotifyLogin login = useLogin();

        listener().startup(jda);

        assertEquals(State.COOKIE_REJECTED, login.state());
        assertOneLoginDm();
    }

    @Test
    @DisplayName("startup when Spotify can't be reached sends no DM")
    void startupNetworkFailureNoDm() throws Exception
    {
        writeCookie(COOKIE);
        tokenHandler = request -> new MockResponse().setResponseCode(500);
        SpotifyLogin login = useLogin();

        listener().startup(jda);

        assertEquals(State.OK, login.state());
        assertTrue(dms.isEmpty());
    }

    @Test
    @DisplayName("an outdated secret at startup logs the values line and sends no DM")
    void startupSecretOutdatedLogsNoDm() throws Exception
    {
        writeCookie(COOKIE);
        tokenHandler = request -> json("token-response-totp-expired.json");
        SpotifyLogin login = useLogin();

        listener().startup(jda);

        assertEquals(State.SECRET_OUTDATED, login.state());
        assertTrue(dms.isEmpty());
        assertEquals(List.of(SECRET_OUTDATED_LOG), warnings());
    }

    @Test
    @DisplayName("login off: no DM and no state listener effects")
    void loginOffNoDm()
    {
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(spotify.login()).thenReturn(SpotifyLogin.disabled());

        listener().startup(jda);

        assertTrue(dms.isEmpty());
        verifyNoInteractions(jda);
    }

    @Test
    @DisplayName("Spotify off: no DM")
    void spotifyOffNoDm()
    {
        when(config.isSpotifyEnabled()).thenReturn(false);
        when(bot.getSpotify()).thenReturn(null);

        listener().startup(jda);

        assertTrue(dms.isEmpty());
        verifyNoInteractions(jda);
    }

    @Test
    @DisplayName("a cookie rejected while running DMs once, not on every request")
    void rejectedWhileRunningDmsOnce() throws Exception
    {
        writeCookie(COOKIE);
        SpotifyLogin login = useLogin();
        listener().startup(jda);
        assertTrue(dms.isEmpty());

        tokenHandler = request -> new MockResponse().setResponseCode(401);
        now.set(EXPIRY);
        try(HttpInterface http = httpManager.getInterface())
        {
            for(int i = 0; i < 3; i++)
            {
                assertTrue(login.accessToken(http).isEmpty());
                now.addAndGet(60_000);
            }
        }

        assertEquals(State.COOKIE_REJECTED, login.state());
        assertOneLoginDm();
    }

    @Test
    @DisplayName("after logging in again, a later rejection DMs again")
    void rejectedAgainAfterLoginDmsAgain() throws Exception
    {
        writeCookie(COOKIE);
        tokenHandler = request -> new MockResponse().setResponseCode(401);
        SpotifyLogin login = useLogin();
        listener().startup(jda);
        assertEquals(1, dms.size());

        tokenHandler = request -> json("token-response.json");
        submit(OWNER, "NEWCOOKIE456");
        assertEquals(State.OK, login.state());

        tokenHandler = request -> new MockResponse().setResponseCode(401);
        now.set(EXPIRY);
        try(HttpInterface http = httpManager.getInterface())
        {
            login.accessToken(http);
        }

        assertEquals(2, dms.size());
    }

    @Test
    @DisplayName("a hand-made cookie rejected after the no-cookie DM gets its own DM")
    void rejectedAfterNoCookieDmsAgain() throws Exception
    {
        SpotifyLogin login = useLogin();
        listener().startup(jda);
        assertEquals(1, dms.size());

        writeCookie(COOKIE);
        tokenHandler = request -> new MockResponse().setResponseCode(401);
        try(HttpInterface http = httpManager.getInterface())
        {
            login.accessToken(http);
            login.accessToken(http);
        }

        assertEquals(State.COOKIE_REJECTED, login.state());
        assertEquals(2, dms.size());
    }

    @Test
    @DisplayName("the DM goes through the JDA startup() was given, even before Bot has one")
    void dmUsesStartupJda()
    {
        useLogin();

        listener().startup(jda);

        assertOneLoginDm();
        verify(bot, never()).getJDA();
    }

    @Test
    @DisplayName("with no JDA at all the DM is skipped with a warning, not an error")
    void noJdaWarns()
    {
        useLogin();

        listener().startup(null);

        assertTrue(dms.isEmpty());
        assertEquals(1, warnings().size(), warnings().toString());
        assertTrue(warnings().get(0).startsWith("Could not DM the bot owner about the Spotify login"), warnings().get(0));
    }

    // ---- button ----

    @Test
    @DisplayName("the button pressed by someone else is refused and opens no form")
    void buttonByStrangerRefused()
    {
        useLogin();
        ButtonInteractionEvent event = button("spotify_login", STRANGER);

        listener().onButtonInteraction(event);

        verify(event).reply(SpotifyLoginListener.NOT_OWNER);
        verify(buttonReply).setEphemeral(true);
        verify(event, never()).replyModal(any(Modal.class));
    }

    @Test
    @DisplayName("the button pressed by the owner opens the form")
    void buttonByOwnerOpensForm()
    {
        useLogin();
        ButtonInteractionEvent event = button("spotify_login", OWNER);

        listener().onButtonInteraction(event);

        ArgumentCaptor<Modal> modal = ArgumentCaptor.forClass(Modal.class);
        verify(event).replyModal(modal.capture());
        assertEquals("spotify_login_modal", modal.getValue().getId());
        verify(event, never()).reply(anyString());
    }

    @Test
    @DisplayName("the button with login off opens no form")
    void buttonLoginOff()
    {
        when(spotify.login()).thenReturn(SpotifyLogin.disabled());
        ButtonInteractionEvent event = button("spotify_login", OWNER);

        listener().onButtonInteraction(event);

        verify(event).reply(SpotifyLoginListener.LOGIN_OFF);
        verify(buttonReply).setEphemeral(true);
        verify(event, never()).replyModal(any(Modal.class));
    }

    @Test
    @DisplayName("other buttons are ignored")
    void otherButtonsIgnored()
    {
        useLogin();
        ButtonInteractionEvent event = button("spotify_pick_1_2", OWNER);

        listener().onButtonInteraction(event);

        verify(event, never()).reply(anyString());
        verify(event, never()).replyModal(any(Modal.class));
    }

    @Test
    @DisplayName("the form has one required short sp_dc box")
    void formShape()
    {
        Modal modal = SpotifyLoginListener.loginForm();

        assertEquals("spotify_login_modal", modal.getId());
        String data = modal.toData().toString();
        assertTrue(data.contains("\"custom_id\":\"spotify_cookie\""), data);
        assertTrue(data.contains("\"required\":true"), data);
        assertTrue(data.contains("sp_dc cookie"), data);
        assertTrue(data.contains("\"max_length\":"), data);
    }

    // ---- form submission ----

    @Test
    @DisplayName("a good cookie is saved and the owner is told it worked")
    void goodCookieSaved() throws Exception
    {
        SpotifyLogin login = useLogin();

        Submission submission = submit(OWNER, COOKIE);

        verify(submission.event).deferReply(true);
        assertEquals(List.of("Logged in. Private Spotify playlists and Liked Songs now work."), submission.replies);
        assertEquals(COOKIE, Files.readString(cookieFile));
        assertEquals(State.OK, login.state());
        assertTrue(dms.isEmpty());
    }

    @Test
    @DisplayName("a rejected cookie saves nothing and says why")
    void badCookieNotSaved()
    {
        useLogin();
        tokenHandler = request -> new MockResponse().setResponseCode(401);

        Submission submission = submit(OWNER, COOKIE);

        assertEquals(List.of(notAccepted("the cookie was rejected")), submission.replies);
        assertFalse(Files.exists(cookieFile));
    }

    @Test
    @DisplayName("an outdated secret saves nothing, says so and logs the values line")
    void outdatedSecretNotSaved()
    {
        useLogin();
        tokenHandler = request -> json("token-response-totp-expired.json");

        Submission submission = submit(OWNER, COOKIE);

        assertEquals(List.of(notAccepted("Spotify's login values are out of date")), submission.replies);
        assertFalse(Files.exists(cookieFile));
        assertEquals(List.of(SECRET_OUTDATED_LOG), warnings());
    }

    @Test
    @DisplayName("Spotify unreachable saves nothing and says so")
    void unreachableNotSaved()
    {
        useLogin();
        tokenHandler = request -> new MockResponse().setResponseCode(500);

        Submission submission = submit(OWNER, COOKIE);

        assertEquals(List.of(notAccepted("couldn't reach Spotify")), submission.replies);
        assertFalse(Files.exists(cookieFile));
    }

    @Test
    @DisplayName("a cookie that works but can't be written says the file couldn't be saved")
    void unwritableFile() throws Exception
    {
        cookieFile = dir.resolve("missing-folder").resolve("spotifycookie.txt");
        useLogin();

        Submission submission = submit(OWNER, COOKIE);

        assertEquals(List.of(notAccepted("couldn't save the file")), submission.replies);
    }

    @Test
    @DisplayName("Spotify rate-limiting saves nothing and says so")
    void rateLimitedNotSaved()
    {
        useLogin();
        tokenHandler = request -> new MockResponse().setResponseCode(429);

        Submission submission = submit(OWNER, COOKIE);

        assertEquals(List.of(notAccepted("Spotify is rate-limiting the bot, try again in a minute")), submission.replies);
        assertFalse(Files.exists(cookieFile));
    }

    @Test
    @DisplayName("an answer Spotify's login can't read saves nothing and says so")
    void unexpectedAnswerNotSaved()
    {
        useLogin();
        tokenHandler = request -> new MockResponse().setBody("not json");

        Submission submission = submit(OWNER, COOKIE);

        assertEquals(List.of(notAccepted("Spotify gave an unexpected answer")), submission.replies);
        assertFalse(Files.exists(cookieFile));
    }

    @Test
    @DisplayName("a form submitted while the bot shuts down gets a fixed answer, not silence")
    void submittedWhileShuttingDown()
    {
        useLogin();
        SpotifyLoginListener listener = new SpotifyLoginListener(bot);
        listener.shutdown();
        Submission submission = new Submission("spotify_login_modal", OWNER, COOKIE);

        listener.onModalInteraction(submission.event);

        verify(submission.event).deferReply(true);
        assertEquals(List.of("The bot is shutting down, try again later."), submission.replies);
        assertTrue(tokenRequests.isEmpty());
        assertFalse(Files.exists(cookieFile));
    }

    @Test
    @DisplayName("the submitted value is never echoed, whatever the outcome")
    void valueNeverEchoed()
    {
        useLogin();
        List<Function<RecordedRequest, MockResponse>> outcomes = List.of(
                request -> json("token-response.json"),
                request -> new MockResponse().setResponseCode(401),
                request -> json("token-response-totp-expired.json"),
                request -> new MockResponse().setResponseCode(500),
                request -> new MockResponse().setResponseCode(429),
                request -> new MockResponse().setBody("not json"));
        List<String> replies = new ArrayList<>();
        for(Function<RecordedRequest, MockResponse> outcome : outcomes)
        {
            tokenHandler = outcome;
            replies.addAll(submit(OWNER, "sp_dc=" + COOKIE).replies);
            replies.addAll(submit(OWNER, "bad;" + COOKIE).replies);
        }

        assertEquals(outcomes.size() * 2, replies.size());
        for(String reply : replies)
            assertFalse(reply.contains(COOKIE), reply);
    }

    @Test
    @DisplayName("a form submitted by someone else is refused and nothing is tried")
    void formByStrangerRefused()
    {
        useLogin();

        Submission submission = submit(STRANGER, COOKIE);

        assertEquals(List.of(SpotifyLoginListener.NOT_OWNER), submission.replies);
        verify(submission.replied).setEphemeral(true);
        verify(submission.event, never()).deferReply(anyBoolean());
        assertTrue(tokenRequests.isEmpty());
        assertFalse(Files.exists(cookieFile));
    }

    @Test
    @DisplayName("a form submitted with login off is refused")
    void formLoginOff()
    {
        when(spotify.login()).thenReturn(SpotifyLogin.disabled());

        Submission submission = submit(OWNER, COOKIE);

        assertEquals(List.of(SpotifyLoginListener.LOGIN_OFF), submission.replies);
        verify(submission.replied).setEphemeral(true);
        assertTrue(tokenRequests.isEmpty());
    }

    @Test
    @DisplayName("other forms are ignored")
    void otherFormsIgnored()
    {
        useLogin();
        Submission submission = new Submission("settings_modal_prefix_1", OWNER, COOKIE);

        listener().onModalInteraction(submission.event);

        assertTrue(submission.replies.isEmpty());
        verify(submission.event, never()).deferReply(anyBoolean());
    }

    // ---- /spotify login ----

    @Test
    @DisplayName("/spotify is admin-only by default and has one login subcommand")
    void slashCommandShape()
    {
        SpotifyLoginSlashCmd command = new SpotifyLoginSlashCmd(bot);

        SlashCommandData data = (SlashCommandData) command.buildCommandData();

        assertEquals("spotify", data.getName());
        assertEquals(DefaultMemberPermissions.DISABLED, data.getDefaultPermissions());
        assertEquals(1, data.getSubcommands().size());
        assertEquals("login", data.getSubcommands().get(0).getName());
    }

    @Test
    @DisplayName("/spotify login by the owner opens the form")
    void slashLoginOpensForm()
    {
        useLogin();
        SlashCommand login = new SpotifyLoginSlashCmd(bot).getChildren()[0];
        SlashCommandEvent event = mock(SlashCommandEvent.class);
        User owner = user(OWNER);
        when(event.getUser()).thenReturn(owner);
        CommandClient client = mock(CommandClient.class);
        when(client.getOwnerId()).thenReturn(Long.toString(OWNER));
        when(event.getClient()).thenReturn(client);
        when(event.replyModal(any(Modal.class))).thenReturn(mock(ModalCallbackAction.class));

        ((SpotifyLoginSlashCmd.Login) login).doOwnerCommand(event);

        ArgumentCaptor<Modal> modal = ArgumentCaptor.forClass(Modal.class);
        verify(event).replyModal(modal.capture());
        assertEquals("spotify_login_modal", modal.getValue().getId());
    }

    /** Exposes the owner check {@code OwnerSlashCommand.execute} runs before the subcommand. */
    private static final class ExposedLogin extends SpotifyLoginSlashCmd.Login
    {
        ExposedLogin(Bot bot)
        {
            super(bot);
        }

        void invoke(SlashCommandEvent event)
        {
            execute(event);
        }
    }

    @Test
    @DisplayName("/spotify login by someone else is refused by the owner check and opens no form")
    void slashLoginByStrangerRefused()
    {
        useLogin();
        SlashCommandEvent event = mock(SlashCommandEvent.class);
        User stranger = user(STRANGER);
        when(event.getUser()).thenReturn(stranger);
        CommandClient client = mock(CommandClient.class);
        when(client.getOwnerId()).thenReturn(Long.toString(OWNER));
        when(client.getError()).thenReturn("x");
        when(event.getClient()).thenReturn(client);
        ReplyCallbackAction reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(event.reply(anyString())).thenReturn(reply);

        new ExposedLogin(bot).invoke(event);

        verify(event).reply("x Only the bot owner can use this command!");
        verify(reply).setEphemeral(true);
        verify(event, never()).replyModal(any(Modal.class));
    }

    @Test
    @DisplayName("/spotify login is registered only when Spotify and login are both on")
    void slashCommandRegistration()
    {
        assertTrue(CommandFactory.hasSpotifyLoginCommand(config));
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        assertFalse(CommandFactory.hasSpotifyLoginCommand(config));
        when(config.isSpotifyLoginEnabled()).thenReturn(true);
        when(config.isSpotifyEnabled()).thenReturn(false);
        assertFalse(CommandFactory.hasSpotifyLoginCommand(config));
    }

    // ---- /debug ----

    @Test
    @DisplayName("/debug's Spotify line for each state, never the cookie")
    void debugLine() throws Exception
    {
        when(config.isSpotifyEnabled()).thenReturn(false);
        assertEquals("disabled", DebugCmd.formatSpotifyStatus(config, null, cookieFile));

        when(config.isSpotifyEnabled()).thenReturn(true);
        when(config.isSpotifyLoginEnabled()).thenReturn(false);
        when(spotify.login()).thenReturn(SpotifyLogin.disabled());
        assertEquals("enabled (login off)", DebugCmd.formatSpotifyStatus(config, spotify, cookieFile));

        when(config.isSpotifyLoginEnabled()).thenReturn(true);
        useLogin();
        assertEquals("enabled (login: NO_COOKIE, cookie file absent)",
                DebugCmd.formatSpotifyStatus(config, spotify, cookieFile));

        writeCookie(COOKIE);
        SpotifyLogin login = useLogin();
        assertEquals("enabled (login: OK, cookie file present)",
                DebugCmd.formatSpotifyStatus(config, spotify, cookieFile));

        tokenHandler = request -> new MockResponse().setResponseCode(401);
        try(HttpInterface http = httpManager.getInterface())
        {
            login.accessToken(http);
        }
        String rejected = DebugCmd.formatSpotifyStatus(config, spotify, cookieFile);
        assertEquals("enabled (login: COOKIE_REJECTED, cookie file present)", rejected);
        assertFalse(rejected.contains(COOKIE));
    }
}
