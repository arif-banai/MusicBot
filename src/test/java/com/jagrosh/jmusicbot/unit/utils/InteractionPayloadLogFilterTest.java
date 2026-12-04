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
 * JDA logs every gateway event's payload at TRACE, including an INTERACTION_CREATE whose form
 * values hold the owner's pasted Spotify cookie. {@link InteractionPayloadLogFilter} drops
 * those lines, whatever log level the bot runs at. No real cookie is used.
 *
 * @author Arif Banai (arif-banai)
 */
@DisplayName("InteractionPayloadLogFilter Tests")
class InteractionPayloadLogFilterTest
{
    private static final String COOKIE = "SECRETCOOKIE123";
    private static final String WEBSOCKET_LOGGER = "net.dv8tion.jda.internal.requests.WebSocketClient";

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

    private List<String> messages()
    {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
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
    @DisplayName("other events, other loggers and warnings still log")
    void keepsEverythingElse()
    {
        InteractionPayloadLogFilter.install(context);
        Logger jda = context.getLogger(WEBSOCKET_LOGGER);

        jda.trace("{} -> {}", "MESSAGE_CREATE", "{}");
        jda.warn("{} went wrong", "INTERACTION_CREATE");
        context.getLogger("com.jagrosh.jmusicbot.Test").trace("{} seen", "INTERACTION_CREATE");

        assertEquals(List.of("MESSAGE_CREATE -> {}", "INTERACTION_CREATE went wrong", "INTERACTION_CREATE seen"), messages());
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
