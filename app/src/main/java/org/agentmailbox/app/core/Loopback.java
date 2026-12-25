package org.agentmailbox.app.core;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntConsumer;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.agentmailbox.app.core.HttpAdapter.*;

/** One bounded HTTP/1.1 exchange per connection. No forwarding, cookies or access log. */
public final class Loopback implements AutoCloseable {
    public static final String ADDRESS = "127.0.0.1";
    public static final int DEFAULT_PORT = 8766, MAX_PNG = 1024 * 1024;
    private final ServerSocket listener;
    public interface Handler { Response handle(Request req); }
    private final Handler adapter;
    private final boolean gateway;
    private final IntConsumer completed;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0,4,15,TimeUnit.SECONDS,
            new SynchronousQueue<>());
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);

    public Loopback(Mailbox box, Remote.LocalShares shares, int port, IntConsumer completed) throws IOException {
        this(port,completed,new HttpAdapter(new Remote(box,shares,MAX_PNG),ADDRESS+":"+port)::handle,false);
    }
    public Loopback(Origin origin) throws IOException {
        this(Origin.PORT,code->{},origin::handle,true);
    }
    private Loopback(int port, IntConsumer completed, Handler route,boolean gateway) throws IOException {
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("INVALID_PORT");
        this.completed = Objects.requireNonNull(completed);
        adapter = route; this.gateway=gateway;
        timer.setRemoveOnCancelPolicy(true);
        listener = new ServerSocket();
        try {
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getByName(ADDRESS),port),8);
        } catch (IOException | RuntimeException failed) {
            close();
            throw failed;
        }
    }

    public boolean listening() { return listener.isBound() && !listener.isClosed(); }

    /** Called on the service's control thread. Closing the socket interrupts accept. */
    public void serve() throws IOException {
        while (listening()) {
            Socket client = listener.accept();
            clients.add(client);
            try {
                if (listening() && client.getInetAddress().isLoopbackAddress()) {
                    workers.execute(() -> exchange(client));
                    continue;
                }
            } catch (RejectedExecutionException full) { /* refuse excess connections */ }
            release(client);
        }
    }

    private void release(Socket s) {
        clients.remove(s);
        try { s.close(); } catch (IOException ignored) {}
    }

    @Override public void close() {
        try { listener.close(); } catch (IOException ignored) {}
        workers.shutdownNow();
        for (Socket s : clients) release(s);
        timer.shutdownNow();
    }

    private void exchange(Socket s) {
        ScheduledFuture<?> deadline = null;
        try {
            deadline = timer.schedule(() -> release(s),15,TimeUnit.SECONDS);
            s.setSoTimeout(5000);
            Response response;
            try { response = parse(new BufferedInputStream(s.getInputStream())); }
            catch (SocketTimeoutException slow) { response = error(408,"TIMEOUT"); }
            catch (IOException | IllegalArgumentException bad) { response = error(400,"INVALID_REQUEST"); }
            if (!listening()) return;
            completed.accept(response.status());
            StringBuilder head = new StringBuilder("HTTP/1.1 ").append(response.status())
                .append(response.status()<300?" OK":" Error").append("\r\nConnection: close\r\n");
            response.headers().forEach((name,value) -> head.append(name).append(": ").append(value).append("\r\n"));
            OutputStream out = s.getOutputStream();
            out.write(head.append("\r\n").toString().getBytes(US_ASCII));
            out.write(response.body());
            out.flush();
        } catch (IOException | RejectedExecutionException ignored) {
            // A lost response is never a reason to repeat a submission.
        } finally {
            if (deadline!=null) deadline.cancel(false);
            release(s);
        }
    }

    private static byte[] line(InputStream in,int budget) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (bytes.size()<=budget) {
            int b = in.read();
            if (b=='\r' && in.read()=='\n') return bytes.toByteArray();
            if (b<32 || b>126) throw new IOException();
            bytes.write(b);
        }
        throw new IOException();
    }

    private Response parse(InputStream in) throws IOException {
        String[] first = new String(line(in,gateway?8192:TARGET_BYTES+24),US_ASCII).split(" ",-1);
        if (first.length!=3 || !"HTTP/1.1".equals(first[2])) return error(400,"INVALID_REQUEST");
        int length=-1, remaining=HEADER_BYTES;
        List<Header> headers=new ArrayList<>();
        while (true) {
            byte[] raw=line(in,remaining);
            if (raw.length==0) break;
            remaining-=raw.length+2;
            if (remaining<0 || headers.size()>=(gateway?64:HEADER_COUNT)) return error(431,"HEADER_LIMIT");
            int i=0;
            while (i<raw.length && raw[i]!=':') i++;
            if (i==0 || i==raw.length) return error(400,"INVALID_HEADER");
            String name=new String(raw,0,i++,US_ASCII);
            while (i<raw.length && raw[i]==' ') i++;
            if ("transfer-encoding".equalsIgnoreCase(name) || "expect".equalsIgnoreCase(name))
                return error(400,"INVALID_HEADER");
            byte[] value=Arrays.copyOfRange(raw,i,raw.length);
            if ("content-length".equalsIgnoreCase(name)) {
                String size=new String(value,US_ASCII);
                if (length!=-1 || !size.matches("0|[1-9][0-9]{0,8}")) return error(400,"INVALID_HEADER");
                length=Integer.parseInt(size);
            }
            headers.add(new Header(name,value));
            Arrays.fill(raw,(byte)0);
            Arrays.fill(value,(byte)0);
        }
        if (length>(isMcpPath(first[1])?MCP_BYTES:Envelope.MAX_BYTES)) return error(413,"REQUEST_LIMIT");
        if (length<0 && "POST".equals(first[0])) return error(411,"LENGTH_REQUIRED");
        byte[] body=new byte[Math.max(0,length)];
        new DataInputStream(in).readFully(body);
        if (!listening()) throw new IOException();
        return adapter.handle(new Request(first[0],first[1],headers,body));
    }
}
