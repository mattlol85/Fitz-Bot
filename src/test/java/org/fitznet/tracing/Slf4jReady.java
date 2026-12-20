package org.fitznet.tracing;

import org.slf4j.LoggerFactory;
import org.slf4j.helpers.SubstituteLoggerFactory;

/**
 * While another test thread is still initialising SLF4J, {@code MDC} hands out a temporary
 * adapter that is swapped for Logback's a moment later, so values put before the swap vanish.
 * Tests that assert on the MDC wait for initialisation to finish first. The bot itself never sees
 * this: SLF4J is ready long before the first Discord event or HTTP request arrives.
 */
final class Slf4jReady {

  private Slf4jReady() {}

  static void await() throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (LoggerFactory.getILoggerFactory() instanceof SubstituteLoggerFactory) {
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("SLF4J did not finish initialising");
      }
      Thread.sleep(10);
    }
  }
}
