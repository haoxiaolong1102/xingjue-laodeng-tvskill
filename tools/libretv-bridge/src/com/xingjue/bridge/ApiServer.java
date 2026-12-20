package com.xingjue.bridge;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Loopback-only compatibility API for DpadTV and a configured Marco AppleCMS source. */
public final class ApiServer implements Closeable {
    private static final int MAX_BODY = 512 * 1024;
    private static final int MAX_UPSTREAM = 8 * 1024 * 1024;
    private static final String UA = "Mozilla/5.0 (Linux; Android 9) AppleWebKit/537.36 Chrome/120.0 Safari/537.36";
    private static final long PROBE_TTL_MS = 180_000;
    private static final int MAX_RECOMMENDATIONS = 18;
    private static final List<String> MOVIE_GENRES = Arrays.asList(
            "剧情片", "动作片", "喜剧片", "科幻片", "爱情片", "悬疑片", "犯罪片", "冒险片",
            "动画片", "纪录片", "战争片", "恐怖片", "惊悚片", "奇幻片", "电影", "电影片");
    private final JSONArray defaults;
    private final ExecutorService clients = new ThreadPoolExecutor(4, 10, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(48), new ThreadPoolExecutor.AbortPolicy());
    private final ExecutorService searches = Executors.newFixedThreadPool(3);
    private final ExecutorService catalogRequests = workers(4, 16);
    private final ExecutorService playbackChecks = workers(6, 36);
    private final Map<String, Cached> cache = Collections.synchronizedMap(new LinkedHashMap<String, Cached>(32, .75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, Cached> e) { return size() > 24; }
    });
    private final Map<String, PlaybackCheck> checkedPlayback = Collections.synchronizedMap(
            new LinkedHashMap<String, PlaybackCheck>(128, .75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, PlaybackCheck> entry) {
                    return size() > 128;
                }
            });
    private ServerSocket listener;
    private Thread thread;
    private volatile boolean running;

    private static final class Cached {
        final long at = System.currentTimeMillis(); final String text;
        Cached(String text) { this.text = text; }
    }
    private static final class Reply {
        final int status; final byte[] body; final String type;
        Reply(int status, byte[] body, String type) { this.status = status; this.body = body; this.type = type; }
    }

    private enum Availability { PLAYABLE, MISSING, UNCONFIRMED }

    private static final class PlaybackCheck {
        final long checkedAt = System.currentTimeMillis();
        final Availability availability;

        PlaybackCheck(Availability availability) { this.availability = availability; }
    }

    private static final class UpstreamReply {
        final URL url;
        final byte[] body;

        UpstreamReply(URL url, byte[] body) { this.url = url; this.body = body; }
    }

    private static final class UpstreamHttpError extends IOException {
        final int status;

        UpstreamHttpError(int status) {
            super("公开片源请求失败 HTTP " + status);
            this.status = status;
        }
    }

    private static ExecutorService workers(int threads, int queued) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(queued));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public ApiServer(JSONArray defaults) { this.defaults = defaults; }

    public synchronized void start(int port) throws IOException {
        if (running) return;
        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 32);
        running = true;
        thread = new Thread(() -> {
            while (running) {
                try {
                    final Socket socket = listener.accept();
                    try { clients.execute(() -> serve(socket)); }
                    catch (RejectedExecutionException busy) { socket.close(); }
                } catch (IOException error) { if (running) System.err.println("bridge accept: " + error.getClass().getSimpleName()); }
            }
        }, "libretv-loopback");
        thread.start();
        System.out.println("READY loopback port=" + port);
    }

    private void serve(Socket socket) {
        String path = "unknown";
        long started = System.currentTimeMillis();
        try (Socket connection = socket) {
            connection.setSoTimeout(12000);
            InputStream input = connection.getInputStream();
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            int tail = 0;
            while (header.size() < 32768) {
                int c = input.read();
                if (c < 0) return;
                header.write(c); tail = (tail << 8) | c;
                if (tail == 0x0d0a0d0a) break;
            }
            String[] lines = new String(header.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
            String[] first = lines[0].split(" ");
            if (first.length != 3 || !first[1].startsWith("/")) throw new IOException("Malformed HTTP request");
            int length = 0;
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].toLowerCase(Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(lines[i].substring(15).trim());
                if (lines[i].toLowerCase(Locale.ROOT).startsWith("transfer-encoding:")) throw new IOException("Chunked request not supported");
            }
            if (length < 0 || length > MAX_BODY) throw new IOException("Request too large");
            byte[] body = new byte[length]; int offset = 0;
            while (offset < length) { int n = input.read(body, offset, length-offset); if (n < 0) throw new EOFException(); offset += n; }
            URI uri = new URI(first[1]); path = uri.getPath();
            Map<String,String> query = query(uri.getRawQuery());
            Reply reply;
            try { reply = route(first[0], path, query, new String(body, StandardCharsets.UTF_8)); }
            catch (Exception error) {
                String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
                reply = new Reply(502, ("{\"error\":"+JSONObject.quote(message)+"}").getBytes(StandardCharsets.UTF_8), "application/json; charset=utf-8");
            }
            String status = reply.status == 200 ? "OK" : reply.status == 404 ? "Not Found" : "Bad Gateway";
            OutputStream output = connection.getOutputStream();
            output.write(("HTTP/1.1 "+reply.status+" "+status+"\r\nContent-Type: "+reply.type+
                    "\r\nContent-Length: "+reply.body.length+"\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            output.write(reply.body); output.flush();
            System.out.println(path+" "+reply.status+" "+(System.currentTimeMillis()-started)+"ms");
        } catch (Exception error) { System.err.println("bridge request: "+error.getClass().getSimpleName()); }
    }

    private Reply route(String method, String path, Map<String,String> query, String body) throws Exception {
        if (path.equals("/api/status") && method.equals("GET")) return json(obj("version", "local-1.5", "passwordRequired", false,
                "verified", true, "defaultSources", defaults, "defaultLiveSources", new JSONArray(), "defaultSubscriptions", new JSONArray(),
                "mode", "on-device-compatibility"));
        if (path.equals("/api/auth") && method.equals("POST")) return json(obj("success", true));
        if (path.equals("/api/search") && method.equals("POST")) return json(search(new JSONObject(body)));
        if (path.equals("/api/detail") && method.equals("GET")) return json(detail(query));
        if (path.equals("/api/douban") && method.equals("GET")) return json(recommend(query));
        if (path.equals("/api/cms") && method.equals("GET")) return json(cms(query));
        if (path.equals("/api/marco-config") && method.equals("GET")) {
            JSONObject source = primarySource();
            JSONObject site = obj("key", source.optString("marcoKey", "local-cms"),
                    "name", source.optString("name", "片库") + " · 本机连接", "type", 1,
                    "api", "http://127.0.0.1:" + listener.getLocalPort() + "/api/cms", "searchable", 1,
                    "quickSearch", 1, "filterable", 1);
            return json(obj("sites", new JSONArray().put(site)));
        }
        if (path.equals("/api/source/test") && method.equals("POST")) {
            String url = new JSONObject(body).getString("url");
            JSONObject root = fetchJson(add(url, "ac", "list"), false);
            return json(obj("ok", root.optJSONArray("list") != null, "count", root.optInt("total", 0), "status", 200));
        }
        if (path.equals("/api/source-list") && method.equals("GET")) {
            byte[] bytes = fetch(required(query,"url"), MAX_UPSTREAM, false);
            return new Reply(200, bytes, "application/json; charset=utf-8");
        }
        if (path.equals("/api/proxy") && method.equals("GET")) {
            byte[] bytes = fetch(required(query,"url"), 4*1024*1024, true);
            String type = bytes.length>3 && bytes[0]==(byte)0xff && bytes[1]==(byte)0xd8 ? "image/jpeg" :
                    bytes.length>8 && bytes[0]==(byte)0x89 && bytes[1]==0x50 ? "image/png" : "image/webp";
            return new Reply(200,bytes,type);
        }
        if (path.equals("/api/live/playlist") && method.equals("GET")) return json(playlist(required(query,"url")));
        return new Reply(404,"{\"error\":\"Unsupported endpoint\"}".getBytes(StandardCharsets.UTF_8),"application/json");
    }

    private JSONObject primarySource() throws Exception {
        for (int i = 0; i < defaults.length(); i++) {
            JSONObject source = defaults.optJSONObject(i);
            if (source != null && source.optBoolean("enabled", true) && !source.optBoolean("isAdult", false)) {
                if (!"https".equalsIgnoreCase(new URL(source.getString("url")).getProtocol()))
                    throw new IOException("本机片库需要 HTTPS 上游");
                return source;
            }
        }
        throw new IOException("没有配置可用片源，请提供自己的 HTTPS AppleCMS 配置");
    }

    /** Same-device AppleCMS adapter. Upstream uses normal platform HTTPS validation. */
    private JSONObject cms(Map<String,String> query) throws Exception {
        String upstream = primarySource().getString("url");
        if (!"https".equalsIgnoreCase(new URL(upstream).getProtocol()))
            throw new IOException("本机片库需要 HTTPS 上游");
        List<String> parameters = new ArrayList<>();
        for (String key : new String[]{"ac", "pg", "t", "wd", "ids", "h", "year", "area", "lang", "letter", "by"}) {
            String value = query.get(key);
            if (value == null || value.isEmpty()) continue;
            if (value.length() > (key.equals("ids") ? 1024 : 160))
                throw new IOException("片库参数过长");
            if (key.equals("ac") && !value.equals("list") && !value.equals("detail"))
                throw new IOException("不支持的片库操作");
            parameters.add(key);
            parameters.add(value);
        }
        JSONObject result = fetchJson(add(upstream, parameters.toArray(new String[0])), false);
        if (result.optJSONArray("list") == null) throw new IOException("片源没有返回有效片单");
        return result;
    }

    private JSONObject search(JSONObject request) throws Exception {
        String keyword = request.optString("wd", "").trim();
        if (keyword.isEmpty() || keyword.length()>160) throw new IOException("请输入要搜索的片名");
        JSONArray sources = request.optJSONArray("sources"); if (sources == null) sources = defaults;
        boolean filter = request.optBoolean("filterAdult", true);
        List<Future<JSONObject>> pending = new ArrayList<>();
        for (int i=0; i<Math.min(8,sources.length()); i++) {
            final JSONObject source = sources.optJSONObject(i);
            if (source == null || !source.optBoolean("enabled",true) || (filter && source.optBoolean("isAdult",false))) continue;
            pending.add(searches.submit(() -> {
                JSONArray items = new JSONArray();
                try {
                    String url = source.getString("url");
                    JSONObject result = fetchJson(add(url,"ac","detail","wd",keyword),false);
                    JSONArray list = result.optJSONArray("list");
                    if (list == null) throw new IOException("片源返回的格式不正确");
                    for (int n=0; n<list.length(); n++) {
                        JSONObject video=list.optJSONObject(n); if(video==null || (filter && adult(video))) continue;
                        items.put(obj("sourceName",source.optString("name","公开片源"),"sourceUrl",url,
                                "vodId",video.optString("vod_id"),"name",video.optString("vod_name"),
                                "pic",video.optString("vod_pic"),"typeName",video.optString("type_name"),
                                "year",video.optString("vod_year"),"area",video.optString("vod_area"),
                                "remarks",video.optString("vod_remarks"),"isAdult",false));
                    }
                    return obj("list",items);
                } catch(Exception error) { return obj("error",source.optString("name","片源")+"连接失败"); }
            }));
        }
        JSONArray items=new JSONArray(),failures=new JSONArray();
        for (Future<JSONObject> future:pending) {
            try {
                JSONObject result=future.get(15,TimeUnit.SECONDS);
                if(result.has("error")) failures.put(result.getString("error"));
                else { JSONArray list=result.getJSONArray("list");for(int i=0;i<list.length();i++) items.put(list.get(i)); }
            } catch(Exception error) { future.cancel(true); failures.put("片源请求超时"); }
        }
        return obj("list",items,"failures",failures);
    }

    private JSONObject detail(Map<String,String> query) throws Exception {
        JSONObject source=new JSONObject(required(query,"source"));
        JSONObject root=fetchJson(add(source.getString("url"),"ac","detail","ids",required(query,"id")),false);
        JSONArray list=root.optJSONArray("list");
        if(list==null || list.length()==0) throw new IOException("片源没有返回该影片详情");
        JSONObject video=list.getJSONObject(0);
        List<List<String>> lines = playbackLines(video);
        if (lines.isEmpty()) return obj("error", "这个片源没有提供播放地址");
        List<String> selected = lines.get(0);
        if (selected.size() == 1) {
            long deadline = deadlineAfter(4_500);
            Availability availability = checkPlayback(selected.get(0), deadline);
            if (availability == Availability.MISSING) {
                for (int i = 1; i < lines.size() && System.nanoTime() < deadline; i++) {
                    List<String> alternative = lines.get(i);
                    if (alternative.size() == 1 && checkPlayback(alternative.get(0), deadline) == Availability.PLAYABLE) {
                        selected = alternative;
                        availability = Availability.PLAYABLE;
                        break;
                    }
                }
                if (availability == Availability.MISSING) {
                    return obj("error", "这个片源的媒体地址已失效（HTTP 404 或 410）。请换源或选择其他影片。");
                }
            }
        }
        JSONObject info=obj("title",video.optString("vod_name"),"cover",video.optString("vod_pic"),
                "desc",video.optString("vod_content").replaceAll("<[^>]*>"," ").trim(),
                "remarks",video.optString("vod_remarks"),"year",video.optString("vod_year"),
                "area",video.optString("vod_area"),"actor",video.optString("vod_actor"));
        return obj("episodes",new JSONArray(selected),"videoInfo",info);
    }

    private static List<List<String>> playbackLines(JSONObject video) {
        String[] groups = video.optString("vod_play_url", "").split("\\$\\$\\$");
        String[] names = video.optString("vod_play_from", "").split("\\$\\$\\$");
        List<List<String>> hls = new ArrayList<>();
        List<List<String>> other = new ArrayList<>();
        for (int i = 0; i < groups.length; i++) {
            List<String> episodes = new ArrayList<>();
            for (String item : groups[i].split("#")) {
                String url = item.substring(item.indexOf('$') + 1).trim();
                if (url.startsWith("https://") || url.startsWith("http://")) episodes.add(url);
            }
            if (episodes.isEmpty()) continue;
            if (i < names.length && names[i].toLowerCase(Locale.ROOT).contains("m3u8")) hls.add(episodes);
            else other.add(episodes);
        }
        hls.addAll(other);
        return hls;
    }

    private JSONObject recommend(Map<String,String> query) throws Exception {
        String type = query.getOrDefault("type", "movie");
        String tag = query.getOrDefault("tag", "热门");
        int start = number(query.get("pageStart"), 0, 0, 3000);
        int size = number(query.get("pageSize"), 48, 1, 60);
        String kind = tag.contains("综艺") || type.equals("show") ? "show" :
                type.equals("anime") || tag.contains("动漫") ? "anime" :
                type.equals("tv") ? "tv" : "movie";
        for (int i = 0; i < defaults.length(); i++) {
            JSONObject source = defaults.optJSONObject(i);
            if (source != null && source.optBoolean("enabled", true) && !source.optBoolean("isAdult", false)) {
                return recommendPlayable(source.getString("url"), kind, start, size);
            }
        }
        return recommendDouban(type, tag, start, size);
    }

    private JSONObject recommendDouban(String type, String tag, int start, int size) throws Exception {
        try {
            JSONObject upstream=fetchJson(add("https://movie.douban.com/j/search_subjects", "type",type,
                    "tag",tag,"page_limit",String.valueOf(size),"page_start",String.valueOf(start)),true,deadlineAfter(8_000));
            JSONArray subjects=upstream.optJSONArray("subjects"),items=new JSONArray();
            if(subjects!=null && subjects.length()>0) {
                for(int i=0;i<subjects.length();i++) {
                    JSONObject item=subjects.optJSONObject(i);if(item!=null)items.put(obj("title",item.optString("title"),
                            "cover",item.optString("cover"),"rating",item.optString("rate")));
                }
                return obj("items",items,"recommendationSource","douban");
            }
        } catch (Exception unavailable) {
            System.err.println("Douban recommendations unavailable: " + unavailable.getClass().getSimpleName());
        }
        return obj("items", new JSONArray(), "recommendationSource", "unavailable");
    }

    private JSONObject recommendPlayable(String source, String kind, int start, int size) throws Exception {
        String cacheKey = "playable:" + source + "|" + kind + "|" + start + "|" + size;
        Cached previous = cache.get(cacheKey);
        if (previous != null && System.currentTimeMillis() - previous.at < PROBE_TTL_MS) {
            return new JSONObject(previous.text);
        }
        long deadline = deadlineAfter(13_000);
        Map<String, JSONObject> categories = new LinkedHashMap<>();
        try {
            JSONArray list = fetchJson(add(source, "ac", "list"), true, deadlineAfter(3_500)).optJSONArray("class");
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject category = list.optJSONObject(i);
                    if (category != null && !category.optString("type_id").isEmpty()) {
                        categories.put(category.optString("type_id"), category);
                    }
                }
            }
        } catch (IOException unavailable) {
            System.err.println("Source categories unavailable: " + unavailable.getClass().getSimpleName());
        }
        Set<String> parents = new HashSet<>();
        for (JSONObject category : categories.values()) parents.add(category.optString("type_pid"));
        List<JSONObject> selected = new ArrayList<>();
        for (JSONObject category : categories.values()) {
            if (!parents.contains(category.optString("type_id")) && kind.equals(catalogKind(category, categories))) {
                selected.add(category);
            }
        }
        if (kind.equals("movie")) selected.sort(Comparator.comparingInt(c -> moviePriority(c.optString("type_name"))));

        String page = String.valueOf(start / size + 1);
        List<Callable<JSONArray>> listingTasks = new ArrayList<>();
        long listingDeadline = Math.min(deadline, deadlineAfter(3_500));
        for (JSONObject category : selected.subList(0, Math.min(4, selected.size()))) {
            String url = add(source, "ac", "detail", "t", category.optString("type_id"), "pg", page);
            listingTasks.add(() -> fetchJson(url, true, listingDeadline).optJSONArray("list"));
        }
        if (listingTasks.isEmpty()) {
            String url = add(source, "ac", "detail", "pg", page);
            listingTasks.add(() -> fetchJson(url, true, listingDeadline).optJSONArray("list"));
        }
        List<JSONArray> pages = collect(catalogRequests, listingTasks, listingDeadline, listingTasks.size());
        List<Callable<JSONObject>> probes = new ArrayList<>();
        Set<String> titles = new HashSet<>();
        for (int row = 0; row < 12 && probes.size() < 28; row++) {
            for (JSONArray videos : pages) {
                JSONObject video = videos.optJSONObject(row);
                if (video == null || adult(video) || !kind.equals(catalogKind(video, categories))) continue;
                String title = video.optString("vod_name").trim();
                List<List<String>> lines = playbackLines(video);
                if (title.isEmpty() || lines.isEmpty() || !titles.add(title)) continue;
                String media = lines.get(0).get(0);
                probes.add(() -> checkPlayback(media, deadline) == Availability.PLAYABLE ? video : null);
                if (probes.size() >= 28) break;
            }
        }
        List<JSONObject> confirmed = collect(playbackChecks, probes, deadline, Math.min(size, MAX_RECOMMENDATIONS));
        JSONArray items = new JSONArray();
        for (JSONObject video : confirmed) {
            String rating = video.optString("vod_douban_score", "");
            if (rating.equals("0.0") || rating.equals("0")) rating = "";
            items.put(obj("title", video.optString("vod_name"), "cover", video.optString("vod_pic"), "rating", rating));
        }
        JSONObject result = obj("items", items, "recommendationSource", "playable-source-catalog");
        if (items.length() > 0) cache.put(cacheKey, new Cached(result.toString()));
        return result;
    }

    private static int moviePriority(String name) {
        int priority = MOVIE_GENRES.indexOf(name);
        return priority >= 0 ? priority : MOVIE_GENRES.size();
    }

    private static String catalogKind(JSONObject row, Map<String, JSONObject> categories) {
        String name = row.optString("type_name").trim();
        String id = row.optString("type_id");
        String kind = "";
        for (int depth = 0; depth < 5; depth++) {
            if (name.matches(".*(短剧|爽剧|漫剧|预告|解说|体育|理论|情色|福利|成人).*")) return "";
            if (MOVIE_GENRES.contains(name) || name.endsWith("电影")) kind = "movie";
            else if (name.contains("综艺")) kind = "show";
            else if (name.contains("动漫")) kind = "anime";
            else if (name.equals("连续剧") || name.equals("剧集") || name.endsWith("剧")) kind = "tv";
            JSONObject category = categories.get(id);
            if (category == null) break;
            String parent = category.optString("type_pid");
            if (parent.isEmpty() || parent.equals("0") || parent.equals(id)) break;
            id = parent;
            JSONObject parentCategory = categories.get(id);
            if (parentCategory == null) break;
            name = parentCategory.optString("type_name").trim();
        }
        return kind;
    }

    private static <T> List<T> collect(ExecutorService executor, List<Callable<T>> tasks, long deadline, int limit)
            throws InterruptedException {
        ExecutorCompletionService<T> completion = new ExecutorCompletionService<>(executor);
        Map<Future<T>, Integer> pending = new LinkedHashMap<>();
        List<T> results = new ArrayList<>(Collections.nCopies(tasks.size(), null));
        int accepted = 0;
        try {
            for (int i = 0; i < tasks.size() && System.nanoTime() < deadline; i++) {
                try { pending.put(completion.submit(tasks.get(i)), i); }
                catch (RejectedExecutionException busy) { break; }
            }
            while (!pending.isEmpty() && accepted < limit) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                Future<T> next = completion.poll(remaining, TimeUnit.NANOSECONDS);
                if (next == null) break;
                int index = pending.remove(next);
                try {
                    T value = next.get();
                    if (value != null) {
                        results.set(index, value);
                        accepted++;
                    }
                } catch (ExecutionException ignored) { }
            }
        } finally {
            for (Future<T> future : pending.keySet()) future.cancel(true);
        }
        results.removeAll(Collections.singleton(null));
        return results;
    }

    private JSONObject playlist(String url) throws Exception {
        String text=new String(fetch(url,MAX_UPSTREAM,false),StandardCharsets.UTF_8);
        JSONArray channels=new JSONArray();String name="",group="",logo="";
        for(String line:text.split("\r?\n")) {
            line=line.trim();
            if(line.startsWith("#EXTINF:")) {
                int comma=line.lastIndexOf(',');name=comma>=0?line.substring(comma+1).trim():"频道";
                group=attribute(line,"group-title");logo=attribute(line,"tvg-logo");
            } else if(!line.isEmpty() && !line.startsWith("#") && (line.startsWith("https://") || line.startsWith("http://"))) {
                channels.put(obj("name",name.isEmpty()?"频道":name,"url",line,"group",group,"logo",logo));name="";
            }
        }
        return obj("channels",channels);
    }

    private static String attribute(String line,String key) {
        java.util.regex.Matcher m=java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(key)+"=\"([^\"]*)\"").matcher(line);
        return m.find()?m.group(1):"";
    }
    private static boolean adult(JSONObject o) {
        return o.optString("type_name").matches(".*(伦理|理论片|情色|福利|成人|裏番|里番).*") || o.optBoolean("isAdult",false);
    }

    private Availability checkPlayback(String media, long deadline) {
        PlaybackCheck saved = checkedPlayback.get(media);
        if (saved != null && System.currentTimeMillis() - saved.checkedAt < PROBE_TTL_MS) {
            return saved.availability;
        }
        Availability result = probePlayback(media, Math.min(deadline, deadlineAfter(4_500)));
        if (result != Availability.UNCONFIRMED) checkedPlayback.put(media, new PlaybackCheck(result));
        return result;
    }

    private static Availability probePlayback(String media, long deadline) {
        try {
            URL url = new URL(media);
            for (int depth = 0; depth < 4; depth++) {
                UpstreamReply reply = fetchUpstream(url, 24 * 1024, false, true, deadline);
                if (looksLikeVideo(reply.body)) return Availability.PLAYABLE;
                String text = new String(reply.body, StandardCharsets.UTF_8).trim();
                if (text.startsWith("\uFEFF")) text = text.substring(1);
                if (!text.startsWith("#EXTM3U")) return Availability.UNCONFIRMED;
                String next = "";
                for (String line : text.split("\\r?\\n")) {
                    String candidate = line.trim();
                    if (!candidate.isEmpty() && !candidate.startsWith("#")) {
                        next = candidate;
                        break;
                    }
                }
                if (next.isEmpty()) return Availability.UNCONFIRMED;
                url = new URL(reply.url, next);
            }
        } catch (UpstreamHttpError error) {
            if (error.status == 404 || error.status == 410) return Availability.MISSING;
        } catch (IOException unavailable) { }
        return Availability.UNCONFIRMED;
    }

    private static boolean looksLikeVideo(byte[] data) {
        if (data.length >= 377 && data[0] == 0x47 && data[188] == 0x47 && data[376] == 0x47) return true;
        if (data.length < 8) return false;
        String box = new String(data, 4, 4, StandardCharsets.US_ASCII);
        return box.equals("ftyp") || box.equals("styp") || box.equals("moof") || box.equals("moov");
    }

    private static long deadlineAfter(long millis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private static int remainingTimeout(long deadline, int maximum) throws SocketTimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new SocketTimeoutException("上游请求超时");
        }
        return (int) Math.max(1, Math.min(maximum, TimeUnit.NANOSECONDS.toMillis(remaining)));
    }

    private JSONObject fetchJson(String url,boolean cached) throws Exception {
        return fetchJson(url, cached, deadlineAfter(12_000));
    }

    private JSONObject fetchJson(String url, boolean cached, long deadline) throws Exception {
        Cached old=cache.get(url);
        if(cached && old!=null && System.currentTimeMillis()-old.at<180000) return new JSONObject(old.text);
        String text = new String(fetchUpstream(new URL(url), 3 * 1024 * 1024, false, false, deadline).body,
                StandardCharsets.UTF_8);
        JSONObject value=new JSONObject(text);
        if(cached && text.length()<700000) cache.put(url,new Cached(text));
        return value;
    }
    private static byte[] fetch(String target,int limit,boolean image) throws Exception {
        return fetchUpstream(new URL(target), limit, image, false, deadlineAfter(12_000)).body;
    }

    private static UpstreamReply fetchUpstream(URL url, int limit, boolean image, boolean probe, long deadline)
            throws IOException {
        for(int redirects=0;redirects<5;redirects++) {
            remainingTimeout(deadline, 5000);
            if(!url.getProtocol().equals("https") && !url.getProtocol().equals("http")) throw new IOException("仅支持公开 HTTP/HTTPS 地址");
            if(url.getUserInfo()!=null) throw new IOException("地址不应包含认证信息");
            for(InetAddress address:InetAddress.getAllByName(url.getHost())) {
                byte[] bytes=address.getAddress();int first=bytes[0]&255,second=bytes[1]&255;
                if(address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                        || address.isMulticastAddress() || (bytes.length==4 && (first==0 || first>=224 || (first==100 && second>=64 && second<=127)))
                        || (bytes.length==16 && (first&0xfe)==0xfc)) throw new IOException("仅允许公开网络地址");
            }
            URL encoded = encodePathAndQuery(url);
            HttpURLConnection connection = (HttpURLConnection) encoded.openConnection();
            connection.setConnectTimeout(remainingTimeout(deadline, probe ? 2_500 : 5_000));
            connection.setReadTimeout(remainingTimeout(deadline, probe ? 2_500 : 8_000));
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("User-Agent", probe ? "DpadTV-Android" : UA);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (probe) connection.setRequestProperty("Range", "bytes=0-" + (limit - 1));
            if(image) connection.setRequestProperty("Referer",url.getHost().contains("douban")?"https://movie.douban.com/":url.getProtocol()+"://"+url.getHost()+"/");
            try {
                int code=connection.getResponseCode();
                if(code>=300 && code<400){String location=connection.getHeaderField("Location");if(location==null)throw new IOException("无效跳转");url=new URL(url,location);continue;}
                if(code<200 || code>=300) throw new UpstreamHttpError(code);
                if(image && (connection.getContentType()==null || !connection.getContentType().toLowerCase(Locale.ROOT).startsWith("image/"))) throw new IOException("封面地址没有返回图片");
                try(InputStream input=connection.getInputStream();ByteArrayOutputStream output=new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    while (!probe || output.size() < limit) {
                        remainingTimeout(deadline, 8_000);
                        int read = input.read(buffer, 0, probe ? Math.min(buffer.length, limit - output.size()) : buffer.length);
                        if (read < 0) break;
                        if (output.size() + read > limit) throw new IOException("响应内容过大");
                        output.write(buffer, 0, read);
                    }
                    return new UpstreamReply(encoded, output.toByteArray());
                }
            } finally { connection.disconnect(); }
        }
        throw new IOException("跳转次数过多");
    }

    private static URL encodePathAndQuery(URL url) throws MalformedURLException {
        StringBuilder encoded = new StringBuilder();
        for (byte b : url.getFile().getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c > 0x20 && c < 0x7f) encoded.append((char) c);
            else encoded.append('%').append(Character.forDigit(c >>> 4, 16)).append(Character.forDigit(c & 15, 16));
        }
        return new URL(url.getProtocol(), url.getHost(), url.getPort(), encoded.toString());
    }
    private static Map<String,String> query(String raw) throws Exception {
        Map<String,String> result=new HashMap<>();if(raw==null)return result;
        for(String item:raw.split("&")){String[] pair=item.split("=",2);result.put(URLDecoder.decode(pair[0],"UTF-8"),pair.length>1?URLDecoder.decode(pair[1],"UTF-8"):"");}
        return result;
    }
    private static String add(String base,String... pairs) throws Exception {
        StringBuilder url=new StringBuilder(base);char join=base.contains("?")?'&':'?';
        for(int i=0;i<pairs.length;i+=2){url.append(join).append(URLEncoder.encode(pairs[i],"UTF-8")).append('=').append(URLEncoder.encode(pairs[i+1],"UTF-8"));join='&';}
        return url.toString();
    }
    private static String required(Map<String,String> query,String key) throws IOException {String v=query.get(key);if(v==null||v.isEmpty())throw new IOException("缺少参数 "+key);return v;}
    private static int number(String value,int fallback,int min,int max) {try{return Math.max(min,Math.min(max,Integer.parseInt(value)));}catch(Exception ignored){return fallback;}}
    private static JSONObject obj(Object... pairs) throws Exception {JSONObject value=new JSONObject();for(int i=0;i<pairs.length;i+=2)value.put((String)pairs[i],pairs[i+1]);return value;}
    private static Reply json(JSONObject value) {return new Reply(200,value.toString().getBytes(StandardCharsets.UTF_8),"application/json; charset=utf-8");}
    public synchronized void close() throws IOException {
        running = false;
        if (listener != null) listener.close();
        clients.shutdownNow();
        searches.shutdownNow();
        catalogRequests.shutdownNow();
        playbackChecks.shutdownNow();
        cache.clear();
        checkedPlayback.clear();
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=2) throw new IllegalArgumentException("port config.json");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(InputStream input=new FileInputStream(args[1])){byte[] b=new byte[4096];int n;while((n=input.read(b))>=0)bytes.write(b,0,n);}
        JSONObject config=new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
        ApiServer server=new ApiServer(config.getJSONArray("sources"));server.start(Integer.parseInt(args[0]));
        Runtime.getRuntime().addShutdownHook(new Thread(()->{try{server.close();}catch(Exception ignored){}}));
    }
}
