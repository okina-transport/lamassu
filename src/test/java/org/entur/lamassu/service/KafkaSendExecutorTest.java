package org.entur.lamassu.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class KafkaSendExecutorTest {

  private final KafkaSendExecutor tested = new KafkaSendExecutor(1, 1);
  private final CountDownLatch release = new CountDownLatch(1);

  @AfterEach
  void tearDown() {
    release.countDown();
    tested.shutdown();
  }

  private void blockingSend() {
    try {
      release.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void execute_runsTaskInDedicatedThread() throws InterruptedException {
    AtomicReference<Thread> runningThread = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);

    assertTrue(
      tested.execute(() -> {
        runningThread.set(Thread.currentThread());
        done.countDown();
      })
    );

    assertTrue(done.await(5, TimeUnit.SECONDS));
    assertNotEquals(Thread.currentThread(), runningThread.get());
    assertTrue(runningThread.get().getName().startsWith("kafka-send-"));
  }

  @Test
  void execute_whenPoolIsFull_discardsTaskWithoutRunningItInCallerThread() {
    // the single thread is blocked (broker down) and the queue (size 1) is full
    assertTrue(tested.execute(this::blockingSend));
    assertTrue(tested.execute(this::blockingSend));

    AtomicReference<Thread> runningThread = new AtomicReference<>();
    long start = System.nanoTime();
    boolean accepted = tested.execute(() -> runningThread.set(Thread.currentThread()));
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

    assertFalse(accepted);
    assertTrue(runningThread.get() == null, "discarded task must not be run");
    assertTrue(elapsedMs < 1000, "caller must not be blocked");
  }
}
