package zemberek.core;

import java.util.concurrent.TimeUnit;

/**
 * Lightweight elapsed-time utility backed by {@link System#nanoTime()}.
 */
public final class Stopwatch {

  private boolean running;
  private long elapsedNanos;
  private long startTick;

  private Stopwatch() {
  }

  public static Stopwatch createUnstarted() {
    return new Stopwatch();
  }

  public static Stopwatch createStarted() {
    return new Stopwatch().start();
  }

  public Stopwatch start() {
    if (running) {
      throw new IllegalStateException("This stopwatch is already running.");
    }
    running = true;
    startTick = System.nanoTime();
    return this;
  }

  public Stopwatch stop() {
    long tick = System.nanoTime();
    if (!running) {
      throw new IllegalStateException("This stopwatch is already stopped.");
    }
    running = false;
    elapsedNanos += tick - startTick;
    return this;
  }

  public Stopwatch reset() {
    elapsedNanos = 0;
    running = false;
    return this;
  }

  private long elapsedNanos() {
    return running ? System.nanoTime() - startTick + elapsedNanos : elapsedNanos;
  }

  public long elapsed(TimeUnit desiredUnit) {
    return desiredUnit.convert(elapsedNanos(), TimeUnit.NANOSECONDS);
  }

  @Override
  public String toString() {
    long nanos = elapsedNanos();
    if (nanos >= TimeUnit.SECONDS.toNanos(1)) {
      return String.format("%.3f s", nanos / 1e9);
    } else if (nanos >= TimeUnit.MILLISECONDS.toNanos(1)) {
      return String.format("%.3f ms", nanos / 1e6);
    } else if (nanos >= TimeUnit.MICROSECONDS.toNanos(1)) {
      return String.format("%.3f μs", nanos / 1e3);
    } else {
      return nanos + " ns";
    }
  }
}
