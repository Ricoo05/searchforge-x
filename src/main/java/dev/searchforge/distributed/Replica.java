package dev.searchforge.distributed;

import dev.searchforge.storage.GenerationStore.Change;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.*;

/** One pull loop per read-only worker. No elections or promotion. */
final class Replica implements AutoCloseable {
  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
  private volatile String status = "starting";

  Replica(URI primary, Supplier<Protocol.Position> position, Consumer<Change> apply) {
    executor.scheduleWithFixedDelay(
        () -> {
          try {
            for (int i = 0; i < 32 && !Thread.currentThread().isInterrupted(); i++) {
              var cursor = position.get();
              var request =
                  HttpRequest.newBuilder(primary.resolve("/changes"))
                      .timeout(Duration.ofSeconds(5))
                      .header("Content-Type", "application/json")
                      .POST(
                          HttpRequest.BodyPublishers.ofByteArray(
                              Protocol.JSON.writeValueAsBytes(cursor)))
                      .build();
              var response = client.send(request, ignored -> new Coordinator.LimitedBody());
              if (response.statusCode() == 409) {
                status = "bootstrap_required";
                return;
              }
              if (response.statusCode() != 200) throw new IOException("Primary unavailable");
              Change[] changes = Protocol.JSON.readValue(response.body(), Change[].class);
              if (changes.length == 0) {
                status = "caught_up";
                return;
              }
              Change change = changes[0];
              if (changes.length != 1
                  || change.generation() != cursor.generation() + 1
                  || !cursor.revision().equals(change.parent()))
                throw new IOException("Invalid predecessor");
              status = "catching_up";
              apply.accept(change);
            }
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
          } catch (IOException | RuntimeException ex) {
            status = "disconnected";
          }
        },
        0,
        200,
        TimeUnit.MILLISECONDS);
  }

  String status() {
    return status;
  }

  public void close() {
    executor.shutdownNow();
    client.shutdownNow();
  }
}
