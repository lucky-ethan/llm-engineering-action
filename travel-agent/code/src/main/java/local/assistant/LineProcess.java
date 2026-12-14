package local.assistant;

import com.fasterxml.jackson.databind.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Single flight JSON lines transport. A timeout destroys the child before another request may run. */
final class LineProcess implements AutoCloseable {
    private final ObjectMapper json;
    private final Process process;
    private final BufferedReader input;
    private final BufferedWriter output;
    private final ExecutorService io=Executors.newVirtualThreadPerTaskExecutor();

    LineProcess(ObjectMapper json,List<String> command) throws IOException {
        this.json=json;
        var builder=new ProcessBuilder(command);
        builder.environment().keySet().removeIf(name->!Set.of("HOME","PATH","LANG","TMPDIR","TEMP","SystemRoot").contains(name));
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        process=builder.start();
        input=process.inputReader(UTF_8);
        output=process.outputWriter(UTF_8);
    }

    boolean alive() { return process.isAlive(); }
    synchronized JsonNode exchange(Object payload,Integer requestId,int seconds) throws IOException {
        if (!alive()) throw new IOException("Child unavailable");
        Future<JsonNode> call=io.submit(()->{
            output.write(json.writeValueAsString(payload));
            output.newLine();
            output.flush();
            if (requestId!=null && requestId<0) return json.nullNode();
            for (int skip=0;skip<32;skip++) {
                StringBuilder line=new StringBuilder();
                for (int c=input.read(); c!='\n'; c=input.read()) {
                    if (c<0) throw new EOFException("Child closed");
                    if (line.length()>=256*1024) throw new IOException("Child response too large");
                    line.append((char)c);
                }
                JsonNode message=json.readTree(line.toString());
                if (message==null || !message.isObject()) throw new IOException("Invalid child response");
                if (requestId!=null) {
                    if (!"2.0".equals(message.path("jsonrpc").asText())) throw new IOException("Invalid JSON-RPC");
                    if (message.has("method") && !message.has("id")) continue;
                    if (!message.path("id").isInt() || message.get("id").asInt()!=requestId) throw new IOException("Mismatched JSON-RPC response");
                }
                if (message.has("error")) throw new IOException("Child request failed");
                return message;
            }
            throw new IOException("Too many notifications");
        });
        try { return call.get(seconds,TimeUnit.SECONDS); }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new InterruptedIOException();
        } catch (TimeoutException | ExecutionException ex) {
            process.destroyForcibly();
            throw new IOException("Local component did not respond",ex);
        }
    }

    @Override public synchronized void close() {
        try {
            if (alive()) {
                output.close();
                if (!process.waitFor(4,TimeUnit.SECONDS)) process.destroyForcibly();
            }
        } catch (IOException ex) { process.destroyForcibly(); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt();process.destroyForcibly(); }
        finally { io.shutdownNow(); }
    }
}
