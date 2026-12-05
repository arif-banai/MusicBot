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
package com.jagrosh.jmusicbot.unit.utils;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jagrosh.jmusicbot.JMusicBot;
import com.jagrosh.jmusicbot.utils.InteractionPayloadLogFilter;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JDA logs every gateway event's payload at TRACE, and a failing event's payload at WARN or
 * ERROR, including an INTERACTION_CREATE whose form values hold the owner's pasted Spotify
 * cookie. {@link InteractionPayloadLogFilter} drops those lines (replacing a WARN or ERROR with
 * one that names only the level and the exception's class), whatever log level the bot runs at.
 * No real cookie is used.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("InteractionPayloadLogFilter Tests")
class InteractionPayloadLogFilterTest
{
    private static final String COOKIE = "SECRETCOOKIE123";
    private static final String WEBSOCKET_LOGGER = "net.dv8tion.jda.internal.requests.WebSocketClient";
    private static final String GUILD_SETUP_LOGGER = "net.dv8tion.jda.internal.handle.GuildSetupController";
    private static final String FILTER_LOGGER = InteractionPayloadLogFilter.class.getName();
    private static final String JDA_VERSION = "6.7.0";

    private LoggerContext context;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp()
    {
        context = new LoggerContext();
        appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        Logger root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.setLevel(Level.ALL);
        root.addAppender(appender);
    }

    @AfterEach
    void tearDown()
    {
        context.stop();
    }

    private static DataObject interactionPayload()
    {
        return DataObject.fromJson("{\"type\":5,\"data\":{\"custom_id\":\"spotify_login_modal\",\"components\":"
                + "[{\"type\":18,\"component\":{\"type\":4,\"custom_id\":\"spotify_cookie\",\"value\":\"" + COOKIE + "\"}}]}}");
    }

    /** A whole gateway event, as {@code GuildSetupController} and the raw-text line see it. */
    private static DataObject gatewayEvent(String type)
    {
        return DataObject.empty().put("op", 0).put("t", type).put("s", 7).put("d", interactionPayload());
    }

    private List<String> messages()
    {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** Every logged line, as logger, level, message and any exception's message, for leak checks. */
    private String everythingLogged()
    {
        StringBuilder all = new StringBuilder();
        for (ILoggingEvent event : appender.list)
        {
            all.append(event.getLoggerName()).append(' ').append(event.getLevel()).append(' ')
                    .append(event.getFormattedMessage());
            if (event.getThrowableProxy() != null)
                all.append(' ').append(event.getThrowableProxy().getMessage());
            all.append('\n');
        }
        return all.toString();
    }

    /**
     * Logs the four WARN/ERROR lines JDA 6.7.0 can print a gateway payload in, for an event of
     * {@code type}, each the way JDA passes its arguments.
     */
    private void logJdaPayloadLines(String type)
    {
        Logger websocket = context.getLogger(WEBSOCKET_LOGGER);
        DataObject content = interactionPayload();
        // WebSocketClient.handleEvent: a ParsingException while handling an event.
        websocket.warn("Got an unexpected Json-parse error. Please redirect the following message to the devs:"
                        + "\n\tJDA {}\n\t{}\n\t{} -> {}", JDA_VERSION, "bad value " + COOKIE, type, content,
                new IllegalArgumentException("parse failed near " + COOKIE));
        // WebSocketClient.handleEvent: any other exception while handling an event.
        websocket.error("Got an unexpected error. Please redirect the following message to the devs:"
                        + "\n\tJDA {}\n\t{} -> {}", JDA_VERSION, type, content,
                new IllegalStateException("handler failed on " + COOKIE));
        // WebSocketClient.handleBinary: the raw text it could not parse, as the only argument.
        websocket.error("Failed to parse json: {}", gatewayEvent(type).toString() + "}");
        // GuildSetupController.cacheEvent: the whole event, then a bare exception.
        context.getLogger(GUILD_SETUP_LOGGER).warn("Attempted to cache event for a guild that is not locked. {}",
                gatewayEvent(type), new IllegalStateException());
    }

    @Test
    @DisplayName("JDA's INTERACTION_CREATE payload lines are dropped at TRACE and DEBUG")
    void dropsInteractionPayloads()
    {
        InteractionPayloadLogFilter.install(context);
        Logger jda = context.getLogger(WEBSOCKET_LOGGER);

        jda.trace("{} -> {}", "INTERACTION_CREATE", interactionPayload());
        jda.debug("Ignoring {} for unavailable guild with id {}. JSON: {}", "INTERACTION_CREATE", 1L, interactionPayload());

        assertEquals(List.of(), messages());
    }

    @Test
    @DisplayName("unparsable INTERACTION_CREATE text with whitespace around the colon is dropped")
    void dropsSpacedRawInteractionText()
    {
        InteractionPayloadLogFilter.install(context);

        context.getLogger(WEBSOCKET_LOGGER).error("Failed to parse json: {}",
                "{\"t\" :\n\t\"INTERACTION_CREATE\", \"d\": {\"value\": \"" + COOKIE + "\"");

        assertFalse(everythingLogged().contains(COOKIE), everythingLogged());
    }

    @Test
    @DisplayName("other events, other loggers and unrelated JDA warnings still log")
    void keepsEverythingElse()
    {
        InteractionPayloadLogFilter.install(context);
        Logger jda = context.getLogger(WEBSOCKET_LOGGER);

        jda.trace("{} -> {}", "MESSAGE_CREATE", "{}");
        jda.warn("{} went wrong", "MESSAGE_CREATE");
        jda.error("Failed to parse json: {}", "{\"t\":\"MESSAGE_CREATE\",\"d\":{}");
        context.getLogger("com.jagrosh.jmusicbot.Test").warn("{} seen", "INTERACTION_CREATE");

        assertEquals(List.of("MESSAGE_CREATE -> {}", "MESSAGE_CREATE went wrong",
                "Failed to parse json: {\"t\":\"MESSAGE_CREATE\",\"d\":{}", "INTERACTION_CREATE seen"), messages());
    }

    @Test
    @DisplayName("JDA's WARN and ERROR lines that print an INTERACTION_CREATE payload are replaced, keeping level and exception class only")
    void replacesWarnAndErrorPayloadLines()
    {
        InteractionPayloadLogFilter.install(context);

        logJdaPayloadLines("INTERACTION_CREATE");

        String logged = everythingLogged();
        assertFalse(logged.contains(COOKIE), logged);
        assertFalse(logged.contains("spotify_cookie"), logged);
        assertEquals(4, appender.list.size(), logged);
        for (ILoggingEvent event : appender.list)
        {
            assertEquals(FILTER_LOGGER, event.getLoggerName(), logged);
            assertNull(event.getThrowableProxy(), "the exception (and its message) is not attached");
        }
        assertEquals(List.of(Level.WARN, Level.ERROR, Level.ERROR, Level.WARN),
                appender.list.stream().map(ILoggingEvent::getLevel).toList());
        List<String> lines = messages();
        assertTrue(lines.get(0).contains("WARN") && lines.get(0).contains("java.lang.IllegalArgumentException"), lines.get(0));
        assertTrue(lines.get(1).contains("ERROR") && lines.get(1).contains("java.lang.IllegalStateException"), lines.get(1));
        assertTrue(lines.get(2).contains("ERROR") && lines.get(2).contains("exception: none"), lines.get(2));
        assertTrue(lines.get(3).contains("WARN") && lines.get(3).contains("java.lang.IllegalStateException"), lines.get(3));
    }

    @Test
    @DisplayName("the same four JDA lines for another event type log unchanged")
    void keepsWarnAndErrorLinesForOtherEvents()
    {
        InteractionPayloadLogFilter.install(context);

        logJdaPayloadLines("MESSAGE_CREATE");

        assertEquals(4, appender.list.size());
        for (ILoggingEvent event : appender.list)
            assertTrue(event.getLoggerName().startsWith("net.dv8tion.jda."), event.getLoggerName());
        assertTrue(messages().get(1).contains("MESSAGE_CREATE -> "), messages().get(1));
    }

    @Test
    @DisplayName("without the filter the four JDA WARN and ERROR lines would log the cookie")
    void withoutFilterWarnAndErrorLinesLeak()
    {
        logJdaPayloadLines("INTERACTION_CREATE");

        assertEquals(4, appender.list.size());
        for (String line : messages())
            assertTrue(line.contains(COOKIE), line);
    }

    @Test
    @DisplayName("without the filter the cookie would be logged (the risk this guards against)")
    void withoutFilterTheCookieLeaks()
    {
        context.getLogger(WEBSOCKET_LOGGER).trace("{} -> {}", "INTERACTION_CREATE", interactionPayload());

        assertEquals(1, messages().size());
        assertTrue(messages().get(0).contains(COOKIE));
    }

    @Test
    @DisplayName("installing twice adds one filter")
    void installIsIdempotent()
    {
        InteractionPayloadLogFilter.install(context);
        InteractionPayloadLogFilter.install(context);

        assertEquals(1, context.getTurboFilterList().stream()
                .filter(f -> f instanceof InteractionPayloadLogFilter).count());
    }

    @Test
    @DisplayName("the bot's log level setting installs the filter, so TRACE never shows a submitted cookie")
    void applyLogLevelInstallsFilter()
    {
        LoggerContext global = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger root = global.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level previous = root.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        Logger jda = global.getLogger(WEBSOCKET_LOGGER);
        jda.addAppender(captured);
        try
        {
            JMusicBot.applyLogLevel("all");
            assertEquals(Level.ALL, root.getLevel());

            // The logger JDA itself uses, the way WebSocketClient logs each dispatch.
            net.dv8tion.jda.internal.requests.WebSocketClient.LOG.trace("{} -> {}", "INTERACTION_CREATE", interactionPayload());
            net.dv8tion.jda.internal.requests.WebSocketClient.LOG.trace("{} -> {}", "MESSAGE_CREATE", "{}");

            List<String> logged = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertEquals(List.of("MESSAGE_CREATE -> {}"), logged);
        }
        finally
        {
            jda.detachAppender(captured);
            root.setLevel(previous);
        }
    }
}
