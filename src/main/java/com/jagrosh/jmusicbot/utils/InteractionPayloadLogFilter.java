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
package com.jagrosh.jmusicbot.utils;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.slf4j.Marker;

import java.util.regex.Pattern;

/**
 * Keeps interaction payloads out of the log. An {@code INTERACTION_CREATE} payload carries what
 * people typed into a popup form, including the Spotify {@code sp_dc} cookie the owner pastes
 * into the login form, so no JDA line that carries one is logged, whatever log level the bot
 * runs at. JDA prints such a payload in these lines:
 * <ul>
 *     <li>TRACE {@code "{} -> {}"}, every gateway event (type, then content);</li>
 *     <li>DEBUG, the payload of an event for an unavailable guild;</li>
 *     <li>WARN and ERROR {@code "... {} -> {}"} in {@code WebSocketClient}, when handling an
 *         event fails (type, then content, then the exception);</li>
 *     <li>ERROR {@code "Failed to parse json: {}"} in {@code WebSocketClient}, with the raw
 *         text as the only argument;</li>
 *     <li>WARN {@code "Attempted to cache event for a guild that is not locked. {}"} in
 *         {@code GuildSetupController}, with the whole event as the only argument.</li>
 * </ul>
 *
 * <p>A line from a {@code net.dv8tion.jda.*} logger is dropped when an argument is the event
 * type {@code INTERACTION_CREATE}, a {@link DataObject} whose {@code t} is
 * {@code INTERACTION_CREATE}, or text naming {@code INTERACTION_CREATE} as its {@code t}. A
 * dropped WARN or ERROR is replaced by one line from this class's own logger, at the same
 * level, giving only the level and the exception's class, so a failure is still visible.
 * Everything else logs as before.
 *
 * @author Arif Banai (arif-banai)
 */
public final class InteractionPayloadLogFilter extends TurboFilter
{
    private static final String JDA_LOGGERS = "net.dv8tion.jda.";
    private static final String INTERACTION_CREATE = "INTERACTION_CREATE";
    /** A raw gateway payload's {@code "t":"INTERACTION_CREATE"}, in text JDA could not parse. */
    private static final Pattern RAW_INTERACTION_TYPE = Pattern.compile("\"t\"\\s*:\\s*\"INTERACTION_CREATE\"");

    /**
     * Adds the filter to {@code context}, once.
     */
    public static void install(LoggerContext context)
    {
        synchronized (context)
        {
            for (TurboFilter filter : context.getTurboFilterList())
            {
                if (filter instanceof InteractionPayloadLogFilter)
                    return;
            }
            InteractionPayloadLogFilter filter = new InteractionPayloadLogFilter();
            filter.setName("interaction-payloads");
            filter.setContext(context);
            filter.start();
            context.addTurboFilter(filter);
        }
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t)
    {
        if (params == null || logger == null || level == null || !logger.getName().startsWith(JDA_LOGGERS))
            return FilterReply.NEUTRAL;
        if (!carriesInteractionPayload(params))
            return FilterReply.NEUTRAL;

        if (level.isGreaterOrEqual(Level.WARN))
            logReplacement(logger, level, throwableOf(params, t));
        return FilterReply.DENY;
    }

    private static boolean carriesInteractionPayload(Object[] params)
    {
        for (Object param : params)
        {
            if (INTERACTION_CREATE.equals(param))
                return true;
            if (param instanceof DataObject event && isInteraction(event))
                return true;
            if (param instanceof CharSequence text && text.toString().contains(INTERACTION_CREATE)
                    && RAW_INTERACTION_TYPE.matcher(text).find())
                return true;
        }
        return false;
    }

    private static boolean isInteraction(DataObject event)
    {
        try
        {
            return INTERACTION_CREATE.equals(event.getString("t", null));
        }
        catch (RuntimeException e)
        {
            return false; // "t" is not text: not a gateway event this filter knows
        }
    }

    /**
     * @return the line's exception: logback hands it to turbo filters as the last argument when
     *         the format has no placeholder left for it, and as {@code t} otherwise
     */
    private static Throwable throwableOf(Object[] params, Throwable t)
    {
        if (t != null)
            return t;
        if (params.length > 0 && params[params.length - 1] instanceof Throwable last)
            return last;
        return null;
    }

    /**
     * Logs the stand-in for a dropped WARN or ERROR line. Never the exception itself: its
     * message can quote the payload.
     */
    private static void logReplacement(Logger jdaLogger, Level level, Throwable error)
    {
        Logger own = jdaLogger.getLoggerContext().getLogger(InteractionPayloadLogFilter.class);
        String errorClass = error == null ? "none" : error.getClass().getName();
        String message = "JDA logged a {} line about an interaction event; it was hidden because it can hold what "
                + "someone typed into a form (exception: {})";
        if (level.isGreaterOrEqual(Level.ERROR))
            own.error(message, level, errorClass);
        else
            own.warn(message, level, errorClass);
    }
}
