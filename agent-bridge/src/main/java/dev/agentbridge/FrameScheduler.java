package dev.agentbridge;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class FrameScheduler {
	private static final ConcurrentLinkedQueue<Runnable> TASKS = new ConcurrentLinkedQueue<>();
	private static final List<Waiter> WAITERS = new ArrayList<>();
	private static final ConcurrentLinkedQueue<Waiter> NEW_WAITERS = new ConcurrentLinkedQueue<>();
	private static volatile long frame;
	private static int depth;

	private record Waiter(BooleanSupplier condition, long deadlineNanos, String what, CompletableFuture<Void> future) {}

	private FrameScheduler() {}

	public static long frame() {
		return frame;
	}

	public static void onFrame() {
		frame++;
		if (depth > 0) return;
		depth++;
		try {
			Runnable r;
			while ((r = TASKS.poll()) != null) {
				try {
					r.run();
				} catch (Throwable t) {
					AgentBridge.LOGGER.error("[agentbridge] task failed", t);
				}
			}
			Waiter w;
			while ((w = NEW_WAITERS.poll()) != null) WAITERS.add(w);
			long now = System.nanoTime();
			for (Iterator<Waiter> it = WAITERS.iterator(); it.hasNext(); ) {
				Waiter waiter = it.next();
				if (waiter.future.isDone()) {
					it.remove();
					continue;
				}
				boolean ok;
				try {
					ok = waiter.condition.getAsBoolean();
				} catch (Throwable t) {
					it.remove();
					waiter.future.completeExceptionally(t);
					continue;
				}
				if (ok) {
					it.remove();
					waiter.future.complete(null);
				} else if (now > waiter.deadlineNanos) {
					it.remove();
					waiter.future.completeExceptionally(new TimeoutException("timed out waiting for " + waiter.what));
				}
			}
		} finally {
			depth--;
		}
	}

	public static <T> CompletableFuture<T> call(Supplier<T> body) {
		CompletableFuture<T> f = new CompletableFuture<>();
		TASKS.add(() -> {
			try {
				f.complete(body.get());
			} catch (Throwable t) {
				f.completeExceptionally(t);
			}
		});
		return f;
	}

	public static <T> CompletableFuture<T> compose(Supplier<CompletableFuture<T>> body) {
		return call(body).thenCompose(x -> x);
	}

	public static CompletableFuture<Void> waitUntil(BooleanSupplier condition, long timeoutMs, String what) {
		CompletableFuture<Void> f = new CompletableFuture<>();
		NEW_WAITERS.add(new Waiter(condition, System.nanoTime() + timeoutMs * 1_000_000L, what, f));
		return f;
	}

	public static CompletableFuture<Void> waitFrames(int n) {
		long[] target = {-1};
		return waitUntil(() -> {
			if (target[0] < 0) target[0] = frame + n;
			return frame >= target[0];
		}, 60_000 + n * 1000L, n + " frames");
	}
}
