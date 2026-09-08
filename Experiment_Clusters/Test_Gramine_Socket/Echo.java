// Minimal cross-node reachability and throughput test for two JVMs inside
// SGX enclaves.
//
//   server side:  java Echo server <bind-ip> [megabytes]
//   client side:  java Echo client <server-ip> [megabytes]
//
// The server binds to one specific address rather than 0.0.0.0 on purpose:
// binding to a named interface is what fails first when a Gramine manifest is
// missing the SIOCGIFCONF ioctl, and that is exactly the failure Spark would
// hit later in a way that is much harder to read.
import java.io.*;
import java.net.*;

public class Echo {
    static final int PORT = 9999;
    static final int MB = 1 << 20;
    static final int DEFAULT_MB = 64;

    // Give up rather than block in accept() forever. A server that never
    // returns keeps the ssh session that launched it open indefinitely, which
    // looks exactly like a hung test.
    static final int ACCEPT_TIMEOUT_MS = 120_000;

    // Enclave creation plus JVM startup on the server side takes anywhere from
    // a couple of seconds to well over half a minute, and it varies run to
    // run. A fixed sleep before starting the client is therefore unreliable;
    // the client retries instead.
    static final int CONNECT_RETRY_MS = 60_000;
    static final int RETRY_INTERVAL_MS = 1_000;

    public static void main(String[] a) throws Exception {
        if (a.length < 2) {
            System.out.println("usage: Echo <server|client> <ip> [megabytes]");
            return;
        }
        int sizeMb = (a.length >= 3) ? Integer.parseInt(a[2]) : DEFAULT_MB;

        if (a[0].equals("server")) {
            runServer(a[1], sizeMb);
        } else {
            runClient(a[1], sizeMb);
        }
    }

    static void runServer(String bindIp, int sizeMb) throws Exception {
        ServerSocket ss = new ServerSocket(PORT, 1, InetAddress.getByName(bindIp));
        ss.setSoTimeout(ACCEPT_TIMEOUT_MS);
        System.out.println("listening on " + bindIp + ":" + PORT);
        System.out.flush();

        Socket s;
        try {
            s = ss.accept();
        } catch (SocketTimeoutException e) {
            System.out.println("no client within " + (ACCEPT_TIMEOUT_MS / 1000) + "s, giving up");
            ss.close();
            return;
        }
        System.out.println("accepted from " + s.getRemoteSocketAddress());

        byte[] buf = new byte[MB];
        long total = 0;
        int r;
        // Start the clock on the first byte, not on accept, so connection
        // setup is not folded into the throughput figure.
        long t0 = -1;
        while ((r = s.getInputStream().read(buf)) > 0) {
            if (t0 < 0) t0 = System.nanoTime();
            total += r;
        }
        double sec = (System.nanoTime() - t0) / 1e9;
        System.out.printf("received %d MB in %.3f s (%.2f Gbit/s)%n",
                total / MB, sec, (total * 8.0 / 1e9) / sec);
        s.close();
        ss.close();
    }

    static void runClient(String serverIp, int sizeMb) throws Exception {
        System.out.println("connecting to " + serverIp + ":" + PORT
                + " (retrying up to " + (CONNECT_RETRY_MS / 1000) + "s)");
        long deadline = System.currentTimeMillis() + CONNECT_RETRY_MS;
        Socket s = null;
        while (s == null) {
            try {
                s = new Socket(serverIp, PORT);
            } catch (ConnectException e) {
                if (System.currentTimeMillis() > deadline) {
                    System.out.println("server never became reachable");
                    throw e;
                }
                Thread.sleep(RETRY_INTERVAL_MS);
            }
        }
        System.out.println("connected");

        byte[] buf = new byte[MB];
        long t0 = System.nanoTime();
        OutputStream out = s.getOutputStream();
        for (int i = 0; i < sizeMb; i++) out.write(buf);
        out.flush();
        s.close();
        System.out.printf("sent %d MB in %.3f s%n", sizeMb, (System.nanoTime() - t0) / 1e9);
    }
}
