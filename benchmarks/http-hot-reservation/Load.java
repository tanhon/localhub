import com.localhub.auth.config.JwtConfiguration;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.user.domain.SystemRole;
import com.sun.tools.attach.VirtualMachine;
import java.io.*;
import java.lang.management.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.management.*;
import javax.management.remote.*;
import tools.jackson.databind.ObjectMapper;

/**
 * Independent Java 21 HTTP/1.1 Keep-Alive load generator and JMX sampler for comparing
 * synchronous reservation (POST /api/reservations) vs hot async admission
 * (POST /api/hot-sessions/{sessionId}/commands) under identical JWT & connection-pool settings.
 */
public class Load {
    static final ObjectMapper mapper = new ObjectMapper();
    static final String root = System.getenv().getOrDefault("BENCH_BASE_URL", "http://127.0.0.1:18080");
    static final HttpClient h = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    static final JwtTokenIssuer issuer = new JwtTokenIssuer(
            new JwtConfiguration().jwtEncoder(System.getenv("SIGN")), Clock.systemUTC());
    static final ExecutorService pool = Executors.newFixedThreadPool(200);
    static MBeanServerConnection m;
    static ObjectName hk, tc, metrics;
    static List<GarbageCollectorMXBean> gc;

    static Object get(ObjectName name, String k) throws Exception {
        return m.getAttribute(name, k);
    }

