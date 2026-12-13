package dev.agentbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.Property;

import java.util.ArrayDeque;

public final class LogBuffer {
	public record Entry(long seq, long timeMillis, String level, String logger, String thread, String message) {
		JsonObject toJson() {
			JsonObject o = new JsonObject();
			o.addProperty("seq", seq);
			o.addProperty("time", timeMillis);
			o.addProperty("level", level);
			o.addProperty("logger", logger);
			o.addProperty("thread", thread);
			o.addProperty("message", message);
			return o;
		}
	}

	private final int capacity;
	private final ArrayDeque<Entry> entries = new ArrayDeque<>();
	private long nextSeq = 1;

	public LogBuffer(int capacity) {
		this.capacity = capacity;
	}

	public synchronized long add(String level, String logger, String thread, String message) {
		Entry e = new Entry(nextSeq++, System.currentTimeMillis(), level, logger, thread, message);
		entries.addLast(e);
		while (entries.size() > capacity) entries.removeFirst();
		return e.seq;
	}

	public synchronized long lastSeq() {
		return nextSeq - 1;
	}

	public interface Filter {
		boolean test(Entry e);
	}

	public synchronized JsonObject query(long since, int limit, Filter filter) {
		JsonArray out = new JsonArray();
		ArrayDeque<Entry> matched = new ArrayDeque<>();
		for (Entry e : entries) {
			if (e.seq <= since || !filter.test(e)) continue;
			matched.addLast(e);
			if (since > 0 && matched.size() >= limit) break;
			if (since == 0 && matched.size() > limit) matched.removeFirst();
		}
		long last = since;
		for (Entry e : matched) {
			out.add(e.toJson());
			last = Math.max(last, e.seq);
		}
		JsonObject r = new JsonObject();
		r.add("entries", out);
		r.addProperty("next_since", Math.max(last, since == 0 ? lastSeq() : last));
		return r;
	}

	public static void installLog4j(LogBuffer buffer) {
		LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
		Configuration cfg = ctx.getConfiguration();
		AbstractAppender appender = new AbstractAppender("AgentBridge", null, null, true, Property.EMPTY_ARRAY) {
			@Override
			public void append(LogEvent event) {
				String msg = event.getMessage() == null ? "" : event.getMessage().getFormattedMessage();
				if (event.getThrown() != null) msg += "\n" + stackTrace(event.getThrown());
				buffer.add(event.getLevel().name(), event.getLoggerName(), event.getThreadName(), msg);
			}
		};
		appender.start();
		cfg.addAppender(appender);
		cfg.getRootLogger().addAppender(appender, Level.INFO, null);
		ctx.updateLoggers();
	}

	private static String stackTrace(Throwable t) {
		java.io.StringWriter sw = new java.io.StringWriter();
		t.printStackTrace(new java.io.PrintWriter(sw));
		String s = sw.toString();
		return s.length() > 8000 ? s.substring(0, 8000) + "\n..." : s;
	}
}
