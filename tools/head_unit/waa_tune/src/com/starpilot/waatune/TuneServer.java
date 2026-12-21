package com.starpilot.waatune;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;

/**
 * Tiny dependency-free HTTP server on port 5299 so the phone companion app can
 * read and update /data/local/tmp/aa_tune.properties over the Civic HU Wi-Fi AP.
 *
 * Endpoints:
 *   GET  /tune
 *   POST /tune?dpi=<0..999>&fps=<30|60>&vtime=<0|1>
 */
public final class TuneServer {
  public static final int PORT = 5299;

  public interface Listener {
    void onConfigUpdated(TuneStore.Config cfg);
    void onServerError(String message);
  }

  private final Context ctx;
  private final Listener listener;
  private volatile boolean running = false;
  private ServerSocket serverSocket;
  private Thread thread;

  public TuneServer(Context ctx, Listener listener) {
    this.ctx = ctx.getApplicationContext();
    this.listener = listener;
  }

  public synchronized boolean isRunning() {
    return running;
  }

  public synchronized void start() {
    if (running) return;
    running = true;
    thread = new Thread(new Runnable() {
      @Override
      public void run() {
        serveLoop();
      }
    }, "WaaTuneServer");
    thread.start();
  }

  public synchronized void stop() {
    running = false;
    if (serverSocket != null) {
      try { serverSocket.close(); } catch (IOException ignored) {}
      serverSocket = null;
    }
    thread = null;
  }

  private void serveLoop() {
    try {
      serverSocket = new ServerSocket(PORT);
      while (running) {
        Socket client;
        try {
          client = serverSocket.accept();
        } catch (IOException e) {
          if (!running) return;
          continue;
        }
        handleClient(client);
      }
    } catch (IOException e) {
      running = false;
      if (listener != null) listener.onServerError(e.getMessage());
    }
  }

  private void handleClient(Socket socket) {
    try {
      socket.setSoTimeout(3000);
      BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
      String requestLine = in.readLine();
      if (requestLine == null) {
        socket.close();
        return;
      }
      // Drain headers
      String line;
      while ((line = in.readLine()) != null && line.length() > 0) {
        // ignore
      }

      String[] parts = requestLine.split(" ");
      String method = parts.length > 0 ? parts[0] : "GET";
      String target = parts.length > 1 ? parts[1] : "/tune";
      String path = target;
      String query = "";
      int q = target.indexOf('?');
      if (q >= 0) {
        path = target.substring(0, q);
        query = target.substring(q + 1);
      }

      if (!"/tune".equals(path)) {
        writeResponse(socket, "404 Not Found", "not found\n");
        return;
      }

      TuneStore.Config cfg = TuneStore.load(ctx);
      if ("POST".equalsIgnoreCase(method) && query.length() > 0) {
        String[] pairs = query.split("&");
        for (String pair : pairs) {
          int eq = pair.indexOf('=');
          if (eq <= 0) continue;
          String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
          String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim();
          if ("dpi".equals(k)) {
            int parsed = Integer.parseInt(v);
            if (parsed >= 0 && parsed < 1000) cfg.dpi = parsed;
          } else if ("fps".equals(k)) {
            int parsed = Integer.parseInt(v);
            if (parsed == 30 || parsed == 60) cfg.fps = parsed;
          } else if ("vtime".equals(k)) {
            cfg.vtime = "0".equals(v) ? 0 : 1;
          }
        }
        TuneStore.save(ctx, cfg);
        if (listener != null) listener.onConfigUpdated(cfg);
      }

      writeResponse(socket, "200 OK", cfg.toPropertiesText());
    } catch (Throwable t) {
      try {
        writeResponse(socket, "400 Bad Request", "error=" + t.getMessage() + "\n");
      } catch (Throwable ignored) {}
    } finally {
      try { socket.close(); } catch (IOException ignored) {}
    }
  }

  private void writeResponse(Socket socket, String status, String body) throws IOException {
    byte[] data = body.getBytes("UTF-8");
    String headers = "HTTP/1.1 " + status + "\r\n"
        + "Content-Type: text/plain; charset=utf-8\r\n"
        + "Content-Length: " + data.length + "\r\n"
        + "Connection: close\r\n\r\n";
    OutputStream out = socket.getOutputStream();
    out.write(headers.getBytes("UTF-8"));
    out.write(data);
    out.flush();
  }
}
