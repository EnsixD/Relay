package ru.relay.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One supervised private Go proxy per LocalProxy. No secrets in arguments or on disk. */
final class NativeCore implements Closeable {
    private final Process process;
    private final CountDownLatch ready = new CountDownLatch(1);
    final String token = UUID.randomUUID().toString();
    private volatile int port;
    private volatile boolean closed;

    NativeCore(File executable, JSONObject proxy, byte[] pin) throws Exception {
        String server = proxy.getString("server");
        // A static Linux Go binary has no access to Android's netd resolver.
        if (!server.matches("[0-9.]+") && !server.contains(":")) {
            server = InetAddress.getByName(server).getHostAddress();
        }
        JSONObject upstream = new JSONObject(proxy, new String[]{"scheme", "server_port", "username", "password"})
                .put("server", server)
                .put("pin", Base64.getUrlEncoder().withoutPadding().encodeToString(pin));
        JSONObject config = new JSONObject().put("port", 0).put("local_token", token)
                .put("proxy", upstream).put("rules", new JSONArray()).put("final", "proxy");
        process = new ProcessBuilder(executable.getAbsolutePath(), "child")
                .redirectErrorStream(true).start();
        try {
            Thread output = new Thread(this::readOutput, "relay-core-output");
            output.setDaemon(true);
            output.start();
            writeLine(config.toString());
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    private void readOutput() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (port == 0 && line.matches("READY [0-9]{1,5}")) {
                    int bound = Integer.parseInt(line.substring(6));
                    if (bound > 0 && bound <= 65535) port = bound;
                    ready.countDown();
                }
                // Drain diagnostics continuously. Never forward child output to logcat.
            }
        } catch (IOException ignored) {
        } finally {
            ready.countDown();
        }
    }

    int awaitPort() throws IOException, InterruptedException {
        if (!ready.await(5, TimeUnit.SECONDS) || port == 0 || !alive()) {
            close();
            throw new IOException("Relay core did not start");
        }
        return port;
    }

    boolean alive() { return !closed && process.isAlive(); }

    private synchronized void writeLine(String line) throws IOException {
        OutputStream control = process.getOutputStream();
        control.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        control.flush();
    }

    boolean networkChanged() {
        if (!alive()) return false;
        try {
            writeLine("network");
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        ready.countDown();
        try { process.getOutputStream().close(); } catch (IOException ignored) {}
        process.destroy();
        if (process.isAlive()) process.destroyForcibly();
    }
}
