package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The Explorar, Filmes and Séries tabs: shelves of posters (trending, new, best rated, one per streaming app on the TV,
 * one per genre) from TMDB. Titles come in English with the Portuguese one after them in parentheses when it differs;
 * the score is TMDB's (0-10). Each kind's shelves are saved for 6 hours, so the tabs open at once.
 */
final class Catalog {
    static final class Title {
        int id;
        String kind;                // "movie" or "tv"
        String name = "", local = "", poster = "", year = "", app, pkg;
        float rating;               // 0 = no score yet
        boolean resolved;           // app/pkg already looked up (they stay null when no app on the TV has it)
        String link;                // a search result's own page in its app (Watchmode), once looked up; null: the app's home
        boolean tallPicture;       // a search result with no wide picture: the poster stands in (shown cropped, never stretched)
        String where = "";          // a search result: where it streams, in words ("Netflix · Max"); "" until looked up
        boolean whereKnown;
        boolean asked;              // where() was already started for it (a poster on screen asks once)
        /** The TV's apps that have it (subscription first, then rent or buy): {app key, package, label}; more than one asks where to watch. */
        final List<String[]> options = new ArrayList<>();
        /** Every service that has it in the region, for the chips of a search result: {name, "sub"|"rent"|"buy", "1" when on the TV}. */
        final List<String[]> providers = new ArrayList<>();

        /** "Parasite (Parasita)": English first, the local title after it only when it is different. */
        String display() {
            if (local.isEmpty() || same(name, local)) return name;
            return name + " (" + local + ")";
        }

        String posterUrl() {
            if (poster.startsWith("http")) return poster;       // a show at the theater: its own picture
            return poster.isEmpty() ? null : "https://image.tmdb.org/t/p/w500" + poster;
        }

        /** A show at the Teatro Claro (not a movie or series): `year` holds its dates, `where` its kind, `link` its ticket page. */
        boolean stage() {
            return STAGE.equals(kind);
        }
    }

    static final class Shelf {
        String title;
        List<Title> items = new ArrayList<>();
    }

    interface Listener { void onCatalog(); }

    private static final long STALE = 6 * 3600_000L;
    private static final int VERSION = 14, MAX = 20;     // 14: Claro tv+ and Paramount+ through it; 13: the classics by decade; 12: the shelves in blocks (new, best, apps, collections, genres), genres may repeat titles; 10, 11: asked again once (the shelves, and Filmes and Séries, load in parallel now); 9: each title on one shelf only, the apps in the shelf's order, the shelves reordered; 8: the classic series without cartoons; 7: the classic series of each app; 6: the Argentine and Brazilian shelves by rating; 5: Argentine and Brazilian shelves by the country's language and titles (4: the cinema shelf and marks; 3: the classics)
    private static final String[] KINDS = {"all", "movie", "tv"};
    private static final int ANIMATION = 16;
    private static Catalog instance;

