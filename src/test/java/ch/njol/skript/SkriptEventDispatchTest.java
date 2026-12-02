package ch.njol.skript;

import ch.njol.skript.config.Config;
import ch.njol.skript.lang.SkriptEvent.ListeningBehavior;
import ch.njol.skript.lang.Trigger;
import ch.njol.skript.lang.TriggerItem;
import ch.njol.skript.lang.util.SimpleEvent;
import org.bukkit.Bukkit;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.Nullable;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SkriptEventDispatchTest {

	private final List<Trigger> registered = new ArrayList<>();

	@After
	public void unregisterTriggers() {
		for (Trigger trigger : registered) {
			SkriptEventHandler.unregisterBukkitEvents(trigger);
		}
	}

	@Test
	public void sharesOnlyInheritedHandlerListsAndRunsDuplicateTriggersOnce() {
		Trigger common = register(ProbeEvent.class, "common", EventPriority.NORMAL, ListeningBehavior.ANY);
		register(ProbeEvent.class, "second", EventPriority.NORMAL, ListeningBehavior.ANY);
		register(ProbeEvent.class, "third", EventPriority.NORMAL, ListeningBehavior.ANY);
		SkriptEventHandler.registerBukkitEvent(common, SharedEvent.class);
		register(SeparateEvent.class, "separate", EventPriority.NORMAL, ListeningBehavior.ANY);

		assertDispatch(new ProbeEvent(), "common", "second", "third");
		assertDispatch(new SharedEvent(), "common", "second", "third");
		assertDispatch(new SeparateEvent(), "separate");
		assertDispatch(new SharedEvent(), "common", "second", "third");
	}

	@Test
	public void unloadingChildKeepsParentListenerOnSharedHandlerList() {
		register(ProbeEvent.class, "parent", EventPriority.NORMAL, ListeningBehavior.ANY);
		Trigger child = register(SharedEvent.class, "child", EventPriority.NORMAL, ListeningBehavior.ANY);

		SharedEvent warm = new SharedEvent();
		Bukkit.getPluginManager().callEvent(warm);
		// The original multimap guarantees order within an event class, not across classes.
		assertEquals(List.of("child", "parent"), warm.calls.stream().sorted().toList());
		SkriptEventHandler.unregisterBukkitEvents(child);
		assertDispatch(new ProbeEvent(), "parent");
		assertDispatch(new SharedEvent(), "parent");
	}

	@Test
	public void warmedDispatchUsesCurrentDefaultPriority() throws IOException {
		EventPriority saved = SkriptConfig.defaultEventPriority.value();
		try {
			setDefaultPriority(EventPriority.NORMAL);
			register(ProbeEvent.class, "default", null, ListeningBehavior.ANY);
			register(ProbeEvent.class, "normal", EventPriority.NORMAL, ListeningBehavior.ANY);
			register(ProbeEvent.class, "high", EventPriority.HIGH, ListeningBehavior.ANY);
			register(ProbeEvent.class, "highest", EventPriority.HIGHEST, ListeningBehavior.ANY);
			assertDispatch(new ProbeEvent(), "default", "normal", "high", "highest");

			setDefaultPriority(EventPriority.HIGHEST);
			assertDispatch(new ProbeEvent(), "normal", "high", "default", "highest");
		} finally {
			setDefaultPriority(saved);
		}
	}

	@Test
	public void earlierTriggerCanChangeAnAddonPriorityDuringWarmDispatch() {
		var warm = new AtomicBoolean();
		var priority = new AtomicReference<>(EventPriority.NORMAL);
		register(ProbeEvent.class, "first", new EventFilter(EventPriority.NORMAL, ListeningBehavior.ANY) {
			@Override
			public boolean check(Event event) {
				if (warm.getAndSet(true)) priority.set(EventPriority.HIGH);
				return true;
			}
		});
		register(ProbeEvent.class, "moving", new EventFilter(EventPriority.NORMAL, ListeningBehavior.ANY) {
			@Override
			public EventPriority getEventPriority() {
				return priority.get();
			}
		});
		register(ProbeEvent.class, "normal", EventPriority.NORMAL, ListeningBehavior.ANY);
		register(ProbeEvent.class, "high", EventPriority.HIGH, ListeningBehavior.ANY);
		try {
			assertDispatch(new ProbeEvent(), "first", "moving", "normal", "high");
			assertDispatch(new ProbeEvent(), "first", "normal", "moving", "high");
		} finally {
			priority.set(EventPriority.NORMAL);
		}
	}

	@Test
	public void warmedDispatchChecksEachEventsCancellationState() {
		register(ProbeEvent.class, "uncancelled", EventPriority.NORMAL, ListeningBehavior.UNCANCELLED);
		register(ProbeEvent.class, "cancelled", EventPriority.NORMAL, ListeningBehavior.CANCELLED);
		register(ProbeEvent.class, "any", EventPriority.NORMAL, ListeningBehavior.ANY);
		assertDispatch(new ProbeEvent(), "uncancelled", "any");
		ProbeEvent cancelled = new ProbeEvent();
		cancelled.setCancelled(true);
		assertDispatch(cancelled, "cancelled", "any");
		assertDispatch(new ProbeEvent(), "uncancelled", "any");
	}

	@Test
	public void inFlightAsyncDispatchFinishesWhileFollowingDispatchUsesReplacement() throws Exception {
		CountDownLatch checking = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		Trigger old = register(ProbeEvent.class, "old", new EventFilter(EventPriority.NORMAL, ListeningBehavior.ANY) {
			@Override
			public boolean check(Event event) {
				checking.countDown();
				try {
					return resume.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
		});
		ProbeEvent inFlight = new ProbeEvent(true);
		try (var worker = Executors.newSingleThreadExecutor()) {
			var result = worker.submit(() -> Bukkit.getPluginManager().callEvent(inFlight));
			try {
				assertTrue("old event filter was never reached", checking.await(10, TimeUnit.SECONDS));
				SkriptEventHandler.unregisterBukkitEvents(old);
				register(ProbeEvent.class, "replacement", EventPriority.NORMAL, ListeningBehavior.ANY);
				assertDispatch(new ProbeEvent(), "replacement");
			} finally {
				resume.countDown();
			}
			result.get(10, TimeUnit.SECONDS);
		}
		assertEquals(List.of("old"), inFlight.calls);
		assertDispatch(new ProbeEvent(), "replacement");
	}

	@Test
	public void coldAsyncResolutionCannotPublishRemovedTriggerToFollowingDispatch() throws Exception {
		var resolving = new CompletableFuture<Thread>();
		var resume = new CompletableFuture<Void>();
		var onHash = new AtomicReference<Runnable>();
		Trigger old = new Trigger(null, "old", new EventFilter(EventPriority.NORMAL, ListeningBehavior.ANY),
				List.of(record("old"))) {
			@Override
			public int hashCode() {
				Runnable probe = onHash.getAndSet(null);
				if (probe != null) probe.run();
				return super.hashCode();
			}
		};
		register(ProbeEvent.class, old);
		register(ProbeEvent.class, "remaining", EventPriority.NORMAL, ListeningBehavior.ANY);
		// Pause the cold resolver when it deduplicates the old trigger, before it publishes the array.
		onHash.set(() -> {
			resolving.complete(Thread.currentThread());
			resume.join();
		});

		ProbeEvent cold = new ProbeEvent(true);
		try (var worker = Executors.newSingleThreadExecutor()) {
			var dispatch = worker.submit(() -> Bukkit.getPluginManager().callEvent(cold));
			var removal = new FutureTask<Void>(() -> SkriptEventHandler.unregisterBukkitEvents(old), null);
			try {
				Thread resolver = resolving.get(10, TimeUnit.SECONDS);
				Thread mutator = Thread.ofPlatform().start(removal);
				// A locked mutation waits on the resolver. A snapshot-based mutation may already have returned.
				var threads = ManagementFactory.getThreadMXBean();
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				while (!removal.isDone()) {
					var info = threads.getThreadInfo(mutator.threadId());
					if (info != null && info.getLockOwnerId() == resolver.threadId()) break;
					assertTrue("unregistration never reached the cold resolution", System.nanoTime() < deadline);
					Thread.sleep(1);
				}
			} finally {
				resume.complete(null);
			}
			removal.get(10, TimeUnit.SECONDS);
			dispatch.get(10, TimeUnit.SECONDS);
		}
		assertEquals(List.of("old", "remaining"), cold.calls);
		assertDispatch(new ProbeEvent(), "remaining");
	}

	private Trigger register(Class<? extends ProbeEvent> type, String name, @Nullable EventPriority priority,
			ListeningBehavior behavior) {
		return register(type, name, new EventFilter(priority, behavior));
	}

	private Trigger register(Class<? extends ProbeEvent> type, String name, EventFilter filter) {
		return register(type, new Trigger(null, name, filter, List.of(record(name))));
	}

	private Trigger register(Class<? extends ProbeEvent> type, Trigger trigger) {
		registered.add(trigger);
		SkriptEventHandler.registerBukkitEvent(trigger, type);
		return trigger;
	}

	private static TriggerItem record(String name) {
		return new TriggerItem() {
			@Override
			protected boolean run(Event event) {
				((ProbeEvent) event).calls.add(name);
				return true;
			}

			@Override
			public String toString(@Nullable Event event, boolean debug) {
				return name;
			}
		};
	}

	private static void assertDispatch(ProbeEvent event, String... expected) {
		Bukkit.getPluginManager().callEvent(event);
		assertEquals(List.of(expected), event.calls);
	}

	private static void setDefaultPriority(EventPriority priority) throws IOException {
		byte[] setting = ("plugin priority: " + priority.name() + "\n").getBytes(StandardCharsets.UTF_8);
		Config config = new Config(new ByteArrayInputStream(setting), "dispatch-test.sk", false, false, ":");
		SkriptConfig.defaultEventPriority.set(config, "");
	}

	private static class EventFilter extends SimpleEvent {
		EventFilter(@Nullable EventPriority priority, ListeningBehavior behavior) {
			eventPriority = priority;
			listeningBehavior = behavior;
		}

		@Override
		public boolean canExecuteAsynchronously() {
			return true;
		}
	}

	public static class ProbeEvent extends Event implements Cancellable {
		private static final HandlerList HANDLERS = new HandlerList();
		final List<String> calls = new ArrayList<>();
		private boolean cancelled;

		ProbeEvent() { }

		ProbeEvent(boolean async) {
			super(async);
		}

		public static HandlerList getHandlerList() {
			return HANDLERS;
		}

		@Override
		public HandlerList getHandlers() {
			return HANDLERS;
		}

		@Override
		public boolean isCancelled() {
			return cancelled;
		}

		@Override
		public void setCancelled(boolean cancelled) {
			this.cancelled = cancelled;
		}
	}

	public static final class SharedEvent extends ProbeEvent { }

	public static final class SeparateEvent extends ProbeEvent {
		private static final HandlerList HANDLERS = new HandlerList();

		public static HandlerList getHandlerList() {
			return HANDLERS;
		}

		@Override
		public HandlerList getHandlers() {
			return HANDLERS;
		}
	}

}
