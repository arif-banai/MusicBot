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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.LoggerFactory;

/** Keeps the most recent log lines in memory so the dashboard can show them. */
public class LogBuffer extends AppenderBase<ILoggingEvent>
{
    public record Line(long seq, String text) {}

    private static final int CAPACITY = 500;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);

    private final Line[] ring = new Line[CAPACITY];
    private long next = 1;

    /** Attaches a new buffer to the root logger. */
    public static LogBuffer install()
    {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        LogBuffer buffer = new LogBuffer();
        buffer.setContext(root.getLoggerContext());
        buffer.setName("web-dashboard-log-buffer");
        buffer.start();
        root.addAppender(buffer);
        return buffer;
    }

    @Override
    protected synchronized void append(ILoggingEvent e)
    {
        // INFO and above, plus DEBUG; TRACE is too noisy for a browser view.
        if (e.getLevel().isGreaterOrEqual(Level.INFO) || e.getLevel() == Level.DEBUG)
        {
            String text = TIME.format(Instant.ofEpochMilli(e.getTimeStamp())) + " " + e.getLevel() + " "
                    + shortName(e.getLoggerName()) + " - " + e.getFormattedMessage();
            ring[(int) (next % CAPACITY)] = new Line(next, text);
            next++;
        }
    }

    private static String shortName(String name)
    {
        int i = name == null ? -1 : name.lastIndexOf('.');
        return i < 0 || name == null ? String.valueOf(name) : name.substring(i + 1);
    }

    /** Lines with a sequence number greater than {@code after}, oldest first. */
    public synchronized List<Line> since(long after)
    {
        List<Line> out = new ArrayList<>();
        long first = Math.max(after + 1, Math.max(1, next - CAPACITY + 1));
        for (long s = first; s < next; s++)
        {
            Line l = ring[(int) (s % CAPACITY)];
            if (l != null && l.seq() == s)
                out.add(l);
        }
        return out;
    }
}
