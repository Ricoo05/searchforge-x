package dev.searchforge.distributed;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.util.Map;
import java.util.concurrent.*;

/** Local-development HTTP boundary. Fixed connection workers and bounded backlog. */
public final class JsonServer implements AutoCloseable {
  static {
    // These JDK 21 properties use seconds (verified against the bundled JDK source).
    // Avoid delayed ACK stalls between headers and the small JSON response body.
    System.setProperty("sun.net.httpserver.nodelay", "true");
    System.setProperty("sun.net.httpserver.maxReqTime", "10");
    System.setProperty("sun.net.httpserver.maxRspTime", "40");
    System.setProperty("sun.net.httpserver.maxReqHeaderSize", "8192");
    System.setProperty("sun.net.httpserver.maxConnections", "256");
  }

  @FunctionalInterface
  public interface Handler<T> {
    Object handle(T request) throws Exception;
  }

  private final HttpServer server;
  private final ThreadPoolExecutor workers =
      new ThreadPoolExecutor(
          8,
          8,
          0,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(64),
          new ThreadPoolExecutor.AbortPolicy());

  public JsonServer(String bind, int port) throws IOException {
    server = HttpServer.create(new InetSocketAddress(bind, port), 64);
    server.setExecutor(workers);
  }

  public <T> void post(String path, Class<T> type, Handler<T> handler) {
    postInternal(path, type, handler, null);
  }

  <T> void postInternal(String path, Class<T> type, Handler<T> handler, String key) {
    server.createContext(
        path,
        exchange -> {
          try (exchange) {
            if (!exchange.getRequestURI().getPath().equals(path)) {
              respond(exchange, 404, Map.of("error", "Unknown endpoint"));
              return;
            }
            if (!exchange.getRequestMethod().equals("POST")) {
              respond(exchange, 405, Map.of("error", "POST required"));
              return;
            }
            if (key != null
                && !key.equals(exchange.getRequestHeaders().getFirst("X-SearchForge-Key"))) {
              respond(exchange, 403, Map.of("error", "Forbidden"));
              return;
            }
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null
                || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
              respond(exchange, 415, Map.of("error", "application/json required"));
              return;
            }
            int limit = (key == null ? 4 : 8) * 1024 * 1024;
            byte[] body = exchange.getRequestBody().readNBytes(limit + 1);
            if (body.length > limit) {
              respond(exchange, 413, Map.of("error", "Request exceeds size limit"));
              return;
            }
            Object result;
            try {
              T request = Protocol.JSON.readValue(body, type);
              if (request == null) throw new IllegalArgumentException("Null request");
              result = handler.handle(request);
            } catch (com.fasterxml.jackson.core.JsonProcessingException
                | IllegalArgumentException ex) {
              respond(exchange, 400, Map.of("error", "Invalid request"));
              return;
            } catch (RejectedExecutionException ex) {
              respond(exchange, 503, Map.of("error", "Worker overloaded"));
              return;
            } catch (IllegalStateException ex) {
              respond(exchange, 409, Map.of("error", "Snapshot unavailable; retry query"));
              return;
            } catch (TimeoutException ex) {
              respond(exchange, 504, Map.of("error", "Deadline exceeded"));
              return;
            } catch (Exception ex) {
              System.err.println("request_error type=" + ex.getClass().getSimpleName());
              respond(exchange, 500, Map.of("error", "Request failed"));
              return;
            }
            // A caller can cancel an unused replica RPC. A failed socket write must
            // close the exchange, never attempt a second response on the same stream.
            respond(exchange, 200, result);
          }
        });
  }

  public int port() {
    return server.getAddress().getPort();
  }

  public void serveWeb() {
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            if (!exchange.getRequestMethod().equals("GET")) {
              respond(exchange, 405, Map.of("error", "GET required"));
              return;
            }
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/")) path = "/index.html";
            if (path.contains("..") || path.contains("\\") || !path.matches("/[A-Za-z0-9_./-]+")) {
              respond(exchange, 404, Map.of("error", "Unknown asset"));
              return;
            }
            try (var input = JsonServer.class.getResourceAsStream("/web" + path)) {
              if (input == null) {
                respond(
                    exchange,
                    404,
                    Map.of("error", "UI asset unavailable; build web then package Java"));
                return;
              }
              String type =
                  path.endsWith(".js")
                      ? "text/javascript"
                      : path.endsWith(".css")
                          ? "text/css"
                          : path.endsWith(".svg") ? "image/svg+xml" : "text/html";
              byte[] bytes = input.readAllBytes();
              exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
              exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
              exchange
                  .getResponseHeaders()
                  .set(
                      "Content-Security-Policy",
                      "default-src 'self'; style-src 'self'; script-src 'self'; connect-src 'self'; object-src 'none'; frame-ancestors 'none'");
              exchange.sendResponseHeaders(200, bytes.length);
              exchange.getResponseBody().write(bytes);
            }
          }
        });
  }

  public void start() {
    server.start();
  }

  private static void respond(HttpExchange exchange, int status, Object value) throws IOException {
    byte[] bytes;
    try {
      bytes = Protocol.JSON.writeValueAsBytes(value);
    } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
      status = 500;
      bytes = Protocol.JSON.writeValueAsBytes(Map.of("error", "Response serialization failed"));
    }
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  @Override
  public void close() {
    server.stop(0);
    workers.shutdownNow();
    try {
      if (!workers.awaitTermination(10, TimeUnit.SECONDS))
        throw new IllegalStateException("HTTP workers still running");
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }
}
