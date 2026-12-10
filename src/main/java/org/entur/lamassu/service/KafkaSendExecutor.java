package org.entur.lamassu.service;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Bounded pool used to send the messages to KAFKA, so that the callers (threads fetching the GBFS
 * feeds) are never blocked by an unavailable broker.
 * <p>
 * When the pool and its queue are full, the task is rejected and never run by the caller thread:
 * KAFKA is a secondary export, losing messages while the broker is unavailable is preferable to
 * blocking the feed updates.
 */
@Component
public class KafkaSendExecutor {

  private final ThreadPoolExecutor executor;

  public KafkaSendExecutor(
    @Value("${fr.okina.lamassu.kafka.send.pool.size:2}") int poolSize,
    @Value("${fr.okina.lamassu.kafka.send.queue.size:1000}") int queueSize
  ) {
    executor =
      new ThreadPoolExecutor(
        poolSize,
        poolSize,
        60,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(queueSize),
        new KafkaSendThreadFactory(),
        new ThreadPoolExecutor.AbortPolicy()
      );
    executor.allowCoreThreadTimeOut(true);
  }

  /**
   * Runs the task asynchronously.
   *
   * @return false if the task was discarded because the pool is full
   */
  public boolean execute(Runnable task) {
    try {
      executor.execute(task);
      return true;
    } catch (RejectedExecutionException e) {
      return false;
    }
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
  }

  private static final class KafkaSendThreadFactory implements ThreadFactory {

    private final AtomicInteger counter = new AtomicInteger();

    @Override
    public Thread newThread(Runnable runnable) {
      Thread thread = new Thread(runnable, "kafka-send-" + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    }
  }
}
