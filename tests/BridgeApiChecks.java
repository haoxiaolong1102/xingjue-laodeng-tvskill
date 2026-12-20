import com.xingjue.bridge.ApiServer;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline protocol checks. Only the test JVM supplies fake upstream responses. */
public final class BridgeApiChecks {
    private static int assertions;
    private static volatile URL lastUpstream;
    private static final AtomicInteger upstreamCalls = new AtomicInteger();
    private static final AtomicInteger mediaCalls = new AtomicInteger();
    private static final String UPSTREAM = "https://93.184.216.34/vod";

    private static void check(boolean value, String label) {
        assertions++;
        if (!value) throw new AssertionError(label);
    }

    private static JSONObject object(String text) throws Exception { return new JSONObject(text); }

    private static JSONObject video(String id, String type) throws Exception {
        return object("{}").put("vod_id", id).put("vod_name", "Film " + id).put("type_name", type)
                .put("type_id", "11").put("vod_play_from", "m3u8")
                .put("vod_play_url", "正片$https://93.184.216.34/media/" + id);
    }

    private static byte[] fixture(URL url) throws Exception {
        if (url.getPath().startsWith("/media/")) {
            mediaCalls.incrementAndGet();
            return url.getPath().endsWith("unknown") ? "<html>Unavailable</html>".getBytes(StandardCharsets.UTF_8)
                    : new byte[]{0, 0, 0, 16, 'f', 't', 'y', 'p', 'm', 'p', '4', '2'};
        }
        if (url.getQuery() != null && url.getQuery().contains("ids=missing"))
            return object("{}").put("list", new JSONArray().put(video("missing", "剧情片"))).toString().getBytes(StandardCharsets.UTF_8);
        if (url.getQuery() != null && url.getQuery().contains("ids=unknown"))
            return object("{}").put("list", new JSONArray().put(video("unknown", "剧情片"))).toString().getBytes(StandardCharsets.UTF_8);
        JSONArray classes = new JSONArray("[{\"type_id\":\"1\",\"type_name\":\"电影\",\"type_pid\":\"0\"},"
                + "{\"type_id\":\"11\",\"type_name\":\"剧情片\",\"type_pid\":\"1\"}]");
        JSONArray list = new JSONArray().put(video("missing", "剧情片")).put(video("unknown", "剧情片"))
                .put(video("short", "短剧"));
        for (int i = 0; i < 20; i++) list.put(video("ok" + i, "剧情片"));
        return object("{}").put("class", classes).put("list", list).put("total", list.length())
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    private static final class FixtureConnection extends HttpURLConnection {
        FixtureConnection(URL url) { super(url); }
        public void connect() { }
        public void disconnect() { }
        public boolean usingProxy() { return false; }
        public int getResponseCode() {
            lastUpstream = url;
            upstreamCalls.incrementAndGet();
            return url.getPath().endsWith("/missing") ? 404 : 200;
        }
        public InputStream getInputStream() throws IOException {
            try { return new ByteArrayInputStream(fixture(url)); }
            catch (Exception e) { throw new IOException(e); }
        }
    }

    private static JSONObject get(int port, String path, int status) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setConnectTimeout(2000);
        c.setReadTimeout(20000);
        try {
            check(c.getResponseCode() == status, "HTTP status for " + path);
            try (InputStream input = status == 200 ? c.getInputStream() : c.getErrorStream()) {
                return new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
        } finally { c.disconnect(); }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    public static void main(String[] args) throws Exception {
        // A mock HTTPS transport is confined to this test JVM; no external network or trust changes.
        URL.setURLStreamHandlerFactory(protocol -> protocol.equals("https") ? new URLStreamHandler() {
            protected URLConnection openConnection(URL url) { return new FixtureConnection(url); }
        } : null);

        int port = freePort();
        try (ApiServer server = new ApiServer(new JSONArray())) {
            server.start(port);
            check(get(port, "/api/status", 200).getJSONArray("defaultSources").length() == 0, "empty distributable default");
            check(get(port, "/api/marco-config", 502).has("error"), "no pretend Marco config without a source");
            check(get(port, "/api/cms", 502).has("error"), "no pretend catalog without a source");
        }

        JSONArray sources = new JSONArray()
                .put(object("{}").put("name", "disabled").put("url", UPSTREAM).put("enabled", false))
                .put(object("{}").put("name", "excluded").put("url", UPSTREAM).put("isAdult", true))
                .put(object("{}").put("name", "自有片库").put("url", UPSTREAM).put("marcoKey", "kept-key"));
        try (ApiServer server = new ApiServer(sources)) {
            server.start(port);
            JSONObject site = get(port, "/api/marco-config", 200).getJSONArray("sites").getJSONObject(0);
            check(site.getString("key").equals("kept-key"), "preserve explicit stable key");
            check(site.getString("name").startsWith("自有片库"), "select active source, not first disabled entry");
            check(site.getString("api").equals("http://127.0.0.1:" + port + "/api/cms"), "same listener port in full config");
            check(site.getInt("type") == 1 && site.getInt("searchable") == 1, "AppleCMS configuration schema");
            JSONObject catalog = get(port, "/api/cms?ac=detail&ids=1%2C2&wd=%E6%B5%8B%E8%AF%95&url=https://other.example/&extra=ignored", 200);
            check(catalog.has("list"), "forward catalog response");
            String query = lastUpstream.getQuery();
            check(query.contains("ids=1%2C2") && query.contains("wd="), "encode metadata query");
            check(!query.contains("extra") && !query.contains("other.example"), "unknown parameters cannot select upstream");
            int calls = upstreamCalls.get();
            get(port, "/api/cms?ac=delete", 502);
            get(port, "/api/cms?wd=" + "a".repeat(161), 502);
            check(upstreamCalls.get() == calls, "reject unsupported operations and long input before network");

            JSONObject rec = get(port, "/api/douban?type=movie&pageSize=60", 200);
            check(rec.getString("recommendationSource").equals("playable-source-catalog"), "identify recommendation origin");
            JSONArray items = rec.getJSONArray("items");
            check(items.length() > 0 && items.length() <= 18, "bounded useful recommendations");
            for (int i = 0; i < items.length(); i++) {
                String title = items.getJSONObject(i).getString("title");
                check(!title.equals("Film missing") && !title.equals("Film unknown") && !title.equals("Film short"), "exclude missing, unconfirmed or wrong-category items");
            }
            int probes = mediaCalls.get();
            check(probes <= 28, "bounded media probes");
            get(port, "/api/douban?type=movie&pageSize=60", 200);
            check(mediaCalls.get() == probes, "cache prevents repeated media probes");
            String source = URLEncoder.encode(object("{}").put("url", UPSTREAM).toString(), "UTF-8");
            check(get(port, "/api/detail?source=" + source + "&id=missing", 200).has("error"), "404 media has a useful failure");
            check(get(port, "/api/detail?source=" + source + "&id=unknown", 200).has("episodes"), "unconfirmed media is not falsely declared missing");
            calls = upstreamCalls.get();
            get(port, "/api/source-list?url=" + URLEncoder.encode("https://127.0.0.1/private", "UTF-8"), 502);
            check(upstreamCalls.get() == calls, "private upstream blocked before transport");
        }
        try (ApiServer server = new ApiServer(new JSONArray().put(object("{}").put("name", "fixture").put("url", UPSTREAM)))) {
            server.start(port);
            check(get(port, "/api/marco-config", 200).getJSONArray("sites").getJSONObject(0).getString("key").equals("local-cms"), "generic stable key when none supplied");
        }
        System.out.println("PASS " + assertions + " offline API assertions");
    }
}
