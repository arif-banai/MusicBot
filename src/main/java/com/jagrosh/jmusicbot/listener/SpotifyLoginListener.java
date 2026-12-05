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
package com.jagrosh.jmusicbot.listener;

import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyAudioSourceManager;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyException;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyLogin.State;
import com.jagrosh.jmusicbot.audio.spotify.SpotifyService;
import com.jagrosh.jmusicbot.listener.interaction.ComponentIdParsers;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.callbacks.IModalCallback;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The owner's Spotify login, when {@code playback.spotify.login} is on:
 * <ul>
 *     <li>At startup ({@link #startup(JDA)}), checks the saved cookie and DMs the owner
 *         {@link #DM_TEXT} with a "Log in to Spotify" button if there is none or Spotify rejects
 *         it. While running, a cookie Spotify starts rejecting DMs the owner once more.</li>
 *     <li>The button ({@code spotify_login}) and {@code /spotify login} open a popup form
 *         ({@code spotify_login_modal}) with one box for the {@code sp_dc} cookie.</li>
 *     <li>Submitting the form tries the cookie with Spotify; only a working cookie is saved.</li>
 * </ul>
 *
 * <p>Only the bot owner can open or submit the form. The cookie is never logged, echoed back or
 * put in a reply: the replies are fixed text. Spotify is contacted off the JDA event thread, on
 * this listener's own worker thread ({@link #shutdown()} stops it). With Spotify or its login off
 * this does nothing: no DM, and a stale button or form gets a short "login is off" reply.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyLoginListener extends ListenerAdapter
{
    /** The login DM's text; sent with the "Log in to Spotify" button. */
    public static final String DM_TEXT = "Spotify login is on but the bot isn't logged in. "
            + "Use a spare Spotify account, not your main one.\n"
            + "1) Log into open.spotify.com in a browser.\n"
            + "2) Copy the sp_dc cookie: https://arif-banai.github.io/MusicBot/features/spotify/#logging-in\n"
            + "3) Press Log in to Spotify below.";
    public static final String BUTTON_LABEL = "Log in to Spotify";
    public static final String LOGGED_IN = "Logged in. Private Spotify playlists and Liked Songs now work.";
    public static final String NOT_OWNER = "Only the bot owner can log in to Spotify.";
    public static final String LOGIN_OFF = "Spotify login is off on this bot.";
    public static final String SHUTTING_DOWN = "The bot is shutting down, try again later.";

    static final String REASON_REJECTED = "the cookie was rejected";
    static final String REASON_OUTDATED = "Spotify's login values are out of date";
    static final String REASON_UNREACHABLE = "couldn't reach Spotify";
    static final String REASON_RATE_LIMITED = "Spotify is rate-limiting the bot, try again in a minute";
    static final String REASON_UNEXPECTED = "Spotify gave an unexpected answer";
    static final String REASON_NOT_SAVED = "couldn't save the file";
    static final String REASON_FAILED = "something went wrong";

    /** An {@code sp_dc} value is a few hundred characters at most. */
    static final int COOKIE_MAX_LENGTH = 1000;

    private static final Logger LOGGER = LoggerFactory.getLogger(SpotifyLoginListener.class);

    private final Bot bot;
    private final Executor worker;
    /** The worker, if this listener made it (and so stops it); {@code null} for one passed in. */
    @Nullable
    private final ExecutorService ownWorker;
    private final AtomicBoolean started = new AtomicBoolean();

    /** The JDA the bot became ready with; DMs go through it. */
    @Nullable
    private volatile JDA jda;

    /** Guards {@link #remindedAbout}. */
    private final Object reminderLock = new Object();

    /**
     * The state the owner was last DMed about ({@link State#NO_COOKIE} or
     * {@link State#COOKIE_REJECTED}), or {@code null} once the login has moved to another state
     * since. Keeps the DM to once per state entered.
     */
    @Nullable
    private State remindedAbout;

    /**
     * Contacts Spotify on its own daemon thread ({@code spotify-login}), started on first use.
     */
    public SpotifyLoginListener(Bot bot)
    {
        this(bot, Executors.newSingleThreadExecutor(task ->
        {
            Thread thread = new Thread(task, "spotify-login");
            thread.setDaemon(true);
            return thread;
        }));
    }

    private SpotifyLoginListener(Bot bot, ExecutorService ownWorker)
    {
        this.bot = bot;
        this.worker = ownWorker;
        this.ownWorker = ownWorker;
    }

    /**
     * @param worker runs the startup check and form submissions; tests pass one that runs inline.
     *        Not stopped by {@link #shutdown()}.
     */
    public SpotifyLoginListener(Bot bot, Executor worker)
    {
        this.bot = bot;
        this.worker = worker;
        this.ownWorker = null;
    }

    /**
     * Stops the worker thread this listener made; a form submitted afterwards is answered with
     * {@link #SHUTTING_DOWN}.
     */
    public void shutdown()
    {
        if (ownWorker != null)
            ownWorker.shutdownNow();
    }

    // ---- startup and state changes ----

    /**
     * Called once the bot is connected: watches the login for state changes, then (on the worker)
     * checks the saved cookie with Spotify and DMs the owner if there is no cookie or Spotify
     * rejects it. Does nothing after the first call, or with Spotify or its login off.
     *
     * @param jda the ready event's JDA, used for the DMs ({@link Bot#getJDA()} may not be set yet)
     */
    public void startup(@Nullable JDA jda)
    {
        SpotifyLogin login = activeLogin(bot);
        if (login == null || !started.compareAndSet(false, true))
            return;
        this.jda = jda;
        login.setStateListener(this::onStateChange);
        try
        {
            worker.execute(() -> checkAtStartup(login));
        }
        catch (RejectedExecutionException e)
        {
            LOGGER.debug("Skipped the Spotify login check: the bot is shutting down");
        }
    }

    private void checkAtStartup(SpotifyLogin login)
    {
        // A new login reports OK while a cookie file exists, before Spotify has seen it.
        HttpInterface http = null;
        try
        {
            http = openHttp();
            if (http != null)
                login.accessToken(http);
        }
        catch (RuntimeException e)
        {
            LOGGER.warn("Could not check the Spotify login at startup ({})", e.getClass().getSimpleName());
        }
        finally
        {
            closeQuietly(http);
        }

        // A transient failure leaves the state at OK: no DM for that.
        State state = login.state();
        if (state == State.NO_COOKIE || state == State.COOKIE_REJECTED)
            remindOwner(state);
    }

    private void onStateChange(State state)
    {
        if (state == State.COOKIE_REJECTED)
        {
            remindOwner(state);
            return;
        }
        // SECRET_OUTDATED needs new values, not a new cookie: SpotifyLogin logs that, no DM.
        synchronized (reminderLock)
        {
            remindedAbout = null;
        }
    }

    /**
     * DMs the owner the login message, unless they already had it for this state: the startup
     * check and the state listener can both see the same rejection.
     *
     * @param reason {@link State#NO_COOKIE} or {@link State#COOKIE_REJECTED}
     */
    private void remindOwner(State reason)
    {
        JDA jda = this.jda != null ? this.jda : bot.getJDA();
        if (jda == null)
        {
            LOGGER.warn("Could not DM the bot owner about the Spotify login (not connected to Discord)");
            return;
        }
        synchronized (reminderLock)
        {
            if (remindedAbout == reason)
                return;
            remindedAbout = reason;
        }
        jda.openPrivateChannelById(bot.getConfig().getOwnerId())
                .flatMap(channel -> channel.sendMessage(loginDm()))
                .queue(null, error -> LOGGER.warn("Could not DM the bot owner about the Spotify login ({})",
                        error.getClass().getSimpleName()));
    }

    /**
     * @return the login DM: {@link #DM_TEXT} with the "Log in to Spotify" button
     */
    public static MessageCreateData loginDm()
    {
        return new MessageCreateBuilder()
                .setContent(DM_TEXT)
                .addComponents(ActionRow.of(Button.primary(ComponentIdParsers.SPOTIFY_LOGIN_BUTTON, BUTTON_LABEL)))
                .build();
    }

    // ---- the popup form ----

    @Override
    public void onButtonInteraction(@NotNull ButtonInteractionEvent event)
    {
        if (!ComponentIdParsers.SPOTIFY_LOGIN_BUTTON.equals(event.getComponentId()))
            return;
        openForm(bot, event);
    }

    /**
     * Opens the login form for the owner; anyone else, or a press while login is off, gets a
     * short reply visible only to them. Shared with {@code /spotify login}.
     */
    public static <T extends IReplyCallback & IModalCallback> void openForm(Bot bot, T event)
    {
        if (!isOwner(bot, event))
        {
            event.reply(NOT_OWNER).setEphemeral(true).queue(null, error -> { });
            return;
        }
        if (activeLogin(bot) == null)
        {
            event.reply(LOGIN_OFF).setEphemeral(true).queue(null, error -> { });
            return;
        }
        event.replyModal(loginForm()).queue(null, error -> { });
    }

    /**
     * @return the login form: one required box for the {@code sp_dc} cookie
     */
    public static Modal loginForm()
    {
        TextInput cookie = TextInput.create(ComponentIdParsers.SPOTIFY_COOKIE_INPUT, TextInputStyle.SHORT)
                .setPlaceholder("Paste the sp_dc value")
                .setMinLength(1)
                .setMaxLength(COOKIE_MAX_LENGTH)
                .setRequired(true)
                .build();
        return Modal.create(ComponentIdParsers.SPOTIFY_LOGIN_MODAL, "Log in to Spotify")
                .addComponents(Label.of("sp_dc cookie", cookie))
                .build();
    }

    @Override
    public void onModalInteraction(@NotNull ModalInteractionEvent event)
    {
        if (!ComponentIdParsers.SPOTIFY_LOGIN_MODAL.equals(event.getModalId()))
            return;
        if (!isOwner(bot, event))
        {
            event.reply(NOT_OWNER).setEphemeral(true).queue(null, error -> { });
            return;
        }
        SpotifyLogin login = activeLogin(bot);
        if (login == null)
        {
            event.reply(LOGIN_OFF).setEphemeral(true).queue(null, error -> { });
            return;
        }
        ModalMapping mapping = event.getValue(ComponentIdParsers.SPOTIFY_COOKIE_INPUT);
        String cookie = mapping == null ? "" : mapping.getAsString();

        // The exchange can take a few seconds: acknowledge now, answer from the worker.
        event.deferReply(true).queue(null, error -> { });
        InteractionHook hook = event.getHook();
        try
        {
            worker.execute(() -> hook.editOriginal(tryCookie(login, cookie)).queue(null, error -> { }));
        }
        catch (RejectedExecutionException e)
        {
            hook.editOriginal(SHUTTING_DOWN).queue(null, error -> { });
        }
    }

    /**
     * Tries the cookie and words the result. Never includes the cookie or an exception's
     * message, which could quote it.
     */
    private String tryCookie(SpotifyLogin login, String cookie)
    {
        HttpInterface http = null;
        try
        {
            http = openHttp();
            if (http == null)
                return notAccepted(REASON_UNREACHABLE);
            State result = login.tryCookie(http, cookie);
            return switch (result)
            {
                case OK -> LOGGED_IN;
                case COOKIE_REJECTED -> notAccepted(REASON_REJECTED);
                case SECRET_OUTDATED -> notAccepted(REASON_OUTDATED);
                case OFF, NO_COOKIE -> LOGIN_OFF;
            };
        }
        catch (SpotifyException e)
        {
            return notAccepted(switch (e.kind())
            {
                case RATE_LIMITED -> REASON_RATE_LIMITED;
                case CHANGED -> REASON_UNEXPECTED;
                default -> REASON_UNREACHABLE;
            });
        }
        catch (IOException e)
        {
            LOGGER.warn("Could not save the Spotify login cookie ({})", e.getClass().getSimpleName());
            return notAccepted(REASON_NOT_SAVED);
        }
        catch (RuntimeException e)
        {
            LOGGER.warn("Could not try the Spotify login cookie ({})", e.getClass().getSimpleName());
            return notAccepted(REASON_FAILED);
        }
        finally
        {
            closeQuietly(http);
        }
    }

    private static String notAccepted(String reason)
    {
        return "Spotify didn't accept that cookie (" + reason + "). Nothing was saved.";
    }

    // ---- helpers ----

    private static boolean isOwner(Bot bot, IReplyCallback event)
    {
        return event.getUser().getIdLong() == bot.getConfig().getOwnerId();
    }

    /**
     * @return the login, or {@code null} if Spotify or its login is off
     */
    private static @Nullable SpotifyLogin activeLogin(Bot bot)
    {
        SpotifyService spotify = bot.getSpotify();
        if (spotify == null)
            return null;
        SpotifyLogin login = spotify.login();
        return login == null || login.state() == State.OFF ? null : login;
    }

    /**
     * @return an HTTP interface with the bot's proxy settings, or {@code null} if the Spotify
     *         source is not registered
     */
    private @Nullable HttpInterface openHttp()
    {
        SpotifyAudioSourceManager source = bot.getPlayerManager().source(SpotifyAudioSourceManager.class);
        return source == null ? null : source.getHttpInterface();
    }

    private static void closeQuietly(@Nullable HttpInterface http)
    {
        if (http == null)
            return;
        try
        {
            http.close();
        }
        catch (IOException ignored)
        {
            // Nothing to do; the interface is released either way.
        }
    }
}
