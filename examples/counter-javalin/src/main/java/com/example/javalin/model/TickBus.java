package com.example.javalin.model;

import java.time.LocalTime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import jakarta.inject.Singleton;

/**
 * App-owned push source (ADR 0014), here a scheduled executor of the app's own. In a real app it could be a message
 * queue listener. Listeners are called on its thread.
 */
@Singleton
public class TickBus implements AutoCloseable {

  private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
    Thread thread = new Thread(task, "tick-bus");
    thread.setDaemon(true);
    return thread;
  });
  private final Set<Consumer<String>> listeners = ConcurrentHashMap.newKeySet();

  public TickBus() {
    scheduler.scheduleAtFixedRate(this::tick, 1, 1, TimeUnit.SECONDS);
  }

  /** Returns the unsubscribe, so it can be an effect cleanup directly. */
  public Runnable subscribe(Consumer<String> listener) {
    listeners.add(listener);
    return () -> listeners.remove(listener);
  }

  public int listenerCount() {
    return listeners.size();
  }

  private void tick() {
    String now = LocalTime.now().withNano(0).toString();
    listeners.forEach(l -> l.accept(now));
  }

  @Override public void close() {
    scheduler.shutdownNow();
  }
}