    static synchronized Catalog get(Context c) {
        if (instance == null) instance = new Catalog(c.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final Recs recs;
    private final SharedPreferences cache;
    // Filmes and Séries load side by side: one after the other, the tab opened second waited for the first
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    // The first page of every shelf is asked all at once (one after another, a tab took a minute or two to fill); the
    // shelves are then put together in order, each taking its answers from here
    private static final ExecutorService AHEAD = Executors.newFixedThreadPool(8);
    private final Map<String, java.util.concurrent.Future<JSONObject>> pending = new java.util.concurrent.ConcurrentHashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, List<Shelf>> shelves = new HashMap<>();
    private final Map<String, Long> loadedAt = new HashMap<>();
    private final Map<String, Boolean> fetching = new HashMap<>();
    private final Map<String, Long> failedAt = new HashMap<>();
    private volatile Listener listener;
    /** TMDB ids of the movies now in the region's cinemas (3 pages of "now playing"); saved with the shelves. */
    private volatile java.util.Set<Integer> cinema = new java.util.HashSet<>();

    /** Whether the title is a movie now showing in the cinemas. */
    boolean inCinemas(Title t) {
        return "movie".equals(t.kind) && cinema.contains(t.id);
    }

    private void fetchCinema() {
        try {
            java.util.Set<Integer> ids = new java.util.HashSet<>();
            for (int page = 1; page <= 3; page++) {
                JSONArray results = recs.get("/movie/now_playing?region=" + Recs.REGION + "&page=" + page + "&language=en-US").getJSONArray("results");
                for (int i = 0; i < results.length(); i++) ids.add(results.getJSONObject(i).optInt("id"));
            }
            if (ids.isEmpty()) return;
            cinema = ids;
            StringBuilder sb = new StringBuilder();
            for (int id : ids) sb.append(sb.length() == 0 ? "" : ",").append(id);
            cache.edit().putString("cinema", sb.toString()).apply();
        } catch (Exception e) {
            AppLog.w("catalog cinema: " + e.getMessage());
        }
    }

    private Catalog(Context c) {
        context = c;
        recs = Recs.get(c);
        cache = c.getSharedPreferences("catalog", Context.MODE_PRIVATE);
        if (cache.getInt("version", 0) != VERSION) cache.edit().clear().putInt("version", VERSION).apply();
        for (String id : cache.getString("cinema", "").split(",")) {
            try {
                if (!id.isEmpty()) cinema.add(Integer.parseInt(id));
            } catch (NumberFormatException ignored) {
            }
        }
        for (String kind : KINDS) {
            try {
                String saved = cache.getString("shelves-" + kind, null);
                if (saved != null) {
                    shelves.put(kind, parse(new JSONArray(saved)));
                    loadedAt.put(kind, cache.getLong("at-" + kind, 0));
                }
            } catch (Exception ignored) {
            }
        }
    }

    void setListener(Listener l) { listener = l; }

    /** The kind's shelves ("all", "movie" or "tv"); fetches in the background when there are none or they are old. */
    synchronized List<Shelf> shelves(String kind) {
        List<Shelf> list = tmdbShelves(kind);
        if (!kind.equals("movie")) return list;
        // Filmes also has the Teatro Claro's program (it needs no TMDB key), after the cinemas
        long now = System.currentTimeMillis();
        if ((stage == null || now - stageAt > STALE || now < stageAt) && !stageFetching && now - stageFailedAt > 5 * 60_000L) {
            stageFetching = true;
            io.execute(new Runnable() {
                @Override public void run() {
                    fetchStage();
                }
            });
        }
        Shelf s = stage;
        if (s == null || s.items.isEmpty()) return list;
        List<Shelf> out = new ArrayList<>(list);
        int at = Math.min(2, out.size());      // right after the cinemas, where they are
        for (int i = 0; i < out.size(); i++) if (out.get(i).title.equals("Em cartaz nos cinemas")) at = i + 1;
        out.add(at, s);
        return out;
    }

    // MARK: - Teatro Claro (Rio de Janeiro)

    static final String STAGE = "stage";
    private static final String STAGE_PAGE = "https://uhuu.com/v/teatroclarorio-256";
    private volatile Shelf stage;
    private long stageAt, stageFailedAt;
    private boolean stageFetching;

    /**
     * The theater's program from its ticket site (Uhuu): the page carries each show as JSON inside its scripts. Talks and
     * courses, cancelled shows and the ones already over are left out; the rest go by their first date.
     */
    private void fetchStage() {
        try {
            String html = page(STAGE_PAGE);
            Shelf shelf = new Shelf();
            shelf.title = "No Teatro Claro RJ";
            java.util.Set<String> seen = new java.util.HashSet<>();
            java.text.SimpleDateFormat in = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            in.setTimeZone(java.util.TimeZone.getTimeZone("America/Sao_Paulo"));
            long now = System.currentTimeMillis();
            String key = "\"url_landing_page\":\"";
            for (int at = html.indexOf(key); at >= 0; at = html.indexOf(key, at + key.length())) {
                JSONObject o = objectAround(html, at);
                if (o == null) continue;
                String url = o.optString("url_landing_page", "");
                String category = o.optString("categoria_nome", "");
                if (url.isEmpty() || !seen.add(url) || o.optBoolean("b_cancelado") || category.equals("Palestra")
                        || category.equals("Curso") || category.equals("Oficina")) continue;
                long first, last;
                try {
                    first = in.parse(o.optString("dt_primeira_apresentacao")).getTime();
                    last = in.parse(o.optString("dt_ultima_apresentacao", o.optString("dt_primeira_apresentacao"))).getTime();
                } catch (Exception e) {
                    continue;
                }
                if (last < now - 3 * 3600_000L) continue;
                Title t = new Title();
                t.id = o.optInt("evento_id", o.optInt("id"));
                t.kind = STAGE;
                t.name = o.optString("evento_nome", "").trim();
                String picture = o.optString("imagem_mobile", "");     // 510×310, close to the cards' 16:9
                if (picture.isEmpty() || "null".equals(picture)) picture = o.optString("imagem_wide", "");
                if (t.name.isEmpty() || picture.isEmpty() || "null".equals(picture)) continue;
                t.poster = picture;
                t.year = stageDates(first, last);
                t.where = category;
                t.link = url;
                t.resolved = true;
                t.whereKnown = true;
                shelf.items.add(t);
            }
            stage = shelf;
            stageAt = System.currentTimeMillis();
        } catch (Exception e) {
            AppLog.w("catalog stage: " + e.getMessage());
            stageFailedAt = System.currentTimeMillis();
        } finally {
            stageFetching = false;
            notifyListener();
        }
    }

    /** "sáb 28/11 · 20h" for one day, "5/12 a 20/12" for a season. */
    static String stageDates(long first, long last) {
        java.util.TimeZone rio = java.util.TimeZone.getTimeZone("America/Sao_Paulo");
        java.text.SimpleDateFormat day = new java.text.SimpleDateFormat("d/MM", Locale.US);
        day.setTimeZone(rio);
        if (day.format(first).equals(day.format(last))) {
            java.text.SimpleDateFormat week = new java.text.SimpleDateFormat("EEE", new Locale("pt", "BR"));
            week.setTimeZone(rio);
            Calendar c = Calendar.getInstance(rio);
            c.setTimeInMillis(first);
            int m = c.get(Calendar.MINUTE);
            String w = week.format(first).replace(".", "");
            return w + " " + day.format(first) + " · " + c.get(Calendar.HOUR_OF_DAY) + "h" + (m == 0 ? "" : String.format(Locale.US, "%02d", m));
        }
        return day.format(first) + " a " + day.format(last);
    }

    /** The JSON object that holds the text at `at` (the nearest "{" before it whose object reaches past it), or null. */
    private static JSONObject objectAround(String s, int at) {
        int from = at;
        for (int tries = 0; tries < 400; tries++) {
            from = s.lastIndexOf('{', from - 1);
            if (from < 0) return null;
            int end = matching(s, from);
            if (end > at) {
                try {
                    return new JSONObject(s.substring(from, end + 1));
                } catch (Exception e) {
                    // a "{" inside some text: try the one before
                }
            }
        }
        return null;
    }

    private static String page(String url) throws java.io.IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android; TV) FreeMyTV");
        try {
            if (c.getResponseCode() != 200) throw new java.io.IOException("HTTP " + c.getResponseCode());
            try (java.io.InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                return out.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    /** Where the object opened at `from` closes (strings skipped), or -1. */
    private static int matching(String s, int from) {
        int depth = 0;
        boolean inString = false, escaped = false;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private List<Shelf> tmdbShelves(String kind) {
        List<Shelf> list = shelves.get(kind);
        Long at = loadedAt.get(kind);
        long now = System.currentTimeMillis();
        boolean stale = list == null || at == null || now - at > STALE || now < at;
        Long failed = failedAt.get(kind);
        boolean waiting = failed != null && now - failed < 5 * 60_000L && now >= failed;
        if (stale && Recs.hasKey(context) && !Boolean.TRUE.equals(fetching.get(kind)) && !waiting) {
            fetching.put(kind, true);
            io.execute(new Runnable() {
                @Override public void run() {
                    fetch(kind);
                }
            });
        }
        return list == null ? new ArrayList<Shelf>() : list;
    }

    private void fetch(String kind) {
        long started = System.currentTimeMillis();
        try {
            if (!kind.equals("tv")) fetchCinema();
            Map<Integer, String[]> services = services();
            StringBuilder all = new StringBuilder();
            for (int id : services.keySet()) all.append(all.length() == 0 ? "" : "|").append(id);
            List<Shelf> out = new ArrayList<>();
            // A refresh keeps the whole old list on screen until the new one is done: filled shelf by shelf, it ended a few
            // shelves down and Down fell to the apps. Only an empty tab fills up as the shelves come.
            boolean partial;
            synchronized (this) {
                List<Shelf> had = shelves.get(kind);
                partial = had == null || had.isEmpty();
            }
            java.util.Set<String> shown = new java.util.HashSet<>();     // each title on one shelf only, the first it comes on
            List<String[]> specs = specs(kind, services, all.toString());
            for (String[] spec : specs) {
                for (final String path : paths(spec, 1)) {
                    pending.put(path, AHEAD.submit(new java.util.concurrent.Callable<JSONObject>() {
                        @Override public JSONObject call() throws Exception {
                            return recs.get(path);
                        }
                    }));
                }
            }
            for (String[] spec : specs) {
                // A genre shelf may repeat what is above it: without its most popular titles (already on the apps' shelves)
                // Drama, Mistério, Ficção científica and Aventura came out empty and were left out
                boolean genre = spec[2].contains("&with_genres=");
                Shelf shelf = build(spec, services, genre ? new java.util.HashSet<String>() : shown);
                if (shelf != null && shelf.items.size() >= 4) {
                    if (!genre) for (Title t : shelf.items) shown.add(t.kind + t.id);
                    out.add(shelf);
                    if (partial) {
                        synchronized (this) {
                            shelves.put(kind, new ArrayList<>(out));
                        }
                        notifyListener();
                    }
                }
            }
            for (String[] spec : specs) for (String path : paths(spec, 1)) pending.remove(path);      // this tab's, not the other's
            if (out.isEmpty()) throw new java.io.IOException("TMDB returned no titles");
            synchronized (this) {
                shelves.put(kind, out);
                loadedAt.put(kind, System.currentTimeMillis());
                failedAt.remove(kind);
            }
            save(kind, out);
            StringBuilder names = new StringBuilder();
            for (Shelf sh : out) names.append(names.length() == 0 ? "" : " | ").append(sh.title);
            AppLog.w("catalog " + kind + ": " + out.size() + " shelves in " + (System.currentTimeMillis() - started) / 1000 + " s: " + names);
        } catch (Exception e) {
            AppLog.w("catalog " + kind + ": " + e.getMessage());
            synchronized (this) {
                failedAt.put(kind, System.currentTimeMillis());
            }
        } finally {
            synchronized (this) {
                fetching.put(kind, false);
            }
            notifyListener();
        }
    }

    /** The TV's streaming apps that TMDB lists in the region: TMDB provider id → {name, app key, package}. One entry per app. */
    private Map<Integer, String[]> services() throws Exception {
        Map<Integer, String[]> out = new LinkedHashMap<>();
        java.util.Set<String> apps = new java.util.HashSet<>();
        JSONArray providers = recs.get("/watch/providers/movie?language=en-US&watch_region=" + Recs.REGION).getJSONArray("results");
        for (int i = 0; i < providers.length(); i++) {
            JSONObject o = providers.getJSONObject(i);
            String[] s = recs.service(o.optString("provider_name"), o.optInt("provider_id"));
            if (s != null && recs.installed(s[2]) && apps.add(s[1])) out.put(o.getInt("provider_id"), s);
        }
        // In the order of the apps on the home screen's shelf (TMDB's own order looks random); apps not on it after them
        final List<String> shelf = HomeApps.shelfPackages(context);
        List<Map.Entry<Integer, String[]>> entries = new ArrayList<>(out.entrySet());
        java.util.Collections.sort(entries, new java.util.Comparator<Map.Entry<Integer, String[]>>() {
            @Override public int compare(Map.Entry<Integer, String[]> a, Map.Entry<Integer, String[]> b) {
                return Integer.compare(rank(shelf, a.getValue()[2]), rank(shelf, b.getValue()[2]));
            }
        });
        Map<Integer, String[]> sorted = new LinkedHashMap<>();
        for (Map.Entry<Integer, String[]> e : entries) sorted.put(e.getKey(), e.getValue());
        return sorted;
    }

    private static int rank(List<String> shelf, String pkg) {
        int i = shelf.indexOf(pkg);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    /** Whether the tab's shelves are being fetched (more may still come). */
    synchronized boolean loading(String kind) {
        return Boolean.TRUE.equals(fetching.get(kind));
    }

    /** {label, kind ("all", "movie", "tv"), path with {kind} for the media type, app key or ""}. */
    private List<String[]> specs(String kind, Map<Integer, String[]> services, String allIds) {
        List<String[]> out = new ArrayList<>();
        boolean hide = Config.HIDE_ANIMATION;
        String region = "&watch_region=" + Recs.REGION + "&with_watch_monetization_types=flatrate&include_adult=false";
        String mine = allIds.isEmpty() ? "" : "&with_watch_providers=" + enc(allIds) + region;
        String noToons = hide ? "&without_genres=" + ANIMATION : "";
        String movieNew = "&primary_release_date.gte=" + day(-120) + "&primary_release_date.lte=" + day(0);
        String tvNew = "&air_date.gte=" + day(-60) + "&air_date.lte=" + day(0);
        if (kind.equals("all")) {
            out.add(new String[] {"Em alta esta semana", "all", "/trending/all/week?x=1", ""});
            if (!mine.isEmpty()) {
                out.add(new String[] {"Novidades", "both", "/discover/{kind}?sort_by=popularity.desc&vote_count.gte=20" + mine + noToons + "{new}", ""});
                out.add(new String[] {"Populares nos seus apps", "both", "/discover/{kind}?sort_by=popularity.desc&vote_count.gte=100" + mine + noToons, ""});
                out.add(new String[] {"Mais bem avaliados", "both", "/discover/{kind}?sort_by=vote_average.desc&vote_count.gte=3000" + mine + noToons, ""});
            }
            for (String[] s : services.values()) {
                out.add(new String[] {"Na " + Recs.nameOf(s[1]), "both",
                        "/discover/{kind}?sort_by=popularity.desc&vote_count.gte=100&with_watch_providers=" + providerOf(services, s[1]) + region + noToons, s[1]});
            }
        } else {
            boolean movie = kind.equals("movie");
            out.add(new String[] {"Em alta esta semana", kind, "/trending/{kind}/week?x=1", ""});
            if (!mine.isEmpty()) {
                // What's new right after what's trending, then the popular and the best rated, then each app, then the genres
                out.add(new String[] {movie ? "Lançamentos" : "Novos episódios", kind,
                        "/discover/{kind}?sort_by=popularity.desc&vote_count.gte=20" + mine + noToons + "{new}", ""});
                out.add(new String[] {"Populares nos seus apps", kind, "/discover/{kind}?sort_by=popularity.desc&vote_count.gte=100" + mine + noToons, ""});
                out.add(new String[] {"Mais bem avaliados", kind, "/discover/{kind}?sort_by=vote_average.desc&vote_count.gte=" + (movie ? 3000 : 1500) + mine + noToons, ""});
            }
            for (String[] s : services.values()) {
                out.add(new String[] {"Na " + Recs.nameOf(s[1]), kind,
                        "/discover/{kind}?sort_by=popularity.desc&vote_count.gte=100&with_watch_providers=" + providerOf(services, s[1]) + region + noToons, s[1]});
            }
            if (!movie) {
                // The classic series of each app: well known (500 votes or more), begun up to 2015, the best rated first;
                // no cartoons or anime (they took the first places: One Piece before The Sopranos)
                for (String[] s : services.values()) {
                    out.add(new String[] {"Séries clássicas na " + Recs.nameOf(s[1]), kind,
                            "/discover/{kind}?sort_by=vote_average.desc&vote_count.gte=500&first_air_date.lte=2015-12-31&without_genres=" + ANIMATION
                                    + "&with_watch_providers=" + providerOf(services, s[1]) + region, s[1]});
                }
            }
            if (movie) {
                out.add(mine.isEmpty() ? 1 : 2, new String[] {"Em cartaz nos cinemas", kind, "/movie/now_playing?region=" + Recs.REGION, ""});    // after the new releases
                // The collections, nearest first: the country's films, its neighbor's, then the classics decade by decade
                // The best rated first (among the films with 100 votes or more), in Spanish like the country's films, whichever app has them: a film that
                // isn't in the TV's apps still shows (and says where it is on OK). Only Spanish-language films: TMDB also lists
                // foreign productions shot or co-produced there (Highlander II, Carandiru).
                out.add(new String[] {"Filmes brasileiros", kind, "/discover/{kind}?sort_by=vote_average.desc&vote_count.gte=50&with_origin_country=BR&with_original_language=pt"
                        + (mine.isEmpty() ? "&watch_region=" + Recs.REGION : mine) + noToons, ""});
                out.add(new String[] {"Filmes argentinos", kind, "/discover/{kind}?sort_by=vote_average.desc&vote_count.gte=100&with_origin_country=AR&with_original_language=es"
                        + noToons, ""});
                String base = "/discover/{kind}?sort_by=vote_average.desc" + (mine.isEmpty() ? "&watch_region=" + Recs.REGION : mine) + noToons;
                // The best rated of each decade, the latest first (the 2020s are in Lançamentos and Mais bem avaliados); fewer votes
                // asked of the older ones, which had fewer people rating them
                String[][] decades = {{"Anos 2010", "2010", "2019", "3000"}, {"Anos 2000", "2000", "2009", "3000"}, {"Anos 90", "1990", "1999", "2000"},
                        {"Anos 80", "1980", "1989", "1500"}, {"Anos 70", "1970", "1979", "1000"}, {"Antes de 1970", "", "1969", "1000"}};
                for (String[] d : decades) {
                    out.add(new String[] {d[0], kind, base + "&vote_count.gte=" + d[3] + (d[1].isEmpty() ? "" : "&primary_release_date.gte=" + d[1] + "-01-01")
                            + "&primary_release_date.lte=" + d[2] + "-12-31", ""});
                }
            }
            // The genres last, kin next to kin (action and adventure, comedy and romance, the dark ones, the imagined ones)
            Object[][] genres = movie
                    ? new Object[][] {{"Ação", 28}, {"Aventura", 12}, {"Comédia", 35}, {"Romance", 10749}, {"Drama", 18}, {"Suspense", 53},
                        {"Terror", 27}, {"Crime", 80}, {"Ficção científica", 878}, {"Fantasia", 14}, {"Animação", ANIMATION}, {"Documentários", 99}}
                    : new Object[][] {{"Drama", 18}, {"Comédia", 35}, {"Crime", 80}, {"Mistério", 9648}, {"Ação e aventura", 10759},
                        {"Ficção científica e fantasia", 10765}, {"Animação", ANIMATION}, {"Infantil", 10762}, {"Documentários", 99}, {"Reality", 10764}};
            for (Object[] g : genres) {
                if (hide && (Integer) g[1] == ANIMATION) continue;
                out.add(new String[] {(String) g[0], kind, "/discover/{kind}?sort_by=popularity.desc&vote_count.gte=100&with_genres=" + g[1]
                        + (mine.isEmpty() ? "&watch_region=" + Recs.REGION : mine) + noToons, ""});
            }
        }
        for (String[] s : out) s[2] = s[2].replace("{new}", "");   // replaced per kind in build()
        return withNew(out, movieNew, tvNew);
    }

    /** Marks the "new releases" shelves: build() adds the movie or TV date filter by media type. */
    private List<String[]> withNew(List<String[]> list, String movieNew, String tvNew) {
        for (String[] s : list) {
            if (s[0].equals("Novidades") || s[0].equals("Lançamentos") || s[0].equals("Novos episódios")) {
                s[2] = s[2] + "{movie:" + movieNew + "}{tv:" + tvNew + "}";
            }
        }
        return list;
    }

    private static String providerOf(Map<Integer, String[]> services, String app) {
        StringBuilder ids = new StringBuilder();
        for (Map.Entry<Integer, String[]> e : services.entrySet()) {
            if (e.getValue()[1].equals(app)) ids.append(ids.length() == 0 ? "" : "|").append(e.getKey());
        }
        return enc(ids.toString());
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return s;
        }
    }

    /** A shelf with fewer new titles than this (once the ones of the shelves above are left out) asks TMDB's next page. */
    private static final int FULL = 12, PAGES = 3;

    /**
     * One shelf: the English and the Portuguese answer of each media type, merged by id. Titles already on a shelf above
     * (`shown`) are left out, so each title shows once in the tab; when that leaves the shelf short, the next pages fill it.
     */
    private Shelf build(String[] spec, Map<Integer, String[]> services, java.util.Set<String> shown) {
        try {
            Shelf shelf = new Shelf();
            shelf.title = spec[0];
            java.util.Set<String> seen = new java.util.HashSet<>(shown);
            for (int page = 1; page <= PAGES && shelf.items.size() < FULL; page++) {
                int before = shelf.items.size();
                boolean more = addPage(shelf, spec, services, seen, page);
                if (!more || (page > 1 && shelf.items.size() == before)) break;
            }
            return shelf;
        } catch (Exception e) {
            AppLog.w("catalog shelf " + spec[0] + ": " + e.getMessage());
            return null;
        }
    }

    /** The media types a shelf asks: both, one, or the mixed trending list. */
    private static String[] kinds(String[] spec) {
        return spec[1].equals("both") ? new String[] {"movie", "tv"} : spec[1].equals("all") ? new String[] {"all"} : new String[] {spec[1]};
    }

    /** The shelf's request for one media type and page, without the language. */
    private static String path(String[] spec, String k, int page) {
        String path = spec[2].replace("{kind}", k) + (page > 1 ? "&page=" + page : "");
        return path.replaceAll("\\{movie:([^}]*)\\}", k.equals("movie") ? "$1" : "").replaceAll("\\{tv:([^}]*)\\}", k.equals("tv") ? "$1" : "");
    }

    /** Every request one page of the shelf makes: English and Portuguese for each media type. */
    private static List<String> paths(String[] spec, int page) {
        List<String> out = new ArrayList<>();
        for (String k : kinds(spec)) {
            out.add(path(spec, k, page) + "&language=en-US");
            out.add(path(spec, k, page) + "&language=pt-BR");
        }
        return out;
    }

    /** TMDB's answer: the one asked ahead if there is one, else asked now. */
    private JSONObject tmdb(String path) throws Exception {
        java.util.concurrent.Future<JSONObject> ahead = pending.remove(path);
        if (ahead != null) {
            try {
                return ahead.get(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                ahead.cancel(true);     // failed or too slow: asked once more below
            }
        }
        return recs.get(path);
    }

    /** Adds one page of TMDB's answer to the shelf (titles not in `seen`). False when TMDB had nothing on that page. */
    private boolean addPage(Shelf shelf, String[] spec, Map<Integer, String[]> services, java.util.Set<String> seen, int page) throws Exception {
        {
            List<List<Title>> lists = new ArrayList<>();
            boolean any = false;
            for (String k : kinds(spec)) {
                String path = path(spec, k, page);
                JSONArray en = tmdb(path + "&language=en-US").getJSONArray("results");
                JSONArray pt = tmdb(path + "&language=pt-BR").getJSONArray("results");
                any |= en.length() > 0;
                Map<Integer, String> local = new HashMap<>();
                for (int i = 0; i < pt.length(); i++) {
                    JSONObject o = pt.getJSONObject(i);
                    local.put(o.optInt("id"), o.optString(isMovie(o, k) ? "title" : "name"));
                }
                List<Title> list = new ArrayList<>();
                for (int i = 0; i < en.length() && list.size() < MAX; i++) {
                    JSONObject o = en.getJSONObject(i);
                    String poster = o.optString("backdrop_path", "");     // the wide picture of the title (the cards are 16:9)
                    if (poster.isEmpty() || "null".equals(poster)) continue;
                    if (Config.HIDE_ANIMATION && animated(o)) continue;
                    boolean movie = isMovie(o, k);
                    Title t = new Title();
                    t.id = o.optInt("id");
                    t.kind = movie ? "movie" : "tv";
                    t.name = o.optString(movie ? "title" : "name");
                    String l = local.get(t.id);
                    t.local = l == null ? "" : l;
                    // The country's own films: Argentine ones by their Spanish title with the Portuguese one in parentheses,
                    // Brazilian ones by their Portuguese title only.
                    String original = o.optString("original_title", "");
                    if (spec[0].equals("Filmes argentinos") && !original.isEmpty()) {
                        t.name = original;
                    } else if (spec[0].equals("Filmes brasileiros")) {
                        t.name = !t.local.isEmpty() ? t.local : !original.isEmpty() ? original : t.name;
                        t.local = "";
                    }
                    t.poster = poster;
                    String date = o.optString(movie ? "release_date" : "first_air_date", "");
                    t.year = date.length() >= 4 ? date.substring(0, 4) : "";
                    t.rating = o.optInt("vote_count") >= 10 ? (float) o.optDouble("vote_average", 0) : 0;
                    if (!spec[3].isEmpty()) {
                        for (String[] s : services.values()) {
                            if (!s[1].equals(spec[3])) continue;
                            t.app = s[1];
                            t.pkg = s[2];
                            break;
                        }
                        t.resolved = t.pkg != null;
                    }
                    list.add(t);
                }
                lists.add(list);
            }
            // Movies and shows alternate on the mixed shelves.
            for (int i = 0; i < MAX; i++) {
                for (List<Title> list : lists) {
                    if (i < list.size() && shelf.items.size() < MAX && seen.add(list.get(i).kind + list.get(i).id)) shelf.items.add(list.get(i));
                }
            }
            return any;
        }
    }

    private static boolean isMovie(JSONObject o, String k) {
        return k.equals("all") ? "movie".equals(o.optString("media_type")) : k.equals("movie");
    }

    private static boolean animated(JSONObject o) {
        JSONArray genres = o.optJSONArray("genre_ids");
        for (int i = 0; genres != null && i < genres.length(); i++) if (genres.optInt(i) == ANIMATION) return true;
        return false;
    }

    private static String day(int offset) {
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, offset);
        return String.format(Locale.US, "%04d-%02d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
    }

    private static boolean same(String a, String b) {
        return norm(a).equals(norm(b));
    }

    private static String norm(String s) {
        String d = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD);
        return d.replaceAll("\\p{M}", "").replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
    }

    // MARK: - Where to watch

    interface Resolved { void done(Title t, boolean found); }

    /** Finds which of the TV's apps has the title (when the shelf didn't say), then calls back on the main thread. */
    void resolve(final Title t, final Resolved r) {
        final Runnable answer = new Runnable() {
            @Override public void run() {
                r.done(t, t.pkg != null);
            }
        };
        if (t.resolved) {
            main.post(answer);
            return;
        }
        io.execute(new Runnable() { @Override public void run() {
            try {
                JSONObject o = recs.get("/" + t.kind + "/" + t.id + "/watch/providers");
                JSONObject br = o.optJSONObject("results") == null ? null : o.getJSONObject("results").optJSONObject(Recs.REGION);
                JSONArray flat = br == null ? null : br.optJSONArray("flatrate");
                for (int i = 0; flat != null && i < flat.length() && t.pkg == null; i++) {
                    String[] s = recs.service(flat.getJSONObject(i).optString("provider_name"), flat.getJSONObject(i).optInt("provider_id"));
                    if (s != null && recs.installed(s[2])) {
                        t.app = s[1];
                        t.pkg = s[2];
                    }
                }
                t.resolved = true;
            } catch (Exception e) {
                AppLog.w("catalog resolve: " + e.getMessage());
            }
            main.post(answer);
        } });
    }

    // MARK: - Search (TMDB's multi search, then where each result streams in the region)

    interface Found { void onTitles(List<Title> titles); }

    private final ExecutorService searcher = Executors.newSingleThreadExecutor();
    private int searchGen;

    /**
     * Searches movies and shows by name. Calls back on the main thread with the results as soon as they arrive, then again
     * each time one learns where it streams (the first 8). A newer search makes the older one stop calling back.
     */
    void search(final String query, final Found cb) {
        final int gen;
        synchronized (this) {
            gen = ++searchGen;
        }
        if (query.trim().isEmpty()) {
            main.post(new Runnable() { @Override public void run() { cb.onTitles(new ArrayList<Title>()); } });
            return;
        }
        searcher.execute(new Runnable() { @Override public void run() {
            final List<Title> out = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            try {
                String q = java.net.URLEncoder.encode(query.trim(), "UTF-8");
                // First the titles that START with what was typed ("AMELI" finds Amélie): TMDB only matches whole words, and its
                // all-in-one search is flooded with people. Watchmode's autocomplete knows the beginnings of names.
                if (query.trim().length() >= 3) {
                    try {
                        JSONArray names = recs.autocomplete(query.trim());
                        for (int i = 0; names != null && i < names.length() && out.size() < 6; i++) {
                            JSONObject n = names.getJSONObject(i);
                            String type = n.optString("tmdb_type");
                            if (!n.optString("result_type").equals("title") || !(type.equals("movie") || type.equals("tv")) || n.optInt("tmdb_id") == 0) continue;
                            if (!seen.add(type + n.optInt("tmdb_id"))) continue;
                            Title t = titleFrom(recs.get("/" + type + "/" + n.optInt("tmdb_id") + "?language=" + Recs.lang()), type);
                            if (t != null) out.add(t);
                        }
                    } catch (Exception e) {
                        AppLog.w("catalog autocomplete: " + e.getMessage());
                    }
                }
                tmdbSearch(q, out, seen);
            } catch (Exception e) {
                AppLog.w("catalog search: " + e.getMessage());
            }
            if (!current(gen)) return;
            main.post(new Runnable() { @Override public void run() { if (current(gen)) cb.onTitles(new ArrayList<>(out)); } });
            for (int i = 0; i < out.size() && i < 8; i++) {
                if (!current(gen)) return;
                fillWhere(out.get(i));
                main.post(new Runnable() { @Override public void run() { if (current(gen)) cb.onTitles(new ArrayList<>(out)); } });
            }
        } });
    }

    /** Adds TMDB's movies and shows for the (already encoded) text to `out`, up to 12, alternating the two lists. */
    private void tmdbSearch(String q, List<Title> out, java.util.Set<String> seen) throws Exception {
        JSONArray movies = recs.get("/search/movie?query=" + q + "&include_adult=false&language=" + Recs.lang()).getJSONArray("results");
        JSONArray shows = recs.get("/search/tv?query=" + q + "&include_adult=false&language=" + Recs.lang()).getJSONArray("results");
        for (int i = 0; i < 12 && out.size() < 12; i++) {
            for (int k = 0; k < 2; k++) {
                JSONArray list = k == 0 ? movies : shows;
                String type = k == 0 ? "movie" : "tv";
                if (i >= list.length() || out.size() >= 12) continue;
                JSONObject o = list.getJSONObject(i);
                if (!seen.add(type + o.optInt("id"))) continue;
                Title t = titleFrom(o, type);
                if (t != null) out.add(t);
            }
        }
    }

    /** A search result from TMDB's movie or show record (a list entry or the full record), or null without an id. */
    private static Title titleFrom(JSONObject o, String type) {
        if (o.optInt("id") == 0) return null;
        Title t = new Title();
        t.id = o.optInt("id");
        t.kind = type;
        t.name = o.optString(type.equals("movie") ? "title" : "name");
        // The wide picture, like the shelves' (a poster is tall: it would be stretched or cut in the same box)
        String wide = o.optString("backdrop_path", ""), tall = o.optString("poster_path", "");
        if ("null".equals(wide)) wide = "";
        if ("null".equals(tall)) tall = "";
        t.poster = !wide.isEmpty() ? wide : tall;
        t.tallPicture = t.poster.equals(tall) && !t.poster.equals(wide);
        String date = o.optString(type.equals("movie") ? "release_date" : "first_air_date");
        t.year = date.length() >= 4 ? date.substring(0, 4) : "";
        t.rating = (float) o.optDouble("vote_average", 0);
        return t;
    }

    /** Looks up the title's own page in its app (needs the Watchmode key), then calls `done` on the main thread; t.link stays null without one. */
    void link(final Title t, final Runnable done) {
        if (Recs.CLARO_TV.equals(t.pkg)) {       // no link to a title there (a Paramount+ address would make the opening fail)
            main.post(done);
            return;
        }
        if (t.link != null || !recs.linksOn()) {
            if (t.link == null && "prime".equals(t.app)) t.link = "https://app.primevideo.com/search?phrase=" + android.net.Uri.encode(t.name);
            main.post(done);
            return;
        }
        searcher.execute(new Runnable() { @Override public void run() {
            t.link = recs.titleLink(t.kind, t.id, t.app);
            // No page of its own in Prime Video (a channel's title, as Paramount+'s): its search, where it is the first card
            if (t.link == null && "prime".equals(t.app)) t.link = "https://app.primevideo.com/search?phrase=" + android.net.Uri.encode(t.name);
            main.post(done);
        } });
    }

    private synchronized boolean current(int gen) {
        return gen == searchGen;
    }

    /** Looks up where the title streams (and which of the TV's apps has it), in words and in app/pkg. */
    private void fillWhere(Title t) {
        if (t.whereKnown) return;
        try {
            JSONObject o = recs.get("/" + t.kind + "/" + t.id + "/watch/providers");
            JSONObject br = o.optJSONObject("results") == null ? null : o.getJSONObject("results").optJSONObject(Recs.REGION);
            List<String> subscription = new ArrayList<>(), other = new ArrayList<>();
            JSONArray flat = br == null ? null : br.optJSONArray("flatrate");
            for (int i = 0; flat != null && i < flat.length(); i++) {
                JSONObject p = flat.getJSONObject(i);
                String name = p.optString("provider_name");
                if (subscription.contains(name)) continue;
                // "Paramount+ Amazon Channel": a channel subscribed inside Prime Video, which is what opens it (Dexter: Resurrection)
                String[] host = channelHost(name);
                if (host != null) {
                    if (!recs.installed(host[2])) continue;
                    String label = channelName(name) + " no " + Recs.nameOf(host[1]);
                    if (!subscription.contains(label)) subscription.add(0, label);      // on the TV: first
                    addProvider(t, label, "sub", true);
                    if (t.pkg == null) {
                        t.app = host[1];
                        t.pkg = host[2];
                    }
                    addOption(t, host, " (canal " + channelName(name) + ")");
                    continue;
                }
                if (name.toLowerCase(Locale.ROOT).contains(" channel")) continue;
                String[] s = recs.service(name, p.optInt("provider_id"));
                boolean mine = s != null && recs.installed(s[2]);
                if (mine) subscription.add(0, name); else subscription.add(name);      // the ones on the TV first
                addProvider(t, name, "sub", mine);
                if (t.pkg == null && mine) {
                    t.app = s[1];
                    t.pkg = s[2];
                }
                if (mine) addOption(t, s, "");
            }
            for (String type : new String[] {"rent", "buy"}) {
                JSONArray list = br == null ? null : br.optJSONArray(type);
                for (int i = 0; list != null && i < list.length(); i++) {
                    JSONObject p = list.getJSONObject(i);
                    String name = p.optString("provider_name");
                    if (name.toLowerCase(Locale.ROOT).contains(" channel")) continue;
                    // A store on the TV (Amazon Video, through the Prime Video app) opens like a subscription does
                    String[] s = recs.service(name, p.optInt("provider_id"));
                    boolean mine = s != null && recs.installed(s[2]);
                    if (mine && t.pkg == null) {
                        t.app = s[1];
                        t.pkg = s[2];
                    }
                    if (mine) addOption(t, s, type.equals("rent") ? " (alugar)" : " (comprar)");
                    addProvider(t, name, type, mine);
                    if (!other.contains(name) && !subscription.contains(name)) {
                        if (mine) other.add(0, name); else other.add(name);
                    }
                }
            }
            t.resolved = true;
            if (!subscription.isEmpty()) t.where = join(subscription, 3);
            else if (!other.isEmpty()) t.where = "Alugar ou comprar: " + join(other, 2);
            else t.where = "Sem streaming por aqui";
            t.whereKnown = true;
        } catch (Exception e) {
            AppLog.w("catalog where: " + e.getMessage());
        }
    }

    /** The app a channel lives in: Prime Video for "… Amazon Channel", Apple TV for "… Apple TV Channel"; null otherwise. */
    private String[] channelHost(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(" amazon channel")) return recs.service("Prime Video", 0);
        if (n.endsWith(" apple tv channel")) return recs.service("Apple TV", 350);
        return null;
    }

    /** "Paramount+ Amazon Channel" → "Paramount+" (and TMDB's "Paramount Plus" → "Paramount+"). */
    private static String channelName(String name) {
        String n = name.replaceAll("(?i)\\s+(amazon|apple tv) channel$", "").trim();
        return n.replaceAll("(?i)\\s+plus\\b", "+");
    }

    /** One chip per service: the ones on the TV first, then subscriptions, then rentals and purchases; a service shows once. */
    private static void addProvider(Title t, String name, String type, boolean mine) {
        for (String[] p : t.providers) if (p[0].equals(name)) return;
        String[] chip = {name, type, mine ? "1" : "0"};
        int at = 0;
        while (at < t.providers.size() && rank(t.providers.get(at)) <= rank(chip)) at++;
        t.providers.add(at, chip);
    }

    private static int rank(String[] p) {
        return (p[2].equals("1") ? 0 : 3) + (p[1].equals("sub") ? 0 : p[1].equals("rent") ? 1 : 2);
    }

    /** One entry per app: an app that has it by subscription isn't listed again as a rental. */
    private static void addOption(Title t, String[] service, String suffix) {
        // One entry per app on the TV: Paramount+ and Claro tv+ are both Claro tv+ there, so it is listed once
        for (String[] o : t.options) if (o[0].equals(service[1]) || o[1].equals(service[2])) return;
        if (Recs.CLARO_TV.equals(service[2]) && !service[1].equals("clarotv")) suffix += " (no Claro tv+)";
        t.options.add(new String[] {service[1], service[2], Recs.nameOf(service[1]) + suffix});
    }

    /** Looks up where the title streams (when it isn't known yet), then calls `done` on the main thread. */
    void where(final Title t, final Runnable done) {
        if (t.whereKnown) {
            main.post(done);
            return;
        }
        searcher.execute(new Runnable() { @Override public void run() {
            fillWhere(t);
            main.post(done);
        } });
    }

    private static String join(List<String> names, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size() && i < max; i++) sb.append(i == 0 ? "" : " · ").append(names.get(i));
        if (names.size() > max) sb.append(" +").append(names.size() - max);
        return sb.toString();
    }

    // MARK: - Saved copy

    private void notifyListener() {
        main.post(new Runnable() {
            @Override public void run() {
                Listener l = listener;
                if (l != null) l.onCatalog();
            }
        });
    }

    private void save(String kind, List<Shelf> list) {
        try {
            JSONArray a = new JSONArray();
            for (Shelf s : list) {
                JSONArray items = new JSONArray();
                for (Title t : s.items) {
                    items.put(new JSONObject().put("id", t.id).put("kind", t.kind).put("name", t.name).put("local", t.local)
                            .put("poster", t.poster).put("year", t.year).put("rating", t.rating)
                            .put("app", t.app == null ? "" : t.app).put("pkg", t.pkg == null ? "" : t.pkg));
                }
                a.put(new JSONObject().put("title", s.title).put("items", items));
            }
            cache.edit().putString("shelves-" + kind, a.toString()).putLong("at-" + kind, System.currentTimeMillis()).apply();
        } catch (Exception ignored) {
        }
    }

    private static List<Shelf> parse(JSONArray a) throws Exception {
        List<Shelf> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject so = a.getJSONObject(i);
            Shelf s = new Shelf();
            s.title = so.getString("title");
            JSONArray items = so.getJSONArray("items");
            for (int j = 0; j < items.length(); j++) {
                JSONObject o = items.getJSONObject(j);
                Title t = new Title();
                t.id = o.getInt("id");
                t.kind = o.getString("kind");
                t.name = o.optString("name");
                t.local = o.optString("local");
                t.poster = o.optString("poster");
                t.year = o.optString("year");
                t.rating = (float) o.optDouble("rating", 0);
                String app = o.optString("app"), pkg = o.optString("pkg");
                t.app = app.isEmpty() ? null : app;
                t.pkg = pkg.isEmpty() ? null : pkg;
                t.resolved = t.pkg != null;
                s.items.add(t);
            }
            out.add(s);
        }
        return out;
    }
}