    static ObjectName bean(String pattern) throws Exception {
        ObjectName query = new ObjectName(pattern);
        for (int attempt = 0; attempt < 50; attempt++) {
            var found = m.queryNames(query, null);
            if (!found.isEmpty()) {
                return found.iterator().next();
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("MBean not registered: " + pattern);
    }

    static String timeout() {
        try {
            return mapper.writeValueAsString(m.invoke(
                    metrics,
                    "metric",
                    new Object[] {"hikaricp.connections.timeout", null},
                    new String[] {"java.lang.String", "[Ljava.lang.String;"}));
        } catch (Exception e) {
            return "na";
        }
    }

    static List<Object> sample() throws Exception {
        return List.of(
                System.nanoTime(),
                get(hk, "ThreadsAwaitingConnection"),
                get(hk, "ActiveConnections"),
                get(tc, "currentThreadsBusy"),
                gc.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum(),
                gc.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum(),
                System.nanoTime());
    }

    static HttpRequest.Builder req(String path, String token) {
        return HttpRequest.newBuilder(URI.create(root + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
    }

    static void out(Object o) {
        System.out.println(mapper.writeValueAsString(o));
        System.out.flush();
    }

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(new BufferedOutputStream(new FileOutputStream(FileDescriptor.out)), true, StandardCharsets.UTF_8));
        var vm = VirtualMachine.attach(args[0]);
        var address = vm.startLocalManagementAgent();
        vm.detach();
        var con = JMXConnectorFactory.connect(new JMXServiceURL(address));
        m = con.getMBeanServerConnection();
        hk = bean("com.zaxxer.hikari:type=Pool (*)");
        tc = bean("*:type=ThreadPool,name=*18080*");
        gc = ManagementFactory.getPlatformMXBeans(m, GarbageCollectorMXBean.class);
        var config = bean("com.zaxxer.hikari:type=PoolConfig (*)");
        for (var n : m.queryNames(new ObjectName("*:type=Endpoint,name=Metrics,*"), null)) {
            metrics = n;
        }
        out(List.of(get(config, "MaximumPoolSize"), get(config, "ConnectionTimeout"), get(tc, "maxThreads"), sample(), ZoneId.systemDefault().toString(), timeout()));

        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            if (line.equals("clock")) {
                out(System.nanoTime());
                continue;
            }
            if (line.startsWith("token ")) {
                String[] p = line.split(" ");
                out(issuer.issueAccessToken(Long.valueOf(p[1]), SystemRole.valueOf(p[2]), Long.parseLong(p[3])).getTokenValue());
                continue;
            }
            if (line.equals("exit")) break;
            String[] a = line.split(" ");
            int c = Integer.parseInt(a[0]), n = Integer.parseInt(a[1]);
            boolean hot = a[2].equals("B");
            String sid = a[3];
            boolean singleUser = a[4].startsWith("C");
            boolean replay = a[4].equals("C2-B");
            HttpRequest[] requests = new HttpRequest[n];
            String[] ids = new String[n];
            String t = "";
            for (int i = 0; i < n; i++) {
                if (!singleUser || i == 0) {
                    var u = in.readLine().split(" ");
                    t = issuer.issueAccessToken(Long.valueOf(u[0]), SystemRole.USER, Long.parseLong(u[1])).getTokenValue();
                }
                ids[i] = hot ? (replay && i > 0 ? ids[0] : UUID.randomUUID().toString()) : "";
                String body = hot ? "{\"requestId\":\"" + ids[i] + "\",\"type\":\"RESERVE\"}" : "{\"sessionId\":" + sid + "}";
                requests[i] = req(hot ? "/api/hot-sessions/" + sid + "/commands" : "/api/reservations", t)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
            }
            var warm = req("/actuator/health", t).GET().build();
            for (int size = 40; size < c; size += 40) {
                var batch = new ArrayList<Future<Integer>>();
                for (int i = 0; i < size; i++) batch.add(pool.submit(() -> h.send(warm, HttpResponse.BodyHandlers.discarding()).statusCode()));
                for (var f : batch) if (f.get() != 200) throw new IllegalStateException("Warmup failed");
            }
            var warmResults = new ArrayList<Future<Integer>>();
            for (int i = 0; i < c; i++) warmResults.add(pool.submit(() -> h.send(warm, HttpResponse.BodyHandlers.discarding()).statusCode()));
            TreeMap<Integer, Integer> ws = new TreeMap<>();
            for (var f : warmResults) ws.merge(f.get(), 1, Integer::sum);

            var go = new CountDownLatch(1);
            var ready = new CountDownLatch(c);
            var done = new CountDownLatch(c);
            var idx = new AtomicInteger();
            long[] start = new long[n], end = new long[n];
            int[] status = new int[n];
            String[] body = new String[n];
            for (int i = 0; i < c; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        for (int j; (j = idx.getAndIncrement()) < n; ) {
                            start[j] = System.nanoTime();
                            try {
                                var res = h.send(requests[j], HttpResponse.BodyHandlers.ofByteArray());
                                end[j] = System.nanoTime();
                                status[j] = res.statusCode();
                                body[j] = new String(res.body(), StandardCharsets.UTF_8);
                            } catch (Exception e) {
                                end[j] = System.nanoTime();
                                body[j] = e.getClass().getSimpleName();
                            }
                        }
                    } finally {
                        done.countDown();
                    }
                    return null;
                });
            }
            ready.await();
            var samples = new ArrayList<List<Object>>();
            samples.add(sample());
            String before = timeout();
            out(List.of(ws, before));
            if (!"go".equals(in.readLine())) break;
            var stop = new AtomicBoolean();
            Thread monitor = Thread.ofPlatform().start(() -> {
                try {
                    while (!stop.get()) {
                        samples.add(sample());
                        Thread.sleep(16);
                    }
                } catch (Exception ignored) {
                }
            });
            go.countDown();
            done.await();
            out(List.of(Arrays.stream(start).min().getAsLong(), Arrays.stream(end).max().getAsLong()));
            if (!"stop".equals(in.readLine())) break;
            stop.set(true);
            monitor.join();
            samples.add(sample());
            out(List.of(samples, timeout()));
            for (int j = 0; j < n; j++) {
                var fields = new TreeMap<String, Object>();
                fields.put("i", j);
                fields.put("start", start[j]);
                fields.put("end", end[j]);
                fields.put("http", status[j]);
                fields.put("rid", ids[j]);
                if (status[j] > 0) {
                    try {
                        var obj = mapper.readTree(body[j]);
                        var data = obj.path("data");
                        fields.put("code", obj.path("code").asInt(-1));
                        for (String k : List.of("status", "requestId", "id", "sessionId", "businessId", "reason"))
                            if (data.hasNonNull(k)) fields.put(k, data.get(k).asString());
                        if (status[j] >= 400) fields.put("msg", obj.path("message").asString(""));
                    } catch (Exception e) {
                        fields.put("msg", "parse-error");
                    }
                } else fields.put("msg", body[j]);
                out(fields);
            }
        }
        con.close();
        pool.shutdownNow();
        h.close();
    }
}
