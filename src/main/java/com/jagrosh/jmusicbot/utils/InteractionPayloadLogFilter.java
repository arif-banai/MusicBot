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
import org.slf4j.Marker;

/**
 * Keeps interaction payloads out of the log. At TRACE, JDA logs every gateway event with its
 * full payload ({@code "{} -> {}"}, type then content), and at DEBUG it logs the payload of an
 * event for an unavailable guild. An {@code INTERACTION_CREATE} payload carries what people typed
 * into a popup form, including the Spotify {@code sp_dc} cookie the owner pastes into the login
 * form, so those lines are dropped whatever log level the bot runs at.
 *
 * <p>Only JDA's TRACE and DEBUG lines that name {@code INTERACTION_CREATE} as an argument are
 * dropped; everything else logs as before.
 *
 * @author Arif Banai (arif-banai)
 */
public final class InteractionPayloadLogFilter extends TurboFilter
{
    private static final String JDA_LOGGERS = "net.dv8tion.jda.";
    private static final String INTERACTION_CREATE = "INTERACTION_CREATE";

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
        if (params == null || logger == null || level == null || level.isGreaterOrEqual(Level.INFO)
                || !logger.getName().startsWith(JDA_LOGGERS))
            return FilterReply.NEUTRAL;
        for (Object param : params)
        {
            if (INTERACTION_CREATE.equals(param))
                return FilterReply.DENY;
        }
        return FilterReply.NEUTRAL;
    }
}
